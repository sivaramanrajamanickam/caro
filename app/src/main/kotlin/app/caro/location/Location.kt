package app.caro.location

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import app.caro.CaroApp
import app.caro.MainActivity
import app.caro.R
import app.caro.core.geo.LatLng
import app.caro.core.nav.Fix
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

fun Location.toFix() = Fix(time, LatLng(latitude, longitude), if (hasAccuracy()) accuracy.toDouble() else 30.0,
    if (hasSpeed()) speed.toDouble() else null, if (hasBearing()) bearing.toDouble() else null,
    if (hasAltitude() && (!hasVerticalAccuracy() || verticalAccuracyMeters < 12f)) altitude else null,
    mock = if (android.os.Build.VERSION.SDK_INT >= 31) isMock else @Suppress("DEPRECATION") isFromMockProvider)

enum class GpsMode(val intervalMs: Long, val highAccuracy: Boolean) {
    NAVIGATING(1_000, true),     // every second while guiding
    RECORDING(2_000, true),      // record-only drives
    STATIONARY(10_000, false),   // parked or stuck for a while: save battery
    BROWSING(5_000, false),      // just looking at the map
}

/** Fused location (Google Play services) with a plain GPS fallback for phones without it. */
class LocationSource(private val ctx: Context) {
    private val fused = if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(ctx) == ConnectionResult.SUCCESS)
        LocationServices.getFusedLocationProviderClient(ctx) else null
    private var callback: LocationCallback? = null
    private var listener: LocationListener? = null
    var mode: GpsMode? = null; private set

    @SuppressLint("MissingPermission")
    fun start(mode: GpsMode, onFix: (Fix) -> Unit) {
        if (this.mode == mode) return
        stop(); this.mode = mode
        if (fused != null) {
            val req = LocationRequest.Builder(if (mode.highAccuracy) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY, mode.intervalMs)
                .setMinUpdateIntervalMillis(mode.intervalMs / 2).setWaitForAccurateLocation(false).build()
            val cb = object : LocationCallback() {
                override fun onLocationResult(r: LocationResult) { r.locations.forEach { onFix(it.toFix()) } }
            }
            callback = cb
            fused.requestLocationUpdates(req, cb, Looper.getMainLooper())
        } else {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val l = LocationListener { onFix(it.toFix()) }
            listener = l
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, mode.intervalMs, 0f, l, Looper.getMainLooper())
        }
    }

    fun stop() {
        callback?.let { fused?.removeLocationUpdates(it) }; callback = null
        listener?.let { (ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(it) }; listener = null
        mode = null
    }

    @SuppressLint("MissingPermission")
    fun lastKnown(onFix: (Fix) -> Unit) {
        fused?.lastLocation?.addOnSuccessListener { it?.let { l -> onFix(l.toFix()) } }
    }
}

/**
 * Foreground service that keeps GPS running while navigating or recording, even with the screen off.
 * It only runs while a drive is active and shows a persistent notification with a Stop action.
 */
class TrackingService : LifecycleService() {
    private lateinit var source: LocationSource
    private var stationarySinceMs = 0L

    override fun onCreate() {
        super.onCreate()
        source = LocationSource(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val controller = (application as CaroApp).container.navigation
        if (intent?.action == ACTION_STOP) { controller.stopFromNotification(); stopSelf(); return START_NOT_STICKY }
        val recording = intent?.getBooleanExtra(EXTRA_RECORD_ONLY, false) ?: false
        ServiceCompat.startForeground(this, NOTIF_ID, notification(if (recording) "Recording your drive" else "Navigating"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        val base = if (recording) GpsMode.RECORDING else GpsMode.NAVIGATING
        val handler: (Fix) -> Unit = { fix ->
            controller.onFix(fix)
            // Adaptive sampling: after 2 minutes without moving, slow GPS right down; speed up on movement.
            val moving = (fix.speedMps ?: 0.0) > 1.5
            if (moving) stationarySinceMs = 0L else if (stationarySinceMs == 0L) stationarySinceMs = fix.timeMs
            val want = if (!moving && stationarySinceMs != 0L && fix.timeMs - stationarySinceMs > 120_000) GpsMode.STATIONARY else base
            if (source.mode != want) restart(want)
        }
        currentHandler = handler
        source.start(base, handler)
        return START_STICKY
    }

    private var currentHandler: ((Fix) -> Unit)? = null
    private fun restart(mode: GpsMode) { currentHandler?.let { source.start(mode, it) } }

    override fun onDestroy() { source.stop(); super.onDestroy() }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Active drive", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, TrackingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_nav_notification).setContentTitle("CARO").setContentText(text)
            .setOngoing(true).setContentIntent(open).addAction(0, "Stop", stop).build()
    }

    companion object {
        private const val CHANNEL = "caro_drive"
        private const val NOTIF_ID = 42
        const val ACTION_STOP = "app.caro.STOP"
        const val EXTRA_RECORD_ONLY = "record_only"

        fun start(ctx: Context, recordOnly: Boolean) =
            ContextCompat.startForegroundService(ctx, Intent(ctx, TrackingService::class.java).putExtra(EXTRA_RECORD_ONLY, recordOnly))

        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, TrackingService::class.java))
    }
}
