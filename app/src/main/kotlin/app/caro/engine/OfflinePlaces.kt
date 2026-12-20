package app.caro.engine

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.caro.CaroApp
import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import app.caro.core.search.MalaysianQuery
import app.caro.net.Http
import app.caro.net.PlaceResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * Optional offline place search built monthly from Overture Maps Places (open data: Meta, Microsoft,
 * OpenStreetMap and others). The file (~35 MB download, ~75 MB on the phone) is published on the
 * CARO GitHub Releases page by .github/workflows/places.yml; each update replaces the old file.
 */
class OfflinePlaces(private val ctx: Context) {
    data class Status(val installed: Boolean, val release: String?, val count: Long, val bytes: Long, val busy: Boolean, val message: String?)

    private val dir = File(ctx.filesDir, "places")
    private val dbFile = File(dir, "places-my.db")
    private val metaFile = File(dir, "places-my.json")
    @Volatile private var db: SQLiteDatabase? = null
    private val _status = MutableStateFlow(readStatus(null, false))
    val status = _status.asStateFlow()

    private fun readStatus(msg: String?, busy: Boolean): Status {
        val meta = runCatching { Http.json.parseToJsonElement(metaFile.readText()).jsonObject }.getOrNull()
        return Status(dbFile.exists(), meta?.get("release")?.jsonPrimitive?.content, meta?.get("count")?.jsonPrimitive?.longOrNull ?: 0,
            if (dbFile.exists()) dbFile.length() else 0, busy, msg)
    }

    private fun open(): SQLiteDatabase? {
        db?.let { return it }
        if (!dbFile.exists()) return null
        return runCatching { SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS) }
            .getOrNull()?.also { db = it }
    }

    private fun close() { runCatching { db?.close() }; db = null }

    /** Words of the (short-form-expanded) query as FTS prefix terms: "smk malim" -> sekolah* menengah* kebangsaan* malim* */
    private fun matchExpr(query: String): String? {
        val expanded = MalaysianQuery.variants(query).getOrNull(1) ?: query
        val words = expanded.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 1 }.take(8)
        if (words.isEmpty()) return null
        return words.joinToString(" ") { "$it*" }
    }

    suspend fun search(query: String, near: LatLng?, limit: Int = 12): List<PlaceResult> = withContext(Dispatchers.IO) {
        val d = open() ?: return@withContext emptyList()
        val expr = matchExpr(query) ?: return@withContext emptyList()
        val out = ArrayList<PlaceResult>()
        runCatching {
            d.rawQuery("SELECT p.name, c.name, p.addr, p.lat, p.lon FROM places p LEFT JOIN cats c ON c.id = p.cat " +
                "WHERE p.id IN (SELECT docid FROM places_fts WHERE places_fts MATCH ? LIMIT 400)", arrayOf(expr)).use { cur ->
                while (cur.moveToNext()) {
                    val pos = LatLng(cur.getDouble(3), cur.getDouble(4))
                    out += PlaceResult(cur.getString(0), cur.getString(2).orEmpty(), pos, cur.getString(1).orEmpty(),
                        near?.let { Geo.distanceM(it, pos) })
                }
            }
        }
        MalaysianQuery.rank(query, out, { it.name }, { it.distanceM }, { 0 }, { it.address }).take(limit)
    }

    fun delete() { close(); dir.deleteRecursively(); _status.value = readStatus("Removed", false) }

    /** Downloads the newest file if it differs from the installed one. Safe: the old file stays until the new one is complete. */
    suspend fun update(force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        dir.mkdirs()
        _status.value = readStatus("Checking for an update…", true)
        try {
            val remoteMeta = Http.get("$BASE/places-my.json")
            val remoteRelease = Http.json.parseToJsonElement(remoteMeta).jsonObject["release"]?.jsonPrimitive?.content
            if (!force && dbFile.exists() && remoteRelease != null && remoteRelease == _status.value.release) {
                _status.value = readStatus("Up to date", false); return@withContext true
            }
            _status.value = readStatus("Downloading place data…", true)
            val tmp = File(dir, "download.db")
            Http.client.newBuilder().readTimeout(120, TimeUnit.SECONDS).build()
                .newCall(Request.Builder().url("$BASE/places-my.db.gz").build()).execute().use { r ->
                    if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}")
                    GZIPInputStream(r.body!!.byteStream(), 64 * 1024).use { input -> tmp.outputStream().use { input.copyTo(it, 64 * 1024) } }
                }
            // Check the new file really works before swapping it in.
            SQLiteDatabase.openDatabase(tmp.path, null, SQLiteDatabase.OPEN_READONLY).use { t ->
                t.rawQuery("SELECT count(*) FROM places", null).use { it.moveToFirst(); require(it.getLong(0) > 1000) }
            }
            close()
            if (!tmp.renameTo(dbFile)) { dbFile.delete(); tmp.renameTo(dbFile) }
            metaFile.writeText(remoteMeta)
            _status.value = readStatus("Updated", false)
            true
        } catch (e: Exception) {
            File(dir, "download.db").delete()
            _status.value = readStatus("Update failed: ${e.message?.take(60)}", false)
            false
        }
    }

    companion object {
        const val BASE = "https://github.com/sivaramanrajamanickam/caro-data/releases/download/places-latest"
    }
}

class PlacesWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val c = (applicationContext as CaroApp).container
        if (!c.settings.current().placesEnabled) return Result.success()
        return if (c.places.update(inputData.getBoolean("force", false))) Result.success() else if (runAttemptCount < 4) Result.retry() else Result.failure()
    }

    companion object {
        private fun constraints(wifiOnly: Boolean) = Constraints.Builder()
            .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).setRequiresStorageNotLow(true).build()

        /** Now (when the network allows) + a monthly check. */
        fun schedule(ctx: Context, wifiOnly: Boolean, monthsBetween: Int) {
            val wm = WorkManager.getInstance(ctx)
            wm.enqueueUniqueWork("caro-places-now", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<PlacesWorker>().setConstraints(constraints(wifiOnly))
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES).build())
            if (monthsBetween > 0) wm.enqueueUniquePeriodicWork("caro-places-monthly", ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<PlacesWorker>(30L * monthsBetween, TimeUnit.DAYS).setConstraints(constraints(wifiOnly)).build())
            else wm.cancelUniqueWork("caro-places-monthly")
        }

        fun cancel(ctx: Context) {
            WorkManager.getInstance(ctx).cancelUniqueWork("caro-places-now"); WorkManager.getInstance(ctx).cancelUniqueWork("caro-places-monthly")
        }
    }
}
