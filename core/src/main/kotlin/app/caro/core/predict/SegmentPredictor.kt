package app.caro.core.predict

import app.caro.core.model.RoadSegment
import app.caro.core.time.TimeContext
import app.caro.core.time.bucketDistance
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

enum class PredictionSource { ROAD_TYPE_ONLY, HISTORY, HISTORY_AND_LIVE }

data class SegmentPrediction(
    val meanS: Double,
    val p10S: Double,
    val p90S: Double,
    val baselineS: Double,           // free-flow reference for this segment
    val confidence: Double,          // 0..1
    val evidenceJourneys: Int,
    val independentDrivers: Int,
    val congestion: CongestionLevel,
    val congestionIsLive: Boolean,
    val relativeDelay: Double,
    val source: PredictionSource,
    val live: LiveState?,
)

data class PredictorConfig(
    /** Cold start: the routing profile's estimate, made a little conservative. */
    val coldStartFactor: Double = 1.08,
    val priorSdLog: Double = 0.30,
    val priorStrength: Double = 2.0,     // pseudo-observations behind each level of the hierarchy
    val minSdLog: Double = 0.08,
    /** Prior rain slowdown used until a segment has its own wet-weather data. Adjustable, not measured. */
    val wetFactorPrior: Double = 1.10,
    /** Live data fades as the arrival time at a segment moves further into the future. */
    val liveFadeMinutes: Double = 20.0,
    val segmentCorrelation: Double = 0.3,
)

/**
 * Predicts travel time on one segment for the moment the driver is expected to reach it.
 * Hierarchical shrinkage: road-type prior -> same slot any day -> same slot in the day group
 * (workdays / rest days) -> same slot on the same day of week. Each level only moves the estimate
 * as far as its evidence justifies, so two drives can't overturn a well-established pattern.
 */
