package app.caro.core.route

import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import app.caro.core.model.CandidateRoute
import app.caro.core.model.Maneuver
import app.caro.core.model.ManeuverType
import app.caro.core.model.RoadSegment
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.PI

/**
 * A road network as built by routing/build_graph.py (one tile) or by [RoadGraph.merge] (the tiles along a route):
 * junctions and the one-way-aware roads between them, with drive times, shapes and names. Read straight from the
 * buffer, so it costs almost no heap.
 */
class RoadGraph(buffer: ByteBuffer) {
    private val b: ByteBuffer = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    val nodeCount: Int
    val edgeCount: Int
    private val geomCount: Int
    private val nameCount: Int
    private val cellCount: Int
    val banCount: Int
    private val oLat: Int; private val oLon: Int; private val oOsm: Int; private val oFirst: Int; private val oArms: Int
    private val oTo: Int; private val oTime: Int; private val oDist: Int; private val oGStart: Int; private val oGLen: Int
    private val oName: Int; private val oCls: Int; private val oGLat: Int; private val oGLon: Int; private val oFrom: Int
    private val oNameOff: Int; private val oNameBytes: Int; private val oLimit: Int
    private val oCellKey: Int; private val oCellStart: Int; private val oCellEdges: Int; private val oBans: Int

    init {
        require(b.capacity() >= 32 && b.get(0) == 'C'.code.toByte() && b.get(1) == 'A'.code.toByte() &&
            b.get(2) == 'R'.code.toByte() && b.get(3) == 'G'.code.toByte()) { "not a CARO road graph" }
        require(b.getInt(4) in 3..VERSION) { "unsupported road graph version ${b.getInt(4)}" }
        nodeCount = b.getInt(8); edgeCount = b.getInt(12); geomCount = b.getInt(16); nameCount = b.getInt(20)
        val nameBytes = b.getInt(24); cellCount = b.getInt(28); banCount = b.getInt(32)
        val n = nodeCount; val m = edgeCount
        var o = HEADER
        oLat = o; o += 4 * n; oLon = o; o += 4 * n; oOsm = o; o += 8 * n; oFirst = o; o += 4 * (n + 1)
        oArms = o; o += n; o += pad4(n)
        oTo = o; o += 4 * m; oTime = o; o += 4 * m; oDist = o; o += 4 * m; oGStart = o; o += 4 * m; oGLen = o; o += 4 * m
        oName = o; o += 4 * m; oCls = o; o += m; o += pad4(m); oLimit = o; o += m; o += pad4(m)
        oGLat = o; o += 4 * geomCount; oGLon = o; o += 4 * geomCount
        oFrom = o; o += 4 * m
        oNameOff = o; o += 4 * (nameCount + 1); oNameBytes = o; o += nameBytes; o += (8 - o % 8) % 8
        oCellKey = o; o += 8 * cellCount; oCellStart = o; o += 4 * (cellCount + 1); oCellEdges = o
        val entries = if (cellCount > 0) b.getInt(oCellStart + 4 * cellCount) else 0
        oBans = oCellEdges + 4 * entries
        require(b.capacity() >= oBans + 12 * banCount) { "road graph file is cut short" }
    }

    fun lat(v: Int) = b.getInt(oLat + 4 * v) / 1e6
    fun lon(v: Int) = b.getInt(oLon + 4 * v) / 1e6
    fun pos(v: Int) = LatLng(lat(v), lon(v))
    fun osm(v: Int): Long = b.getLong(oOsm + 8 * v)
    fun firstEdge(v: Int) = b.getInt(oFirst + 4 * v)
    /** Distinct roads meeting at junction v. */
    fun arms(v: Int) = b.get(oArms + v).toInt()
    fun from(e: Int) = b.getInt(oFrom + 4 * e)
    fun to(e: Int) = b.getInt(oTo + 4 * e)
    fun timeS(e: Int) = b.getFloat(oTime + 4 * e).toDouble()
    fun distM(e: Int) = b.getFloat(oDist + 4 * e).toDouble()
    internal fun clsRaw(e: Int) = b.get(oCls + e).toInt() and 0xff
    /** Road class code (1 motorway ... 14 service, 15 motorcycle track). */
    fun cls(e: Int) = clsRaw(e) and 0x0f
    /** Cars may not use it (motorcycle-only lane, path or back lane). Format v4. */
    fun noCars(e: Int) = clsRaw(e) and 0x20 != 0
    /** Motorcycles may not use it (motorcycle=no, e.g. some tunnels and elevated highways). Format v4. */
    fun noMotorcycles(e: Int) = clsRaw(e) and 0x10 != 0
    fun allows(e: Int, v: Vehicle) = if (v == Vehicle.MOTORCYCLE) !noMotorcycles(e) else !noCars(e)
    fun toll(e: Int) = clsRaw(e) and 0x40 != 0
    fun roundabout(e: Int) = clsRaw(e) and 0x80 != 0
    /** Signposted speed limit in km/h, 0 when the map doesn't say. */
    fun limit(e: Int) = b.get(oLimit + e).toInt() and 0xff
    fun ban(i: Int, k: Int) = b.getInt(oBans + 12 * i + 4 * k)

