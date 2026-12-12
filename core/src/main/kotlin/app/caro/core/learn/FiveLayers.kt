package app.caro.core.learn

import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import app.caro.core.model.CandidateRoute
import app.caro.core.model.RoadSegment
import app.caro.core.nav.Fix
import app.caro.core.predict.BucketStat
import app.caro.core.predict.Condition
import app.caro.core.predict.SegmentHistory
import app.caro.core.predict.SegmentPredictor
import app.caro.core.time.TimeContext
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/*
 * CARO's five evidence layers. Each layer is a separate stage with its own output type, so a raw
 * GPS fix can never change routing knowledge without passing every check:
 *
 *   L1 RawFix          -> stored untouched (gps_fixes)
 *   L2 Traversal       -> cleaned, map-matched, per-segment time, driver-normalised
 *   L3 TemporalVerdict -> is it plausible for this segment, direction, time slot, weather?
 *   L4 Corroboration   -> do other drivers / neighbouring segments agree?
 *   L5 ConsensusUpdate -> weighted, decayed statistics used by the predictor
 */

// ---------- Layer 2: normalisation ----------

data class Traversal(
    val segmentId: String,
    val segment: RoadSegment,
    val journeyId: String,
    val driverId: String,
    val entryMs: Long,
    val exitMs: Long,
    val movingS: Double,
    val stoppedS: Double,
    val meanAccuracyM: Double,
    val quality: Double,             // 0..1 from GPS accuracy, sampling gaps and match offset
    val condition: Condition,
) {
    val observedS get() = (exitMs - entryMs) / 1000.0
    /** Shared-scale time: the driver's personal pace removed from the moving part. */
    fun normalisedS(paceRatio: Double) = movingS * paceRatio + stoppedS
}

data class NormaliserReport(val kept: Int, val droppedAccuracy: Int, val droppedDuplicate: Int, val droppedSpike: Int, val droppedOffRoad: Int)

object Layer2Normaliser {
    const val MAX_ACCURACY_M = 35.0
    const val MAX_SPEED_MPS = 50.0      // 180 km/h: anything faster between fixes is a GPS jump
    const val MAX_OFFSET_M = 40.0
    const val MAX_GAP_S = 45.0

    /** Removes inaccurate fixes, duplicates and impossible jumps (GPS drift / spikes). */
    fun clean(fixes: List<Fix>): Pair<List<Fix>, NormaliserReport> {
        var acc = 0; var dup = 0; var spike = 0
        val out = ArrayList<Fix>(fixes.size)
        for (f in fixes.sortedBy { it.timeMs }) {
            if (f.accuracyM > MAX_ACCURACY_M) { acc++; continue }
            val prev = out.lastOrNull()
            if (prev != null) {
                if (f.timeMs == prev.timeMs || (f.position == prev.position && f.timeMs - prev.timeMs < 1000)) { dup++; continue }
                val dt = (f.timeMs - prev.timeMs) / 1000.0
                if (Geo.distanceM(prev.position, f.position) / dt > MAX_SPEED_MPS) { spike++; continue }
            }
            out += f
        }
        return out to NormaliserReport(out.size, acc, dup, spike, 0)
    }

