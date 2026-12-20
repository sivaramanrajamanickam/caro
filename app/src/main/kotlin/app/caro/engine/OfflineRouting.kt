package app.caro.engine

import android.content.Context
import app.caro.core.geo.LatLng
import app.caro.core.route.OfflineRouter
import app.caro.core.route.RoadGraph
import app.caro.core.route.RoadTiles
import app.caro.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.util.zip.GZIPInputStream

/**
 * Offline re-routing along the current trip. Like the silent route map, it quietly downloads the road network in a
 * strip around the route (about 10 km each side, a few MB) while there is signal. When the signal is gone, routes are
 * found on the phone ([OfflineRouter]) inside that strip.
 *
 * The network is published as ~0.2-degree tiles on the release "roadnet-latest" of the public github.com/sivaramanrajamanickam/caro-data repo
 * (.github/workflows/road-network.yml, monthly from OpenStreetMap). Tiles stay on the phone and are reused by later
 * trips; ones not used for 60 days are deleted.
 */
class OfflineRouting(ctx: Context) {
    private val dir = File(ctx.filesDir, "roadnet").apply { mkdirs() }
    private val metaFile = File(dir, "tiles.json")
    private val lock = Mutex()

    @Volatile private var router: OfflineRouter? = null
    @Volatile private var graph: RoadGraph? = null
    @Volatile private var loadedTiles: Set<String> = emptySet()
    @Volatile var lastRoute: List<LatLng> = emptyList(); private set
    @Volatile private var metaCheckedMs = 0L

    /** The router for the current strip, or null if nothing is downloaded yet. */
    fun router(): OfflineRouter? = router

    /** The road network loaded for the current strip (for speed limits), or null. */
    fun graph(): RoadGraph? = graph

    /**
     * Makes sure the tiles around [route] are on the phone (downloading what's missing when [online]) and loads them.
     * Safe to call again: after a re-route, when the signal comes back (it resumes), or with no signal at all
     * (it then loads whatever is already saved).
     */
    suspend fun prepare(route: List<LatLng>, online: Boolean) {
        if (route.size < 2) return
        lastRoute = route
        lock.withLock {
            withContext(Dispatchers.IO) {
                val meta = if (online) runCatching { meta() }.getOrNull() ?: savedMeta() else savedMeta()
                val tileDeg = meta?.first ?: DEFAULT_TILE_DEG
                val wanted = RoadTiles.forRoute(route, BUFFER_M, tileDeg)
                val available = meta?.second
                val need = if (available != null) wanted.filter { it in available } else wanted.toList()
                if (online && available != null) {
                    val missing = need.filter { !file(it).exists() }
                    val gate = Semaphore(3)
                    coroutineScope {
                        missing.map { t -> async { gate.withPermit { runCatching { download(t) } } } }.awaitAll()
                    }
                }
                val present = need.filter { file(it).exists() }.toSet()
                if (present.isEmpty()) return@withContext
                if (present == loadedTiles && router != null) return@withContext
                val graphs = present.mapNotNull { t ->
                    runCatching {
                        val f = file(t); f.setLastModified(System.currentTimeMillis())
                        RandomAccessFile(f, "r").use { raf -> RoadGraph(raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length())) }
                    }.onFailure { file(t).delete() }.getOrNull()
                }
                val merged = withContext(Dispatchers.Default) { RoadGraph.merge(graphs) }
                router = OfflineRouter(merged); graph = merged
                loadedTiles = present
                CrashLog.note("offline routing ready: ${present.size} tiles, ${merged.nodeCount} junctions")
            }
            cleanUp()
        }
    }

    private fun file(tile: String) = File(dir, "tile_$tile.bin")

    /** (tile size, tiles that exist) from the release listing, refreshed at most every 12 hours. */
    private suspend fun meta(): Pair<Double, Set<String>>? {
        val now = System.currentTimeMillis()
        if (now - metaCheckedMs > 12 * 3_600_000L || !metaFile.exists()) {
            val body = Http.get("$BASE/tiles.json")
            val old = savedMetaRelease()
            metaFile.writeText(body)
            metaCheckedMs = now
            val release = runCatching { Http.json.parseToJsonElement(body).jsonObject["release"]?.jsonPrimitive?.content }.getOrNull()
            // A new monthly build: old tiles may not join up with new ones, so start fresh.
            if (old != null && release != null && old != release) {
                dir.listFiles { f -> f.name.startsWith("tile_") }?.forEach { it.delete() }
                router = null; graph = null; loadedTiles = emptySet()
            }
        }
        return savedMeta()
    }

    private fun savedMetaRelease(): String? = runCatching {
        Http.json.parseToJsonElement(metaFile.readText()).jsonObject["release"]?.jsonPrimitive?.content
    }.getOrNull()

    private fun savedMeta(): Pair<Double, Set<String>>? = runCatching {
        val o = Http.json.parseToJsonElement(metaFile.readText()).jsonObject
        (o["tileDeg"]?.jsonPrimitive?.doubleOrNull ?: DEFAULT_TILE_DEG) to (o["tiles"]?.jsonObject?.keys ?: emptySet())
    }.getOrNull()

    private fun download(tile: String) {
        val tmp = File(dir, "tile_$tile.part")
        try {
            Http.client.newCall(Request.Builder().url("$BASE/tile_$tile.bin.gz").build()).execute().use { r ->
                if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}")
                GZIPInputStream(r.body!!.byteStream(), 64 * 1024).use { input -> tmp.outputStream().use { input.copyTo(it, 64 * 1024) } }
            }
            // Only a complete, readable tile is kept: a cut-off download is simply fetched again next time.
            RandomAccessFile(tmp, "r").use { raf -> RoadGraph(raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length())) }
            if (!tmp.renameTo(file(tile))) { file(tile).delete(); tmp.renameTo(file(tile)) }
        } finally {
            tmp.delete()
        }
    }

    /** Tiles not used for 60 days go, and the oldest go first if they pass 200 MB. */
    private fun cleanUp() {
        val tiles = dir.listFiles { f -> f.name.startsWith("tile_") && f.name.endsWith(".bin") }?.sortedBy { it.lastModified() } ?: return
        val cutoff = System.currentTimeMillis() - 60L * 24 * 3_600_000
        var total = tiles.sumOf { it.length() }
        for (f in tiles) {
            val inUse = f.name.removePrefix("tile_").removeSuffix(".bin") in loadedTiles
            if (!inUse && (f.lastModified() < cutoff || total > MAX_BYTES)) { total -= f.length(); f.delete() }
        }
    }

    fun sizeBytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    fun clear() {
        router = null; graph = null; loadedTiles = emptySet()
        dir.listFiles()?.forEach { it.delete() }
    }

    companion object {
        const val BASE = "https://github.com/sivaramanrajamanickam/caro-data/releases/download/roadnet-latest"
        const val BUFFER_M = 10_000.0
        const val DEFAULT_TILE_DEG = 0.2
        const val MAX_BYTES = 200L * 1024 * 1024
    }
}
