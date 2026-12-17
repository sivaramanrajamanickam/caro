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

/** How sure CARO is: an answer from drivers, the map's own bridge/tunnel tags, or a guess from road shapes. */
enum class LevelSource { CONFIRMED, MAP, GUESS }

data class LevelCall(val hint: LevelHint, val source: LevelSource)

/**
 * A driver's answer about a split: on the branch to [side] ("left"/"right"/"straight") seen when approaching
 * on [approachDeg], the road is [level]: 1 flyover, 0 the road below/beside it, -1 underpass, [NONE] no structure at all.
 */
data class StructureRecord(val lat: Double, val lon: Double, val approachDeg: Double, val side: String, val level: Int, val votes: Int = 1) {
    companion object { const val NONE = 9 }
}

/** A place on the route where a structure question can be asked or looked up. */
data class Spot(val lat: Double, val lon: Double, val approachDeg: Double, val side: String)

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

    /** Where the route is at [atM]: position, heading on the approach and which way it leaves (left/right/straight). */
    fun spot(route: MeasuredLine, atM: Double): Spot {
        val p = route.pointAt(atM)
        val approach = Geo.bearingDeg(route.pointAt(atM - 40), p)
        val exit = Geo.bearingDeg(p, route.pointAt(atM + 60))
        val turn = Geo.turnDeg(approach, exit)
        return Spot(p.lat, p.lon, approach, if (turn < -8) "left" else if (turn > 8) "right" else "straight")
    }

    /** Hint from drivers' answers near this spot; null = none known; [Result.NONE] style suppression via [suppress]. */
    fun fromRecords(spot: Spot, records: List<StructureRecord>): Pair<LevelHint?, Boolean> {
        val near = records.filter { Geo.distanceM(LatLng(it.lat, it.lon), LatLng(spot.lat, spot.lon)) < 30 && Geo.angleDiff(it.approachDeg, spot.approachDeg) < 35 }
        if (near.isEmpty()) return null to false
        val best = near.maxBy { it.votes }
        if (best.level == StructureRecord.NONE) return null to true
        val same = best.side == spot.side
        val h = if (same) when (best.level) { 1 -> LevelHint.UP; -1 -> LevelHint.UNDER; else -> LevelHint.STAY_LOW }
        else when (best.level) { 1 -> LevelHint.STAY_LOW; -1 -> LevelHint.STAY_TOP; else -> LevelHint.UP }
        return h to false
    }

    /**
     * Guess from road shapes when the map has no bridge/tunnel tags. Two roads that cross with no shared
     * junction point must be at different heights. OSRM's route has a point at every junction it passes,
     * so: if the route crosses a road with no route point there, the route is the raised (or sunken) road;
     * if the route meets that road at a junction while a branch running alongside it crosses the same road,
     * the branch is the flyover and the route stays low. Flyovers are far more common than underpasses
     * in Malaysia, so an unknown structure is called a flyover.
     */
    fun infer(route: MeasuredLine, atM: Double, pieces: List<RoadPiece>, routeVertices: List<LatLng>): LevelHint? {
        if (pieces.isEmpty()) return null
        val end = minOf(atM + 400, route.lengthM - 5)
        if (end <= atM + 60) return null
        val path = generateSequence(atM) { it + 10 }.takeWhile { it <= end }.map { route.pointAt(it) }.toList()
        val origin = path.first()
        val kx = Geo.EARTH_RADIUS_M * Math.PI / 180 * kotlin.math.cos(origin.lat * Math.PI / 180); val ky = Geo.EARTH_RADIUS_M * Math.PI / 180
        fun xy(p: LatLng) = (p.lon - origin.lon) * kx to (p.lat - origin.lat) * ky
        // A branch alongside: a piece running parallel 6-40 m from the route somewhere 40-150 m after the split.
        val branch = pieces.filter { pc ->
            (4..15).count { i -> val pr = route.pointAt(atM + i * 10.0); val b = Geo.bearingDeg(pr, route.pointAt(atM + i * 10.0 + 8))
                val d = parallelDistance(pr, b, pc.line); d != null && d in 6.0..40.0 } >= 3 }
        if (branch.isEmpty()) return null
        val nearVertex = routeVertices.filter { v -> path.any { Geo.distanceM(it, v) < 15 } }
        for (pc in pieces) {
            if (pc in branch) continue
            for (i in 0 until pc.line.size - 1) {
                val c1 = xy(pc.line[i]); val c2 = xy(pc.line[i + 1])
                for (j in 0 until path.size - 1) {
                    val r1 = xy(path[j]); val r2 = xy(path[j + 1])
                    val x = intersect(r1, r2, c1, c2) ?: continue
                    val ang = Geo.angleDiff(Geo.bearingDeg(path[j], path[j + 1]), Geo.bearingDeg(pc.line[i], pc.line[i + 1]))
                    if (ang < 40 || ang > 140) continue
                    if (j < 2) continue   // the split junction itself
                    val meets = nearVertex.any { v -> val (vx, vy) = xy(v); kotlin.math.hypot(vx - x.first, vy - x.second) < 3.0 }
                    if (!meets) return LevelHint.UP
                    val branchCrosses = branch.any { b -> (0 until b.line.size - 1).any { k ->
                        intersect(xy(b.line[k]), xy(b.line[k + 1]), c1, c2) != null } }
                    if (branchCrosses) return LevelHint.STAY_LOW
                }
            }
        }
        return null
    }

    private fun intersect(a1: Pair<Double, Double>, a2: Pair<Double, Double>, b1: Pair<Double, Double>, b2: Pair<Double, Double>): Pair<Double, Double>? {
        val d = (a2.first - a1.first) * (b2.second - b1.second) - (a2.second - a1.second) * (b2.first - b1.first)
        if (kotlin.math.abs(d) < 1e-9) return null
        val t = ((b1.first - a1.first) * (b2.second - b1.second) - (b1.second - a1.second) * (b2.first - b1.first)) / d
        val u = ((b1.first - a1.first) * (a2.second - a1.second) - (b1.second - a1.second) * (a2.first - a1.first)) / d
        if (t !in 0.0..1.0 || u !in 0.0..1.0) return null
        return (a1.first + t * (a2.first - a1.first)) to (a1.second + t * (a2.second - a1.second))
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