    /**
     * Map-matches fixes onto the matched route geometry (from OSRM /match or the followed route)
     * and extracts one traversal per complete segment. Partial traversals are dropped.
     */
    fun traversals(
        route: CandidateRoute,
        fixes: List<Fix>,
        journeyId: String,
        driverId: String,
        conditionAt: (Long) -> Condition,
    ): List<Traversal> {
        val line = route.line
        data class P(val t: Long, val along: Double, val acc: Double, val offset: Double, val speed: Double?)
        val pts = ArrayList<P>()
        var cursor = 0
        for (f in fixes) {
            val s = line.snap(f.position, (cursor - 3).coerceAtLeast(0), (cursor + 80).coerceAtMost(line.points.size - 1)) ?: continue
            if (s.offsetM > MAX_OFFSET_M) continue
            if (pts.isNotEmpty() && s.distanceAlongM < pts.last().along - 15) continue   // no going backwards
            cursor = s.index
            pts += P(f.timeMs, max(s.distanceAlongM, pts.lastOrNull()?.along ?: 0.0), f.accuracyM, s.offsetM, f.speedMps)
        }
        if (pts.size < 2) return emptyList()

        fun timeAt(d: Double): Pair<Long, Double>? {   // interpolated time + gap length at distance d
            val i = pts.indexOfFirst { it.along >= d }
            if (i <= 0) return null
            val a = pts[i - 1]; val b = pts[i]
            val gap = (b.t - a.t) / 1000.0
            val f = if (b.along == a.along) 0.0 else (d - a.along) / (b.along - a.along)
            return (a.t + ((b.t - a.t) * f).toLong()) to gap
        }

        val out = ArrayList<Traversal>()
        for (seg in route.segments) {
            if (!seg.complete) continue
            val (tIn, gIn) = timeAt(seg.startDistanceM) ?: continue
            val (tOut, gOut) = timeAt(seg.endDistanceM) ?: continue
            if (gIn > MAX_GAP_S || gOut > MAX_GAP_S || tOut <= tIn) continue
            val inside = pts.filter { it.t in tIn..tOut }
            // Stationary time: fixes inside the segment with speed under ~4 km/h.
            var stopped = 0.0
            for (k in 1 until inside.size) {
                val dt = (inside[k].t - inside[k - 1].t) / 1000.0
                val sp = inside[k].speed ?: ((inside[k].along - inside[k - 1].along) / dt)
                if (sp < 1.1) stopped += dt
            }
            val total = (tOut - tIn) / 1000.0
            val meanAcc = if (inside.isEmpty()) max(gIn, gOut) else inside.map { it.acc }.average()
            val maxGap = inside.zipWithNext { a, b -> (b.t - a.t) / 1000.0 }.maxOrNull() ?: max(gIn, gOut)
            val quality = (1.0 - meanAcc / 50.0).coerceIn(0.1, 1.0) * (1.0 - maxGap / 90.0).coerceIn(0.2, 1.0)
            // Implausibly fast for the road (e.g. GPS shortcut): reject outright.
            if (seg.lengthM / total > MAX_SPEED_MPS) continue
            out += Traversal(seg.id, seg, journeyId, driverId, tIn, tOut, (total - stopped).coerceAtLeast(0.0), min(stopped, total), meanAcc, quality, conditionAt(tIn))
        }
        return out
    }
}

// ---------- Driver calibration (supports Layer 2; private to the phone) ----------

/**
 * The driver's pace relative to the reference time on clear, straight, free-moving roads.
 * ratio > 1 means this driver is usually quicker than the reference. It is used to put their
 * observations on a shared scale, never to tell them to drive faster.
 */
data class DriverCalibration(val logRatio: Double = 0.0, val samples: Int = 0, val enabled: Boolean = true) {
    val ratio: Double get() = if (!enabled || samples < 5) 1.0 else Math.exp(logRatio).coerceIn(0.75, 1.25)

    fun eligible(t: Traversal): Boolean =
        t.stoppedS < 1.0 && t.segment.lengthM >= 300 && t.segment.headingChangeDeg < 25 &&
            t.quality >= 0.6 && t.condition == Condition.NORMAL

    /** Robust update: each sample moves the estimate a bounded amount (outliers can't swing it). */
    fun update(t: Traversal, referenceS: Double): DriverCalibration {
        if (!enabled || !eligible(t) || t.movingS <= 0 || referenceS <= 0) return this
        val x = ln(referenceS / t.movingS).coerceIn(-0.4, 0.4)
        val step = if (samples < 20) 1.0 / (samples + 1) else 0.05
        val delta = (x - logRatio).coerceIn(-0.1, 0.1)
        return copy(logRatio = logRatio + step * delta, samples = samples + 1)
    }
}

// ---------- Layer 3: temporal validation ----------

enum class Plausibility { CONSISTENT, UNUSUAL, EXTREME }

data class TemporalVerdict(val z: Double, val plausibility: Plausibility, val expectedS: Double)

class Layer3TemporalValidator(private val predictor: SegmentPredictor) {
    fun validate(t: Traversal, normalisedS: Double, history: SegmentHistory?): TemporalVerdict {
        val (mu, sd) = predictor.expectedLog(t.segment, t.entryMs, if (t.condition == Condition.WET) Condition.WET else Condition.NORMAL, history)
        val z = (ln(normalisedS) - mu) / sd
        val p = when { abs(z) < 2.0 -> Plausibility.CONSISTENT; abs(z) < 4.0 -> Plausibility.UNUSUAL; else -> Plausibility.EXTREME }
        return TemporalVerdict(z, p, Math.exp(mu))
    }
}

