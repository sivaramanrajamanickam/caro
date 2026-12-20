package app.caro.net

import app.caro.core.geo.LatLng
import app.caro.core.learn.WeatherSample
import app.caro.core.model.CandidateRoute
import app.caro.core.nav.Fix
import app.caro.core.osrm.OsrmParser
import app.caro.core.osrm.OsrmUrls
import app.caro.core.predict.LiveState
import app.caro.data.ServerConfig
import app.caro.data.SegmentStatEntity
import app.caro.data.TraversalEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class HttpException(val code: Int, message: String) : IOException(message)

object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)   // weak mobile signal needs longer than 6 s
        .readTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("User-Agent", "CARO/0.1 (Android navigation app)").build()) }
        .build()
    val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        client.newCall(req).execute().use { r ->
            val body = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw HttpException(r.code, "HTTP ${r.code}: ${body.take(200)}")
            body
        }
    }

    suspend fun post(url: String, body: String, headers: Map<String, String> = emptyMap()): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).post(body.toRequestBody("application/json".toMediaType()))
            .apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        client.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw HttpException(r.code, "HTTP ${r.code}: ${text.take(200)}")
            text
        }
    }

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private val noRedirect by lazy { client.newBuilder().followRedirects(false).followSslRedirects(false).build() }

    /** Follows a short link (e.g. maps.app.goo.gl) hop by hop and returns every address it passes through. */
    suspend fun redirectChain(url: String, maxHops: Int = 6): List<String> = withContext(Dispatchers.IO) {
        val out = ArrayList<String>(); var u = url
        repeat(maxHops) {
            val next = runCatching {
                noRedirect.newCall(Request.Builder().url(u).header("User-Agent", "Mozilla/5.0 (Android) CARO").build()).execute().use { r ->
                    if (r.isRedirect) r.header("Location")?.let { loc -> r.request.url.resolve(loc)?.toString() } else null
                }
            }.getOrNull() ?: return@withContext out
            out += next; u = next
        }
        out
    }
}

/**
 * Tries a list of servers in order (your own first, then free public backups). A server that fails
 * rests for 2 minutes, then gets first chance again, so CARO returns to your own server when it is back.
 */
class Failover(private val servers: () -> List<String>, private val isFinal: (Throwable) -> Boolean = { false }) {
    private val restUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile var current: String? = null
        private set

    suspend fun <T> call(block: suspend (base: String) -> T): T {
        val now = System.currentTimeMillis()
        val ordered = servers().map { it.trim().trimEnd('/') }.filter { it.startsWith("http") }.distinct()
            .sortedBy { if ((restUntil[it] ?: 0L) > now) 1 else 0 }   // stable: keeps priority order
        var last: Throwable = IOException("No server configured")
        for (base in ordered) {
            try {
                val r = block(base); restUntil.remove(base); current = base; return r
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Throwable) {
                if (isFinal(e)) { current = base; throw e }   // e.g. "no route exists": another server won't help
                restUntil[base] = System.currentTimeMillis() + 120_000; last = e
            }
        }
        throw last
    }

    companion object {
        /** "a, b c" or one per line -> list, then the public backups appended. */
        fun list(userValue: String, vararg backups: String): List<String> =
            (userValue.split(',', ' ', '\n', ';').map { it.trim() }.filter { it.isNotEmpty() } + backups).distinct()
    }
}

/** Routing + map matching on an OSRM-compatible server. Spaces requests ~1/s (public server fair use). */
class OsrmClient(private val server: () -> ServerConfig) {
    val failover = Failover({ Failover.list(server().osrmUrl, ServerConfig.DEFAULT_OSRM, ServerConfig.BACKUP_OSRM) },
        isFinal = { e -> e is HttpException && e.code == 400 && listOf("NoRoute", "NoSegment", "NoMatch", "TooBig").any { it in (e.message ?: "") } })
    private val gate = Mutex()
    private var lastMs = 0L

    private suspend fun <T> paced(block: suspend () -> T): T = gate.withLock {
        val wait = 1100 - (System.currentTimeMillis() - lastMs)
        if (wait > 0) delay(wait)
        try { block() } finally { lastMs = System.currentTimeMillis() }
    }

