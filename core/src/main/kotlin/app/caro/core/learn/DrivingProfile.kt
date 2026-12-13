package app.caro.core.learn

import app.caro.core.nav.Fix
import kotlin.math.max
import kotlin.math.min

/**
 * How this driver accelerates and brakes, learned from GPS speed changes (stays on the phone).
 * Used to estimate the time lost when the car has to stop and pull away again at a junction:
 * slowing from v to 0 at b m/s^2 and back to v at a m/s^2 costs v/(2a) + v/(2b) seconds
 * compared with driving through at v.
 */
data class DrivingProfile(val accelMps2: Double = 1.4, val brakeMps2: Double = 1.8, val trips: Int = 0) {

    fun stopLossS(speedMps: Double): Double = speedMps / (2 * accelMps2) + speedMps / (2 * brakeMps2)

    /** One finished trip: the driver's firm-but-normal acceleration/braking (75th percentile, so one harsh brake can't skew it). */
    fun update(fixes: List<Fix>): DrivingProfile {
        val acc = ArrayList<Double>(); val brk = ArrayList<Double>()
        for (i in 1 until fixes.size) {
            val a = fixes[i - 1]; val b = fixes[i]
            val va = a.speedMps ?: continue; val vb = b.speedMps ?: continue
            val dt = (b.timeMs - a.timeMs) / 1000.0
            if (dt < 0.8 || dt > 3.5 || a.accuracyM > 25 || b.accuracyM > 25) continue
            val g = (vb - va) / dt
            if (max(va, vb) < 2.0 || g !in -6.0..5.0) continue   // standing still, or GPS noise
            if (g > 0.3) acc += g else if (g < -0.3) brk += -g
        }
        if (acc.size < 15 || brk.size < 15) return this
        fun p75(l: List<Double>) = l.sorted()[(l.size * 3) / 4]
        val w = if (trips < 5) 1.0 / (trips + 1) else 0.2
        return copy(
            accelMps2 = (accelMps2 + w * (p75(acc) - accelMps2)).coerceIn(0.6, 3.5),
            brakeMps2 = (brakeMps2 + w * (p75(brk) - brakeMps2)).coerceIn(0.8, 4.5),
            trips = min(trips + 1, 1000),
        )
    }
}