// ---------- Layer 4: independent corroboration ----------

data class RecentObservation(val segmentId: String, val driverId: String, val journeyId: String, val timeMs: Long, val ratio: Double)

data class Corroboration(val independentDrivers: Int, val agreeing: Int, val neighbourAgrees: Boolean) {
    val corroborated get() = agreeing >= 1 || neighbourAgrees
}

object Layer4Corroborator {
    /**
     * Counts agreement from OTHER drivers on the same segment within +-30 min (same vehicle never
     * counts as independent), and whether the next/previous segment in this journey shows the same
     * kind of delay (real congestion spreads; a GPS glitch doesn't).
     */
    fun check(t: Traversal, ratio: Double, recent: List<RecentObservation>, neighbourRatios: List<Double>): Corroboration {
        val window = 30 * 60_000L
        val others = recent.filter { it.segmentId == t.segmentId && it.driverId != t.driverId && abs(it.timeMs - t.entryMs) <= window }
            .groupBy { it.driverId }.mapValues { (_, v) -> v.map { it.ratio }.sorted()[v.size / 2] }
        val agree = others.values.count { (it > 1.3) == (ratio > 1.3) && abs(ln(it) - ln(ratio)) < 0.5 }
        val neighbour = neighbourRatios.any { (it > 1.3 && ratio > 1.3) || (it < 1.15 && ratio < 1.15) }
        return Corroboration(others.size, agree, neighbour)
    }
}

// ---------- Layer 5: consensus ----------

data class ConsensusUpdate(val stat: BucketStat, val weight: Double, val accepted: Boolean, val note: String)

object Layer5Consensus {
    const val MODEL_VERSION = "caro-consensus-1"

    /**
     * Weighted (not majority) consensus: weight = GPS quality x plausibility x corroboration.
     * Extreme, uncorroborated observations go to the EXCEPTIONAL profile with tiny weight, so they
     * are kept as evidence but can't distort normal predictions. Wet trips go to the WET profile.
     */
    fun apply(t: Traversal, normalisedS: Double, verdict: TemporalVerdict, corr: Corroboration, existing: BucketStat?, time: TimeContext, firstTripOfDriver: Boolean): ConsensusUpdate {
        val key = time.keyOf(t.entryMs)
        var condition = t.condition
        val w = when (verdict.plausibility) {
            Plausibility.CONSISTENT -> 1.0
            Plausibility.UNUSUAL -> if (corr.corroborated) 0.8 else 0.4
            Plausibility.EXTREME -> if (corr.agreeing >= 2) 0.6 else { condition = Condition.EXCEPTIONAL; 0.1 }
        } * t.quality
        val base = existing?.takeIf { it.condition == condition }
            ?: BucketStat(t.segmentId, key.dayKey, key.bucket, condition)
        val updated = base.add(normalisedS, w, t.exitMs, firstTripOfDriver)
        val final = if (verdict.plausibility == Plausibility.EXTREME && !corr.corroborated) updated.withOutlier(t.exitMs) else updated
        return ConsensusUpdate(final, w, w >= 0.3, "${verdict.plausibility.name.lowercase()}, z=${"%.1f".format(java.util.Locale.US, verdict.z)}, corroborated=${corr.corroborated}")
    }
}

/** Weather snapshot at a place and time (Open-Meteo). Rain >= 0.5 mm/h counts as wet. */
data class WeatherSample(val timeMs: Long, val at: LatLng, val precipitationMm: Double, val temperatureC: Double?, val visibilityM: Double?, val windKmh: Double?, val code: Int?, val source: String = "open-meteo") {
    val condition get() = if (precipitationMm >= 0.5) Condition.WET else Condition.NORMAL
    val label get() = when {
        precipitationMm >= 7.5 -> "Heavy rain"
        precipitationMm >= 2.5 -> "Rain"
        precipitationMm >= 0.5 -> "Light rain"
        else -> "Dry"
    }
}
