package app.caro.engine

import app.caro.core.geo.LatLng
import app.caro.core.score.JamHotspot
import app.caro.core.score.ReportKind
import app.caro.core.score.RoadReport
import app.caro.net.SupabaseClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime

/** Drivers' road reports and usual jam spots, fetched for the area of a route (cached a few minutes). */
class RoadReportsRepo(private val supabase: SupabaseClient) {
    private val _live = MutableStateFlow<List<RoadReport>>(emptyList())
    /** Reports currently shown on the map. */
    val live: StateFlow<List<RoadReport>> = _live
    private var fetchedAt = 0L
    private var fetchedBox: DoubleArray? = null
    private val mine = ArrayList<Pair<Long, RoadReport>>()   // my own reports, shown at once

    private fun covered(b: DoubleArray) = fetchedBox?.let { f -> b[0] >= f[0] && b[1] >= f[1] && b[2] <= f[2] && b[3] <= f[3] } == true

    /** Reports in the box, with ages brought up to date. Network trouble -> what we have. */
    suspend fun reports(s: Double, w: Double, n: Double, e: Double, maxAgeMs: Long = 180_000): List<RoadReport> {
        val box = doubleArrayOf(s, w, n, e)
        val now = System.currentTimeMillis()
        if (supabase.configured && (!covered(box) || now - fetchedAt > maxAgeMs)) {
            withTimeoutOrNull(5_000) { runCatching { supabase.roadReports(s - 0.02, w - 0.02, n + 0.02, e + 0.02) }.getOrNull() }?.let {
                _live.value = it; fetchedAt = now; fetchedBox = doubleArrayOf(s - 0.02, w - 0.02, n + 0.02, e + 0.02)
            }
        }
        val passed = (System.currentTimeMillis() - fetchedAt) / 60_000.0
        val own = synchronized(mine) { mine.removeAll { now - it.first > 48 * 3_600_000L }; mine.map { (t, r) -> r.copy(ageMin = (now - t) / 60_000.0) } }
        return _live.value.map { it.copy(ageMin = it.ageMin + passed) } + own
    }

    suspend fun hotspots(s: Double, w: Double, n: Double, e: Double): List<JamHotspot> {
        if (!supabase.configured) return emptyList()
        val t = ZonedDateTime.now(ZoneId.of("Asia/Kuala_Lumpur"))
        val day = if (t.dayOfWeek == DayOfWeek.SATURDAY || t.dayOfWeek == DayOfWeek.SUNDAY) "weekend" else "workday"
        return withTimeoutOrNull(5_000) { runCatching { supabase.jamHotspots(s, w, n, e, day, t.hour) }.getOrNull() } ?: emptyList()
    }

    private var tollCache: Pair<DoubleArray, List<app.caro.core.score.TollPlaza>>? = null

    /** Toll plazas in the box (fixed data, refreshed monthly on the server; cached for the session). */
    suspend fun tolls(s: Double, w: Double, n: Double, e: Double): List<app.caro.core.score.TollPlaza> {
        tollCache?.let { (b, list) -> if (s >= b[0] && w >= b[1] && n <= b[2] && e <= b[3]) return list }
        if (!supabase.configured) return emptyList()
        val box = doubleArrayOf(s - 0.1, w - 0.1, n + 0.1, e + 0.1)
        val list = withTimeoutOrNull(5_000) { runCatching { supabase.tollPlazas(box[0], box[1], box[2], box[3]) }.getOrNull() } ?: return tollCache?.second ?: emptyList()
        tollCache = box to list
        return list
    }

    /** Sends a report; it shows on your map straight away. Returns false if it couldn't be sent (no signal). */
    suspend fun send(driverHash: String, kind: ReportKind, at: LatLng, headingDeg: Double?, speedKmh: Double?): Boolean {
        synchronized(mine) { mine += System.currentTimeMillis() to RoadReport(kind, at, 0.0, 1) }
        _live.value = _live.value + RoadReport(kind, at, 0.0, 1)
        if (!supabase.configured) return false
        return runCatching { supabase.reportRoad(driverHash, kind, at, headingDeg, speedKmh) }.isSuccess
    }
}
