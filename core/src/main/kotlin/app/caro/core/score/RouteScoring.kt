package app.caro.core.score

import app.caro.core.model.CandidateRoute
import app.caro.core.model.ManeuverType
import app.caro.core.model.RoadSegment
import app.caro.core.predict.CongestionLevel
import app.caro.core.predict.CongestionModel
import app.caro.core.predict.Condition
import app.caro.core.predict.LiveState
import app.caro.core.predict.SegmentHistory
import app.caro.core.predict.SegmentPrediction
import app.caro.core.predict.SegmentPredictor
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class RouteMode { FASTEST, BALANCED, PERSONAL }

/** Personal preferences. They change ranking only; legal restrictions are enforced by the router. */
data class PersonalPrefs(
    val avoidTolls: Boolean = false,
    val avoidMotorways: Boolean = false,
    val reliabilityWeight: Double = 0.5,   // 0 = only speed matters, 1 = strongly prefer predictable routes
    val fewerTurns: Boolean = false,
    val avoidMinorRoads: Boolean = false,
)

data class ScoreWeights(val uncertainty: Double, val suitability: Double, val perTurnS: Double, val congestion: Boolean) {
    companion object {
        fun of(mode: RouteMode, p: PersonalPrefs) = when (mode) {
            RouteMode.FASTEST -> ScoreWeights(0.0, 0.0, 0.0, congestion = true)
            RouteMode.BALANCED -> ScoreWeights(0.5, 1.0, 4.0, congestion = true)
            RouteMode.PERSONAL -> ScoreWeights(p.reliabilityWeight, if (p.avoidMinorRoads) 2.0 else 0.5, if (p.fewerTurns) 12.0 else 3.0, congestion = true)
        }
    }
}

data class SegmentEval(
    val segment: RoadSegment,
    val arrivalMs: Long,
    val prediction: SegmentPrediction,
    val congestionPenaltyS: Double,
    val suitabilityPenaltyS: Double,
    val uncertaintyPenaltyS: Double,
) {
    val costS get() = prediction.meanS + congestionPenaltyS + suitabilityPenaltyS + uncertaintyPenaltyS
}

data class RouteEvaluation(
    val route: CandidateRoute,
    val segments: List<SegmentEval>,
    val departureMs: Long,
    val predictedS: Double,
    val p10S: Double,
    val p90S: Double,
    val freeFlowS: Double,
    val costS: Double,
    val confidence: Double,
    val turns: Int,
    val rightTurns: Int,
    val knownFraction: Double,     // share of distance with drive history
    val congestedM: Double,        // distance with moderate+ congestion
    val worst: SegmentEval?,       // most delayed segment
    val hasToll: Boolean,
    val hasMotorway: Boolean,
    /** Extra time added for drivers' reports (accident, jam, flood...) and known jam spots on this route. */
    val reportPenaltyS: Double = 0.0,
    /** e.g. "Accident reported 8 min ago" (shown on the route card). */
    val reportNote: String? = null,
    /** Toll plazas on this route (from OpenStreetMap). */
    val tollPlazas: Int = 0,
    /** Toll price for the chosen vehicle class, when the route's toll plazas are in the price list. */
    val toll: TollPrice? = null,
) {
    val etaMs get() = departureMs + (predictedS * 1000).toLong()
}

data class RankedRoute(
    val evaluation: RouteEvaluation,
    val rank: Int,
    val efficiencyScore: Int,
    val labels: List<String>,      // "Fastest", "Most reliable", "Balanced pick"
    val reasons: List<String>,
)

/** Supplies per-segment knowledge; loaded in one batch per evaluation so it stays fast on low-end phones. */
fun interface KnowledgeSource {
    fun load(segmentIds: Collection<String>): Map<String, Pair<SegmentHistory?, LiveState?>>
}

class RouteEvaluator(private val predictor: SegmentPredictor) {

