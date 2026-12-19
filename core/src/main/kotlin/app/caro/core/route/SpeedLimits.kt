package app.caro.core.route

import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import app.caro.core.geo.MeasuredLine

/**
 * Signposted speed limits along a route, from the road network (OpenStreetMap maxspeed). Works for any route,
 * from the server or found on the phone: the route is matched to the road network every ~30 m.
 * Stretches where the map has no limit give null, so the app shows nothing rather than a guess.
 */
class SpeedLimitProfile(private val starts: DoubleArray, private val limits: IntArray) {
    /** Limit in km/h at [alongM] metres from the route start, or null when not mapped. */
    fun at(alongM: Double): Int? {
        if (starts.isEmpty()) return null
        var lo = 0; var hi = starts.size - 1
        while (lo < hi) { val mid = (lo + hi + 1) ushr 1; if (starts[mid] <= alongM) lo = mid else hi = mid - 1 }
        return limits[lo].takeIf { it > 0 }
    }

    /** How much of the route has a known limit (0..1). */
    val coverage: Double get() = if (starts.size < 2) (if (limits.firstOrNull() ?: 0 > 0) 1.0 else 0.0) else {
        var known = 0.0
        for (i in 0 until starts.size - 1) if (limits[i] > 0) known += starts[i + 1] - starts[i]
        known / (starts.last() - starts.first()).coerceAtLeast(1.0)
    }

    companion object {
        private const val STEP_M = 30.0

        fun along(route: List<LatLng>, g: RoadGraph): SpeedLimitProfile {
            val line = MeasuredLine(route)
            val len = line.lengthM
            if (route.size < 2 || len < 1) return SpeedLimitProfile(DoubleArray(0), IntArray(0))
            val n = (len / STEP_M).toInt() + 1
            val raw = IntArray(n)
            for (k in 0 until n) {
                val d = (k * STEP_M + 5).coerceAtMost(len)
                val p = line.pointAt(d)
                val ahead = line.pointAt((d + 10).coerceAtMost(len))
                val behind = line.pointAt((d - 10).coerceAtLeast(0.0))
                val bearing = Geo.bearingDeg(behind, ahead)
                val s = g.snap(p, 25.0, bearing).firstOrNull() ?: continue
                val e = s.edge
                val hd = Geo.bearingDeg(g.shape(e, s.shapeIndex), g.shape(e, s.shapeIndex + 1))
                if (Geo.angleDiff(hd, bearing) <= 50) raw[k] = g.limit(e)
            }
            // A single odd sample (a side road at a junction) doesn't change the limit.
            val clean = raw.copyOf()
            for (k in 1 until n - 1) if (raw[k] != raw[k - 1] && raw[k - 1] == raw[k + 1]) clean[k] = raw[k - 1]
            val starts = ArrayList<Double>(); val limits = ArrayList<Int>()
            for (k in 0 until n) if (k == 0 || clean[k] != clean[k - 1]) { starts += k * STEP_M; limits += clean[k] }
            return SpeedLimitProfile(starts.toDoubleArray(), limits.toIntArray())
        }
    }
}
