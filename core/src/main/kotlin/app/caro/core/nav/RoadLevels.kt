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

/** [confidence]: 1 for drivers' answers and map tags; the estimated probability for a shape guess. */
data class LevelCall(val hint: LevelHint, val source: LevelSource, val confidence: Double = 1.0)

/** A flyover guess from road shapes, with its estimated probability of being right. */
data class Guess(val hint: LevelHint, val p: Double)

/**
 * A driver's answer about a split: on the branch to [side] ("left"/"right"/"straight") seen when approaching
 * on [approachDeg], the road is [level]: 1 flyover, 0 the road below/beside it, -1 underpass, [NONE] no structure at all.
 */
data class StructureRecord(val lat: Double, val lon: Double, val approachDeg: Double, val side: String, val level: Int, val votes: Int = 1) {
    companion object { const val NONE = 9 }
}

/** A place on the route where a structure question can be asked or looked up. */
data class Spot(val lat: Double, val lon: Double, val approachDeg: Double, val side: String)

/**
 * A road from the map tiles: [level] > 0 bridge/flyover, < 0 tunnel/underpass, 0 ground.
 * [cls] is the map's road class (motorway, trunk, primary, secondary, tertiary, minor, service; "" = unknown)
 * and [ramp] marks slip roads / link roads.
 */