    /**
     * Walks the route segment by segment, advancing the clock by each prediction, so every segment
     * is predicted for the time the driver will actually reach it, not the departure time.
     */
    fun evaluate(
        route: CandidateRoute,
        departureMs: Long,
        nowMs: Long,
        condition: Condition,
        knowledge: Map<String, Pair<SegmentHistory?, LiveState?>>,
        weights: ScoreWeights,
        personalPaceRatio: Double = 1.0,
        startFromM: Double = 0.0,
    ): RouteEvaluation {
        var clock = departureMs.toDouble()
        val evals = ArrayList<SegmentEval>(route.segments.size)
        var mean = 0.0; var sdSum = 0.0; var varSum = 0.0; var free = 0.0; var cost = 0.0
        var known = 0.0; var congested = 0.0; var confW = 0.0
        for (seg in route.segments) {
            if (seg.endDistanceM <= startFromM) continue
            val fraction = if (seg.startDistanceM >= startFromM) 1.0 else (seg.endDistanceM - startFromM) / seg.lengthM
            val (hist, live) = knowledge[seg.id] ?: (null to null)
            val raw = predictor.predict(seg, clock.toLong(), nowMs, condition, hist, live)
            // Personal pace adjusts only the moving part of the prediction, and never below the road-type time.
            val personal = if (personalPaceRatio != 1.0) (raw.meanS / personalPaceRatio).coerceAtLeast(seg.baseDurationS * 0.9) else raw.meanS
            val scale = personal / raw.meanS * fraction
            val p = raw.copy(meanS = raw.meanS * scale, p10S = raw.p10S * scale, p90S = raw.p90S * scale, baselineS = raw.baselineS * fraction)
            val congPen = if (weights.congestion) p.meanS * CongestionModel.penaltyFraction(
                p.congestion, if (p.congestionIsLive) p.live?.independentReports ?: 0 else p.evidenceJourneys.coerceAtMost(3),
                p.live?.sustainedMinutes ?: 15.0, p.confidence.coerceAtLeast(0.4)) else 0.0
            val minor = seg.baseSpeedKmh in 0.1..25.0 && "motorway" !in seg.classes
            val suitPen = if (minor) weights.suitability * 0.15 * p.meanS else 0.0
            val uncPen = weights.uncertainty * (p.p90S - p.meanS).coerceAtLeast(0.0)
            val e = SegmentEval(seg, clock.toLong(), p, congPen, suitPen, uncPen)
            evals += e
            clock += p.meanS * 1000
            mean += p.meanS; free += p.baselineS; cost += e.costS
            val sd = (p.p90S - p.p10S) / (2 * 1.2816)
            sdSum += sd; varSum += sd * sd
            if (p.evidenceJourneys > 0) known += seg.lengthM * fraction
            if (p.congestion.ordinal in CongestionLevel.MODERATE.ordinal..CongestionLevel.SEVERE.ordinal) congested += seg.lengthM * fraction
            confW += p.confidence * seg.lengthM * fraction
        }
        val rho = predictor.config.segmentCorrelation
        val routeSd = sqrt((1 - rho) * varSum + rho * sdSum * sdSum)
        val upcoming = route.maneuvers.filter { it.distanceAlongM > startFromM }
        val turns = upcoming.count { it.type in TURNISH && it.modifier != null && it.modifier != "straight" }
        val rightTurns = upcoming.count { it.type in TURNISH && it.modifier in setOf("right", "sharp right", "uturn") }
        cost += turns * weights.perTurnS
        val remaining = (route.distanceM - startFromM).coerceAtLeast(1.0)
        return RouteEvaluation(
            route = route, segments = evals, departureMs = departureMs,
            predictedS = mean, p10S = (mean - 1.2816 * routeSd).coerceAtLeast(free * 0.85), p90S = mean + 1.2816 * routeSd,
            freeFlowS = free, costS = cost, confidence = (confW / remaining).coerceIn(0.0, 1.0),
            turns = turns, rightTurns = rightTurns, knownFraction = known / remaining, congestedM = congested,
            worst = evals.maxByOrNull { it.prediction.meanS - it.prediction.baselineS },
            hasToll = route.segments.any { "toll" in it.classes }, hasMotorway = route.segments.any { "motorway" in it.classes },
        )
    }

    companion object {
        private val TURNISH = setOf(ManeuverType.TURN, ManeuverType.END_OF_ROAD, ManeuverType.FORK, ManeuverType.ON_RAMP,
            ManeuverType.OFF_RAMP, ManeuverType.ROUNDABOUT, ManeuverType.ROTARY, ManeuverType.ROUNDABOUT_TURN, ManeuverType.MERGE)
    }
}

object RouteRanker {
    /**
     * Efficiency score (0-100), one fixed benchmark for every candidate:
     *   100 x (quickest free-flow time among all candidates) / (this route's predicted time).
     * 100 = this trip is predicted to take as little time as the ideal empty-road route would.
     * The History screen compares it with actual trips, so it can be checked against reality.
     */
    fun efficiency(e: RouteEvaluation, idealS: Double) = (100.0 * idealS / e.predictedS).roundToInt().coerceIn(0, 100)