    /** Turn bans as packed (from junction, via junction, to junction) keys; see [banKey]. */
    val bans: Set<Long> by lazy { HashSet<Long>(banCount * 2).also { s -> for (i in 0 until banCount) s += banKey(ban(i, 0), ban(i, 1), ban(i, 2)) } }
    fun banned(a: Int, via: Int, c: Int) = banCount > 0 && banKey(a, via, c) in bans
    fun motorway(e: Int) = cls(e) in 1..2
    fun shapeSize(e: Int) = b.getInt(oGLen + 4 * e) ushr 1
    /** Point k of edge e's shape, in driving direction (k = 0 is the start junction). */
    fun shape(e: Int, k: Int): LatLng {
        val raw = b.getInt(oGLen + 4 * e)
        val len = raw ushr 1
        val i = b.getInt(oGStart + 4 * e) + if (raw and 1 == 1) len - 1 - k else k
        return LatLng(b.getInt(oGLat + 4 * i) / 1e6, b.getInt(oGLon + 4 * i) / 1e6)
    }
    fun name(e: Int): String {
        val k = b.getInt(oName + 4 * e)
        if (k <= 0 || k >= nameCount) return ""
        val s = b.getInt(oNameOff + 4 * k); val t = b.getInt(oNameOff + 4 * (k + 1))
        val bytes = ByteArray(t - s)
        for (i in bytes.indices) bytes[i] = b.get(oNameBytes + s + i)
        return String(bytes, Charsets.UTF_8)
    }