class SegmentPredictor(
    private val time: TimeContext,
    val config: PredictorConfig = PredictorConfig(),
    /** Global wet-weather multiplier learned across all segments (falls back to the prior). */
    var learnedWetFactor: Double? = null,
    /** This driver's acceleration/braking (time lost per stop). */
    var driving: app.caro.core.learn.DrivingProfile = app.caro.core.learn.DrivingProfile(),
) {
    /** Starting estimate for a segment with no history: road-type speed x rush hour + expected junction delay. */
    fun prior(seg: RoadSegment, key: app.caro.core.time.TimeKey): Triple<Double, Double, JunctionDelay> {
        val rush = RushHour.factor(seg.kind(), key.dayKey, key.bucket, time.isWorkday(key.dayKey))
        val j = JunctionModel.at(seg, rush, driving)
        val drive = seg.baseDurationS * config.coldStartFactor * rush
        // Lights make the time less predictable: widen the prior where a signal is likely.
        val sd = sqrt(config.priorSdLog * config.priorSdLog + (j.signalProbability * 0.25) * (j.signalProbability * 0.25))
        return Triple(drive + j.expectedS, sd, j)
    }

    private data class Agg(val weight: Double, val meanLog: Double, val varLog: Double, val journeys: Int, val drivers: Int)

    private fun aggregate(stats: List<BucketStat>, bucket: Int, days: Set<Int>?, spread: Int): Agg? {
        var w = 0.0; var s = 0.0; var ss = 0.0; var j = 0; var d = 0
        for (st in stats) {
            if (days != null && st.dayKey !in days) continue
            val bd = bucketDistance(st.bucket, bucket)
            if (bd > spread) continue
            val k = when (bd) { 0 -> 1.0; 1 -> 0.6; 2 -> 0.35; else -> 0.15 } * st.weight
            if (k <= 0) continue
            w += k; s += k * st.meanLog
            ss += k * ((if (st.varianceLog.isNaN()) 0.0 else st.varianceLog) + st.meanLog * st.meanLog)
            j += st.journeys; d = max(d, st.drivers)
        }
        if (w <= 0) return null
        val mean = s / w
        return Agg(w, mean, max(0.0, ss / w - mean * mean), j, d)
    }

    /** Free-flow reference: the quickest well-observed slot, or the road-type estimate. */
    fun baselineS(seg: RoadSegment, history: SegmentHistory?): Double {
        val best = history?.of(Condition.NORMAL)?.filter { it.weight >= 2.0 }?.minOfOrNull { it.meanS }
        return best?.coerceAtMost(seg.baseDurationS * config.coldStartFactor * 1.5) ?: (seg.baseDurationS * config.coldStartFactor)
    }

    fun predict(
        seg: RoadSegment,
        arrivalMs: Long,
        nowMs: Long,
        condition: Condition,
        history: SegmentHistory?,
        live: LiveState?,
    ): SegmentPrediction {
        val key = time.keyOf(arrivalMs)
        val (priorS, priorSd, _) = prior(seg, key)
        val priorMean = ln(max(1.0, priorS))
        var mu = priorMean
        var varLog = priorSd * priorSd
        var strength = 0.0
        var journeys = 0; var drivers = 0

        val wantWet = condition == Condition.WET
        val normal = history?.of(Condition.NORMAL).orEmpty()
        val levels = listOf(
            Triple<Set<Int>?, Int, Double>(null, 4, 0.5),
            Triple(time.groupOf(key.dayKey), 3, 0.8),
            Triple(setOf(key.dayKey), 2, 1.0),
        )
        for ((days, spread, trust) in levels) {
            val a = aggregate(normal, key.bucket, days, spread) ?: continue
            val n = a.weight * trust
            mu = (config.priorStrength * mu + n * a.meanLog) / (config.priorStrength + n)
            if (a.weight >= 2.0) varLog = (config.priorStrength * varLog + a.weight * max(a.varLog, config.minSdLog * config.minSdLog)) / (config.priorStrength + a.weight)
            strength = max(strength, n)
            journeys = max(journeys, a.journeys); drivers = max(drivers, a.drivers)
        }

        // Weather: use the segment's own wet profile when it has one, else a global multiplier.
        if (wantWet) {
            val wet = history?.of(Condition.WET).orEmpty()
            val a = aggregate(wet, key.bucket, null, 4)
            mu = if (a != null && a.weight >= 3.0) (config.priorStrength * mu + a.weight * a.meanLog) / (config.priorStrength + a.weight)
            else mu + ln(learnedWetFactor ?: config.wetFactorPrior)
            varLog *= 1.3
        }

        val baseline = baselineS(seg, history)
        val historicalMean = exp(mu)

        // Live data counts for segments reached soon, and fades for segments reached later.
        var liveUsed = false
        if (live != null && live.independentReports > 0) {
            val minutesAhead = max(0.0, (arrivalMs - nowMs) / 60_000.0)
            val fade = exp(-(minutesAhead + live.ageMinutes) / config.liveFadeMinutes)
            val evidence = 1 - exp(-live.independentReports / 1.5)
            val w = fade * evidence
            if (w > 0.05) {
                mu += w * ln(live.ratio.coerceIn(0.5, 6.0))
                liveUsed = true
            }
        }

        val posteriorVar = varLog / (1 + config.priorStrength + strength)
        val sd = sqrt(max(varLog, config.minSdLog * config.minSdLog) + posteriorVar)
        val mean = exp(mu + sd * sd / 2)  // lognormal mean
        val p10 = exp(mu - 1.2816 * sd)
        val p90 = exp(mu + 1.2816 * sd)
        val confidence = (strength / (strength + 4.0)) * (if (drivers >= 3) 1.0 else 0.75 + 0.08 * drivers)

        val liveDelay = if (liveUsed && live != null) live.ratio * historicalMean / baseline - 1 else null
        val relDelay = liveDelay ?: (exp(mu) / baseline - 1)
        val level = if (liveUsed || strength >= 2.0) CongestionLevel.ofRelativeDelay(relDelay) else CongestionLevel.UNKNOWN

        return SegmentPrediction(
            meanS = mean, p10S = p10, p90S = p90, baselineS = baseline, confidence = confidence.coerceIn(0.0, 1.0),
            evidenceJourneys = journeys, independentDrivers = drivers, congestion = level, congestionIsLive = liveUsed,
            relativeDelay = relDelay,
            source = when { liveUsed -> PredictionSource.HISTORY_AND_LIVE; strength > 0 -> PredictionSource.HISTORY; else -> PredictionSource.ROAD_TYPE_ONLY },
            live = live,
        )
    }

    /** Typical spread of a prediction, used by Layer 3 to judge whether an observation is unusual. */
    fun expectedLog(seg: RoadSegment, atMs: Long, condition: Condition, history: SegmentHistory?): Pair<Double, Double> {
        val p = predict(seg, atMs, atMs, condition, history, null)
        val mu = (ln(p.p10S) + ln(p.p90S)) / 2
        val sd = (ln(p.p90S) - ln(p.p10S)) / (2 * 1.2816)
        return mu to max(sd, config.minSdLog)
    }
}
