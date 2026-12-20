package app.caro.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

// ---------- places ----------

@Entity(tableName = "favorite_places")
data class FavoritePlace(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val label: String,
    val icon: String,          // key into PlaceIcons
    val lat: Double,
    val lon: Double,
    val address: String,
    val sortOrder: Int = 0,
)

@Entity(tableName = "recent_places", indices = [Index(value = ["lat", "lon"], unique = true)])
data class RecentPlace(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val address: String,
    val lat: Double,
    val lon: Double,
    val usedMs: Long,
)

// ---------- journeys (decision-outcome learning) ----------

@Entity(tableName = "journeys")
data class JourneyEntity(
    @PrimaryKey val id: String,
    val startedMs: Long,
    val endedMs: Long? = null,
    val originLat: Double, val originLon: Double,
    val destLat: Double?, val destLon: Double?,
    val destName: String?,
    val mode: String,                 // FASTEST / BALANCED / PERSONAL / RECORD_ONLY
    val selectedCandidate: String?,
    val predictedS: Double?, val p10S: Double?, val p90S: Double?,
    val selectedPolyline: String?,    // planned route geometry (polyline6) for shortcut comparison
    val actualS: Double? = null,
    val distanceM: Double? = null,
    val weather: String? = null,
    val reroutes: Int = 0,
    val status: String = "ACTIVE",    // ACTIVE, ENDED, PROCESSED, FAILED
    val note: String? = null,
)

@Entity(tableName = "journey_candidates", primaryKeys = ["journeyId", "candidateId"])
data class CandidateEntity(
    val journeyId: String,
    val candidateId: String,
    val source: String,
    val rank: Int,
    val predictedS: Double,
    val p10S: Double, val p90S: Double,
    val distanceM: Double,
    val efficiency: Int,
    val confidence: Double,
    val segmentIds: String,           // comma separated, in driving order
    val selected: Boolean,
)

// ---------- Layer 1: raw GPS ----------

@Entity(tableName = "gps_fixes", indices = [Index("journeyId")])
data class GpsFixEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val journeyId: String,
    val timeMs: Long,
    val lat: Double, val lon: Double,
    val accuracyM: Float,
    val speedMps: Float?,
    val bearingDeg: Float?,
)

// ---------- Layers 2-5: evidence per segment traversal ----------

@Entity(tableName = "segment_traversals", indices = [Index("segmentId"), Index("journeyId"), Index("uploaded")])
data class TraversalEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val journeyId: String,
    val segmentId: String,
    val roadName: String,
    val entryMs: Long, val exitMs: Long,
    val observedS: Double, val movingS: Double, val stoppedS: Double,
    val normalisedS: Double,          // L2 (driver pace removed)
    val baseS: Double,
    val lengthM: Double,
    val quality: Double,
    val condition: String,
    val z: Double,                    // L3
    val plausibility: String,
    val independentDrivers: Int,      // L4
    val corroborated: Boolean,
    val weight: Double,               // L5
    val accepted: Boolean,
    val dayKey: Int, val bucket: Int,
    val modelVersion: String,
    val uploaded: Boolean = false,
)

// ---------- Layer 5: consensus statistics ----------

@Entity(tableName = "segment_stats", primaryKeys = ["segmentId", "dayKey", "bucket", "condition", "origin"])
data class SegmentStatEntity(
    val segmentId: String,
    val dayKey: Int,
    val bucket: Int,
    val condition: String,
    val origin: String,               // "local" = this phone (car), "moto" = this phone on a motorcycle, "shared" = downloaded consensus
    val weight: Double,
    val meanLog: Double,
    val m2Log: Double,
    val journeys: Int,
    val drivers: Int,
    val outliers: Int,
    val updatedMs: Long,
)

@Entity(tableName = "segment_meta")
data class SegmentMetaEntity(
    @PrimaryKey val segmentId: String,
    val roadName: String,
    val lengthM: Double,
    val baseS: Double,
    val classes: String,
    val midLat: Double, val midLon: Double,
)

@Entity(tableName = "shortcuts")
data class ShortcutEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val originX: Int, val originY: Int, val destX: Int, val destY: Int,
    val vias: String,                 // "lat,lon;lat,lon;lat,lon"
    val actualS: Double,
    val plannedS: Double,
    val trips: Int,
    val lastUsedMs: Long,
)

// ---------- DAOs ----------

@Dao
interface PlacesDao {
    @Query("SELECT * FROM favorite_places ORDER BY sortOrder, id") fun favorites(): Flow<List<FavoritePlace>>
    @Upsert suspend fun upsertFavorite(p: FavoritePlace): Long
    @Query("DELETE FROM favorite_places WHERE id = :id") suspend fun deleteFavorite(id: Long)
    @Query("SELECT * FROM recent_places ORDER BY usedMs DESC LIMIT 12") fun recents(): Flow<List<RecentPlace>>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun addRecent(p: RecentPlace)
    @Query("DELETE FROM recent_places") suspend fun clearRecents()
}