    /** Edges with a shape point in grid cell [key] (see [cellKey]). */
    private inline fun forEdgesIn(key: Long, f: (Int) -> Unit) {
        var lo = 0; var hi = cellCount - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val k = b.getLong(oCellKey + 8 * mid)
            when {
                k < key -> lo = mid + 1
                k > key -> hi = mid - 1
                else -> {
                    for (i in b.getInt(oCellStart + 4 * mid) until b.getInt(oCellStart + 4 * (mid + 1))) f(b.getInt(oCellEdges + 4 * i))
                    return
                }
            }
        }
    }

    companion object {
        const val VERSION = 4
        private const val HEADER = 40
        const val CELL_DEG = 0.01
        fun banKey(a: Int, via: Int, c: Int): Long = (a.toLong() shl 42) or (via.toLong() shl 21) or c.toLong()
        private fun pad4(x: Int) = (4 - x % 4) % 4
        fun cellKey(lat: Double, lon: Double): Long = floor(lat / CELL_DEG).toLong() shl 32 or (floor(lon / CELL_DEG).toLong() and 0xffffffffL)

        /**
         * Joins tiles (each holding the roads that start inside it) into one graph, matching junctions by OSM node id.
         * Arms and the search grid are worked out again for the joined network, so tile borders disappear.
         */
        fun merge(tiles: List<RoadGraph>): RoadGraph {
            val index = HashMap<Long, Int>()
            val lat = IntArrayList(); val lon = IntArrayList(); val osm = ArrayList<Long>()
            fun node(t: RoadGraph, v: Int): Int = index.getOrPut(t.osm(v)) {
                lat.add(t.b.getInt(t.oLat + 4 * v)); lon.add(t.b.getInt(t.oLon + 4 * v)); osm += t.osm(v); osm.size - 1
            }
            class E(val from: Int, val to: Int, val time: Float, val dist: Float, val t: RoadGraph, val e: Int, val name: Int, val cls: Byte, val limit: Byte)
            val names = HashMap<String, Int>().apply { put("", 0) }
            val nameList = arrayListOf("")
            val seen = HashSet<Long>()
            val edges = ArrayList<E>()
            for (t in tiles) for (e in 0 until t.edgeCount) {
                val u = node(t, t.from(e)); val v = node(t, t.to(e))
                // The same tile loaded twice, or an edge repeated: keep one.
                val sig = (u.toLong() shl 32 or v.toLong()) * 31 + t.b.getFloat(t.oDist + 4 * e).toBits()
                if (!seen.add(sig)) continue
                val nm = t.name(e)
                val ni = names.getOrPut(nm) { nameList += nm; nameList.size - 1 }
                edges += E(u, v, t.b.getFloat(t.oTime + 4 * e), t.b.getFloat(t.oDist + 4 * e), t, e, ni, t.clsRaw(e).toByte(), t.limit(e).toByte())
            }
            val bans = LinkedHashSet<Triple<Int, Int, Int>>()
            for (t in tiles) for (i in 0 until t.banCount) bans += Triple(node(t, t.ban(i, 0)), node(t, t.ban(i, 1)), node(t, t.ban(i, 2)))
            require(osm.size < (1 shl 21)) { "too many junctions for one strip" }
            edges.sortBy { it.from }
            val n = osm.size; val m = edges.size
            val geomCount = edges.sumOf { it.t.shapeSize(it.e) }
            val nameBytes = nameList.map { it.toByteArray(Charsets.UTF_8) }
            val nameTotal = nameBytes.sumOf { it.size }

            // Arms: distinct neighbours either way.
            val pairs = LongArray(m) { i -> val e = edges[i]; minOf(e.from, e.to).toLong() shl 32 or maxOf(e.from, e.to).toLong() }
            pairs.sort()
            val arms = IntArray(n)
            for (i in 0 until m) if (i == 0 || pairs[i] != pairs[i - 1]) { arms[(pairs[i] ushr 32).toInt()]++; arms[(pairs[i] and 0xffffffffL).toInt()]++ }

            // Search grid: cell -> edges.
            val cells = java.util.TreeMap<Long, IntArrayList>()
            for ((i, e) in edges.withIndex()) {
                var last = Long.MIN_VALUE
                for (k in 0 until e.t.shapeSize(e.e)) {
                    val p = e.t.shape(e.e, k)
                    val key = cellKey(p.lat, p.lon)
                    if (key != last) { val l = cells.getOrPut(key) { IntArrayList() }; if (l.size == 0 || l.last() != i) l.add(i); last = key }
                }
            }
            val entries = cells.values.sumOf { it.size }

            var size = HEADER + 4 * n + 4 * n + 8 * n + 4 * (n + 1) + n + pad4(n) + 4 * m * 6 + 2 * (m + pad4(m)) + 8 * geomCount + 4 * m +
                4 * (nameList.size + 1) + nameTotal
            size += (8 - size % 8) % 8
            size += 8 * cells.size + 4 * (cells.size + 1) + 4 * entries + 12 * bans.size
            val out = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN)   // off the Java heap
            out.put("CARG".toByteArray()); out.putInt(VERSION); out.putInt(n); out.putInt(m); out.putInt(geomCount)
            out.putInt(nameList.size); out.putInt(nameTotal); out.putInt(cells.size); out.putInt(bans.size); out.putInt(0)
            for (i in 0 until n) out.putInt(lat[i])
            for (i in 0 until n) out.putInt(lon[i])
            for (i in 0 until n) out.putLong(osm[i])
            val first = IntArray(n + 1)
            for (e in edges) first[e.from + 1]++
            for (i in 0 until n) first[i + 1] += first[i]
            first.forEach { out.putInt(it) }
            for (i in 0 until n) out.put(arms[i].coerceAtMost(127).toByte())
            repeat(pad4(n)) { out.put(0) }
            edges.forEach { out.putInt(it.to) }
            edges.forEach { out.putFloat(it.time) }
            edges.forEach { out.putFloat(it.dist) }
            var g = 0
            edges.forEach { out.putInt(g); g += it.t.shapeSize(it.e) }
            edges.forEach { out.putInt(it.t.shapeSize(it.e) shl 1) }       // shapes are written in driving order
            edges.forEach { out.putInt(it.name) }
            edges.forEach { out.put(it.cls) }
            repeat(pad4(m)) { out.put(0) }
            edges.forEach { out.put(it.limit) }
            repeat(pad4(m)) { out.put(0) }
            edges.forEach { e -> for (k in 0 until e.t.shapeSize(e.e)) out.putInt(Math.round(e.t.shape(e.e, k).lat * 1e6).toInt()) }
            edges.forEach { e -> for (k in 0 until e.t.shapeSize(e.e)) out.putInt(Math.round(e.t.shape(e.e, k).lon * 1e6).toInt()) }
            edges.forEach { out.putInt(it.from) }
            var off = 0
            out.putInt(0); nameBytes.forEach { off += it.size; out.putInt(off) }
            nameBytes.forEach { out.put(it) }
            while (out.position() % 8 != 0) out.put(0)
            cells.keys.forEach { out.putLong(it) }
            var c = 0
            out.putInt(0); cells.values.forEach { c += it.size; out.putInt(c) }
            cells.values.forEach { l -> for (i in 0 until l.size) out.putInt(l[i]) }
            bans.forEach { (a, v, c) -> out.putInt(a); out.putInt(v); out.putInt(c) }
            check(out.position() == size)
            out.rewind()
            return RoadGraph(out)
        }
    }

    internal class IntArrayList {
        private var a = IntArray(8); var size = 0; private set
        fun add(v: Int) { if (size == a.size) a = a.copyOf(size * 2); a[size++] = v }
        operator fun get(i: Int) = a[i]
        fun last() = a[size - 1]
    }

    class Snap(val edge: Int, val fraction: Double, val offsetM: Double, val point: LatLng, val shapeIndex: Int)

    /**
     * Roads within [radiusM] of p, best first. With a [bearing], roads heading the other way score worse,
     * so a driver on a dual carriageway is put on their own side.
     */
    fun snap(p: LatLng, radiusM: Double = 300.0, bearing: Double? = null, allowed: (Int) -> Boolean = { true }): List<Snap> {
        val out = ArrayList<Pair<Double, Snap>>()
        val seen = HashSet<Int>()
        val dLat = radiusM / 111_000.0; val dLon = radiusM / (111_000.0 * cos(p.lat * PI / 180))
        var la = floor((p.lat - dLat) / CELL_DEG)
        while (la <= floor((p.lat + dLat) / CELL_DEG)) {
            var lo = floor((p.lon - dLon) / CELL_DEG)
            while (lo <= floor((p.lon + dLon) / CELL_DEG)) {
                forEdgesIn(la.toLong() shl 32 or (lo.toLong() and 0xffffffffL)) { e ->
                    if (seen.add(e) && allowed(e)) bestOn(e, p)?.let { s ->
                        if (s.offsetM <= radiusM) {
                            var score = s.offsetM
                            if (bearing != null) {
                                val k = s.shapeIndex
                                val hd = Geo.bearingDeg(shape(e, k), shape(e, k + 1))
                                val diff = Geo.angleDiff(hd, bearing)
                                score += if (diff > 100) 250.0 else diff * 0.4
                            }
                            out += score to s
                        }
                    }
                }
                lo += 1
            }
            la += 1
        }
        return out.sortedBy { it.first }.map { it.second }
    }

    private fun bestOn(e: Int, p: LatLng): Snap? {
        val n = shapeSize(e)
        if (n < 2) return null
        var best: Snap? = null
        var along = 0.0
        var prev = shape(e, 0)
        val total = distM(e).coerceAtLeast(0.1)
        for (k in 1 until n) {
            val cur = shape(e, k)
            val segLen = Geo.distanceM(prev, cur)
            val (t, d) = Geo.project(p, prev, cur)
            if (best == null || d < best.offsetM) {
                best = Snap(e, ((along + t * segLen) / total).coerceIn(0.0, 1.0), d, Geo.interpolate(prev, cur, t), k - 1)
            }
            along += segLen; prev = cur
        }
        return best
    }
}

