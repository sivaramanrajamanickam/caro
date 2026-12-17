package app.caro.core.nav

import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import app.caro.core.geo.MeasuredLine

/** What to tell the driver where a flyover/underpass and a ground road part ways. */
enum class LevelHint(val short: String, val phrase: String) {
    UP("Go up the flyover", "take the flyover (the upper road)"),
    STAY_LOW("Stay low, not the flyover", "stay on the lower road, don't go up the flyover"),
    UNDER("Go into the underpass", "take the underpass (the lower road)"),
    STAY_TOP("Stay up, not the underpass", "stay on the top road, don't go into the underpass"),
}

/** A road from the map tiles: [level] > 0 bridge/flyover, < 0 tunnel/underpass, 0 ground. */
data class RoadPiece(val level: Int, val line: List<LatLng>)

/**
 * Works out whether the planned route goes up a flyover, stays below it, or takes an underpass,
 * by walking ahead along the route after a junction or split and checking which road it follows
 * compared with the other roads running the same way. Only "clear" samples count: the route's road
 * must be close to the route line and clearly nearer than the road at the other level, so a flyover
 * stacked right above the road below never gives a wrong answer.
 */
object RoadLevels {
    fun levelOf(brunnel: String?, layer: Int?): Int = when (brunnel) {
        "bridge" -> maxOf(1, layer ?: 1)
        "tunnel" -> minOf(-1, layer ?: -1)
        else -> 0
    }

    fun decide(route: MeasuredLine, atAlongM: Double, pieces: List<RoadPiece>,
               from: Double = 30.0, to: Double = 400.0, step: Double = 20.0): LevelHint? {
        if (pieces.isEmpty()) return null
        var a = atAlongM + from
        while (a <= minOf(atAlongM + to, route.lengthM - 5)) {
            val p = route.pointAt(a)
            val ahead = route.pointAt(a + 8)
            val bearing = Geo.bearingDeg(p, ahead)
            // Nearest distance from the probe to each roughly-parallel piece, best per level.
            val bestByLevel = HashMap<Int, Double>()
            for (pc in pieces) {
                val d = parallelDistance(p, bearing, pc.line) ?: continue
                if (d < (bestByLevel[pc.level] ?: Double.MAX_VALUE)) bestByLevel[pc.level] = d
            }
            if (bestByLevel.size >= 2) {
                val sorted = bestByLevel.entries.sortedBy { it.value }
                val mine = sorted[0]; val other = sorted[1]
                if (mine.value <= 8.0 && other.value - mine.value >= 6.0 && other.value <= 60.0) {
                    return when {
                        mine.key > 0 && other.key <= 0 -> LevelHint.UP
                        mine.key == 0 && other.key > 0 -> LevelHint.STAY_LOW
                        mine.key < 0 && other.key >= 0 -> LevelHint.UNDER
                        mine.key == 0 && other.key < 0 -> LevelHint.STAY_TOP
                        else -> null
                    }
                }
            }
            a += step
        }
        return null
    }

    /** Distance to the piece where it runs within 35° of [bearing] (either direction), or null. */
    private fun parallelDistance(p: LatLng, bearing: Double, line: List<LatLng>): Double? {
        var best: Double? = null
        for (i in 0 until line.size - 1) {
            val (t, d) = Geo.project(p, line[i], line[i + 1])
            if (d > 80 || (best != null && d >= best)) continue
            // Only count roads that run past the probe, not one that ends (or starts) short of it.
            val segLen = Geo.distanceM(line[i], line[i + 1])
            if ((t <= 0.0 && i == 0) || (t >= 1.0 && i == line.size - 2)) { if (d > 3.0 || segLen <= 0) continue }
            if (Geo.distanceM(line[i], line[i + 1]) < 0.5) continue
            val b = Geo.bearingDeg(line[i], line[i + 1])
            val diff = Geo.angleDiff(bearing, b)
            if (diff <= 35 || diff >= 145) best = d
        }
        return best
    }
}
