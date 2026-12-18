package app.caro.location

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import app.caro.CaroApp
import app.caro.MainActivity
import app.caro.R
import app.caro.core.nav.Fix
import app.caro.engine.CrashLog
import app.caro.net.Telegram
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Emergency location sharing. Sends where you are right away, then keeps sharing your live location
 * for the set minutes:
 *  - Telegram (bot): fully automatic, a live location that moves on the map in the chat, updated every interval;
 *  - WhatsApp: opens the chat with the message and a map link ready (WhatsApp lets no app send by itself);
 *    the notification has "Send update to WhatsApp" for a fresh link.
 * Runs as a foreground service so it keeps going with the screen off or CARO in the background.
 */
class EmergencyService : LifecycleService() {
    private lateinit var source: LocationSource
    private var job: Job? = null
    @Volatile private var last: Fix? = null
    @Volatile private var sos: app.caro.data.SosSettings? = null

    override fun onCreate() { super.onCreate(); source = LocationSource(this) }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> { finishSharing("Emergency sharing stopped"); return START_NOT_STICKY }
        }
        if (job?.isActive == true) return START_STICKY
        ServiceCompat.startForeground(this, NOTIF_ID, notification("Sharing your location…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        val container = (application as CaroApp).container
        source.start(GpsMode.NAVIGATING) { last = it }
        container.navigation.ui.value.lastFix?.let { if (last == null) last = it }
        job = lifecycleScope.launch {
            val sos = container.settings.current().sos
            active.value = true
            CrashLog.note("emergency sharing started")
            // Wait up to 15 s for a first good fix (the last known one is used if nothing better arrives).
            var waited = 0
            while ((last == null || (last!!.accuracyM > 50 && waited < 15)) && waited < 30) { delay(1000); waited++ }
            val first = last
            if (first == null) { finishSharing("No GPS signal: couldn't share your location"); return@launch }
            val tg = sos.telegramToken.takeIf { sos.telegramReady }?.let { Telegram(it) }
            var liveId: Long? = null
            if (tg != null) runCatching {
                tg.sendText(sos.telegramChatId, "${sos.message}\n${mapLink(first)}\n(Live location for ${sos.minutes} min follows.)")
                liveId = tg.sendLiveLocation(sos.telegramChatId, first.position.lat, first.position.lon, sos.minutes * 60, first.accuracyM)
            }.onFailure { status.value = "Telegram failed: ${it.message?.take(60)}" }
            this@EmergencyService.sos = sos
            val endAt = System.currentTimeMillis() + sos.minutes * 60_000L
            while (System.currentTimeMillis() < endAt) {
                val left = ((endAt - System.currentTimeMillis()) / 60_000).toInt() + 1
                status.value = "Sharing live location · $left min left" + (if (tg != null && liveId == null) " (Telegram not reached yet)" else "")
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(status.value))
                delay(sos.everySeconds.coerceIn(15, 600) * 1000L)
                val f = last ?: continue
                if (tg != null) runCatching {
                    val id = liveId ?: tg.sendLiveLocation(sos.telegramChatId, f.position.lat, f.position.lon, ((endAt - System.currentTimeMillis()) / 1000).toInt(), f.accuracyM)
                    liveId = id
                    if (id != null) tg.updateLiveLocation(sos.telegramChatId, id, f.position.lat, f.position.lon, f.accuracyM)
                }
            }
            liveId?.let { id -> tg?.stopLiveLocation(sos.telegramChatId, id) }
            finishSharing("Emergency sharing finished")
        }
        return START_STICKY
    }

    private fun finishSharing(msg: String) {
        job?.cancel(); job = null
        source.stop(); active.value = false; status.value = msg
        CrashLog.note("emergency sharing ended")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { source.stop(); active.value = false; super.onDestroy() }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Emergency location", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 11, Intent(this, EmergencyService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_nav_notification).setContentTitle("CARO emergency").setContentText(text)
            .setOngoing(true).setContentIntent(open).setOnlyAlertOnce(true)
            .addAction(0, "Stop sharing", stop)
        // WhatsApp can't be sent to automatically: this button opens the chat with the newest location ready to send.
        val s = sos; val f = last
        if (s != null && f != null && s.whatsappReady) {
            val wa = PendingIntent.getActivity(this, 12, whatsAppIntent(f, s), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(0, "Send update to WhatsApp", wa)
        }
        return b.build()
    }

    companion object {
        private const val CHANNEL = "caro_sos"
        private const val NOTIF_ID = 77
        const val ACTION_STOP = "app.caro.SOS_STOP"
        val active = MutableStateFlow(false)
        val status = MutableStateFlow("")

        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, EmergencyService::class.java))
        fun stop(ctx: Context) { ctx.startService(Intent(ctx, EmergencyService::class.java).setAction(ACTION_STOP)) }

        fun mapLink(f: Fix) = "https://maps.google.com/?q=${"%.6f".format(java.util.Locale.US, f.position.lat)},${"%.6f".format(java.util.Locale.US, f.position.lon)}"

        fun whatsAppIntent(f: Fix, s: app.caro.data.SosSettings): Intent {
            val number = s.whatsapp.filter { it.isDigit() }
            val text = "${s.message}\n${mapLink(f)}\n(${java.time.LocalTime.now().withNano(0)}, accuracy ${f.accuracyM.toInt()} m)"
            return Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$number?text=${Uri.encode(text)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        /** Opens WhatsApp with the message ready (call from the screen: Android blocks this from the background). */
        fun openWhatsApp(ctx: Context, f: Fix, s: app.caro.data.SosSettings) {
            if (s.whatsappReady) runCatching { ctx.startActivity(whatsAppIntent(f, s)) }
        }
    }
}