/**
 * Finds routes on the phone when there is no internet: edge-based A* over [RoadGraph],
 * then up to two alternatives by making the roads of routes already found 40% "slower" and searching again,
 * keeping only ones that really differ and are not much longer. The results look exactly like the server's
 * routes (same segment ids from OSM junction nodes), so learned traffic, ranking and alerts all still work.
 *
 * It obeys one-ways and mapped turn bans, counts roundabout exits, and adds time for traffic lights and for turns
 * (right turns across traffic cost more). It has no live traffic, so it is the fallback, not the main router.
 */
class OfflineRouter(private val g: RoadGraph) {
    companion object {
        const val SOURCE = "offline"
        /** For the A* estimate. Slightly below the fastest roads: a tiny loss of exactness for a much faster search. */
        private const val MAX_SPEED_MS = 100.0 / 3.6
        private const val ALT_PENALTY = 1.4
        private const val ALT_MAX_RATIO = 1.35
        private const val ALT_MAX_SHARED = 0.75
        private const val MAX_SETTLED = 3_000_000
    }

    /**
     * Same shape as the server fetch used by CandidateGenerator: one route through all [points] (in order),
     * plus up to [alternatives] other ways when there are no via points.
     */
    @Synchronized
    fun route(
        points: List<LatLng>, alternatives: Int = 2, exclude: Set<String> = emptySet(), startBearing: Double? = null,
        vehicle: Vehicle = Vehicle.CAR,
    ): List<CandidateRoute> {
        require(points.size >= 2)
        this.vehicle = vehicle
        val allowed: (Int) -> Boolean = { e -> g.allows(e, vehicle) && !("toll" in exclude && g.toll(e)) && !("motorway" in exclude && g.motorway(e)) }
        if (points.size > 2) {
            val legs = ArrayList<Path>()
            for (i in 0 until points.size - 1) {
                legs += search(points[i], points[i + 1], if (i == 0) startBearing else null, allowed, emptyMap()) ?: return emptyList()
            }
            return listOf(build(legs, "$SOURCE-0"))
        }
        val first = search(points[0], points[1], startBearing, allowed, emptyMap()) ?: return emptyList()
        val found = arrayListOf(first)
        val penalty = HashMap<Int, Double>()
        var tries = 0
        while (found.size <= alternatives && tries < alternatives + 2) {
            tries++
            for (p in found) for (e in p.edges) penalty[e] = (penalty[e] ?: 1.0) * ALT_PENALTY
            val alt = search(points[0], points[1], startBearing, allowed, penalty) ?: break
            if (alt.timeS > first.timeS * ALT_MAX_RATIO) break
            val altLen = alt.edges.sumOf { g.distM(it) }.coerceAtLeast(1.0)
            val distinct = found.all { f ->
                val shared = alt.edges.filter { it in f.edgeSet }.sumOf { g.distM(it) }
                shared / altLen < ALT_MAX_SHARED
            }
            if (distinct) found += alt
        }
        return found.mapIndexed { i, p -> build(listOf(p), "$SOURCE-$i") }
    }

