package app.caro.engine

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.caro.CaroApp
import app.caro.core.geo.LatLng
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.TimeUnit

@Serializable
data class TripStop(val name: String, val address: String, val lat: Double, val lon: Double)

/**
 * A planned trip, saved to start later: its stops, the stop-order choices and (optionally) when to leave.
 * [fromLat]/[fromLon]: where you were when you planned it, used to estimate the drive time for the reminder.
 */
@Serializable
data class TripPlan(
    val id: Long,
    val name: String,
    val stops: List<TripStop>,
    val keepOrder: Boolean = true,
    val lastIsFinal: Boolean = true,
    val leaveAtMs: Long? = null,
    val fromLat: Double? = null,
    val fromLon: Double? = null,
)

/** Saved trips, kept only on this phone (a small JSON file), plus the "time to leave" reminder. */
class TripPlans(ctx: Context) {
    private val app = ctx.applicationContext
    private val file = File(app.filesDir, "trip_plans.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val _all = MutableStateFlow(load())
    val all: StateFlow<List<TripPlan>> = _all

    private fun load(): List<TripPlan> = runCatching { json.decodeFromString(ListSerializer(TripPlan.serializer()), file.readText()) }.getOrDefault(emptyList())
    private fun save(list: List<TripPlan>) {
        _all.value = list.sortedWith(compareBy<TripPlan> { it.leaveAtMs ?: Long.MAX_VALUE }.thenBy { it.name })
        runCatching { file.writeText(json.encodeToString(ListSerializer(TripPlan.serializer()), _all.value)) }
    }

    fun get(id: Long) = _all.value.firstOrNull { it.id == id }

    fun put(t: TripPlan) {
        save(_all.value.filterNot { it.id == t.id } + t)
        schedule(t)
    }

    fun delete(id: Long) {
        save(_all.value.filterNot { it.id == id })
        WorkManager.getInstance(app).cancelUniqueWork("trip-$id")
    }

    /** Reminder 15 minutes before the leaving time (checks the drive time with traffic then). */
    private fun schedule(t: TripPlan) {
        val wm = WorkManager.getInstance(app)
        val at = t.leaveAtMs
        if (at == null || at < System.currentTimeMillis()) { wm.cancelUniqueWork("trip-${t.id}"); return }
        val delay = (at - 15 * 60_000L - System.currentTimeMillis()).coerceAtLeast(0L)
        wm.enqueueUniqueWork("trip-${t.id}", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<TripReminderWorker>().setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setInputData(workDataOf("id" to t.id)).build())
    }

    companion object {
        const val CHANNEL = "trip-reminders"
        const val EXTRA_TRIP = "app.caro.TRIP_ID"
    }
}

/** "Time to leave" notification. Tapping it opens CARO with the trip planned from where you are, ready to Start. */
class TripReminderWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val c = (applicationContext as CaroApp).container
        val t = c.trips.get(inputData.getLong("id", -1)) ?: return Result.success()
        val leave = t.leaveAtMs ?: return Result.success()
        // Drive time at the leaving time, from where the trip was planned (a rough guide; the real plan uses your GPS).
        val mins = runCatching {
            val from = LatLng(t.fromLat ?: return@runCatching null, t.fromLon ?: return@runCatching null)
            val first = t.stops.firstOrNull() ?: return@runCatching null
            val s = c.settings.current()
            c.routing.plan(from, LatLng(first.lat, first.lon), leave, s.mode, s.prefs, null, s.calibration.ratio, 2)
                .ranked.firstOrNull()?.evaluation?.predictedS?.let { (it / 60).toInt() }
        }.getOrNull()
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(TripPlans.CHANNEL, "Trip reminders", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(applicationContext, t.id.toInt(),
            Intent(applicationContext, app.caro.MainActivity::class.java).putExtra(TripPlans.EXTRA_TRIP, t.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val clock = java.text.SimpleDateFormat("h:mm a", java.util.Locale.ENGLISH).format(java.util.Date(leave))
        val text = "Leave at $clock" + (mins?.let { " · about $it min to ${t.stops.first().name}" } ?: "") +
            (if (t.stops.size > 1) " · ${t.stops.size} stops" else "") + ". Tap to start."
        runCatching {
            nm.notify(7000 + (t.id % 1000).toInt(), NotificationCompat.Builder(applicationContext, TripPlans.CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_directions).setContentTitle("Trip: ${t.name}").setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(open).setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH).build())
        }
        return Result.success()
    }
}
