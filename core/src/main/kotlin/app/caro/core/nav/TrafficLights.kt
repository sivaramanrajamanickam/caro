package app.caro.core.nav

import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import app.caro.core.geo.MeasuredLine
import app.caro.core.score.RouteEvaluation
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Traffic-light junctions (from OpenStreetMap, one point per junction), with a grid for quick "is there a light near
 * here" lookups. Malaysia publishes no light timings, so how long each light keeps drivers waiting is learned from
 * drives ([LightWaits]).
 */
class TrafficLights(val points: List<LatLng>) {
    private val cell = 0.005   // ~550 m
    private val grid = HashMap<Long, MutableList<Int>>()

    init {
        points.forEachIndexed { i, p -> grid.getOrPut(key(p.lat, p.lon)) { ArrayList() }.add(i) }
    }

    private fun key(lat: Double, lon: Double): Long = (floor(lat / cell).toLong() shl 32) or (floor(lon / cell).toLong() and 0xffffffffL)

    /** Stable id of a light: its position rounded to ~30 m, so it survives the monthly rebuild of the file. */
    fun id(i: Int): String = idOf(points[i])

    /** Nearest light within [withinM] metres: (index, distance). */
    fun nearest(p: LatLng, withinM: Double): Pair<Int, Double>? {
        var best: Pair<Int, Double>? = null
        val cy = floor(p.lat / cell).toLong(); val cx = floor(p.lon / cell).toLong()
        for (dy in -1..1) for (dx in -1..1) {
            val list = grid[((cy + dy) shl 32) or ((cx + dx) and 0xffffffffL)] ?: continue
            for (i in list) {
                val d = Geo.distanceM(p, points[i])
                if (d <= withinM && (best == null || d < best.second)) best = i to d
            }
        }
        return best
    }

    /** Lights the route goes through (within [withinM] of the line), in order: (metres along the route, index). */
    fun on(line: MeasuredLine, withinM: Double = 25.0): List<Pair<Double, Int>> {
        if (points.isEmpty() || line.points.size < 2) return emptyList()
        var s = 90.0; var w = 180.0; var n = -90.0; var e = -180.0
        for (p in line.points) { s = minOf(s, p.lat); n = maxOf(n, p.lat); w = minOf(w, p.lon); e = maxOf(e, p.lon) }
        val out = ArrayList<Pair<Double, Int>>()
        var y = floor(s / cell).toLong() - 1
        while (y <= floor(n / cell).toLong() + 1) {
            var x = floor(w / cell).toLong() - 1
            while (x <= floor(e / cell).toLong() + 1) {
                grid[(y shl 32) or (x and 0xffffffffL)]?.forEach { i ->
                    line.snap(points[i])?.takeIf { it.offsetM <= withinM }?.let { out += it.distanceAlongM to i }
                }
                x++
            }
            y++
        }
        return out.sortedBy { it.first }
    }

    companion object {
        fun idOf(p: LatLng): String = "${(p.lat / 0.0003).roundToInt()}:${(p.lon / 0.0003).roundToInt()}"

        /** One light per line: "lat<TAB>lon". */
        fun parse(text: String): TrafficLights = TrafficLights(text.lineSequence().mapNotNull { l ->
            val f = l.split('\t'); if (f.size < 2) null else {
                val la = f[0].toDoubleOrNull(); val lo = f[1].toDoubleOrNull()
                if (la == null || lo == null) null else LatLng(la, lo)
            }
        }.toList())
    }
}

/**
 * How long each light keeps the driver waiting, learned from drives: per light, per hour of day, workdays and weekends
 * apart. A pass on green counts as 0 s, so the average is the real expected wait. Few drives: the estimate leans on
 * [PRIOR_S], the usual average wait the road network already assumes.
 */
class LightWaits {
    private class Stat(var n: Int = 0, var sum: Double = 0.0)
    private val byLight = HashMap<String, Array<Stat?>>()   // 48 slots: 0..23 workday, 24..47 weekend

    @Synchronized fun add(id: String, timeMs: Long, waitS: Double) {
        val slots = byLight.getOrPut(id) { arrayOfNulls(48) }
        val st = slots[slot(timeMs)] ?: Stat().also { slots[slot(timeMs)] = it }
        st.n++; st.sum += waitS.coerceIn(0.0, MAX_WAIT_S)
    }

    /** Drives seen at this light (all hours). */
    @Synchronized fun samples(id: String): Int = byLight[id]?.sumOf { it?.n ?: 0 } ?: 0

    /**
     * Expected wait (s) at the light around [timeMs], or null when it hasn't been learned (fewer than [minSamples] drives).
     * Neighbouring hours help when this hour has few drives; the whole-day average helps after that.
     */
    @Synchronized fun expected(id: String, timeMs: Long, minSamples: Int = 3): Double? {
        val slots = byLight[id] ?: return null
        val all = slots.filterNotNull(); val total = all.sumOf { it.n }
        if (total < minSamples) return null
        val dayMean = all.sumOf { it.sum } / total
        val s = slot(timeMs); val base = if (s >= 24) 24 else 0; val h = s - base
        var n = 0.0; var sum = 0.0
        for ((dh, wgt) in listOf(0 to 1.0, -1 to 0.5, 1 to 0.5)) {
            val st = slots[base + (h + dh + 24) % 24] ?: continue
            n += st.n * wgt; sum += st.sum * wgt
        }
        // Shrink towards the whole-day average, and that towards the prior.
        val day = (dayMean * total + PRIOR_S * 2) / (total + 2)
        return (sum + day * 3) / (n + 3)
    }

