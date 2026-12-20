package app.caro.core.route

import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import app.caro.core.model.CandidateRoute
import kotlin.math.cos
import kotlin.math.PI

/** How many candidates this phone can afford to evaluate per check, by total RAM. */
object DeviceTier {
    fun candidatesFor(totalRamMb: Long, lowRamDevice: Boolean): Int = when {
        lowRamDevice || totalRamMb < 3_000 -> 3
        totalRamMb < 6_000 -> 4
        else -> 5
    }
}

data class CandidateRequest(
    val origin: LatLng,
    val destination: LatLng,
    val wanted: Int,
    val exclude: Set<String> = emptySet(),   // "toll", "motorway" (router-enforced)
    val timeBudgetMs: Long = 9_000,
    val originBearing: Double? = null,
    /** Driver-discovered shortcuts for this origin/destination area, as via points. */
    val shortcuts: List<List<LatLng>> = emptyList(),
    /** When every route found uses toll roads, also look for the best toll-free one (shown if not a big detour). */
    val tollFreeOption: Boolean = false,
)

data class CandidateResult(val routes: List<CandidateRoute>, val requests: Int, val rejected: Map<String, Int>)

/**
 * Builds a set of genuinely different, legal routes:
 * 1. The router's own alternatives (OSRM's alternative-path search on its contracted graph).
 * 2. If fewer than wanted, extra paths forced through via points placed to either side of the
 *    straight line, so the router explores other corridors. Every path is still a legal OSRM route.
 * 3. Filters: no loops, no U-turn at the via point, not a long detour, not a near-copy of another.
 * It never pads the list with artificial routes: if only two real options exist, it returns two.
 */
class CandidateGenerator(
    private val fetch: suspend (points: List<LatLng>, alternatives: Int, exclude: Set<String>) -> List<CandidateRoute>,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    var maxDetourRatio = 1.6
    var maxOverlap = 0.8

    suspend fun generate(req: CandidateRequest): CandidateResult {
        val started = clock()
        val rejected = HashMap<String, Int>()
        fun reject(why: String) { rejected[why] = (rejected[why] ?: 0) + 1 }
        var requests = 1
        val kept = ArrayList<CandidateRoute>()

        fun consider(r: CandidateRoute) {
            val best = kept.minOfOrNull { it.baseDurationS } ?: r.baseDurationS
            when {
                hasLoop(r) -> reject("loop")
                r.baseDurationS > best * maxDetourRatio -> reject("detour")
                kept.any { overlap(r, it) > maxOverlap } -> reject("duplicate")
                else -> kept += r
            }
        }

        fetch(listOf(req.origin, req.destination), 3, req.exclude).forEach(::consider)
        if (req.tollFreeOption && "toll" !in req.exclude && kept.isNotEmpty() && kept.all { r -> r.segments.any { "toll" in it.classes } }) {
            requests++
            runCatching { fetch(listOf(req.origin, req.destination), 0, req.exclude + "toll") }.getOrNull()?.firstOrNull()
                ?.takeIf { r -> r.segments.none { "toll" in it.classes } }
                ?.let { r -> consider(r.copy(id = "notoll-$requests")) }
        }
        // The driver's own proven shortcuts always get evaluated (re-routed, so they stay legal).
        for (vias in req.shortcuts.take(2)) {
            requests++
            runCatching { fetch(listOf(req.origin) + vias + req.destination, 0, req.exclude) }.getOrNull()?.firstOrNull()
                ?.let { r -> if (hasUturn(r)) reject("u-turn") else consider(r.copy(source = "shortcut", id = "shortcut-${requests}")) }
        }
        val viaPoints = viaCandidates(req.origin, req.destination)
        for (via in viaPoints) {
            if (kept.size >= req.wanted || clock() - started > req.timeBudgetMs) break
            requests++
            val routes = runCatching { fetch(listOf(req.origin, via, req.destination), 0, req.exclude) }.getOrElse { reject("error"); emptyList() }
            routes.firstOrNull()?.let { r -> if (hasUturn(r)) reject("u-turn") else consider(r) }
        }
        // Keep the quickest-by-router first, so the fastest known feasible path is never dropped.
        return CandidateResult(kept.sortedBy { it.baseDurationS }, requests, rejected)
    }

    companion object {
        /** Via points perpendicular to the straight line, alternating sides, widening each round. */
        fun viaCandidates(a: LatLng, b: LatLng): List<LatLng> {
            val d = Geo.distanceM(a, b)
            if (d < 800) return emptyList()
            val mLat = (a.lat + b.lat) / 2; val mLon = (a.lon + b.lon) / 2
            val kx = cos(mLat * PI / 180) * 111_320.0; val ky = 110_540.0
            val dx = (b.lon - a.lon) * kx; val dy = (b.lat - a.lat) * ky
            val len = Math.hypot(dx, dy)
            val px = -dy / len; val py = dx / len
            val out = ArrayList<LatLng>()
            for ((f, along) in listOf(0.18 to 0.5, 0.3 to 0.5, 0.2 to 0.33, 0.2 to 0.67)) {
                for (side in listOf(1.0, -1.0)) {
                    val cx = (along - 0.5) * dx + side * f * d * px
                    val cy = (along - 0.5) * dy + side * f * d * py
                    out += LatLng(mLat + cy / ky, mLon + cx / kx)
                }
            }
            return out
        }

        fun overlap(a: CandidateRoute, b: CandidateRoute): Double {
            val ka = a.edgeKeys; val kb = b.edgeKeys
            if (ka.isEmpty() || kb.isEmpty()) return 0.0
            val shared = ka.count { it in kb }
            return shared.toDouble() / minOf(ka.size, kb.size)
        }

        fun hasLoop(r: CandidateRoute): Boolean {
            val seen = HashSet<Long>()
            var prev = Long.MIN_VALUE
            for (n in r.nodes) {
                if (n == prev) continue
                if (n > 0 && !seen.add(n)) return true
                prev = n
            }
            return false
        }

        /** A via point can force "drive past, U-turn, come back": the same edge appears in both directions. */
        fun hasUturn(r: CandidateRoute): Boolean {
            val fwd = HashSet<Pair<Long, Long>>()
            for (i in 1 until r.nodes.size) {
                val a = r.nodes[i - 1]; val b = r.nodes[i]
                if (a == b) continue
                if ((b to a) in fwd) return true
                fwd += a to b
            }
            return r.maneuvers.any { it.modifier == "uturn" }
        }
    }
}