    private var vehicle = Vehicle.CAR

    /** Whether the loaded network has a road near p (so a route from or to it can be found here). */
    fun covers(p: LatLng): Boolean = g.snap(p, 500.0).isNotEmpty()

    /**
     * Seconds to ride edge e. Cars: the built drive time. Motorcycles filter past queues in town and use their own
     * lanes, so town roads count a little faster for them; open highways stay the same.
     */
    private fun cost(e: Int): Double {
        val t = g.timeS(e)
        if (vehicle != Vehicle.MOTORCYCLE) return t
        return when {
            g.noCars(e) -> t * 0.9
            g.cls(e) in 5..13 -> t * 0.9
            else -> t
        }
    }

    /** One leg: start point, where it joins the network, edges driven, where it leaves the network, end point. */
    private class Path(
        val start: LatLng, val startSnap: RoadGraph.Snap, val edges: List<Int>, val endSnap: RoadGraph.Snap, val end: LatLng,
        val timeS: Double,
    ) { val edgeSet: Set<Int> by lazy { edges.toHashSet() } }

    private fun search(
        from: LatLng, to: LatLng, bearing: Double?, allowed: (Int) -> Boolean, penalty: Map<Int, Double>,
    ): Path? {
        val starts = g.snap(from, 300.0, bearing, allowed).take(3).ifEmpty { g.snap(from, 2_000.0, bearing, allowed).take(2) }
        val ends = g.snap(to, 300.0, null, allowed).take(4).ifEmpty { g.snap(to, 2_000.0, null, allowed).take(2) }
        if (starts.isEmpty() || ends.isEmpty()) return null
        val target = to

        // Same road, end further along: no search needed.
        for (s in starts) for (e in ends) if (s.edge == e.edge && e.fraction >= s.fraction) {
            return Path(from, s, emptyList(), e, to, (e.fraction - s.fraction) * cost(s.edge))
        }

        // Edge-based A*: a label is "arrived at the end of edge e", so turn bans and turn costs can be applied
        // between the edge driven and the next one.
        val st = state()
        st.next()
        val heap = MinHeap()
        val startOf = HashMap<Int, RoadGraph.Snap>()
        for ((i, s) in starts.withIndex()) {
            val t = (1 - s.fraction) * cost(s.edge) * (penalty[s.edge] ?: 1.0) + i * 5.0 + s.offsetM / 5.0
            if (t < st.best(s.edge)) {
                st.set(s.edge, t, -1); startOf[s.edge] = s
                heap.push(s.edge, t + h(g.to(s.edge), target))
            }
        }
        // Finish: from the end of a settled edge onto an end edge, then part of it.
        val finish = HashMap<Int, MutableList<Pair<RoadGraph.Snap, Double>>>()
        for ((i, e) in ends.withIndex()) {
            finish.getOrPut(g.from(e.edge)) { ArrayList() } += e to (e.fraction * cost(e.edge) * (penalty[e.edge] ?: 1.0) + i * 5.0 + e.offsetM / 5.0)
        }
        var bestTotal = Double.MAX_VALUE
        var bestLast = -1
        var bestEnd: RoadGraph.Snap? = null
        var settled = 0
        while (heap.size > 0) {
            val e = heap.peekNode(); val key = heap.peekKey(); heap.pop()
            if (key >= bestTotal) break
            val te = st.best(e)
            val v = g.to(e)
            if (key > te + h(v, target) + 1e-3) continue
            if (++settled > MAX_SETTLED) break
            finish[v]?.forEach { (snap, extra) ->
                if (!g.banned(g.from(e), v, g.to(snap.edge)) && !isUTurn(e, snap.edge, v)) {
                    val total = te + turnCost(e, snap.edge, v) + extra
                    if (total < bestTotal) { bestTotal = total; bestLast = e; bestEnd = snap }
                }
            }
            val u = g.from(e)
            for (e2 in g.firstEdge(v) until g.firstEdge(v + 1)) {
                if (!allowed(e2) || isUTurn(e, e2, v)) continue
                val w = g.to(e2)
                if (g.banned(u, v, w)) continue
                val t = te + turnCost(e, e2, v) + cost(e2) * (penalty[e2] ?: 1.0)
                if (t < st.best(e2)) {
                    st.set(e2, t, e)
                    heap.push(e2, t + h(w, target))
                }
            }
        }
        if (bestLast < 0) return null
        val chain = ArrayList<Int>()
        var e = bestLast
        while (e >= 0) { chain += e; e = st.via(e) }
        chain.reverse()
        val start = startOf[chain.first()] ?: return null
        val edges = chain.drop(1)
        val end = bestEnd!!
        // Real time, without the alternative-search penalty.
        var time = (1 - start.fraction) * cost(start.edge) + edges.sumOf { cost(it) } + end.fraction * cost(end.edge)
        var prev = start.edge
        for (x in edges + end.edge) { time += turnCost(prev, x, g.from(x)); prev = x }
        return Path(from, start, edges, end, to, time)
    }

