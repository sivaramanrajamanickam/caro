package app.caro.engine

import android.content.Context
import app.caro.core.nav.LevelHint
import app.caro.core.nav.Spot
import app.caro.core.nav.StructureRecord
import app.caro.net.SupabaseClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/** A suspected flyover/underpass the car just passed, to ask about after the trip. */
@Serializable
data class StructureQuestion(val lat: Double, val lon: Double, val approachDeg: Double, val side: String,
                             val guess: String, val roadName: String, val askedAtMs: Long)

@Serializable
private data class Rec(val lat: Double, val lon: Double, val approachDeg: Double, val side: String, val level: Int)

/**
 * Drivers' answers about flyovers and underpasses the map doesn't tag. Your own answers are kept on the
 * phone (and always win); everyone's answers come from Supabase (majority per spot) when a route starts.
 */
class Structures(ctx: Context, private val supabase: SupabaseClient) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mineFile = File(ctx.filesDir, "structures-mine.json")
    private val askFile = File(ctx.filesDir, "structures-questions.json")
    @Volatile private var mine: List<StructureRecord> = load()
    @Volatile private var shared: List<StructureRecord> = emptyList()
    private val _questions = MutableStateFlow(loadQuestions())
    val questions: StateFlow<List<StructureQuestion>> = _questions

    fun records(): List<StructureRecord> = mine + shared

    /** Fetch everyone's answers along a route (one small request; silently skipped offline). */
    suspend fun refresh(south: Double, west: Double, north: Double, east: Double) {
        if (!supabase.configured) return
        runCatching { supabase.structures(south, west, north, east) }.onSuccess { shared = it }
    }

    suspend fun reportFlag(driverHash: String, spot: Spot, guess: String, road: String?) {
        if (supabase.configured) supabase.reportFlag(driverHash, spot, guess, road)
    }

    /** An automatic height reading (barometer or GPS) at a guessed spot: shared as a weaker vote than an answer. */
    suspend fun measured(driverHash: String, spot: Spot, level: Int, road: String?, source: String) {
        if (!supabase.configured) return
        supabase.reportStructure(driverHash, StructureRecord(spot.lat, spot.lon, spot.approachDeg, spot.side, level), road, source)
    }

    fun ask(spot: Spot, guess: LevelHint, roadName: String) {
        val q = _questions.value
        if (q.any { app.caro.core.geo.Geo.distanceM(app.caro.core.geo.LatLng(it.lat, it.lon), app.caro.core.geo.LatLng(spot.lat, spot.lon)) < 40 }) return
        if (mine.any { app.caro.core.geo.Geo.distanceM(app.caro.core.geo.LatLng(it.lat, it.lon), app.caro.core.geo.LatLng(spot.lat, spot.lon)) < 30 }) return
        _questions.value = (q + StructureQuestion(spot.lat, spot.lon, spot.approachDeg, spot.side, guess.name, roadName, System.currentTimeMillis())).takeLast(3)
        saveQuestions()
    }

    /** level: 1 went up a flyover, 0 stayed on the road below/beside, -1 underpass, NONE no structure, null = skip. */
    fun answer(q: StructureQuestion, level: Int?): StructureRecord? {
        _questions.value = _questions.value - q; saveQuestions()
        if (level == null) return null
        val r = StructureRecord(q.lat, q.lon, q.approachDeg, q.side, level)
        mine = mine.filterNot { app.caro.core.geo.Geo.distanceM(app.caro.core.geo.LatLng(it.lat, it.lon), app.caro.core.geo.LatLng(q.lat, q.lon)) < 15 &&
            app.caro.core.geo.Geo.angleDiff(it.approachDeg, q.approachDeg) < 35 } + r
        runCatching { mineFile.writeText(json.encodeToString(ListSerializer(Rec.serializer()), mine.map { Rec(it.lat, it.lon, it.approachDeg, it.side, it.level) })) }
        return r
    }

    fun skipAll() { _questions.value = emptyList(); saveQuestions() }

    private fun load(): List<StructureRecord> = runCatching {
        json.decodeFromString(ListSerializer(Rec.serializer()), mineFile.readText()).map { StructureRecord(it.lat, it.lon, it.approachDeg, it.side, it.level, votes = 1000) }
    }.getOrDefault(emptyList())
    private fun loadQuestions(): List<StructureQuestion> = runCatching {
        json.decodeFromString(ListSerializer(StructureQuestion.serializer()), askFile.readText()).filter { System.currentTimeMillis() - it.askedAtMs < 3 * 86_400_000L }
    }.getOrDefault(emptyList())
    private fun saveQuestions() { runCatching { askFile.writeText(json.encodeToString(ListSerializer(StructureQuestion.serializer()), _questions.value)) } }
}
