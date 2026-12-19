package app.caro.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import app.caro.core.geo.LatLng
import app.caro.core.geo.RouteCorridor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.maplibre.android.offline.OfflineGeometryRegionDefinition
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.offline.OfflineRegion
import org.maplibre.android.offline.OfflineRegionError
import org.maplibre.android.offline.OfflineRegionStatus
import org.maplibre.geojson.MultiPolygon
import org.maplibre.geojson.Point
import kotlin.coroutines.resume

/** A saved offline map: the route plus 5 km around it. */
data class SavedMap(val id: Long, val name: String, val createdMs: Long, val keep: Boolean, val sizeBytes: Long, val complete: Boolean)

sealed interface OfflineDownload {
    data object Idle : OfflineDownload
    data class Running(val name: String, val percent: Int, val mb: Double) : OfflineDownload
    data class Done(val id: Long, val name: String, val mb: Double, val keep: Boolean) : OfflineDownload
    data class Failed(val message: String) : OfflineDownload
}

@Serializable
private data class Meta(val name: String, val created: Long, val keep: Boolean = false)

/**
 * Offline maps with MapLibre's offline regions. Map tiles, the style, fonts and icons for the
 * corridor are stored on the phone, so the map keeps drawing and guidance keeps working with no signal.
 * Regions not marked "keep" are deleted when the trip ends.
 */
class OfflineMaps(ctx: Context) {
    private val app = ctx.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val json = Json { ignoreUnknownKeys = true }
    private val manager: OfflineManager by lazy { OfflineManager.getInstance(app).also { it.setOfflineMapboxTileCountLimit(MAX_TILES) } }
    private val _state = MutableStateFlow<OfflineDownload>(OfflineDownload.Idle)
    val state: StateFlow<OfflineDownload> = _state
    @Volatile private var running: OfflineRegion? = null

    /** Rough size before downloading, in MB (OpenFreeMap vector tiles average ~35 KB). */
    fun estimateMb(route: List<LatLng>, radiusM: Double = RADIUS_M): Double =
        RouteCorridor.tileEstimate(RouteCorridor.boxes(simplify(route), radiusM), MIN_ZOOM.toInt(), maxZoomFor(route).toInt()) * 0.035

    /**
     * Silent copy of the map along a route (3 km each side), made in the background as soon as a route is chosen
     * and again after a re-route. Nothing shows on screen; it's used automatically when the signal drops and
     * deleted after the trip. A newer route replaces a download still running for an older one.
     */
    fun auto(route: List<LatLng>, styleUrl: String) = main.post {
        if (route.size < 2) return@post
        val r = running
        if (r != null) {
            if (!autoRunning) return@post   // a download the user asked for: leave it
            r.setDownloadState(OfflineRegion.STATE_INACTIVE); r.setObserver(null); running = null
            r.delete(object : OfflineRegion.OfflineRegionDeleteCallback { override fun onDelete() {}; override fun onError(error: String) {} })
        }
        autoRunning = true
        start(route, AUTO_NAME, styleUrl, false, AUTO_RADIUS_M, silent = true)
    }
    @Volatile private var autoRunning = false

    fun download(route: List<LatLng>, name: String, styleUrl: String, keep: Boolean = false) = main.post {
        if (_state.value is OfflineDownload.Running) return@post
        autoRunning = false
        start(route, name, styleUrl, keep, RADIUS_M, silent = false)
    }

    private fun start(route: List<LatLng>, name: String, styleUrl: String, keep: Boolean, radiusM: Double, silent: Boolean) {
        val boxes = RouteCorridor.boxes(simplify(route), radiusM)
        if (boxes.isEmpty()) { if (!silent) _state.value = OfflineDownload.Failed("No route to save"); return }
        val geometry = MultiPolygon.fromLngLats(boxes.map { b -> listOf(b.ring().map { Point.fromLngLat(it.lon, it.lat) }) })
        val pixelRatio = app.resources.displayMetrics.density
        val def = OfflineGeometryRegionDefinition(styleUrl, geometry, MIN_ZOOM, maxZoomFor(route), pixelRatio)
        val meta = json.encodeToString(Meta.serializer(), Meta(name, System.currentTimeMillis(), keep)).toByteArray()
        if (!silent) _state.value = OfflineDownload.Running(name, 0, 0.0)
        runCatching {
            manager.createOfflineRegion(def, meta, object : OfflineManager.CreateOfflineRegionCallback {
                override fun onCreate(offlineRegion: OfflineRegion) { observe(offlineRegion, name, keep, silent) }
                override fun onError(error: String) { if (!silent) _state.value = OfflineDownload.Failed("Couldn't start the download: $error") }
            })
        }.onFailure { if (!silent) _state.value = OfflineDownload.Failed("Couldn't start the download: ${it.message}") }
    }

    private fun observe(region: OfflineRegion, name: String, keep: Boolean, silent: Boolean) {
        running = region
        region.setObserver(object : OfflineRegion.OfflineRegionObserver {
            override fun onStatusChanged(status: OfflineRegionStatus) {
                val mb = status.completedResourceSize / 1_048_576.0
                if (status.isComplete) {
                    region.setDownloadState(OfflineRegion.STATE_INACTIVE); region.setObserver(null); running = null
                    if (silent) autoRunning = false else _state.value = OfflineDownload.Done(region.id, name, mb, keep)
                } else if (silent) {
                    // quiet: no progress on screen
                } else if (status.requiredResourceCount > 0) {
                    val pct = (100.0 * status.completedResourceCount / status.requiredResourceCount).toInt().coerceIn(0, 99)
                    _state.value = OfflineDownload.Running(name, pct, mb)
                }
            }
            // Single tile errors (one missing tile, a timeout) are retried by MapLibre; only report, don't stop.
            override fun onError(error: OfflineRegionError) {}
            override fun mapboxTileCountLimitExceeded(limit: Long) {
                region.setDownloadState(OfflineRegion.STATE_INACTIVE); running = null
                if (!silent) _state.value = OfflineDownload.Failed("This trip is too long to save in one go (over $limit map tiles).")
            }
        })
        region.setDownloadState(OfflineRegion.STATE_ACTIVE)
    }

