package app.caro.core.nav

import app.caro.core.geo.Geo
import app.caro.core.geo.MeasuredLine
import app.caro.core.model.Maneuver
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

data class Bend(val distanceAlongM: Double, val turnDeg: Double, val radiusM: Double, val advisoryKmh: Double) {
    val direction get() = if (turnDeg > 0) "right" else "left"
}

/**
 * Finds sharp bends along the route geometry that are NOT turns at junctions (those get turn
 * instructions instead). Bend = heading change of 45+ degrees within 80 m of road. Advisory
 * speed comes from a comfortable sideways acceleration of 2.5 m/s^2 (v = sqrt(a * r)).
 */
object BendDetector {
    fun detect(line: MeasuredLine, maneuvers: List<Maneuver>, windowM: Double = 80.0, minTurnDeg: Double = 45.0): List<Bend> {
        val pts = line.points; val cum = line.cumulative
        if (pts.size < 3) return emptyList()
        val headings = DoubleArray(pts.size - 1) { Geo.bearingDeg(pts[it], pts[it + 1]) }
        val out = ArrayList<Bend>()
        var i = 1
        while (i < pts.size - 1) {
            var j = i; var total = 0.0
            while (j < pts.size - 1 && cum[j] - cum[i] <= windowM) {
                total += Geo.turnDeg(headings[j - 1], headings[j]); j++
            }
            if (abs(total) >= minTurnDeg) {
                val start = cum[i]; val len = (cum[j - 1] - cum[i]).coerceAtLeast(10.0)
                val atJunction = maneuvers.any { abs(it.distanceAlongM - start) < 60 || abs(it.distanceAlongM - cum[j - 1]) < 60 }
                if (!atJunction) {
                    val radius = len / (abs(total) * PI / 180)
                    val advisory = (sqrt(2.5 * radius) * 3.6).coerceIn(15.0, 90.0)
                    out += Bend(start, total, radius, advisory)
                }
                i = j  // skip past this bend
            } else i++
        }
        return out
    }
}
