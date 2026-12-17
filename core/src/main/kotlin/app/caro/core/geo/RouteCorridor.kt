package app.caro.core.geo

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/** A lat/lon rectangle. */
data class Box(val south: Double, val west: Double, val north: Double, val east: Double) {
    fun contains(p: LatLng) = p.lat in south..north && p.lon in west..east
    /** Corners in GeoJSON order (lon, lat), closed ring. */
    fun ring(): List<LatLng> = listOf(LatLng(south, west), LatLng(south, east), LatLng(north, east), LatLng(north, west), LatLng(south, west))
}

/**
 * The area to save for offline use: every point within [radiusM] of the route.
 * Built as a chain of overlapping boxes (one per [chunkM] of road), which follows
 * the route closely instead of covering a huge rectangle around a diagonal trip.
 */
object RouteCorridor {
    fun boxes(route: List<LatLng>, radiusM: Double = 5_000.0, chunkM: Double = 4_000.0): List<Box> {
        if (route.isEmpty()) return emptyList()
        val out = ArrayList<Box>()
        var s = route[0].lat; var n = s; var w = route[0].lon; var e = w
        var run = 0.0
        fun flush() {
            val mid = (s + n) / 2
            val dLat = radiusM / 111_320.0
            val dLon = radiusM / (111_320.0 * max(0.2, cos(mid * PI / 180)))
            out += Box(s - dLat, w - dLon, n + dLat, e + dLon)
        }
        for (i in 1 until route.size) {
            val p = route[i]
            run += Geo.distanceM(route[i - 1], p)
            s = min(s, p.lat); n = max(n, p.lat); w = min(w, p.lon); e = max(e, p.lon)
            if (run >= chunkM) {
                flush()
                // The next box starts at this point so boxes overlap and leave no gaps.
                s = p.lat; n = p.lat; w = p.lon; e = p.lon; run = 0.0
            }
        }
        flush()
        return out
    }

    /** Rough number of map tiles needed (for a size estimate before downloading). */
    fun tileEstimate(boxes: List<Box>, minZoom: Int, maxZoom: Int): Long {
        var total = 0L
        for (z in minZoom..maxZoom) {
            val tiles = 1 shl z
            val seen = HashSet<Long>()
            for (b in boxes) {
                val x0 = lonToX(b.west, tiles); val x1 = lonToX(b.east, tiles)
                val y0 = latToY(b.north, tiles); val y1 = latToY(b.south, tiles)
                for (x in x0..x1) for (y in y0..y1) seen += x.toLong() * tiles + y
            }
            total += seen.size
        }
        return total
    }

    private fun lonToX(lon: Double, n: Int) = ((lon + 180) / 360 * n).toInt().coerceIn(0, n - 1)
    private fun latToY(lat: Double, n: Int): Int {
        val r = lat * PI / 180
        return ((1 - kotlin.math.ln(kotlin.math.tan(r) + 1 / cos(r)) / PI) / 2 * n).toInt().coerceIn(0, n - 1)
    }
}
