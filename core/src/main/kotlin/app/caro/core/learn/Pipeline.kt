package app.caro.core.learn

import app.caro.core.model.CandidateRoute
import app.caro.core.nav.Fix
import app.caro.core.predict.BucketStat
import app.caro.core.predict.Condition
import app.caro.core.predict.SegmentHistory
import app.caro.core.predict.SegmentPredictor
import app.caro.core.time.TimeContext

/** Storage the pipeline needs; implemented with Room on the phone and with Postgres on the server. */
interface LearningStore {
    fun histories(segmentIds: Collection<String>): Map<String, SegmentHistory>
    fun recentObservations(segmentIds: Collection<String>, sinceMs: Long): List<RecentObservation>
    fun driverHasSeen(segmentId: String): Boolean
}

data class EvidenceRecord(
    val traversal: Traversal,
    val normalisedS: Double,
    val verdict: TemporalVerdict,
    val corroboration: Corroboration,
    val update: ConsensusUpdate,
)

data class PipelineResult(
    val evidence: List<EvidenceRecord>,
    val statUpdates: List<BucketStat>,
    val calibration: DriverCalibration,
    val report: NormaliserReport,
)

/** Runs one finished trip through layers 2-5. Layer 1 (raw fixes) is stored before this runs. */
class LearningPipeline(private val predictor: SegmentPredictor, private val time: TimeContext) {
    private val l3 = Layer3TemporalValidator(predictor)

    fun process(
        matched: CandidateRoute,
        rawFixes: List<Fix>,
        journeyId: String,
        driverId: String,
        calibration: DriverCalibration,
        store: LearningStore,
        conditionAt: (Long) -> Condition,
    ): PipelineResult {
        val (clean, report) = Layer2Normaliser.clean(rawFixes)
        val traversals = Layer2Normaliser.traversals(matched, clean, journeyId, driverId, conditionAt)
        val ids = traversals.map { it.segmentId }.toSet()
        val histories = store.histories(ids)
        val recent = store.recentObservations(ids, (traversals.minOfOrNull { it.entryMs } ?: 0L) - 3_600_000L)

        var cal = calibration
        val pending = HashMap<String, BucketStat>()
        val evidence = ArrayList<EvidenceRecord>()
        // Ratios of each traversal vs expectation, to let neighbours corroborate each other.
        val ratios = traversals.map { t ->
            val (mu, _) = predictor.expectedLog(t.segment, t.entryMs, Condition.NORMAL, histories[t.segmentId])
            t.normalisedS(cal.ratio) / Math.exp(mu)
        }
        traversals.forEachIndexed { i, t ->
            val hist = histories[t.segmentId]
            // Calibrate against the established consensus where there is one, else the road-type estimate.
            val (mu, _) = predictor.expectedLog(t.segment, t.entryMs, Condition.NORMAL, hist)
            cal = cal.update(t, if ((hist?.maxDrivers ?: 0) >= 2) Math.exp(mu) else t.segment.baseDurationS)
            val norm = t.normalisedS(cal.ratio)
            val verdict = l3.validate(t, norm, hist)
            val corr = Layer4Corroborator.check(t, ratios[i], recent, listOfNotNull(ratios.getOrNull(i - 1), ratios.getOrNull(i + 1)))
            val key = time.keyOf(t.entryMs)
            val mapKey = "${t.segmentId}|${key.dayKey}|${key.bucket}|${t.condition}"
            val existing = pending[mapKey] ?: hist?.byCondition?.values?.flatten()?.firstOrNull {
                it.dayKey == key.dayKey && it.bucket == key.bucket && it.condition == t.condition
            }
            val upd = Layer5Consensus.apply(t, norm, verdict, corr, existing, time, !store.driverHasSeen(t.segmentId))
            pending["${t.segmentId}|${key.dayKey}|${key.bucket}|${upd.stat.condition}"] = upd.stat
            evidence += EvidenceRecord(t, norm, verdict, corr, upd)
        }
        return PipelineResult(evidence, pending.values.toList(), cal, report)
    }
}

/** Decision-outcome record: what CARO predicted vs what actually happened (for the History screen and training). */
data class JourneyOutcome(val predictedS: Double, val actualS: Double, val p10S: Double, val p90S: Double) {
    val errorS get() = actualS - predictedS
    val percentError get() = errorS / actualS * 100
    val withinRange get() = actualS in p10S..p90S
}

object OutcomeStats {
    data class Summary(val trips: Int, val maeS: Double, val medianAeS: Double, val mapePct: Double, val inRangePct: Double, val biasS: Double)

    fun summarise(outcomes: List<JourneyOutcome>): Summary? {
        if (outcomes.isEmpty()) return null
        val ae = outcomes.map { Math.abs(it.errorS) }.sorted()
        return Summary(
            outcomes.size, ae.average(), ae[ae.size / 2],
            outcomes.map { Math.abs(it.percentError) }.average(),
            outcomes.count { it.withinRange } * 100.0 / outcomes.size,
            outcomes.map { it.errorS }.average(),
        )
    }
}