    /** Straight back the way we came, allowed only at a dead end. */
    private fun isUTurn(e: Int, e2: Int, v: Int) = g.to(e2) == g.from(e) && g.firstEdge(v + 1) - g.firstEdge(v) > 1 && !g.roundabout(e2)

    /**
     * Seconds lost turning at a junction. Malaysia drives on the left, so a right turn crosses oncoming traffic and
     * waits longer than a left turn. Nothing inside a roundabout (its edges already carry the drive time).
     */
    private fun turnCost(e: Int, e2: Int, v: Int): Double {
        if (g.arms(v) < 3 || (g.roundabout(e) && g.roundabout(e2))) return 0.0
        val n = g.shapeSize(e)
        if (n < 2 || g.shapeSize(e2) < 2) return 0.0
        val turn = Geo.turnDeg(Geo.bearingDeg(g.shape(e, n - 2), g.shape(e, n - 1)), Geo.bearingDeg(g.shape(e2, 0), g.shape(e2, 1)))
        val a = abs(turn)
        return when {
            a < 30 -> 0.0
            a > 150 -> 25.0
            turn > 0 -> 7.0     // right, across traffic
            else -> 2.0         // left
        }
    }

    private fun h(v: Int, target: LatLng) = Geo.distanceM(g.pos(v), target) / MAX_SPEED_MS

    /** Search arrays per edge, kept between searches (a few MB) and reset cheaply with a generation stamp. */
    private class State(n: Int) {
        private val time = FloatArray(n); private val edge = IntArray(n); private val stamp = IntArray(n); private var gen = 0
        fun next() { gen++ }
        fun best(v: Int): Double = if (stamp[v] == gen) time[v].toDouble() else Double.MAX_VALUE
        fun via(v: Int): Int = if (stamp[v] == gen) edge[v] else -1
        fun set(v: Int, t: Double, e: Int) { stamp[v] = gen; time[v] = t.toFloat(); edge[v] = e }
    }
    private var stateCache: State? = null
    private fun state(): State = stateCache ?: State(g.edgeCount).also { stateCache = it }

    // --- Turning a path into the same CandidateRoute the server parser makes. ---

