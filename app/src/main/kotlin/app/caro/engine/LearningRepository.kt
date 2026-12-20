package app.caro.engine

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.caro.CaroApp
import app.caro.core.geo.LatLng
import app.caro.core.learn.Cell
import app.caro.core.learn.LearningPipeline
import app.caro.core.learn.LearningStore
import app.caro.core.learn.Layer5Consensus
import app.caro.core.learn.RecentObservation
import app.caro.core.learn.ShortcutDetector
import app.caro.core.nav.Fix
import app.caro.core.predict.Condition
import app.caro.core.predict.SegmentHistory
import app.caro.core.predict.SegmentPredictor
import app.caro.data.CaroDb
import app.caro.data.JourneyEntity
import app.caro.data.SettingsRepo
import app.caro.data.ShortcutEntity
import app.caro.data.TraversalEntity
import app.caro.net.OsrmClient
import app.caro.net.SupabaseClient
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

fun driverHash(driverId: String): String =
    MessageDigest.getInstance("SHA-256").digest("caro:$driverId".toByteArray()).joinToString("") { "%02x".format(it) }.take(32)

/** Runs finished trips through layers 2-5 after they end, then syncs summaries if sharing is on. */
class LearningRepository(
    private val db: CaroDb,
    private val settings: SettingsRepo,
    private val osrm: OsrmClient,
    private val supabase: SupabaseClient,
    private val routing: RoutingRepository,
) {
    suspend fun processPending(): Int {
        var done = 0
        for (j in db.journeys().pending()) {
            runCatching { process(j) }.onFailure {
                db.journeys().upsert(j.copy(note = "Learning will retry: ${it.message?.take(80)}"))
                throw it
            }
            done++
        }
        db.journeys().purgeOldFixes(System.currentTimeMillis() - 7 * 86_400_000L)
        return done
    }

    private suspend fun process(j: JourneyEntity) {
        val s = settings.current()
        val fixes = db.journeys().fixes(j.id).map { Fix(it.timeMs, LatLng(it.lat, it.lon), it.accuracyM.toDouble(), it.speedMps?.toDouble(), it.bearingDeg?.toDouble()) }
        if (fixes.size < 10) { db.journeys().upsert(j.copy(status = "PROCESSED", note = "Too short to learn from")); return }
        val actualS = (fixes.last().timeMs - fixes.first().timeMs) / 1000.0
        val matched = osrm.match(fixes)   // needs network; WorkManager retries when offline
        if (matched.isEmpty()) { db.journeys().upsert(j.copy(status = "PROCESSED", actualS = actualS, note = "Could not match GPS to roads")); return }

        // Rider trips learn into their own table rows ("moto") and stay on the phone: bikes filter through jams, so
        // their times would make cars' traffic look falsely fast.
        val moto = j.mode.startsWith(MOTO_PREFIX)
        val origin = if (moto) "moto" else "local"
        val time = routing.timeContext()
        val predictor = SegmentPredictor(time, driving = s.driving)
        val pipeline = LearningPipeline(predictor, time)
        val condition = runCatching { Condition.valueOf(j.weather ?: "") }.getOrDefault(Condition.NORMAL).takeIf { it != Condition.EXCEPTIONAL } ?: Condition.NORMAL
        var cal = s.calibration
        val rows = ArrayList<TraversalEntity>()
        var distance = 0.0
        for (m in matched) {
            distance += m.distanceM
            val ids = m.segments.map { it.id }
            val stats = ids.chunked(500).flatMap { db.learning().stats(it) }.filter { it.origin == origin }.groupBy { it.segmentId }
            val since = fixes.first().timeMs - 3_600_000L
            val recent = db.learning().recentOn(ids, since).filter { it.journeyId != j.id }
            val seen = ids.associateWith { db.learning().seenCount(it) > 0 }
            val store = object : LearningStore {
                override fun histories(segmentIds: Collection<String>) = segmentIds.associateWith { id -> SegmentHistory(id, stats[id].orEmpty().map { it.toBucket() }) }
                // Local "other journeys" are the same driver, so Layer 4 correctly treats them as non-independent.
                override fun recentObservations(segmentIds: Collection<String>, sinceMs: Long) =
                    recent.map { RecentObservation(it.segmentId, s.driverId, it.journeyId, it.entryMs, it.normalisedS / it.baseS.coerceAtLeast(1.0)) }
                override fun driverHasSeen(segmentId: String) = seen[segmentId] == true
            }
            val res = pipeline.process(m, fixes, j.id, s.driverId, cal, store) { condition }
            if (!moto) cal = res.calibration
            db.learning().upsertStats(res.statUpdates.map { it.toEntity(origin) })
            res.evidence.forEach { e ->
                val t = e.traversal; val k = time.keyOf(t.entryMs)
                rows += TraversalEntity(journeyId = j.id, segmentId = t.segmentId, roadName = t.segment.roadName, entryMs = t.entryMs, exitMs = t.exitMs,
                    observedS = t.observedS, movingS = t.movingS, stoppedS = t.stoppedS, normalisedS = e.normalisedS, baseS = t.segment.baseDurationS,
                    lengthM = t.segment.lengthM, quality = t.quality, condition = e.update.stat.condition.name, z = e.verdict.z,
                    plausibility = e.verdict.plausibility.name, independentDrivers = e.corroboration.independentDrivers,
                    corroborated = e.corroboration.corroborated, weight = e.update.weight, accepted = e.update.accepted,
                    dayKey = k.dayKey, bucket = k.bucket, modelVersion = Layer5Consensus.MODEL_VERSION, uploaded = moto)
            }
        }
        db.learning().insertTraversals(rows)
        if (!moto) {
            settings.setCalibration(cal)
            settings.setDriving(s.driving.update(fixes))   // learn acceleration / braking from this trip (cars only)
        }

        // Shortcut: the driver's own path beat (or matched) CARO's prediction for its suggested route.
        val main = matched.maxBy { it.distanceM }
        if (!moto && j.predictedS != null && j.selectedCandidate != null && !j.mode.endsWith("RECORD_ONLY")) {
            val planned = db.journeys().candidates(j.id).firstOrNull { it.selected }?.segmentIds?.split(',')?.toSet().orEmpty()
            val mine = matched.flatMap { m -> m.segments.map { it.id } }.toSet()
            val overlap = if (planned.isEmpty()) 1.0 else mine.count { it in planned }.toDouble() / planned.size
            if (actualS <= j.predictedS * 1.03 && overlap < 0.8 && distance > 1000) {
                val o = Cell.of(main.geometry.first()); val d = Cell.of(main.geometry.last())
                val vias = ShortcutDetector.viasOf(main).joinToString(";") { "%.6f,%.6f".format(java.util.Locale.US, it.lat, it.lon) }
                val existing = db.learning().shortcuts().firstOrNull { Cell(it.originX, it.originY).near(o) && Cell(it.destX, it.destY).near(d) }
                db.learning().upsertShortcut(ShortcutEntity(existing?.id ?: 0, o.x, o.y, d.x, d.y, vias, actualS, j.predictedS, (existing?.trips ?: 0) + 1, System.currentTimeMillis()))
            }
        }
        db.journeys().upsert(j.copy(status = "PROCESSED", actualS = actualS, distanceM = distance,
            note = "${rows.size} road segments learned" + if (rows.count { !it.accepted } > 0) ", ${rows.count { !it.accepted }} held back as unusual" else ""))
    }

    /**
     * Takes a trip out of learning (e.g. a test drive with a fake-location app): its road times, GPS points and record
     * go, this phone's learned times for those roads are rebuilt from the remaining trips, and its shared summaries are
     * removed from the server if the nightly job hasn't merged them yet. Returns a short message.
     */
    suspend fun forget(journeyId: String): String {
        val j = db.journeys().get(journeyId) ?: return "Trip not found"
        val moto = j.mode.startsWith(MOTO_PREFIX)
        val origin = if (moto) "moto" else "local"
        val rows = db.learning().traversalsOf(journeyId)
        val segments = rows.map { it.segmentId }.distinct()
        val wasShared = rows.any { it.uploaded } && !moto
        db.learning().deleteTraversalsOf(journeyId)
        db.journeys().deleteFixesOf(journeyId); db.journeys().deleteCandidatesOf(journeyId); db.journeys().deleteJourney(journeyId)
        val now = System.currentTimeMillis()
        for (chunk in segments.chunked(500)) {
            db.learning().deleteStatsOf(chunk, origin)
            val rest = db.learning().acceptedOn(chunk)
            val modes = rest.map { it.journeyId }.distinct().associateWith { db.journeys().get(it)?.mode.orEmpty() }
            val stats = LinkedHashMap<String, app.caro.core.predict.BucketStat>()
            for (t in rest) {
                if ((modes[t.journeyId]?.startsWith(MOTO_PREFIX) == true) != moto || t.normalisedS <= 0 || t.weight <= 0) continue
                val key = "${t.segmentId}|${t.dayKey}|${t.bucket}|${t.condition}"
                val cur = stats[key] ?: app.caro.core.predict.BucketStat(t.segmentId, t.dayKey, t.bucket,
                    runCatching { Condition.valueOf(t.condition) }.getOrDefault(Condition.NORMAL))
                stats[key] = cur.add(t.normalisedS, t.weight, minOf(t.entryMs, now), newDriver = cur.journeys == 0)
            }
            db.learning().upsertStats(stats.values.map { it.toEntity(origin) })
        }
        var msg = "Trip removed from learning (${segments.size} road pieces re-learned from your other trips)"
        if (wasShared) {
            val s = settings.current()
            val removed = runCatching { supabase.forget(driverHash(s.driverId), journeyId.hashCode().toString(16)) }
            msg += when {
                removed.isFailure -> ". Couldn't reach the shared database to remove its summaries: try again with internet"
                removed.getOrDefault(0) > 0 -> ", and its ${removed.getOrDefault(0)} shared summaries were deleted"
                else -> ". Its shared summaries were already merged last night (one trip among many, it fades out over time)"
            }
        }
        return msg
    }

    suspend fun sync(): Int {
        val s = settings.current()
        if (!s.shareAnonymous || !supabase.configured || !s.consentGiven) return 0
        val hash = driverHash(s.driverId)
        var sent = 0
        var dropped = 0
        var lastError: String? = null
        // The server only accepts summaries from the last 14 days; older ones are marked done without sending.
        val oldest = System.currentTimeMillis() - 13 * 86_400_000L

        /** Sends a batch; when the server refuses it, splits it so one bad row can't block the rest forever. */
        suspend fun send(rows: List<TraversalEntity>) {
            if (rows.isEmpty()) return
            try {
                supabase.upload(hash, rows)
                db.learning().markUploaded(rows.map { it.id }); sent += rows.size
            } catch (e: app.caro.net.HttpException) {
                lastError = e.message
                if (e.code !in 400..499) throw e           // server or network trouble: try again later
                if (rows.size == 1) { db.learning().markUploaded(rows.map { it.id }); dropped++; return }
                send(rows.subList(0, rows.size / 2)); send(rows.subList(rows.size / 2, rows.size))
            }
        }

        try {
            while (true) {
                val batch = db.learning().unuploaded()
                if (batch.isEmpty()) break
                val (stale, fresh) = batch.partition { it.entryMs < oldest }
                if (stale.isNotEmpty()) { db.learning().markUploaded(stale.map { it.id }); dropped += stale.size }
                send(fresh.filter { it.observedS > 0 && it.normalisedS > 0 && it.lengthM > 0 })
                fresh.filterNot { it.observedS > 0 && it.normalisedS > 0 && it.lengthM > 0 }.takeIf { it.isNotEmpty() }?.let {
                    db.learning().markUploaded(it.map { r -> r.id }); dropped += it.size
                }
                if (batch.size < 500) break
            }
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            CrashLog.note("sync failed: ${lastError?.take(120)}")
        }
        val time = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("d MMM, h:mm a", java.util.Locale.ENGLISH))
        if (sent > 0 || dropped > 0 || lastError != null)
            settings.setSyncStatus(buildString {
                append("Last upload $time: $sent road summaries sent")
                if (dropped > 0) append(", $dropped skipped")
                if (lastError != null && sent == 0) append(". Problem: ${lastError!!.take(90)}")
            })
        return sent
    }
}

class LearnWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val c = (applicationContext as CaroApp).container
        // Upload whatever is ready even when one trip can't be processed yet (e.g. map matching offline).
        val processed = runCatching { c.learning.processPending() }
        runCatching { c.learning.sync() }
        return if (processed.isSuccess) Result.success() else if (runAttemptCount < 8) Result.retry() else Result.failure()
    }

    companion object {
        fun enqueue(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<LearnWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("caro-learn", ExistingWorkPolicy.APPEND_OR_REPLACE, req)
        }
    }
}