    suspend fun route(points: List<LatLng>, alternatives: Int, exclude: Set<String>, startBearing: Double? = null): List<CandidateRoute> {
        if (startBearing != null) {
            // Start on the car's own road and direction; if that finds nothing (odd spot), route without it.
            val first = runCatching {
                val body = paced { failover.call { base -> Http.get(OsrmUrls(base).route(points, alternatives, exclude, startBearing)) } }
                withContext(Dispatchers.Default) { OsrmParser.parseRoutes(body, if (points.size > 2) "via" else "main") }
            }.getOrNull()
            if (!first.isNullOrEmpty()) return first
        }
        val body = paced { failover.call { base -> Http.get(OsrmUrls(base).route(points, alternatives, exclude)) } }
        return withContext(Dispatchers.Default) { OsrmParser.parseRoutes(body, if (points.size > 2) "via" else "main") }
    }

    suspend fun table(points: List<LatLng>): Array<DoubleArray> {
        val body = paced { failover.call { base -> Http.get(OsrmUrls(base).table(points)) } }
        return OsrmParser.parseTable(body)
    }

    /** Matches a recorded trip in chunks of up to 90 fixes (server limit is 100). */
    suspend fun match(fixes: List<Fix>): List<CandidateRoute> {
        val out = ArrayList<CandidateRoute>()
        val thinned = thin(fixes)
        var i = 0
        while (i < thinned.size - 1) {
            val chunk = thinned.subList(i, minOf(thinned.size, i + 90))
            if (chunk.size >= 2) {
                val body = runCatching { paced { failover.call { base -> Http.get(OsrmUrls(base).match(chunk.map { it.position }, chunk.map { it.timeMs / 1000 },
                    chunk.map { (it.accuracyM * 1.5).toInt().coerceIn(10, 50) })) } } }.getOrNull()
                if (body != null) runCatching { OsrmParser.parseMatchings(body) }.getOrNull()?.let { out += it }
            }
            i += 89   // overlap by one fix so no segment is lost at a chunk boundary
        }
        return out
    }

    /** One fix per ~40 m or 10 s keeps match requests small without losing road changes. */
    private fun thin(f: List<Fix>): List<Fix> {
        val out = ArrayList<Fix>()
        for (x in f) {
            val last = out.lastOrNull()
            if (last == null || x.timeMs - last.timeMs >= 10_000 ||
                app.caro.core.geo.Geo.distanceM(last.position, x.position) >= 40) out += x
        }
        if (f.isNotEmpty() && out.last() != f.last()) out += f.last()
        return out
    }
}

data class PlaceResult(val name: String, val address: String, val position: LatLng, val kind: String, val distanceM: Double?, val isRoad: Boolean = false)

/** Place search on Photon (OpenStreetMap data), biased towards the current location. */
class PhotonClient(private val server: () -> ServerConfig) {
    val failover = Failover({ Failover.list(server().photonUrl, ServerConfig.DEFAULT_PHOTON) })
    suspend fun search(query: String, near: LatLng?): List<PlaceResult> {
        if (query.isBlank()) return emptyList()
        fun url(base: String, q: String) = buildString {
            append(base).append("/api/?limit=15&lang=en&q=").append(Http.enc(q))
            // Prefer places around you (zoom 9 ~ a state-sized area), with less weight on how "famous" a place is.
            if (near != null) append("&lat=${near.lat}&lon=${near.lon}&zoom=9&location_bias_scale=0.15")
            // Peninsular Malaysia + Singapore bounding box keeps results relevant.
            append("&bbox=99.5,1.1,104.7,6.8")
        }
        // "SMK Malim" is stored as "Sekolah Menengah Kebangsaan Malim" in the map data: search both spellings.
        // Full addresses: also try without the house number, street + town, taman + town.
        val variants = (app.caro.core.search.MalaysianQuery.variants(query) + app.caro.core.search.MalaysianQuery.addressFallbacks(query))
            .distinctBy { it.lowercase() }.take(5)
        val gate = kotlinx.coroutines.sync.Semaphore(2)   // the free server limits bursts; two at a time is enough
        val all = kotlinx.coroutines.coroutineScope {
            variants.map { v -> async { gate.withPermit { runCatching { parse(failover.call { Http.get(url(it, v)) }, near) }
                .onFailure { e -> if (e is kotlinx.coroutines.CancellationException) throw e }.getOrNull() } } }.map { it.await() }
        }
        if (all.all { it == null }) parse(failover.call { Http.get(url(it, query)) }, near)   // surface the real error
        val order = HashMap<String, Int>()
        val merged = ArrayList<PlaceResult>()
        all.filterNotNull().forEach { list -> list.forEachIndexed { i, r ->
            val k = "${r.name.lowercase()}|${"%.3f".format(r.position.lat)}|${"%.3f".format(r.position.lon)}"
            if (k !in order) { order[k] = i; merged += r } else order[k] = minOf(order[k]!!, i)
        } }
        fun key(r: PlaceResult) = "${r.name.lowercase()}|${"%.3f".format(r.position.lat)}|${"%.3f".format(r.position.lon)}"
        return app.caro.core.search.MalaysianQuery.rank(query, merged, { it.name }, { it.distanceM }, { order[key(it)] ?: 10 }, { it.address }).take(12)
    }