    @Synchronized fun serialize(): String = buildString {
        for ((id, slots) in byLight) slots.forEachIndexed { i, st -> if (st != null) append("$id\t$i\t${st.n}\t${"%.1f".format(java.util.Locale.ROOT, st.sum)}\n") }
    }

    val size: Int @Synchronized get() = byLight.size

    @Synchronized fun clear() = byLight.clear()

    companion object {
        const val PRIOR_S = 12.0
        const val MAX_WAIT_S = 240.0
        private val MYT = java.time.ZoneOffset.ofHours(8)

        fun slot(timeMs: Long): Int {
            val t = java.time.Instant.ofEpochMilli(timeMs).atOffset(MYT)
            val weekend = t.dayOfWeek == java.time.DayOfWeek.SATURDAY || t.dayOfWeek == java.time.DayOfWeek.SUNDAY
            return (if (weekend) 24 else 0) + t.hour
        }

        fun parse(text: String): LightWaits = LightWaits().also { w ->
            for (l in text.lineSequence()) {
                val f = l.split('\t'); if (f.size < 4) continue
                val i = f[1].toIntOrNull() ?: continue; val n = f[2].toIntOrNull() ?: continue; val s = f[3].toDoubleOrNull() ?: continue
                if (i !in 0..47 || n <= 0) continue
                w.byLight.getOrPut(f[0]) { arrayOfNulls(48) }[i] = Stat(n, s)
            }
        }
    }
}

/**
 * Watches the drive and measures the wait at each light the car goes through: the time spent stopped (or crawling)
 * in the last 120 m before the light, counted when the car has clearly passed it. A pass on green is a 0 s wait.
 * Works with or without a route, so record-only drives teach it too.
 */
class LightWatcher(private val lights: TrafficLights, private val onWait: (id: String, timeMs: Long, waitS: Double) -> Unit) {
    private var target = -1
    private var minD = Double.MAX_VALUE
    private var waited = 0.0
    private var lastMs = 0L
    private var startMs = 0L

    fun update(fix: Fix) {
        if (fix.mock || fix.accuracyM > 40) { lastMs = fix.timeMs; return }
        val dt = if (lastMs == 0L) 0.0 else ((fix.timeMs - lastMs) / 1000.0).coerceIn(0.0, 10.0)
        lastMs = fix.timeMs
        if (target < 0) {
            val (i, d) = lights.nearest(fix.position, 120.0) ?: return
            target = i; minD = d; waited = 0.0; startMs = fix.timeMs
            return
        }
        val d = Geo.distanceM(fix.position, lights.points[target])
        val slow = (fix.speedMps ?: 0.0) < 1.5
        if (d < minD) minD = d
        if (slow && d <= 120) waited += dt
        when {
            // Passed: was at the light and is now clearly moving away from it.
            minD <= 30 && d > minD + 25 && d > 30 && !slow -> { onWait(lights.id(target), startMs, waited); reset() }
            // Went elsewhere, or parked near the light: nothing to learn.
            d > 200 || waited > LightWaits.MAX_WAIT_S || fix.timeMs - startMs > 600_000 -> reset()
        }
    }

    private fun reset() { target = -1; minD = Double.MAX_VALUE; waited = 0.0 }
}

object LightPenalty {
    /**
     * Adds what the route's lights really cost at departure time, compared with the usual guess, for lights learned
     * from drives. Lights not learned yet change nothing (the route times already count an average wait).
     */
    fun apply(e: RouteEvaluation, lights: TrafficLights?, waits: LightWaits?, timeMs: Long): RouteEvaluation {
        if (lights == null || waits == null || waits.size == 0) return e
        var extra = 0.0; var learned = 0
        for ((_, i) in lights.on(e.route.line)) {
            val w = waits.expected(lights.id(i), timeMs) ?: continue
            extra += w - LightWaits.PRIOR_S; learned++
        }
        if (learned == 0 || kotlin.math.abs(extra) < 5) return e
        val note = if (extra >= 60 && e.reportNote == null) "Traffic lights here usually add ~${(extra / 60).roundToInt()} min now" else e.reportNote
        return e.copy(predictedS = (e.predictedS + extra).coerceAtLeast(e.freeFlowS), p10S = (e.p10S + extra * 0.6).coerceAtLeast(0.0),
            p90S = e.p90S + maxOf(extra, 0.0) * 1.3, costS = e.costS + extra, reportNote = note)
    }

    /** Next learned light ahead within [aheadM]: (metres to it, expected wait s). */
    fun ahead(onRoute: List<Pair<Double, Int>>, lights: TrafficLights, waits: LightWaits, alongM: Double, timeMs: Long, aheadM: Double = 400.0): Pair<Double, Double>? {
        for ((at, i) in onRoute) {
            if (at < alongM + 5) continue
            if (at > alongM + aheadM) return null
            val w = waits.expected(lights.id(i), timeMs) ?: continue
            return (at - alongM) to w
        }
        return null
    }
}
