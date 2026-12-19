package app.caro.core.places

import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import app.caro.core.geo.MeasuredLine
import kotlin.math.cos
import kotlin.math.PI

/** Kinds of place behind the "Nearby" button (file codes from routing/build_pois.py). */
enum class PoiCategory(val code: String, val label: String) {
    FUEL("fuel", "Petrol"), EV("ev", "EV charge"), FOOD("food", "Food"), COFFEE("coffee", "Coffee"),
    MART("mart", "Mart"), MOSQUE("mosque", "Mosque"), REST("rest", "R&R");

    companion object { fun of(code: String) = entries.firstOrNull { it.code == code } }
}

/** [brandName] is set for chains the monthly job found by itself (brand ids starting with "x"). */
data class Poi(val category: PoiCategory, val brand: String, val name: String, val position: LatLng, val brandName: String = "")

/**
 * A place found for the driver. [aheadM] is how far along the route it is (null when not on a route: then
 * [distanceM] is straight-line), [offsetM] how far it is off the route, [detourS] a rough extra time to call there.
 */
data class PoiHit(val poi: Poi, val distanceM: Double, val aheadM: Double?, val offsetM: Double, val detourS: Double)

object Pois {
    fun parse(text: String): List<Poi> = text.lineSequence().mapNotNull { line ->
        val f = line.split('\t')
        if (f.size < 5) return@mapNotNull null
        val cat = PoiCategory.of(f[0]) ?: return@mapNotNull null
        val lat = f[3].toDoubleOrNull() ?: return@mapNotNull null
        val lon = f[4].toDoubleOrNull() ?: return@mapNotNull null
        Poi(cat, f[1], f[2], LatLng(lat, lon), f.getOrNull(5).orEmpty())
    }.toList()

    /**
     * The next places of [category] ahead on the route, in the order you'll reach them: within [corridorM] of the
     * route, from just behind the car up to [lookaheadM] ahead. Detour = there and back off the route at town speed,
     * plus a minute to turn in and out.
     */
    fun ahead(
        line: MeasuredLine, alongM: Double, pois: List<Poi>, category: PoiCategory,
        max: Int = 6, corridorM: Double = 1_500.0, lookaheadM: Double = 80_000.0,
    ): List<PoiHit> {
        val pts = line.points
        if (pts.size < 2) return emptyList()
        // Route part ahead, and its box (plus the corridor) to skip far places quickly.
        val endAlong = alongM + lookaheadM
        var i0 = 0
        while (i0 < pts.size - 2 && line.cumulative[i0 + 1] < alongM - 100) i0++
        var i1 = i0
        while (i1 < pts.size - 1 && line.cumulative[i1] < endAlong) i1++
        var s = 90.0; var w = 180.0; var n = -90.0; var e = -180.0
        for (i in i0..i1) { val p = pts[i]; s = minOf(s, p.lat); n = maxOf(n, p.lat); w = minOf(w, p.lon); e = maxOf(e, p.lon) }
        val dLat = corridorM / 111_000.0; val dLon = corridorM / (111_000.0 * cos(pts[i0].lat * PI / 180))
        val hits = ArrayList<PoiHit>()
        for (p in pois) {
            if (p.category != category) continue
            val q = p.position
            if (q.lat < s - dLat || q.lat > n + dLat || q.lon < w - dLon || q.lon > e + dLon) continue
            val snap = line.snap(q, i0, i1) ?: continue
            if (snap.offsetM > corridorM) continue
            val ahead = snap.distanceAlongM - alongM
            if (ahead < -50 || ahead > lookaheadM) continue
            hits += PoiHit(p, ahead.coerceAtLeast(0.0) + snap.offsetM, ahead.coerceAtLeast(0.0), snap.offsetM, detourS(snap.offsetM))
        }
        return hits.sortedBy { it.aheadM }.take(max)
    }

    /** Nearest places of [category] around [from] (not on a route), closest first. */
    fun near(from: LatLng, pois: List<Poi>, category: PoiCategory, max: Int = 6, radiusM: Double = 30_000.0): List<PoiHit> =
        pois.asSequence().filter { it.category == category }
            .map { p -> val d = Geo.distanceM(from, p.position); PoiHit(p, d, null, d, d * 1.3 / (35 / 3.6)) }
            .filter { it.distanceM <= radiusM }
            .sortedBy { it.distanceM }.take(max).toList()

    private fun detourS(offsetM: Double) = 2 * offsetM * 1.3 / (30 / 3.6) + 60.0
}
