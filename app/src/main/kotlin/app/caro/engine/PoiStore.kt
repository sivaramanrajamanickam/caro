package app.caro.engine

import android.content.Context
import app.caro.core.places.Poi
import app.caro.core.places.Pois
import app.caro.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * Petrol stations, EV chargers, food / coffee / mart brands, mosques and R&R for the "Nearby" button and the map icons.
 * One small file (~0.4 MB download) from the "roadnet-latest" release of the public caro-data repo, rebuilt monthly from OpenStreetMap and
 * kept on the phone, so it works without signal.
 */
class PoiStore(ctx: Context) {
    private val file = File(ctx.filesDir, "pois/pois-my.tsv").apply { parentFile?.mkdirs() }
    private val lock = Mutex()
    private val _all = MutableStateFlow<List<Poi>>(emptyList())
    val all: StateFlow<List<Poi>> = _all
    private val tollFile = File(ctx.filesDir, "pois/tolls-my.json")
    /** Official toll prices with the plazas on the map (same release, ~50 KB). */
    @Volatile var tolls: app.caro.core.score.TollTable? = null; private set

    /**
     * Loads the saved files, and when online checks for newer ones: places weekly, toll prices daily (they change when
     * new rates are gazetted or more plazas get priced). Unchanged files aren't downloaded again.
     */
    suspend fun refresh(online: Boolean) = lock.withLock {
        withContext(Dispatchers.IO) {
            val stale = !file.exists() || System.currentTimeMillis() - file.lastModified() > 7L * 24 * 3_600_000
            if (online && stale) runCatching { download() }.onFailure { CrashLog.caught("places download", it) }
            if (_all.value.isEmpty() && file.exists()) _all.value = runCatching { Pois.parse(file.readText()) }.getOrDefault(emptyList())
            val tollStale = !tollFile.exists() || System.currentTimeMillis() - tollFile.lastModified() > 24L * 3_600_000
            if (online && tollStale) runCatching { downloadTolls() }.onFailure { CrashLog.caught("toll prices download", it) }
            if (tolls == null && tollFile.exists()) tolls = runCatching { app.caro.core.score.TollTable.parse(tollFile.readText()) }.getOrNull()
        }
    }

    private fun downloadTolls() {
        val tmp = File(file.parentFile, "tolls.part")
        try {
            val req = Request.Builder().url("${OfflineRouting.BASE}/tolls-my.json.gz")
            if (tollFile.exists()) req.header("If-Modified-Since", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
                .format(java.time.Instant.ofEpochMilli(tollFile.lastModified()).atZone(java.time.ZoneOffset.UTC)))
            Http.client.newCall(req.build()).execute().use { r ->
                if (r.code == 304) { tollFile.setLastModified(System.currentTimeMillis()); return }
                if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}")
                GZIPInputStream(r.body!!.byteStream()).use { input -> tmp.outputStream().use { input.copyTo(it) } }
            }
            val t = app.caro.core.score.TollTable.parse(tmp.readText())
            require(t.plazas.size > 20) { "toll file looks empty" }
            if (!tmp.renameTo(tollFile)) { tollFile.delete(); tmp.renameTo(tollFile) }
            tolls = t
        } finally {
            tmp.delete()
        }
    }

    private fun download() {
        val tmp = File(file.parentFile, "pois.part")
        try {
            Http.client.newCall(Request.Builder().url("${OfflineRouting.BASE}/pois-my.tsv.gz").build()).execute().use { r ->
                if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}")
                GZIPInputStream(r.body!!.byteStream()).use { input -> tmp.outputStream().use { input.copyTo(it) } }
            }
            val parsed = Pois.parse(tmp.readText())
            require(parsed.size > 100) { "places file looks empty" }
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
            _all.value = parsed
        } finally {
            tmp.delete()
        }
    }
}
