package app.caro.core.geo

import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

@Serializable
data class LatLng(val lat: Double, val lon: Double)

object Geo {
    const val EARTH_RADIUS_M = 6_371_008.8

    private fun rad(d: Double) = d * PI / 180.0
    private fun deg(r: Double) = r * 180.0 / PI

    fun distanceM(a: LatLng, b: LatLng): Double {
        val dLat = rad(b.lat - a.lat)
        val dLon = rad(b.lon - a.lon)
        val h = sin(dLat / 2).let { it * it } +
            cos(rad(a.lat)) * cos(rad(b.lat)) * sin(dLon / 2).let { it * it }
        return 2 * EARTH_RADIUS_M * atan2(sqrt(h), sqrt(1 - h))
    }

    /** Initial bearing from a to b, degrees 0..360 (0 = north). */
    fun bearingDeg(a: LatLng, b: LatLng): Double {
        val y = sin(rad(b.lon - a.lon)) * cos(rad(b.lat))
        val x = cos(rad(a.lat)) * sin(rad(b.lat)) - sin(rad(a.lat)) * cos(rad(b.lat)) * cos(rad(b.lon - a.lon))
        return (deg(atan2(y, x)) + 360.0) % 360.0
    }

    /** Signed smallest difference b - a in degrees, -180..180. Positive = turning right. */
    fun turnDeg(a: Double, b: Double): Double {
        var d = (b - a) % 360.0
        if (d > 180) d -= 360
        if (d < -180) d += 360
        return d
    }

    fun angleDiff(a: Double, b: Double): Double = abs(turnDeg(a, b))

    fun interpolate(a: LatLng, b: LatLng, f: Double) =
        LatLng(a.lat + (b.lat - a.lat) * f, a.lon + (b.lon - a.lon) * f)

    /**
     * Projects p onto segment a-b using a local equirectangular approximation (accurate to
     * well under a metre at road-segment scale). Returns fraction along a-b (0..1) and distance in metres.
     */
    fun project(p: LatLng, a: LatLng, b: LatLng): Pair<Double, Double> {
        val kx = cos(rad(p.lat)) * EARTH_RADIUS_M * PI / 180.0
        val ky = EARTH_RADIUS_M * PI / 180.0
        val ax = (a.lon - p.lon) * kx; val ay = (a.lat - p.lat) * ky
        val bx = (b.lon - p.lon) * kx; val by = (b.lat - p.lat) * ky
        val dx = bx - ax; val dy = by - ay
        val len2 = dx * dx + dy * dy
        val t = if (len2 == 0.0) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
        val cx = ax + t * dx; val cy = ay + t * dy
        return t to sqrt(cx * cx + cy * cy)
    }

    /** Decodes a Google-style encoded polyline with the given precision (OSRM polyline6 = 6). */
    fun decodePolyline(encoded: String, precision: Int = 6): List<LatLng> {
        val factor = Math.pow(10.0, precision.toDouble())
        val out = ArrayList<LatLng>(encoded.length / 4)
        var index = 0; var lat = 0L; var lon = 0L
        while (index < encoded.length) {
            for (k in 0..1) {
                var shift = 0; var result = 0L; var byte: Int
                do {
                    byte = encoded[index++].code - 63
                    result = result or ((byte and 0x1f).toLong() shl shift)
                    shift += 5
                } while (byte >= 0x20)
                val delta = if (result and 1L != 0L) (result shr 1).inv() else (result shr 1)
                if (k == 0) lat += delta else lon += delta
            }
            out += LatLng(lat / factor, lon / factor)
        }
        return out
    }

    fun encodePolyline(points: List<LatLng>, precision: Int = 6): String {
        val factor = Math.pow(10.0, precision.toDouble())
        val sb = StringBuilder()
        var pLat = 0L; var pLon = 0L
        fun enc(v: Long) {
            var x = if (v < 0) (v shl 1).inv() else (v shl 1)
            while (x >= 0x20) { sb.append(((0x20 or (x and 0x1f).toInt()) + 63).toChar()); x = x shr 5 }
            sb.append((x + 63).toInt().toChar())
        }
        for (p in points) {
            val lat = Math.round(p.lat * factor); val lon = Math.round(p.lon * factor)
            enc(lat - pLat); enc(lon - pLon); pLat = lat; pLon = lon
        }
        return sb.toString()
    }
}

/** A polyline with cumulative distances, for fast "where along the route am I" queries. */
class MeasuredLine(val points: List<LatLng>) {
    val cumulative: DoubleArray = DoubleArray(points.size).also { c ->
        for (i in 1 until points.size) c[i] = c[i - 1] + Geo.distanceM(points[i - 1], points[i])
    }
    val lengthM: Double get() = if (cumulative.isEmpty()) 0.0 else cumulative.last()

    data class Snap(val distanceAlongM: Double, val offsetM: Double, val index: Int, val point: LatLng, val bearingDeg: Double)

    /** Nearest point on the line, searching only vertices [fromIndex, toIndex) for speed. */
    fun snap(p: LatLng, fromIndex: Int = 0, toIndex: Int = points.size - 1): Snap? {
        if (points.size < 2) return null
        var best: Snap? = null
        val lo = fromIndex.coerceIn(0, points.size - 2)
        val hi = toIndex.coerceIn(lo + 1, points.size - 1)
        for (i in lo until hi) {
            val (t, d) = Geo.project(p, points[i], points[i + 1])
            if (best == null || d < best.offsetM) {
                val along = cumulative[i] + t * (cumulative[i + 1] - cumulative[i])
                best = Snap(along, d, i, Geo.interpolate(points[i], points[i + 1], t), Geo.bearingDeg(points[i], points[i + 1]))
            }
        }
        return best
    }

    fun pointAt(distanceM: Double): LatLng {
        if (points.isEmpty()) return LatLng(0.0, 0.0)
        if (distanceM <= 0) return points.first()
        if (distanceM >= lengthM) return points.last()
        var i = cumulative.binarySearch(distanceM).let { if (it < 0) -it - 2 else it }
        i = i.coerceIn(0, points.size - 2)
        val seg = cumulative[i + 1] - cumulative[i]
        return Geo.interpolate(points[i], points[i + 1], if (seg == 0.0) 0.0 else (distanceM - cumulative[i]) / seg)
    }

    fun indexAt(distanceM: Double): Int =
        cumulative.binarySearch(distanceM).let { if (it < 0) -it - 2 else it }.coerceIn(0, (points.size - 2).coerceAtLeast(0))
}
