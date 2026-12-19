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
 * One small file (~0.4 MB download) from the CARO "roadnet-latest" release, rebuilt monthly from OpenStreetMap and
 * kept on the phone, so it works without signal.
 */
class PoiStore(ctx: Context) {
    private val file = File(ctx.filesDir, "pois/pois-my.tsv").apply { parentFile?.mkdirs() }
    private val lock = Mutex()
    private val _all = MutableStateFlow<List<Poi>>(emptyList())
    val all: StateFlow<List<Poi>> = _all

    /** Loads the saved file, and fetches a new one when online and the saved one is missing or over 30 days old. */
    suspend fun refresh(online: Boolean) = lock.withLock {
        withContext(Dispatchers.IO) {
            val stale = !file.exists() || System.currentTimeMillis() - file.lastModified() > 30L * 24 * 3_600_000
            if (online && stale) runCatching { download() }.onFailure { CrashLog.caught("places download", it) }
            if (_all.value.isEmpty() && file.exists()) _all.value = runCatching { Pois.parse(file.readText()) }.getOrDefault(emptyList())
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