    /**
     * Name for a point on the map. The nearest OSM object is often just a road, so look at several
     * nearby objects and prefer a named place (shop, school, building, house number) within ~60 m.
     */
    suspend fun reverse(p: LatLng): PlaceResult? = runCatching {
        val all = parse(failover.call { Http.get("$it/reverse?lat=${p.lat}&lon=${p.lon}&lang=en&limit=12&radius=0.3") }, p)
        val place = all.filter { !it.isRoad && (it.distanceM ?: 999.0) <= 60.0 }.minByOrNull { it.distanceM ?: 999.0 }
        val road = all.firstOrNull { it.isRoad }
        when {
            place != null -> place
            road != null -> road.copy(name = "Near ${road.name}")
            else -> all.firstOrNull()
        }
    }.getOrNull()

    private fun parse(body: String, near: LatLng?): List<PlaceResult> {
        val feats = Http.json.parseToJsonElement(body).jsonObject["features"]?.jsonArray ?: return emptyList()
        return feats.mapNotNull { f ->
            val o = f.jsonObject
            val c = o["geometry"]?.jsonObject?.get("coordinates")?.jsonArray ?: return@mapNotNull null
            val p = o["properties"]?.jsonObject ?: return@mapNotNull null
            fun s(k: String) = p[k]?.jsonPrimitive?.content
            val pos = LatLng(c[1].jsonPrimitive.doubleOrNull ?: return@mapNotNull null, c[0].jsonPrimitive.doubleOrNull ?: return@mapNotNull null)
            val name = s("name") ?: listOfNotNull(s("housenumber"), s("street")).joinToString(" ").ifBlank { null } ?: return@mapNotNull null
            // Full address: house no. + street, area (taman/kampung), district, postcode + town, state.
            val street = listOfNotNull(s("housenumber"), s("street")).joinToString(" ").ifBlank { null }
            val town = listOfNotNull(s("postcode"), s("city") ?: s("county")).joinToString(" ").ifBlank { null }
            val addr = listOfNotNull(street?.takeIf { it != name }, s("locality"), s("district"), town, s("state"))
                .filter { it.isNotBlank() && it != name }.distinct().joinToString(", ")
            val kind = s("osm_value") ?: s("type") ?: "place"
            val isRoad = s("osm_key") == "highway" || s("type") == "street"
            PlaceResult(name, addr, pos, kind, near?.let { app.caro.core.geo.Geo.distanceM(it, pos) }, isRoad)
        }.distinctBy { "${it.name}|${"%.4f".format(it.position.lat)}|${"%.4f".format(it.position.lon)}" }
    }
}

/**
 * Second opinion for addresses: Nominatim (OpenStreetMap's own geocoder) reads full Malaysian addresses with
 * house numbers and postcodes better than Photon. Its fair-use rule is at most 1 request a second and no
 * search-as-you-type, so CARO only asks it once typing has paused and Photon's answers look weak.
 */
class NominatimClient {
    private val gate = Mutex()
    private var lastMs = 0L

