package app.caro.core.score

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/** Chances from predicted time ranges (p10..p90 treated as a normal spread on the total). */
object Odds {
    fun sdOf(p10: Double, p90: Double) = max(1.0, (p90 - p10) / (2 * 1.2816))

    /** Standard normal CDF (Abramowitz-Stegun 7.1.26, error < 1e-6). */
    fun phi(z: Double): Double {
        val t = 1 / (1 + 0.3275911 * abs(z) / sqrt(2.0))
        val y = 1 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * exp(-z * z / 2)
        return if (z >= 0) 0.5 * (1 + y) else 0.5 * (1 - y)
    }

    /**
     * Chance that route A really is quicker than route B. Shared road (overlap 0..1) moves both
     * routes together, so it doesn't add uncertainty to the difference.
     */
    fun chanceFaster(meanA: Double, sdA: Double, meanB: Double, sdB: Double, overlap: Double = 0.0): Double {
        val rho = overlap.coerceIn(0.0, 0.95)
        val sd = sqrt(max(1.0, sdA * sdA + sdB * sdB - 2 * rho * sdA * sdB))
        return phi((meanB - meanA) / sd)
    }

    /** Chance of arriving within [budgetS]. */
    fun chanceWithin(mean: Double, sd: Double, budgetS: Double) = phi((budgetS - mean) / max(1.0, sd))

    fun inTen(p: Double) = (p * 10).toInt().coerceIn(0, 10).let { if (p >= 0.95) 10 else it.coerceAtMost(9) }
}
