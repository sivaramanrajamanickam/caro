package app.caro.core.score

import app.caro.core.geo.LatLng
import app.caro.core.geo.MeasuredLine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double

/** A toll plaza of a highway, where it is on the map (all its booths: both directions, ramps). */
data class PricedPlaza(val highway: Int, val id: Int, val name: String, val points: List<LatLng>)

/**
 * Official toll rates (LLM, Malaysian Highway Authority) from entry to exit plaza, per vehicle class 1..5
 * (1 car, 2 two-axle lorry/van, 3 three+ axle lorry, 4 taxi, 5 bus). See routing/build_tolls.py.
 */
class TollTable(
    val highways: Map<Int, String>, val plazas: List<PricedPlaza>, private val rates: Map<Long, IntArray>, val ratesFrom: String?,
    private val flat: Map<Long, IntArray> = emptyMap(),
) {
    /** Flat rate in sen charged when passing this plaza (open-system highways such as KESAS, SMART, DUKE), or null. */
    fun flatRate(highway: Int, plaza: Int, vehicleClass: Int): Int? =
        flat[key(highway, plaza, 0)]?.getOrNull(vehicleClass - 1)?.takeIf { it >= 0 }

    val flatCount get() = flat.size

    /** Rate in sen for this pair (either direction), or null. */
    fun rate(highway: Int, a: Int, b: Int, vehicleClass: Int): Int? {
        val r = rates[key(highway, a, b)] ?: rates[key(highway, b, a)] ?: return null
        return r.getOrNull(vehicleClass - 1)?.takeIf { it >= 0 }
    }

    companion object {
        private fun key(h: Int, a: Int, b: Int): Long = (h.toLong() shl 42) or (a.toLong() shl 21) or b.toLong()

        fun parse(text: String): TollTable {
            val o = Json.parseToJsonElement(text).jsonObject
            val highways = o["highways"]?.jsonObject?.mapNotNull { (k, v) -> k.toIntOrNull()?.let { it to v.jsonPrimitive.content } }?.toMap().orEmpty()
            val plazas = (o["plazas"] as? JsonArray).orEmpty().map { e ->
                val a = e.jsonArray
                PricedPlaza(a[0].jsonPrimitive.int, a[1].jsonPrimitive.int, a[2].jsonPrimitive.content,
                    a[3].jsonArray.map { p -> LatLng(p.jsonArray[0].jsonPrimitive.double, p.jsonArray[1].jsonPrimitive.double) })
            }
            val rates = HashMap<Long, IntArray>()
            (o["rates"] as? JsonArray).orEmpty().forEach { e ->
                val a = e.jsonArray
                rates[key(a[0].jsonPrimitive.int, a[1].jsonPrimitive.int, a[2].jsonPrimitive.int)] = IntArray(5) { i -> a.getOrNull(3 + i)?.jsonPrimitive?.int ?: -1 }
            }
            val flat = HashMap<Long, IntArray>()
            (o["flat"] as? JsonArray).orEmpty().forEach { e ->
                val a = e.jsonArray
                flat[key(a[0].jsonPrimitive.int, a[1].jsonPrimitive.int, 0)] = IntArray(5) { i -> a.getOrNull(2 + i)?.jsonPrimitive?.int ?: -1 }
            }
            return TollTable(highways, plazas, rates, o["ratesFrom"]?.jsonPrimitive?.contentOrNull, flat)
        }
    }
}

/** What a route costs in tolls. [plazasPriced] plazas were matched to a price; the rest of the route's plazas weren't. */
/** [free]: toll roads on the route, but this vehicle pays nothing (motorcycles). */
data class TollPrice(val sen: Int, val plazasPriced: Int, val legs: List<String>, val free: Boolean = false) {
    val rm: Double get() = sen / 100.0
}

/** One toll paid: at [alongM] metres along the route, at plaza [plaza], [sen] cents, covering [plazas] plazas passed. */
data class TollCharge(val alongM: Double, val plaza: String, val sen: Int, val plazas: Int, val label: String)

object TollPricing {
    /** How close (m) a plaza's booth must be to the route to count as passed. */
    private const val NEAR_M = 40.0

    /**
     * Plazas passed, in order; then per highway, from each entry the farthest exit that has a rate (a closed system
     * like PLUS charges entry to exit); plazas of open-system highways charge their flat rate. Returns null if nothing is priced.
     */
    fun price(line: MeasuredLine, table: TollTable, vehicleClass: Int = 1): TollPrice? {
        val charges = charges(line, table, vehicleClass)
        if (charges.isEmpty()) return null
        return TollPrice(charges.sumOf { it.sen }, charges.sumOf { it.plazas }, charges.map { it.label })
    }

    /**
     * Each toll paid along the route, where it is paid: at the exit plaza for a closed system (entry to exit), at the
     * plaza itself for an open one. For the drive screen (toll still to pay, spoken amount at the plaza).
     */
    fun charges(line: MeasuredLine, table: TollTable, vehicleClass: Int = 1): List<TollCharge> {
        val pts = line.points
        if (pts.size < 2) return emptyList()
        var s = 90.0; var w = 180.0; var n = -90.0; var e = -180.0
        for (p in pts) { s = minOf(s, p.lat); n = maxOf(n, p.lat); w = minOf(w, p.lon); e = maxOf(e, p.lon) }
        val pad = 0.002
        data class Pass(val plaza: PricedPlaza, val along: Double)
        val passes = ArrayList<Pass>()
        for (pl in table.plazas) {
            var best: Double? = null
            for (q in pl.points) {
                if (q.lat < s - pad || q.lat > n + pad || q.lon < w - pad || q.lon > e + pad) continue
                val snap = line.snap(q) ?: continue
                if (snap.offsetM <= NEAR_M && (best == null || snap.distanceAlongM < best)) best = snap.distanceAlongM
            }
            if (best != null) passes += Pass(pl, best)
        }
        if (passes.isEmpty()) return emptyList()
        passes.sortBy { it.along }
        val out = ArrayList<TollCharge>()
        var i = 0
        while (i < passes.size) {
            val h = passes[i].plaza.highway
            var j = i
            while (j + 1 < passes.size && passes[j + 1].plaza.highway == h) j++
            // passes[i..j] are on one highway, in order.
            var k = i
            while (k <= j) {
                var bestEnd = -1; var bestRate = 0
                for (m in j downTo k + 1) {
                    val r = table.rate(h, passes[k].plaza.id, passes[m].plaza.id, vehicleClass) ?: continue
                    bestEnd = m; bestRate = r; break
                }
                if (bestEnd < 0) {
                    // Open system: a flat toll at this plaza, whatever comes before or after.
                    table.flatRate(h, passes[k].plaza.id, vehicleClass)?.let { r ->
                        out += TollCharge(passes[k].along, passes[k].plaza.name.lowercase().titleCase(), r, 1,
                            "${passes[k].plaza.name.lowercase().titleCase()} RM ${"%.2f".format(r / 100.0)}")
                    }
                    k++; continue
                }
                out += TollCharge(passes[bestEnd].along, passes[bestEnd].plaza.name.lowercase().titleCase(), bestRate, bestEnd - k + 1,
                    "${passes[k].plaza.name.lowercase().titleCase()} → ${passes[bestEnd].plaza.name.lowercase().titleCase()} RM ${"%.2f".format(bestRate / 100.0)}")
                k = bestEnd + 1
            }
            i = j + 1
        }
        return out
    }

    private fun String.titleCase() = split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
}