@Dao
interface JourneyDao {
    @Upsert suspend fun upsert(j: JourneyEntity)
    @Query("SELECT * FROM journeys WHERE id = :id") suspend fun get(id: String): JourneyEntity?
    @Query("SELECT * FROM journeys ORDER BY startedMs DESC LIMIT 100") fun recent(): Flow<List<JourneyEntity>>
    @Query("SELECT * FROM journeys WHERE status = 'ENDED' ORDER BY startedMs") suspend fun pending(): List<JourneyEntity>
    @Query("SELECT * FROM journeys WHERE status = 'PROCESSED' AND actualS IS NOT NULL AND predictedS IS NOT NULL ORDER BY startedMs DESC LIMIT 50")
    suspend fun outcomes(): List<JourneyEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertCandidates(c: List<CandidateEntity>)
    @Query("SELECT * FROM journey_candidates WHERE journeyId = :id ORDER BY rank") suspend fun candidates(id: String): List<CandidateEntity>
    @Insert suspend fun insertFixes(f: List<GpsFixEntity>)
    @Query("SELECT * FROM gps_fixes WHERE journeyId = :id ORDER BY timeMs") suspend fun fixes(id: String): List<GpsFixEntity>
    @Query("SELECT COUNT(*) FROM gps_fixes WHERE journeyId = :id") suspend fun fixCount(id: String): Int
    @Query("DELETE FROM gps_fixes WHERE journeyId IN (SELECT id FROM journeys WHERE status = 'PROCESSED' AND endedMs < :beforeMs)")
    suspend fun purgeOldFixes(beforeMs: Long)
    @Query("DELETE FROM journeys WHERE id = :id") suspend fun deleteJourney(id: String)
    @Query("DELETE FROM journey_candidates WHERE journeyId = :id") suspend fun deleteCandidatesOf(id: String)
    @Query("DELETE FROM gps_fixes WHERE journeyId = :id") suspend fun deleteFixesOf(id: String)
    @Query("DELETE FROM journeys") suspend fun deleteAllJourneys()
    @Query("DELETE FROM journey_candidates") suspend fun deleteAllCandidates()
    @Query("DELETE FROM gps_fixes") suspend fun deleteAllFixes()
}

@Dao
interface LearningDao {
    @Insert suspend fun insertTraversals(t: List<TraversalEntity>)
    @Query("SELECT * FROM segment_traversals WHERE journeyId = :id ORDER BY entryMs") suspend fun traversalsOf(id: String): List<TraversalEntity>
    @Query("SELECT * FROM segment_traversals WHERE uploaded = 0 AND accepted = 1 LIMIT 500") suspend fun unuploaded(): List<TraversalEntity>
    @Query("UPDATE segment_traversals SET uploaded = 1 WHERE id IN (:ids)") suspend fun markUploaded(ids: List<Long>)
    @Query("SELECT * FROM segment_traversals WHERE segmentId IN (:ids) AND entryMs >= :sinceMs") suspend fun recentOn(ids: List<String>, sinceMs: Long): List<TraversalEntity>
    @Query("SELECT COUNT(*) FROM segment_traversals WHERE segmentId = :id") suspend fun seenCount(id: String): Int
    @Query("SELECT * FROM segment_stats WHERE segmentId IN (:ids)") suspend fun stats(ids: List<String>): List<SegmentStatEntity>
    @Upsert suspend fun upsertStats(s: List<SegmentStatEntity>)
    @Upsert suspend fun upsertMeta(m: List<SegmentMetaEntity>)
    @Query("SELECT * FROM segment_meta") suspend fun allMeta(): List<SegmentMetaEntity>
    @Query("SELECT * FROM segment_stats") suspend fun allStats(): List<SegmentStatEntity>
    @Query("SELECT COUNT(DISTINCT segmentId) FROM segment_stats WHERE origin IN ('local', 'moto')") fun learnedSegments(): Flow<Int>
    @Query("SELECT * FROM shortcuts") suspend fun shortcuts(): List<ShortcutEntity>
    @Upsert suspend fun upsertShortcut(s: ShortcutEntity)
    @Query("DELETE FROM segment_traversals") suspend fun deleteTraversals()
    @Query("DELETE FROM segment_traversals WHERE journeyId = :id") suspend fun deleteTraversalsOf(id: String)
    @Query("DELETE FROM segment_stats WHERE segmentId IN (:ids) AND origin = :origin") suspend fun deleteStatsOf(ids: List<String>, origin: String)
    @Query("SELECT * FROM segment_traversals WHERE segmentId IN (:ids) AND accepted = 1 ORDER BY entryMs") suspend fun acceptedOn(ids: List<String>): List<TraversalEntity>
    @Query("DELETE FROM segment_stats WHERE origin IN ('local', 'moto')") suspend fun deleteLocalStats()
    @Query("DELETE FROM shortcuts") suspend fun deleteShortcuts()
}

@Database(
    entities = [FavoritePlace::class, RecentPlace::class, JourneyEntity::class, CandidateEntity::class, GpsFixEntity::class,
        TraversalEntity::class, SegmentStatEntity::class, SegmentMetaEntity::class, ShortcutEntity::class],
    version = 1, exportSchema = true,
)
abstract class CaroDb : RoomDatabase() {
    abstract fun places(): PlacesDao
    abstract fun journeys(): JourneyDao
    abstract fun learning(): LearningDao

    companion object {
        fun open(ctx: Context): CaroDb = Room.databaseBuilder(ctx, CaroDb::class.java, "caro.db").build()
    }
}
