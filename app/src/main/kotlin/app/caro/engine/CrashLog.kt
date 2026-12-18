package app.caro.engine

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** One crash, as saved on the phone and sent to Supabase (table crash_reports). No locations, ever. */
@Serializable
data class CrashReport(
    val appVersion: String, val build: Int, val commit: String, val happenedAt: String,
    val device: String, val android: String, val api: Int,
    val ramTotalMb: Long, val ramFreeMb: Long, val lowMemory: Boolean, val heapUsedMb: Long, val heapMaxMb: Long,
    val thread: String, val exception: String, val message: String?, val stack: String,
    val online: String, val screen: String, val state: String, val breadcrumbs: List<String>,
)

/**
 * Saves the reason for a crash on the phone, with the last ~60 things the app did (breadcrumbs) and the
 * app's state, so a crash on the road can be traced exactly. On the next start CARO sends it to Supabase
 * (if set up) and offers to share it. A nightly GitHub job decodes it into a GitHub issue.
 */
object CrashLog {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private fun file(ctx: Context) = File(ctx.filesDir, "last-crash.json")
    private val crumbs = ArrayDeque<String>()
    private val t0 = System.currentTimeMillis()
    @Volatile var screen: String = "start"
    /** Filled in by the app: drive mode, route size, settings that matter. */
    @Volatile var stateProvider: () -> String = { "" }

    /** Records an event (never a location). Cheap; keeps the last 60. */
    fun note(event: String) {
        val line = "+${(System.currentTimeMillis() - t0) / 1000}s ${Thread.currentThread().name.take(12)}: ${event.take(160)}"
        synchronized(crumbs) { crumbs.addLast(line); while (crumbs.size > 60) crumbs.removeFirst() }
    }

    fun install(ctx: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { file(ctx).writeText(json.encodeToString(CrashReport.serializer(), build(ctx, t, e))) }
            previous?.uncaughtException(t, e)
        }
        note("app started")
    }

    /** For errors CARO caught and survived: kept as breadcrumbs so the next crash report shows them. */
    fun caught(where: String, e: Throwable) = note("caught in $where: ${e::class.java.simpleName}: ${e.message?.take(80)} @ ${e.stackTrace.firstOrNull()}")

    private fun build(ctx: Context, t: Thread, e: Throwable): CrashReport {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val rt = Runtime.getRuntime()
        val online = runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            when { caps == null -> "offline"; caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"; caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"; else -> "other" }
        }.getOrDefault("?")
        val root = generateSequence(e) { it.cause }.last()
        return CrashReport(
            app.caro.BuildConfig.VERSION_NAME, app.caro.BuildConfig.VERSION_CODE, app.caro.BuildConfig.GIT_SHA, java.time.ZonedDateTime.now().toString(),
            "${Build.MANUFACTURER} ${Build.MODEL}", Build.VERSION.RELEASE, Build.VERSION.SDK_INT,
            mi.totalMem / 1_048_576, mi.availMem / 1_048_576, mi.lowMemory, (rt.totalMemory() - rt.freeMemory()) / 1_048_576, rt.maxMemory() / 1_048_576,
            t.name, root::class.java.name, root.message?.take(300), e.stackTraceToString().take(16_000),
            online, screen, runCatching { stateProvider() }.getOrDefault("?").take(600), synchronized(crumbs) { crumbs.toList() },
        )
    }

    fun take(ctx: Context): CrashReport? = file(ctx).takeIf { it.exists() }?.let { f ->
        runCatching { json.decodeFromString(CrashReport.serializer(), f.readText()) }.getOrNull().also { f.delete() }
    }.also { File(ctx.filesDir, "last-crash.txt").delete() }

    private fun retryFile(ctx: Context) = File(ctx.filesDir, "crash-unsent.json")
    fun keepForRetry(ctx: Context, r: CrashReport) { runCatching { retryFile(ctx).writeText(json.encodeToString(CrashReport.serializer(), r)) } }
    fun takeUnsent(ctx: Context): CrashReport? = retryFile(ctx).takeIf { it.exists() }?.let { f ->
        runCatching { json.decodeFromString(CrashReport.serializer(), f.readText()) }.getOrNull().also { f.delete() } }

    fun text(r: CrashReport) = buildString {
        appendLine("CARO ${r.appVersion} (build ${r.build}, ${r.commit}) crash at ${r.happenedAt}")
        appendLine("Phone: ${r.device}, Android ${r.android} (API ${r.api})")
        appendLine("RAM: ${r.ramTotalMb} MB total, ${r.ramFreeMb} MB free, low=${r.lowMemory}; app heap ${r.heapUsedMb}/${r.heapMaxMb} MB")
        appendLine("Thread: ${r.thread} · network: ${r.online} · screen: ${r.screen}")
        appendLine("State: ${r.state}")
        appendLine(); appendLine(r.stack)
        appendLine("Last events:"); r.breadcrumbs.forEach { appendLine(it) }
    }
}