data class RoadPiece(val level: Int, val line: List<LatLng>, val cls: String = "", val ramp: Boolean = false) {
    /** Roads that get flyovers in Malaysia: highways and main roads. Nobody builds one for a taman road. */
    val big get() = cls.isEmpty() || cls in BIG
    /** Roads a flyover can pass over (anything but small lanes and service roads). */
    val crossable get() = cls.isEmpty() || cls !in SMALL
    companion object {
        val BIG = setOf("motorway", "trunk", "primary", "secondary")
        val SMALL = setOf("minor", "service", "track", "path")
    }
}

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
     * Guess from road shapes when the map has no bridge/tunnel tags.
     *
     * Two roads that cross where OSRM reports no junction must be at different heights (OSRM lists every
     * place where 3+ roads meet, so a real traffic-light or roundabout crossing always has one). A "branch"
     * is a road that leaves the route at the split going the same way (the other half of a fork, never the
     * opposite carriageway). Then:
     *  - the route crosses a road with no junction there -> the route is the raised road (UP);
     *  - a road is drawn up to one side of the route, cut off, and carries on from the other side with
     *    nothing joining it -> it passes under/over the route -> UP;
     *  - the route meets a road at a junction while the branch runs right across that same road and carries
     *    on past it (a slip lane would end at the road instead) -> the branch is the flyover, stay low.
     * Junction type is never a reason to skip: flyovers over traffic lights and roundabouts are common.
     * Flyovers are far more common than underpasses in Malaysia, so an unknown structure is called a flyover.
     */
    fun infer(route: MeasuredLine, atM: Double, pieces: List<RoadPiece>, junctionsM: List<Double>): LevelHint? =
        guess(route, atM, pieces, junctionsM)?.takeIf { it.p >= 0.5 }?.hint

    /**
     * The guess with a probability, from weighted evidence (log-odds, like a small logistic model):
     *  - flyovers are built on major roads to ease congestion: motorway/trunk > primary > secondary; fast, multi-lane
     *    roads ([roadBonus], from the route's own speed and lanes) add more;
     *  - the "eye" (split, run side by side, join again) is the strongest shape clue;
     *  - crossing a road with no junction (more if that road is itself a main road), stacked roads, cut-off roads;
     *  - clues that agree add up, clues that disagree cancel out.
     * The weights are starting values; the after-trip answers and the pressure-sensor height checks are the data to
     * tune them with.
     */
    fun guess(route: MeasuredLine, atM: Double, pieces: List<RoadPiece>, junctionsM: List<Double>, roadBonus: Double = 0.0): Guess? {
        if (pieces.isEmpty()) return null
        val end = minOf(atM + 400, route.lengthM - 5)
        if (end <= atM + 60) return null
        val origin = route.pointAt(atM)
        val kx = Geo.EARTH_RADIUS_M * Math.PI / 180 * kotlin.math.cos(origin.lat * Math.PI / 180); val ky = Geo.EARTH_RADIUS_M * Math.PI / 180
        fun xy(p: LatLng) = (p.lon - origin.lon) * kx to (p.lat - origin.lat) * ky
        fun junctionNear(a: Double) = junctionsM.any { kotlin.math.abs(it - a) < 15 }

        // 1. Size: the road we're on at the split must be a highway or main road.
        val before = route.pointAt(atM - 20)
        val ownBearing = Geo.bearingDeg(route.pointAt(atM - 40), before)
        val own = pieces.mapNotNull { pc -> sameWayDistance(before, ownBearing, pc.line)?.takeIf { it <= 8.0 }?.let { pc to it } }.minByOrNull { it.second }?.first
        if (own != null && !own.big) return null

        // The real route geometry (OSRM vertices) from the split onwards, with along-distances.
        val pts = ArrayList<Pair<LatLng, Double>>()
        pts += origin to atM
        for (i in route.points.indices) { val c = route.cumulative[i]; if (c > atM && c < end) pts += route.points[i] to c }
        pts += route.pointAt(end) to end

        // 2. A branch: a big road (not a slip road) going the same way, starting at the split (within 6 m in the first
        //    25 m), then running 6-40 m beside us for at least 50 m. A short slip lane or a side road can't qualify.
        val branch = pieces.filter { pc ->
            if (!pc.big || pc.ramp) return@filter false
            val starts = (0..2).any { i -> val pr = route.pointAt(atM + i * 10.0)
                (sameWayDistance(pr, Geo.bearingDeg(pr, route.pointAt(atM + i * 10.0 + 8)), pc.line) ?: 99.0) <= 6.0 }
            val apart = (4..15).count { i -> val pr = route.pointAt(atM + i * 10.0)
                val d = sameWayDistance(pr, Geo.bearingDeg(pr, route.pointAt(atM + i * 10.0 + 8)), pc.line); d != null && d in 6.0..40.0 }
            starts && apart >= 5
        }
        if (branch.isEmpty()) return null

        // 3. Clues of a structure, each with a direction and a weight (log-odds).
        val clues = ArrayList<Pair<LevelHint, Double>>()
        crossing@ for (pc in pieces) {
            if (pc in branch || !pc.crossable) continue
            for (i in 0 until pc.line.size - 1) {
                val c1 = xy(pc.line[i]); val c2 = xy(pc.line[i + 1])
                for (j in 0 until pts.size - 1) {
                    val (r1, a1) = pts[j]; val (r2, a2) = pts[j + 1]
                    val hit = intersectT(xy(r1), xy(r2), c1, c2) ?: continue
                    val along = a1 + hit.first * (a2 - a1)
                    if (along < atM + 20) continue   // the split junction itself
                    val ang = Geo.angleDiff(Geo.bearingDeg(r1, r2), Geo.bearingDeg(pc.line[i], pc.line[i + 1]))
                    if (ang < 40 || ang > 140) continue
                    val crossMajor = if (pc.cls in RoadPiece.BIG) 0.4 else 0.0
                    if (!junctionNear(along)) { clues += LevelHint.UP to (1.2 + crossMajor); break@crossing }
                    val crossPoint = Geo.interpolate(r1, r2, hit.first)
                    if (branch.any { b -> crossesAndContinues(b, c1, c2, ::xy, crossPoint) }) { clues += LevelHint.STAY_LOW to (1.2 + crossMajor); break@crossing }
                }
            }
        }
        // Roads drawn on top of each other (stacked, within 4 m, running together for 40 m+) with no junction joining
        // them: one is built over the other. The one that keeps the straight line of the approach is the flyover;
        // the one that swings out to the side and comes back underneath is the road below.
        stackedHint(route, atM, end, pieces.filter { it.big }, branch, junctionsM)?.let { clues += it to 1.0 }
        // A road cut off beside the route that shows up again on the other side, with no junction: it goes under/over us.
        cutOffHint(route, atM, end, pieces.filter { it !in branch && it.crossable }, ::junctionNear)?.let { clues += it to 0.8 }
        if (clues.isEmpty()) return null

        val hint = clues.groupBy { it.first }.maxBy { (_, v) -> v.sumOf { it.second } }.key
        var logit = -2.2                                                     // most splits are not flyovers
        logit += when (own?.cls) { "motorway", "trunk" -> 1.0; "primary" -> 0.6; else -> 0.0 }
        if (branch.any { own != null && it.cls == own.cls }) logit += 0.3    // both halves the same main road
        logit += roadBonus.coerceIn(0.0, 0.8)
        if (branch.any { rejoins(route, atM, it, pieces) }) logit += 1.6     // the flyover "eye"
        logit += clues.filter { it.first == hint }.sumOf { it.second }
        logit -= clues.filter { it.first != hint }.sumOf { it.second } + if (clues.any { it.first != hint }) 0.5 else 0.0
        if (clues.count { it.first == hint } >= 2) logit += 0.5
        return Guess(hint, 1.0 / (1.0 + kotlin.math.exp(-logit)))
    }

    private fun cutOffHint(route: MeasuredLine, atM: Double, end: Double, others: List<RoadPiece>, junctionNear: (Double) -> Boolean): LevelHint? {
        val ends = others.filter { it.line.size >= 2 }.flatMap { pc ->
            listOf(pc.line.last() to Geo.bearingDeg(pc.line[pc.line.size - 2], pc.line.last()), pc.line.first() to Geo.bearingDeg(pc.line[1], pc.line.first()))
        }
        for ((p1, b1) in ends) {
            val s1 = route.snap(p1) ?: continue
            if (s1.offsetM > 30 || s1.distanceAlongM < atM + 20 || s1.distanceAlongM > end) continue
            val crossAng = Geo.angleDiff(b1, s1.bearingDeg); if (crossAng < 40 || crossAng > 140) continue
            if (junctionNear(s1.distanceAlongM)) continue
            for ((p2, b2) in ends) {
                if (p2 === p1) continue
                val gap = Geo.distanceM(p1, p2)
                if (gap !in 25.0..90.0) continue
                // p2 must continue in line with p1's road, coming back out the other side.
                if (Geo.angleDiff(Geo.bearingDeg(p1, p2), b1) > 20 || Geo.angleDiff(b2, (b1 + 180) % 360) > 25) continue
                val s2 = route.snap(p2) ?: continue
                if (s2.offsetM > 45) continue
                return LevelHint.UP
            }
        }
        return null
    }

    /**
     * The flyover "eye": the branch (followed through the next map pieces it connects to) is 6-40 m from the route
     * for 60 m or more and later comes back to within 6 m of it, 100-900 m after the split. That is the shape of a
     * flyover and the road beside/below it. A fork or a slip road to a side road never comes back.
     */
    private fun rejoins(route: MeasuredLine, atM: Double, branch: RoadPiece, pieces: List<RoadPiece>): Boolean {
        val chain = ArrayList(branch.line)
        val used = HashSet<RoadPiece>(); used += branch
        repeat(8) {
            val tail = chain.last(); val heading = Geo.bearingDeg(chain[chain.size - 2], tail)
            val next = pieces.firstOrNull { pc -> pc !in used && pc.line.size >= 2 && Geo.distanceM(pc.line.first(), tail) < 3.0 &&
                Geo.angleDiff(heading, Geo.bearingDeg(pc.line[0], pc.line[1])) < 60 } ?: return@repeat
            used += next; chain += next.line.drop(1)
        }
        // Walk the chain every 10 m (map lines can have long straight pieces with no vertex in between).
        var apartM = 0.0
        for (k in 0 until chain.size - 1) {
            val len = Geo.distanceM(chain[k], chain[k + 1]); val n = maxOf(1, (len / 10).toInt())
            for (q in 0 until n) {
                val p = Geo.interpolate(chain[k], chain[k + 1], q.toDouble() / n)
                val sn = route.snap(p) ?: continue
                if (sn.distanceAlongM < atM - 5 || sn.distanceAlongM > atM + 900) continue
                when {
                    sn.offsetM in 6.0..40.0 -> apartM += len / n
                    sn.offsetM <= 6.0 && apartM >= 60 && sn.distanceAlongM >= atM + 100 -> return true
                }
            }
        }
        return false
    }

    private fun stackedHint(route: MeasuredLine, atM: Double, end: Double, pieces: List<RoadPiece>, branch: List<RoadPiece>, junctionsM: List<Double>): LevelHint? {
        for (pc in pieces) {
            var run = 0.0; var runStart = -1.0
            var a = atM + 40
            while (a <= end) {
                val p = route.pointAt(a)
                val d = parallelDistance(p, Geo.bearingDeg(p, route.pointAt(a + 8)), pc.line)
                if (d != null && d <= 4.0) { if (runStart < 0) runStart = a; run += 10 } else { run = 0.0; runStart = -1.0 }
                if (run >= 40) {
                    // Joined by a junction where the overlap starts? Then it's just the same road, not stacked.
                    if (junctionsM.any { kotlin.math.abs(it - runStart) < 20 }) break
                    // The piece must not be the route's own road (that runs with us all the way): it has to part from us
                    // somewhere between the split and the overlap, then come back on top of / under us.
                    val between = generateSequence(atM + 10) { it + 10 }.takeWhile { it < runStart }.toList()
                    val apart = between.count { b -> val q = route.pointAt(b); (parallelDistance(q, Geo.bearingDeg(q, route.pointAt(b + 8)), pc.line) ?: 99.0) > 6.0 }
                    if (apart < 3) break
                    val approach = Geo.bearingDeg(route.pointAt(atM - 60), route.pointAt(atM))
                    val routeSwing = swing(route.points.filterIndexed { i, _ -> route.cumulative[i] in atM..runStart }, route.pointAt(atM), approach)
                    val branchSwing = branch.minOf { b -> swing(b.line, route.pointAt(atM), approach) }
                    return if (routeSwing + 3 < branchSwing) LevelHint.UP else if (branchSwing + 3 < routeSwing) LevelHint.STAY_LOW else null
                }
                a += 10
            }
        }
        return null
    }

    /** How far (m) a line swings sideways from the straight line through [from] on [bearing], within 250 m ahead. */
    private fun swing(line: List<LatLng>, from: LatLng, bearing: Double): Double {
        var m = 0.0
        for (p in line) {
            val dist = Geo.distanceM(from, p); if (dist < 1 || dist > 250) continue
            val off = dist * kotlin.math.sin(Math.toRadians(Geo.turnDeg(bearing, Geo.bearingDeg(from, p))))
            m = maxOf(m, kotlin.math.abs(off))
        }
        return m
    }

    /** True if branch [b] crosses segment c1-c2 at an inner point and runs on for 30 m+ past it. */
    private fun crossesAndContinues(b: RoadPiece, c1: Pair<Double, Double>, c2: Pair<Double, Double>, xy: (LatLng) -> Pair<Double, Double>, near: LatLng): Boolean {
        val cum = DoubleArray(b.line.size); for (k in 1 until b.line.size) cum[k] = cum[k - 1] + Geo.distanceM(b.line[k - 1], b.line[k])
        for (k in 0 until b.line.size - 1) {
            val h = intersectT(xy(b.line[k]), xy(b.line[k + 1]), c1, c2) ?: continue
            val at = cum[k] + h.first * (cum[k + 1] - cum[k])
            val crossing = Geo.interpolate(b.line[k], b.line[k + 1], h.first)
            if (Geo.distanceM(crossing, near) > 120) continue
            if (at >= 15 && cum.last() - at >= 30) return true
        }
        return false
    }

    /** Distance to the piece where it runs the same way as [bearing] (within 35 degrees), or null. */
    private fun sameWayDistance(p: LatLng, bearing: Double, line: List<LatLng>): Double? {
        var best: Double? = null
        for (i in 0 until line.size - 1) {
            if (Geo.distanceM(line[i], line[i + 1]) < 0.5) continue
            val (_, d) = Geo.project(p, line[i], line[i + 1])
            if (d > 80 || (best != null && d >= best)) continue
            if (Geo.angleDiff(bearing, Geo.bearingDeg(line[i], line[i + 1])) <= 35) best = d
        }
        return best
    }

    /** Segment intersection: (t along a, u along b) or null. */
    private fun intersectT(a1: Pair<Double, Double>, a2: Pair<Double, Double>, b1: Pair<Double, Double>, b2: Pair<Double, Double>): Pair<Double, Double>? {
        val d = (a2.first - a1.first) * (b2.second - b1.second) - (a2.second - a1.second) * (b2.first - b1.first)
        if (kotlin.math.abs(d) < 1e-9) return null
        val t = ((b1.first - a1.first) * (b2.second - b1.second) - (b1.second - a1.second) * (b2.first - b1.first)) / d
        val u = ((b1.first - a1.first) * (a2.second - a1.second) - (b1.second - a1.second) * (a2.first - a1.first)) / d
        if (t !in 0.0..1.0 || u !in 0.0..1.0) return null
        return t to u
    }

    /**
     * A bridge only matters for "go up / stay low" if it is a grade separation between roads: it must pass over
     * (or a tunnel under) another road it isn't joined to. A bridge over a river or a monsoon drain is just road
     * at ground level for the driver, so it is treated as level 0.
     */
    fun onlyRoadStructures(pieces: List<RoadPiece>): List<RoadPiece> {
        val ground = pieces.filter { it.level == 0 && it.crossable }
        return pieces.map { pc ->
            if (pc.level == 0) pc
            else if (ground.any { g -> passesOver(pc.line, g.line) }) pc
            else pc.copy(level = 0)
        }
    }

    /** True if the two lines cross in the middle of segments (no shared end point = not joined there). */
    private fun passesOver(a: List<LatLng>, b: List<LatLng>): Boolean {
        if (a.size < 2 || b.size < 2) return false
        val o = a.first()
        val kx = Geo.EARTH_RADIUS_M * Math.PI / 180 * kotlin.math.cos(o.lat * Math.PI / 180); val ky = Geo.EARTH_RADIUS_M * Math.PI / 180
        fun xy(p: LatLng) = (p.lon - o.lon) * kx to (p.lat - o.lat) * ky
        for (i in 0 until a.size - 1) for (j in 0 until b.size - 1) {
            val h = intersectT(xy(a[i]), xy(a[i + 1]), xy(b[j]), xy(b[j + 1])) ?: continue
            val joined = Geo.distanceM(Geo.interpolate(a[i], a[i + 1], h.first), b[j]) < 2.0 || Geo.distanceM(Geo.interpolate(a[i], a[i + 1], h.first), b[j + 1]) < 2.0
            if (joined) continue
            val ang = Geo.angleDiff(Geo.bearingDeg(a[i], a[i + 1]), Geo.bearingDeg(b[j], b[j + 1]))
            if (ang in 20.0..160.0) return true
        }
        return false
    }

    fun decide(route: MeasuredLine, atAlongM: Double, rawPieces: List<RoadPiece>,
               from: Double = 30.0, to: Double = 400.0, step: Double = 20.0): LevelHint? {
        if (rawPieces.isEmpty()) return null
        val pieces = onlyRoadStructures(rawPieces)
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