    /**
     * Picks up a route map that didn't finish (the app was closed, or the phone lost signal for a long time).
     * Called when the app starts and whenever the internet comes back. MapLibre keeps the tiles already saved,
     * so it only fetches what is missing.
     */
    suspend fun resume() {
        if (running != null) return
        val unfinished = regions().firstOrNull { r -> status(r)?.isComplete == false } ?: return
        val m = meta(unfinished)
        main.post {
            if (running != null) return@post
            val silent = m.name == AUTO_NAME
            if (silent) autoRunning = true
            observe(unfinished, m.name, m.keep, silent)
        }
    }

    fun cancel() = main.post {
        val r = running ?: return@post
        r.setDownloadState(OfflineRegion.STATE_INACTIVE); r.setObserver(null); running = null
        r.delete(object : OfflineRegion.OfflineRegionDeleteCallback { override fun onDelete() {}; override fun onError(error: String) {} })
        _state.value = OfflineDownload.Idle
    }

    fun clearMessage() { if (_state.value !is OfflineDownload.Running) _state.value = OfflineDownload.Idle }

    private suspend fun regions(): List<OfflineRegion> = suspendCancellableCoroutine { k ->
        main.post {
            runCatching {
                manager.listOfflineRegions(object : OfflineManager.ListOfflineRegionsCallback {
                    override fun onList(offlineRegions: Array<OfflineRegion>?) { k.resume(offlineRegions?.toList().orEmpty()) }
                    override fun onError(error: String) { k.resume(emptyList()) }
                })
            }.onFailure { if (k.isActive) k.resume(emptyList()) }
        }
    }

    private suspend fun status(r: OfflineRegion): OfflineRegionStatus? = suspendCancellableCoroutine { k ->
        main.post {
            r.getStatus(object : OfflineRegion.OfflineRegionStatusCallback {
                override fun onStatus(status: OfflineRegionStatus?) { k.resume(status) }
                override fun onError(error: String?) { k.resume(null) }
            })
        }
    }

    private fun meta(r: OfflineRegion): Meta = runCatching { json.decodeFromString(Meta.serializer(), String(r.metadata)) }.getOrElse { Meta("Saved map", 0) }

    suspend fun list(): List<SavedMap> = regions().map { r ->
        val m = meta(r); val s = status(r)
        SavedMap(r.id, m.name, m.created, m.keep, s?.completedResourceSize ?: 0, s?.isComplete == true)
    }.sortedByDescending { it.createdMs }

    suspend fun delete(id: Long) {
        val r = regions().firstOrNull { it.id == id } ?: return
        suspendCancellableCoroutine<Unit> { k ->
            main.post {
                if (running?.id == id) { r.setDownloadState(OfflineRegion.STATE_INACTIVE); running = null; _state.value = OfflineDownload.Idle }
                r.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
                    override fun onDelete() { k.resume(Unit) }
                    override fun onError(error: String) { k.resume(Unit) }
                })
            }
        }
        val st = _state.value
        if (st is OfflineDownload.Done && st.id == id) _state.value = OfflineDownload.Idle
    }

    suspend fun setKeep(id: Long, keep: Boolean) {
        val r = regions().firstOrNull { it.id == id } ?: return
        val bytes = json.encodeToString(Meta.serializer(), meta(r).copy(keep = keep)).toByteArray()
        suspendCancellableCoroutine<Unit> { k ->
            main.post {
                r.updateMetadata(bytes, object : OfflineRegion.OfflineRegionUpdateMetadataCallback {
                    override fun onUpdate(metadata: ByteArray) { k.resume(Unit) }
                    override fun onError(error: String) { k.resume(Unit) }
                })
            }
        }
        val st = _state.value
        if (st is OfflineDownload.Done && st.id == id) _state.value = st.copy(keep = keep)
    }

    /** After a trip: remove maps the user didn't choose to keep. */
    suspend fun cleanUpAfterTrip(): Int {
        if (_state.value is OfflineDownload.Running) return 0
        val gone = list().filter { !it.keep }
        gone.forEach { delete(it.id) }
        if (gone.isNotEmpty()) _state.value = OfflineDownload.Idle
        return gone.size
    }

    companion object {
        const val RADIUS_M = 5_000.0
        const val AUTO_RADIUS_M = 3_000.0
        const val AUTO_NAME = "Route (automatic)"
        const val MIN_ZOOM = 6.0
        const val MAX_TILES = 30_000L
        /** OpenFreeMap tiles stop at zoom 14 (the map zooms in further from them), so 14 is full detail. */
        fun maxZoomFor(route: List<LatLng>): Double = if (lengthKm(route) > 450) 13.0 else 14.0
        private fun lengthKm(r: List<LatLng>) = r.zipWithNext { a, b -> app.caro.core.geo.Geo.distanceM(a, b) }.sum() / 1000
        /** Keep about one point every 200 m: plenty for a 5 km corridor and much lighter. */
        fun simplify(r: List<LatLng>): List<LatLng> {
            if (r.size < 3) return r
            val out = arrayListOf(r.first()); var acc = 0.0
            for (i in 1 until r.size) { acc += app.caro.core.geo.Geo.distanceM(r[i - 1], r[i]); if (acc >= 200) { out += r[i]; acc = 0.0 } }
            if (out.last() != r.last()) out += r.last()
            return out
        }
    }
}
