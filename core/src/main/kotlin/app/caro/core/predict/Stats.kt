package app.caro.core.predict

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

/** Weather/condition class kept apart so temporary weather never rewrites the normal profile. */
enum class Condition { NORMAL, WET, EXCEPTIONAL }

/**
 * Layer-5 consensus statistics for one directional segment, in one 15-minute slot of one day key,
 * under one condition. Travel times are kept in log space (traffic delays are multiplicative).
 * Weights decay with age so old patterns fade when roads change (drift handling).
 */
data class BucketStat(
    val segmentId: String,
    val dayKey: Int,
    val bucket: Int,
    val condition: Condition,
    val weight: Double = 0.0,        // effective sample weight after quality/independence/decay
    val meanLog: Double = 0.0,
    val m2Log: Double = 0.0,         // weighted sum of squared deviations
    val journeys: Int = 0,
    val drivers: Int = 0,
    val outliers: Int = 0,
    val updatedMs: Long = 0,
) {
    val meanS get() = exp(meanLog)
    val varianceLog get() = if (weight > 1.0) m2Log / weight else Double.NaN

    /** Weighted Welford update with exponential age decay (half-life [halfLifeDays]). */
    fun add(timeS: Double, w: Double, nowMs: Long, newDriver: Boolean, halfLifeDays: Double = 120.0): BucketStat {
        val ageDays = if (updatedMs == 0L) 0.0 else max(0.0, (nowMs - updatedMs) / 86_400_000.0)
        val decay = exp(-ln(2.0) * ageDays / halfLifeDays)
        val w0 = weight * decay
        val m20 = m2Log * decay
        val x = ln(timeS)
        val wn = w0 + w
        val delta = x - meanLog
        val mean = if (w0 == 0.0) x else meanLog + delta * w / wn
        val m2 = m20 + w * delta * (x - mean)
        return copy(weight = wn, meanLog = mean, m2Log = m2, journeys = journeys + 1,
            drivers = drivers + if (newDriver) 1 else 0, updatedMs = nowMs)
    }

    fun withOutlier(nowMs: Long) = copy(outliers = outliers + 1, updatedMs = maxOf(updatedMs, nowMs))
}

/** Everything known about one segment (all slots, all conditions), loaded in one query. */
class SegmentHistory(val segmentId: String, stats: List<BucketStat>) {
    val byCondition: Map<Condition, List<BucketStat>> = stats.groupBy { it.condition }
    val totalJourneys: Int = stats.sumOf { it.journeys }
    val maxDrivers: Int = stats.maxOfOrNull { it.drivers } ?: 0
    fun of(c: Condition) = byCondition[c].orEmpty()
}

/** Recent observations on a segment (last ~30 minutes): the "live" signal. */
data class LiveState(
    val ratio: Double,                 // observed / expected, median of recent traversals
    val independentReports: Int,       // distinct drivers (or journeys locally)
    val ageMinutes: Double,            // age of the newest report
    val sustainedMinutes: Double,      // how long the slowdown has been seen
)
