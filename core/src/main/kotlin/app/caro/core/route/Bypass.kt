package app.caro.core.route

import app.caro.core.model.CandidateRoute

/**
 * Bypasses on a route. A bypass can be flat, raised or partly joined to other roads, so shape alone can't tell.
 *  - Confirmed: the road's own name says so (Bypass, Jalan Pintas, Lingkaran / Ring Road, Lebuhraya Pintas).
 *  - Probable: a fast main road (70 km/h+ by the routing profile, 2 km+ long) with limited junctions (one every
 *    1.5 km or more), which is how a road built to go around a town looks in the road network.
 * Everything else: unknown (not labelled).
 */
object Bypass {
    private val NAMES = Regex("(?i)\\b(bypass|by-pass|jalan pintas|lebuhraya pintas|lingkaran|ring road|outer ring)\\b")

    data class Found(val name: String, val confirmed: Boolean, val lengthM: Double)

    fun on(route: CandidateRoute): List<Found> {
        val byName = route.segments.groupBy { it.roadName }.filterKeys { it.isNotBlank() }
        return byName.mapNotNull { (name, segs) ->
            val len = segs.sumOf { it.lengthM }
            when {
                NAMES.containsMatchIn(name) && len >= 500 -> Found(name, true, len)
                len >= 2000 && segs.sumOf { it.baseDurationS } > 0 && len / segs.sumOf { it.baseDurationS } * 3.6 >= 70 &&
                    "motorway" !in segs.flatMap { it.classes } && len / segs.count { it.endArms >= 3 }.coerceAtLeast(1) >= 1500 -> Found(name, false, len)
                else -> null
            }
        }.sortedByDescending { it.lengthM }
    }
}