    fun rank(evals: List<RouteEvaluation>, mode: RouteMode): List<RankedRoute> {
        if (evals.isEmpty()) return emptyList()
        val ideal = evals.minOf { it.freeFlowS }
        val sorted = when (mode) {
            RouteMode.FASTEST -> evals.sortedBy { it.predictedS }
            else -> evals.sortedBy { it.costS }
        }
        val fastest = evals.minBy { it.predictedS }
        val reliable = evals.minBy { it.p90S - it.p10S + it.predictedS * 0.2 }
        val balanced = sorted.first()
        return sorted.mapIndexed { i, e ->
            val labels = buildList {
                if (e === fastest) add("Fastest")
                if (e === reliable && e !== fastest) add("Most reliable")
                if (mode != RouteMode.FASTEST && e === balanced && e !== fastest) add(if (mode == RouteMode.BALANCED) "Balanced pick" else "Your preference")
            }
            RankedRoute(e, i + 1, efficiency(e, ideal), labels, reasons(e, evals, fastest))
        }
    }

    fun minutes(s: Double) = (s / 60.0).roundToInt().coerceAtLeast(1)

    private fun reasons(e: RouteEvaluation, all: List<RouteEvaluation>, fastest: RouteEvaluation): List<String> = buildList {
        val others = all.filter { it !== e }
        if (e === fastest && others.isNotEmpty()) {
            val next = others.minOf { it.predictedS }
            val gain = next - e.predictedS
            add(if (gain >= 60) "Quickest predicted: ${minutes(gain)} min faster than the next option" else "Quickest predicted, but the next option is within a minute")
            val runner = others.minBy { it.predictedS }
            val mineLen = e.route.segments.associate { it.id to it.lengthM }
            val shared = runner.route.segments.sumOf { if (it.id in mineLen) it.lengthM else 0.0 } / maxOf(1.0, e.route.distanceM)
            val p = Odds.chanceFaster(e.predictedS, Odds.sdOf(e.p10S, e.p90S), runner.predictedS, Odds.sdOf(runner.p10S, runner.p90S), shared)
            add("Really the quicker one about ${Odds.inTen(p)} times in 10")
        } else if (e !== fastest) {
            add("${minutes(e.predictedS - fastest.predictedS)} min slower than the fastest route")
        }
        // Traffic it avoids: congested stretches on other routes that this one does not use.
        val mine = e.route.segments.map { it.id }.toSet()
        val avoided = others.flatMap { it.segments }.filter {
            it.segment.id !in mine && it.prediction.congestion.ordinal in CongestionLevel.MODERATE.ordinal..CongestionLevel.SEVERE.ordinal
        }.maxByOrNull { it.prediction.meanS - it.prediction.baselineS }
        if (avoided != null && avoided.segment.roadName.isNotBlank()) {
            val extra = avoided.prediction.meanS - avoided.prediction.baselineS
            if (extra >= 30) add("Avoids ${if (avoided.prediction.congestionIsLive) "slow traffic now" else "usual slow traffic"} on ${avoided.segment.roadName} (+${minutes(extra)} min there)")
        }
        e.worst?.let { w ->
            val extra = w.prediction.meanS - w.prediction.baselineS
            if (extra >= 60 && w.segment.roadName.isNotBlank()) add("Slowest part: ${w.segment.roadName}, ${w.prediction.congestion.label.lowercase()} (+${minutes(extra)} min)")
        }
        when {
            e.knownFraction >= 0.6 -> add("Based on your past drives over ${(e.knownFraction * 100).roundToInt()}% of this route")
            e.knownFraction > 0.05 -> add("Drive history covers ${(e.knownFraction * 100).roundToInt()}% of this route; the rest uses road-type speeds")
            else -> add("No drive history here yet: times come from road types and will improve as you drive")
        }
        add("9 times in 10 the trip takes ${minutes(e.p90S)} min or less")
        if (e.p90S - e.p10S >= 300) add("Wide time range (${minutes(e.p10S)}-${minutes(e.p90S)} min): conditions here vary a lot")
        if (e.hasToll) add("Uses toll roads")
        if (e.rightTurns >= 4) add("${e.rightTurns} right turns across traffic")
    }
}