    private fun build(legs: List<Path>, id: String): CandidateRoute {
        val geometry = ArrayList<LatLng>()
        val nodes = ArrayList<Long>()
        val edgeAt = ArrayList<Int>()                 // edge driven from each vertex to the next
        val junctionVertex = ArrayList<Pair<Int, Int>>()   // (vertex index, graph node)
        var synthetic = -1L
        fun add(p: LatLng, node: Long, edge: Int) {
            if (geometry.isNotEmpty() && Geo.distanceM(geometry.last(), p) < 0.3) {
                if (node > 0 && nodes.last() <= 0) nodes[nodes.size - 1] = node
                return
            }
            geometry += p; nodes += node; edgeAt += edge
        }
        var time = 0.0
        val viaIdx = ArrayList<Int>()
        for ((li, leg) in legs.withIndex()) {
            if (li > 0) viaIdx += geometry.size - 1
            val s = leg.startSnap; val e = leg.endSnap
            add(leg.start, synthetic--, s.edge)
            if (leg.edges.isEmpty() && s.edge == e.edge) {
                add(s.point, synthetic--, s.edge)
                for (k in s.shapeIndex + 1..e.shapeIndex) add(g.shape(s.edge, k), synthetic--, s.edge)
                add(e.point, synthetic--, s.edge)
            } else {
                add(s.point, synthetic--, s.edge)
                val n0 = g.shapeSize(s.edge)
                for (k in s.shapeIndex + 1 until n0 - 1) add(g.shape(s.edge, k), synthetic--, s.edge)
                for (edge in leg.edges) {
                    val v = g.from(edge)
                    add(g.shape(edge, 0), g.osm(v), edge); junctionVertex += geometry.size - 1 to v
                    for (k in 1 until g.shapeSize(edge) - 1) add(g.shape(edge, k), synthetic--, edge)
                }
                val v = g.from(e.edge)
                add(g.shape(e.edge, 0), g.osm(v), e.edge); junctionVertex += geometry.size - 1 to v
                for (k in 1..e.shapeIndex) add(g.shape(e.edge, k), synthetic--, e.edge)
                add(e.point, synthetic--, e.edge)
            }
            add(leg.end, synthetic--, e.edge)
            time += leg.timeS
        }
        if (geometry.size < 2) { geometry += geometry.last(); nodes += synthetic--; edgeAt += edgeAt.last() }

        val cum = DoubleArray(geometry.size)
        for (i in 1 until geometry.size) cum[i] = cum[i - 1] + Geo.distanceM(geometry[i - 1], geometry[i])
        val total = cum.last()
        val speedAt = { i: Int -> val e = edgeAt[i]; val d = g.distM(e); if (d > 0) cost(e) / d else 0.1 }
        fun bearingOut(i: Int) = Geo.bearingDeg(geometry[i], geometry[(i + 1).coerceAtMost(geometry.size - 1)])
        fun bearingIn(i: Int) = Geo.bearingDeg(geometry[(i - 1).coerceAtLeast(0)], geometry[i])

        // Real junctions (3+ arms) cut segments and may carry a maneuver; 2-arm joins (a road changing name) do not.
        val junctions = junctionVertex.filter { (i, v) -> i in 1 until geometry.size - 1 && g.arms(v) >= 3 }
        val cuts = junctions.map { it.first }.toSortedSet()
        val segments = ArrayList<RoadSegment>()
        var start = 0
        for (i in 1 until geometry.size) {
            val isJunction = i in cuts
            if (isJunction || i == geometry.size - 1) {
                val len = cum[i] - cum[start]
                if (len > 0.5) {
                    var t = 0.0; var heading = 0.0
                    for (k in start until i) t += (cum[k + 1] - cum[k]) * speedAt(k)
                    for (k in start + 1 until i) heading += abs(Geo.turnDeg(bearingIn(k), bearingOut(k)))
                    val e = edgeAt[start]
                    val classes = HashSet<String>()
                    if ((start until i).any { g.motorway(edgeAt[it]) }) classes += "motorway"
                    if ((start until i).any { g.toll(edgeAt[it]) }) classes += "toll"
                    segments += RoadSegment(
                        id = "${nodes[start]}-${nodes[i]}", fromNode = nodes[start], toNode = nodes[i],
                        startIndex = start, endIndex = i, startDistanceM = cum[start], lengthM = len, baseDurationS = t,
                        roadName = g.name(e), classes = classes,
                        complete = start in cuts && isJunction && nodes[start] > 0 && nodes[i] > 0,
                        headingChangeDeg = heading,
                        endArms = junctions.firstOrNull { it.first == i }?.let { g.arms(it.second) } ?: 0,
                        endTurnDeg = if (i < geometry.size - 1) Geo.turnDeg(bearingIn(i), bearingOut(i)) else 0.0,
                    )
                }
                start = i
            }
        }

        val maneuvers = ArrayList<Maneuver>()
        maneuvers += Maneuver(ManeuverType.DEPART, null, geometry[0], 0, bearingOut(0).toInt(), null,
            g.name(edgeAt[0]), null, null, 0.0, emptyList())
        var jv = 0
        while (jv < junctionVertex.size) {
            val (i, v) = junctionVertex[jv++]
            if (i !in 1 until geometry.size - 1) continue
            val before = bearingIn(i); val after = bearingOut(i)
            // Into a roundabout: count the exits passed until ours ("take the 2nd exit"), say nothing inside it.
            if (g.roundabout(edgeAt[i]) && !g.roundabout(edgeAt[i - 1])) {
                var exits = 0; var exitIdx = -1
                while (jv < junctionVertex.size) {
                    val (k, w) = junctionVertex[jv]
                    if (!g.roundabout(edgeAt[k - 1])) break
                    jv++
                    var hasExit = false
                    for (x in g.firstEdge(w) until g.firstEdge(w + 1)) if (!g.roundabout(x)) hasExit = true
                    if (hasExit) exits++
                    if (k >= geometry.size - 1 || !g.roundabout(edgeAt[k])) { exitIdx = k; break }
                }
                val outBearing = if (exitIdx > 0) bearingOut(exitIdx) else after
                maneuvers += Maneuver(
                    type = ManeuverType.ROUNDABOUT, modifier = modifierOf(Geo.turnDeg(before, outBearing)).let { if (it == "uturn") "uturn" else it },
                    location = geometry[i], bearingBefore = before.toInt(), bearingAfter = after.toInt(),
                    exit = exits.takeIf { it > 0 && exitIdx > 0 }, roadName = if (exitIdx > 0) g.name(edgeAt[exitIdx]) else "",
                    roadRef = null, destinations = null, distanceAlongM = cum[i], lanes = emptyList(),
                )
                continue
            }
            val turn = Geo.turnDeg(before, after)
            val nameBefore = g.name(edgeAt[i - 1]); val nameAfter = g.name(edgeAt[i])
            var modifier = modifierOf(turn)
            val sameRoad = nameAfter == nameBefore || nameAfter.isBlank()
            // Onto a slip road (from a main road = exit, otherwise = joining the highway): always said, even when straight.
            val rampStart = isLink(edgeAt[i]) && !isLink(edgeAt[i - 1]) && g.arms(v) >= 3
            val type = when {
                rampStart && g.cls(edgeAt[i - 1]) in 1..4 -> ManeuverType.OFF_RAMP
                rampStart -> ManeuverType.ON_RAMP
                modifier == "straight" -> ManeuverType.NEW_NAME
                else -> ManeuverType.TURN
            }
            if (rampStart && modifier == "straight") modifier = if (turn >= 0) "slight right" else "slight left"
            // Going straight on along the same road, or a plain bend where nothing else joins: nothing to say.
            if (!rampStart && modifier == "straight" && sameRoad) continue
            if (!rampStart && g.arms(v) < 3 && sameRoad) continue
            // A slip road is usually unnamed: name it after the road it leads to.
            val sayName = if (rampStart && nameAfter.isBlank()) {
                var k = i; var n = ""
                while (k < edgeAt.size && n.isBlank() && cum[k] - cum[i] < 5_000) { n = g.name(edgeAt[k]); k++ }
                n
            } else nameAfter
            // The other roads at this junction: the one closest to ours is the easy mistake.
            var wrong: Int? = null; var wrongDiff = Double.MAX_VALUE
            for (e in g.firstEdge(v) until g.firstEdge(v + 1)) if (e != edgeAt[i] && g.shapeSize(e) >= 2) {
                val bOut = Geo.bearingDeg(g.shape(e, 0), g.shape(e, 1))
                if (Geo.angleDiff(bOut, before) > 150) continue
                val d = Geo.angleDiff(bOut, after)
                if (d < wrongDiff) { wrongDiff = d; wrong = bOut.toInt() }
            }
            maneuvers += Maneuver(
                type = type,
                modifier = modifier, location = geometry[i], bearingBefore = before.toInt(), bearingAfter = after.toInt(),
                exit = null, roadName = sayName, roadRef = null, destinations = null, distanceAlongM = cum[i],
                lanes = emptyList(), wrongBearing = wrong,
            )
        }
        for (i in viaIdx) maneuvers += Maneuver(ManeuverType.ARRIVE, null, geometry[i], bearingIn(i).toInt(), bearingOut(i).toInt(),
            null, g.name(edgeAt[i]), null, null, cum[i], emptyList())
        maneuvers += Maneuver(ManeuverType.ARRIVE, null, geometry.last(), bearingIn(geometry.size - 1).toInt(), 0, null,
            g.name(edgeAt.last()), null, null, total, emptyList())
        maneuvers.sortBy { it.distanceAlongM }

        return CandidateRoute(
            id = id, source = SOURCE, geometry = geometry, nodes = nodes, distanceM = total, baseDurationS = time,
            segments = segments, maneuvers = maneuvers, junctionDistancesM = junctions.map { cum[it.first] },
        )
    }