    suspend fun search(query: String, near: LatLng?): List<PlaceResult> = gate.withLock {
        val wait = 1100 - (System.currentTimeMillis() - lastMs)
        if (wait > 0) delay(wait)
        try {
            val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&addressdetails=1&limit=8&countrycodes=my,sg" +
                "&viewbox=99.5,6.8,104.7,1.1&bounded=1&accept-language=en&q=" + Http.enc(query)
            Http.json.parseToJsonElement(Http.get(url)).jsonArray.mapNotNull { e ->
                val o = e.jsonObject
                val lat = o["lat"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return@mapNotNull null
                val lon = o["lon"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return@mapNotNull null
                val a = o["address"]?.jsonObject
                fun s(k: String) = a?.get(k)?.jsonPrimitive?.content
                val street = listOfNotNull(s("house_number"), s("road")).joinToString(" ").ifBlank { null }
                val name = o["name"]?.jsonPrimitive?.content?.ifBlank { null } ?: street ?: return@mapNotNull null
                val town = listOfNotNull(s("postcode"), s("city") ?: s("town") ?: s("village")).joinToString(" ").ifBlank { null }
                val addr = listOfNotNull(street?.takeIf { it != name }, s("suburb") ?: s("neighbourhood") ?: s("residential"), town, s("state"))
                    .filter { it.isNotBlank() && it != name }.distinct().joinToString(", ")
                val pos = LatLng(lat, lon)
                PlaceResult(name, addr, pos, o["type"]?.jsonPrimitive?.content ?: "place", near?.let { app.caro.core.geo.Geo.distanceM(it, pos) },
                    o["category"]?.jsonPrimitive?.content == "highway")
            }
        } finally { lastMs = System.currentTimeMillis() }
    }
}

/** Current weather from Open-Meteo, cached per ~10 km cell for 15 minutes. Failures return null (routing continues). */
class WeatherClient(private val server: () -> ServerConfig) {
    private val cache = HashMap<String, WeatherSample>()

    suspend fun current(at: LatLng): WeatherSample? {
        val key = "%.1f,%.1f".format(java.util.Locale.US, at.lat, at.lon)
        val now = System.currentTimeMillis()
        cache[key]?.takeIf { now - it.timeMs < 15 * 60_000 }?.let { return it }
        val url = "${server().weatherUrl.trimEnd('/')}/v1/forecast?latitude=${at.lat}&longitude=${at.lon}" +
            "&current=precipitation,temperature_2m,weather_code,wind_speed_10m,visibility&timezone=auto"
        return runCatching {
            val cur = Http.json.parseToJsonElement(Http.get(url)).jsonObject["current"]!!.jsonObject
            WeatherSample(now, at, cur["precipitation"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                cur["temperature_2m"]?.jsonPrimitive?.doubleOrNull, cur["visibility"]?.jsonPrimitive?.doubleOrNull,
                cur["wind_speed_10m"]?.jsonPrimitive?.doubleOrNull, cur["weather_code"]?.jsonPrimitive?.intOrNull)
        }.getOrNull()?.also { cache[key] = it }
    }
}

/**
 * Shared traffic intelligence on Supabase (PostgREST). The anon key can only insert observations
 * and read weights/live summaries (enforced by row-level security in supabase/migrations).
 */
class SupabaseClient(private val server: () -> ServerConfig) {
    private fun headers(): Map<String, String> {
        val k = server().supabaseKey
        return mapOf("apikey" to k, "Authorization" to "Bearer $k")
    }
    private fun base() = server().supabaseUrl.trimEnd('/') + "/rest/v1"
    val configured get() = server().syncConfigured

    suspend fun upload(driverHash: String, rows: List<TraversalEntity>) {
        if (rows.isEmpty()) return
        val body = buildJsonArray {
            rows.forEach { t ->
                add(buildJsonObject {
                    put("driver_hash", driverHash); put("journey_hash", t.journeyId.hashCode().toString(16))
                    put("segment_id", t.segmentId); put("entry_at", java.time.Instant.ofEpochMilli(t.entryMs).toString())
                    put("day_key", t.dayKey); put("bucket", t.bucket); put("condition", t.condition)
                    // Values kept inside the database's checks (and finite: NaN is not valid JSON).
                    fun f(v: Double, lo: Double, hi: Double) = if (v.isFinite()) v.coerceIn(lo, hi) else lo
                    put("observed_s", f(t.observedS, 0.01, 7200.0)); put("normalised_s", f(t.normalisedS, 0.01, 7200.0))
                    put("stopped_s", f(t.stoppedS, 0.0, 7200.0))
                    put("base_s", f(t.baseS, 0.0, 7200.0)); put("length_m", f(t.lengthM, 0.01, 5000.0)); put("quality", f(t.quality, 0.0, 1.0))
                    put("plausibility", t.plausibility); put("z", t.z.takeIf { it.isFinite() }); put("road_name", t.roadName)
                    put("model_version", t.modelVersion)
                })
            }
        }
        Http.post("${base()}/segment_observations", body.toString(), headers() + ("Prefer" to "return=minimal"))
    }

    suspend fun weights(segmentIds: Collection<String>): List<SegmentStatEntity> {
        if (segmentIds.isEmpty()) return emptyList()
        val out = ArrayList<SegmentStatEntity>()
        for (chunk in segmentIds.chunked(80)) {
            val inList = chunk.joinToString(",") { "\"$it\"" }
            val url = "${base()}/segment_weights?select=segment_id,day_key,bucket,condition,weight,mean_log,m2_log,journeys,drivers,outliers,updated_at" +
                "&segment_id=in.(${Http.enc(inList)})"
            Http.json.parseToJsonElement(Http.get(url, headers())).jsonArray.forEach { e ->
                val o = e.jsonObject
                fun d(k: String) = o[k]?.jsonPrimitive?.doubleOrNull ?: 0.0
                fun i(k: String) = o[k]?.jsonPrimitive?.intOrNull ?: 0
                out += SegmentStatEntity(o["segment_id"]!!.jsonPrimitive.content, i("day_key"), i("bucket"), o["condition"]!!.jsonPrimitive.content,
                    "shared", d("weight"), d("mean_log"), d("m2_log"), i("journeys"), i("drivers"), i("outliers"),
                    runCatching { java.time.OffsetDateTime.parse(o["updated_at"]!!.jsonPrimitive.content).toInstant().toEpochMilli() }.getOrDefault(0L))
            }
        }
        return out
    }

    /** Removes one of this phone's trips from the shared inbox (if the nightly job hasn't used it yet). Rows removed. */
    suspend fun forget(driverHash: String, journeyHash: String): Int {
        val body = buildJsonObject { put("p_driver", driverHash); put("p_journey", journeyHash) }
        return Http.post("${base()}/rpc/forget_journey", body.toString(), headers()).trim().toIntOrNull() ?: 0
    }

    /** Last-30-minute summary per segment from other drivers (server function live_segments). */
    suspend fun live(segmentIds: Collection<String>, driverHash: String): Map<String, LiveState> {
        if (segmentIds.isEmpty()) return emptyMap()
        val body = buildJsonObject {
            put("segment_ids", JsonArray(segmentIds.map { JsonPrimitive(it) })); put("exclude_driver", driverHash)
        }
        val arr = Http.json.parseToJsonElement(Http.post("${base()}/rpc/live_segments", body.toString(), headers())).jsonArray
        return arr.associate { e ->
            val o = e.jsonObject
            o["segment_id"]!!.jsonPrimitive.content to LiveState(
                ratio = o["ratio"]?.jsonPrimitive?.doubleOrNull ?: 1.0,
                independentReports = o["drivers"]?.jsonPrimitive?.intOrNull ?: 0,
                ageMinutes = o["age_min"]?.jsonPrimitive?.doubleOrNull ?: 30.0,
                sustainedMinutes = o["span_min"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
            )
        }
    }

    /** Drivers' flyover/underpass answers inside a box (majority per spot). */
    suspend fun structures(south: Double, west: Double, north: Double, east: Double): List<app.caro.core.nav.StructureRecord> {
        val body = buildJsonObject { put("s", south); put("w", west); put("n", north); put("e", east) }
        return Http.json.parseToJsonElement(Http.post("${base()}/rpc/structures_in_box", body.toString(), headers())).jsonArray.mapNotNull { e ->
            val o = e.jsonObject
            app.caro.core.nav.StructureRecord(o["lat"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null, o["lon"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null,
                o["approach_deg"]?.jsonPrimitive?.doubleOrNull ?: 0.0, o["side"]?.jsonPrimitive?.content ?: "straight",
                o["level"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null, o["votes"]?.jsonPrimitive?.intOrNull ?: 1)
        }
    }

    /** [source]: "driver" (an answer, weight 1), "barometer" (0.8) or "gps-height" (0.3) for automatic height checks. */
    suspend fun reportStructure(driverHash: String, r: app.caro.core.nav.StructureRecord, roadName: String?, source: String = "driver") {
        val body = buildJsonObject {
            put("driver_hash", driverHash); put("lat", r.lat); put("lon", r.lon); put("approach_deg", ((r.approachDeg % 360 + 360) % 360).toInt())
            put("side", r.side); put("level", r.level); roadName?.take(120)?.let { put("road_name", it) }
            put("source", source); put("weight", when (source) { "barometer" -> 0.8; "gps-height" -> 0.3; else -> 1.0 })
        }
        Http.post("${base()}/structure_reports", body.toString(), headers() + ("Prefer" to "return=minimal"))
    }

    /** Crash report (no locations) -> crash_reports; decoded into a GitHub issue by the nightly crash job. */
    suspend fun reportCrash(r: app.caro.engine.CrashReport) {
        val body = buildJsonObject {
            put("app_version", r.appVersion); put("build", r.build); put("git_sha", r.commit); put("happened_at", r.happenedAt)
            put("device", r.device); put("android", r.android); put("api", r.api)
            put("ram_total_mb", r.ramTotalMb); put("ram_free_mb", r.ramFreeMb); put("low_memory", r.lowMemory)
            put("heap_used_mb", r.heapUsedMb); put("heap_max_mb", r.heapMaxMb); put("thread", r.thread)
            put("exception", r.exception); r.message?.let { put("message", it) }; put("stack", r.stack)
            put("network", r.online); put("screen", r.screen); put("state", r.state); put("breadcrumbs", r.breadcrumbs.joinToString("\n"))
        }
        Http.post("${base()}/crash_reports", body.toString(), headers() + ("Prefer" to "return=minimal"))
    }

    /** A flyover the app guessed from road shapes: checked against OpenStreetMap by the nightly job. */
    suspend fun reportFlag(driverHash: String, spot: app.caro.core.nav.Spot, guess: String, roadName: String?) {
        val body = buildJsonObject {
            put("driver_hash", driverHash); put("lat", spot.lat); put("lon", spot.lon); put("approach_deg", ((spot.approachDeg % 360 + 360) % 360).toInt())
            put("side", spot.side); put("guess", guess); roadName?.take(120)?.let { put("road_name", it) }
        }
        Http.post("${base()}/structure_flags", body.toString(), headers() + ("Prefer" to "return=minimal"))
    }

    /** A driver's road report (accident, jam...). Kept 48 h on the server; speed cameras permanently. */
    suspend fun reportRoad(driverHash: String, kind: app.caro.core.score.ReportKind, at: app.caro.core.geo.LatLng, headingDeg: Double?, speedKmh: Double?) {
        val body = buildJsonObject {
            put("driver_hash", driverHash); put("kind", kind.name); put("lat", at.lat); put("lon", at.lon)
            headingDeg?.let { put("heading_deg", ((it % 360 + 360) % 360).toInt()) }; speedKmh?.let { put("speed_kmh", it.toInt()) }
        }
        Http.post("${base()}/road_reports", body.toString(), headers() + ("Prefer" to "return=minimal"))
    }

    suspend fun roadReports(s: Double, w: Double, n: Double, e: Double): List<app.caro.core.score.RoadReport> {
        val body = buildJsonObject { put("s", s); put("w", w); put("n", n); put("e", e) }
        return Http.json.parseToJsonElement(Http.post("${base()}/rpc/reports_in_box", body.toString(), headers())).jsonArray.mapNotNull { el ->
            val o = el.jsonObject
            val kind = runCatching { app.caro.core.score.ReportKind.valueOf(o["kind"]!!.jsonPrimitive.content) }.getOrNull() ?: return@mapNotNull null
            app.caro.core.score.RoadReport(kind, app.caro.core.geo.LatLng(o["lat"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null, o["lon"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null),
                o["age_min"]?.jsonPrimitive?.doubleOrNull ?: 0.0, o["reports"]?.jsonPrimitive?.intOrNull ?: 1)
        }
    }

    suspend fun jamHotspots(s: Double, w: Double, n: Double, e: Double, dayType: String, hour: Int): List<app.caro.core.score.JamHotspot> {
        val body = buildJsonObject { put("s", s); put("w", w); put("n", n); put("e", e); put("p_day_type", dayType); put("p_hour", hour) }
        return Http.json.parseToJsonElement(Http.post("${base()}/rpc/hotspots_in_box", body.toString(), headers())).jsonArray.mapNotNull { el ->
            val o = el.jsonObject
            app.caro.core.score.JamHotspot(app.caro.core.geo.LatLng(o["lat"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null, o["lon"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null),
                o["reports"]?.jsonPrimitive?.intOrNull ?: 1, o["drivers"]?.jsonPrimitive?.intOrNull ?: 1)
        }
    }

    suspend fun tollPlazas(s: Double, w: Double, n: Double, e: Double): List<app.caro.core.score.TollPlaza> {
        val body = buildJsonObject { put("s", s); put("w", w); put("n", n); put("e", e) }
        return Http.json.parseToJsonElement(Http.post("${base()}/rpc/tolls_in_box", body.toString(), headers())).jsonArray.mapNotNull { el ->
            val o = el.jsonObject
            app.caro.core.score.TollPlaza(app.caro.core.geo.LatLng(o["lat"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null,
                o["lon"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null), o["name"]?.jsonPrimitive?.content.orEmpty())
        }
    }
}
