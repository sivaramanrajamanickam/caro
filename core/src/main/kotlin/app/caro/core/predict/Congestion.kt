package app.caro.core.predict

enum class CongestionLevel(val label: String) {
    FREE("Free flowing"), SLIGHT("Slightly slower than normal"), MODERATE("Moderate congestion"),
    HEAVY("Heavy congestion"), SEVERE("Severe congestion"), UNKNOWN("Unknown conditions");

    companion object {
        /** Relative delay = (observed - expected) / expected, against the segment's free-flow baseline. */
        fun ofRelativeDelay(d: Double?): CongestionLevel = when {
            d == null || d.isNaN() -> UNKNOWN
            d < 0.15 -> FREE
            d < 0.35 -> SLIGHT
            d < 0.75 -> MODERATE
            d < 1.5 -> HEAVY
            else -> SEVERE
        }
    }
}

enum class ProbableCause { RECURRING, WEATHER, SIGNALS_OR_JUNCTION, UNREPORTED_OBSTRUCTION, UNKNOWN }

data class CauseEstimate(val cause: ProbableCause, val confidence: Double)

object CongestionModel {
    /**
     * Progressive penalty, as a fraction of predicted segment time. One slow car barely moves it;
     * several independent reports that persist push it up; a verified closure removes the segment
     * (handled as a hard constraint elsewhere, never as a penalty).
     */
    fun penaltyFraction(level: CongestionLevel, independentReports: Int, sustainedMinutes: Double, confidence: Double): Double {
        val base = when (level) {
            CongestionLevel.FREE, CongestionLevel.SLIGHT, CongestionLevel.UNKNOWN -> 0.0
            CongestionLevel.MODERATE -> 0.05
            CongestionLevel.HEAVY -> 0.12
            CongestionLevel.SEVERE -> 0.25
        }
        if (base == 0.0) return 0.0
        val evidence = 1 - Math.exp(-independentReports / 2.0)          // 1 report: 0.39, 3: 0.78
        val persistence = (0.4 + sustainedMinutes / 20.0).coerceAtMost(1.0) // grows over ~12 min
        return base * evidence * persistence * confidence.coerceIn(0.3, 1.0)
    }

    /** Never says "accident" from speed alone: an unexplained live delay is an "unreported obstruction" at most. */
    fun probableCause(liveDelay: Double?, historicalDelay: Double, wet: Boolean, shortSegmentEndingAtSignal: Boolean): CauseEstimate {
        val live = liveDelay ?: return if (historicalDelay > 0.35) CauseEstimate(ProbableCause.RECURRING, 0.7)
        else CauseEstimate(ProbableCause.UNKNOWN, 0.3)
        return when {
            historicalDelay >= live * 0.7 && historicalDelay > 0.35 -> CauseEstimate(ProbableCause.RECURRING, 0.75)
            wet -> CauseEstimate(ProbableCause.WEATHER, 0.55)
            shortSegmentEndingAtSignal && live < 1.0 -> CauseEstimate(ProbableCause.SIGNALS_OR_JUNCTION, 0.5)
            live > 1.0 -> CauseEstimate(ProbableCause.UNREPORTED_OBSTRUCTION, 0.4)
            else -> CauseEstimate(ProbableCause.UNKNOWN, 0.3)
        }
    }
}