    private fun isLink(e: Int) = g.cls(e) in setOf(2, 4, 6, 8, 10)

    private fun modifierOf(turn: Double): String {
        val a = abs(turn)
        val side = if (turn > 0) "right" else "left"
        return when {
            a < 25 -> "straight"
            a < 50 -> "slight $side"
            a < 125 -> side
            a < 165 -> "sharp $side"
            else -> "uturn"
        }
    }

    /** Binary heap of (node, key) on primitive arrays. */
    private class MinHeap {
        private var nodes = IntArray(1024); private var keys = DoubleArray(1024)
        var size = 0; private set
        fun push(v: Int, k: Double) {
            if (size == nodes.size) { nodes = nodes.copyOf(size * 2); keys = keys.copyOf(size * 2) }
            var i = size++
            while (i > 0) {
                val p = (i - 1) / 2
                if (keys[p] <= k) break
                nodes[i] = nodes[p]; keys[i] = keys[p]; i = p
            }
            nodes[i] = v; keys[i] = k
        }
        fun peekNode() = nodes[0]
        fun peekKey() = keys[0]
        fun pop() {
            val v = nodes[--size]; val k = keys[size]
            var i = 0
            while (true) {
                var c = 2 * i + 1
                if (c >= size) break
                if (c + 1 < size && keys[c + 1] < keys[c]) c++
                if (keys[c] >= k) break
                nodes[i] = nodes[c]; keys[i] = keys[c]; i = c
            }
            if (size > 0) { nodes[i] = v; keys[i] = k }
        }
    }
}

/** Which road-network tiles (named "latCell_lonCell", see routing/build_graph.py) cover a strip around a route. */
object RoadTiles {
    fun forRoute(line: List<LatLng>, bufferM: Double, tileDeg: Double): Set<String> {
        val out = LinkedHashSet<String>()
        if (line.isEmpty()) return out
        // Walk the line every ~1/4 tile and take every tile within the buffer of each point.
        val stepM = tileDeg * 111_000 / 4
        fun cover(p: LatLng) {
            val dLat = bufferM / 111_000.0; val dLon = bufferM / (111_000.0 * cos(p.lat * PI / 180))
            var y = floor((p.lat - dLat) / tileDeg).toInt()
            while (y <= floor((p.lat + dLat) / tileDeg).toInt()) {
                var x = floor((p.lon - dLon) / tileDeg).toInt()
                while (x <= floor((p.lon + dLon) / tileDeg).toInt()) { out += "${y}_$x"; x++ }
                y++
            }
        }
        cover(line[0])
        for (i in 1 until line.size) {
            val d = Geo.distanceM(line[i - 1], line[i])
            val steps = (d / stepM).toInt()
            for (k in 1..steps) cover(Geo.interpolate(line[i - 1], line[i], k.toDouble() / (steps + 1)))
            cover(line[i])
        }
        return out
    }
}
