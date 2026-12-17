package app.caro.engine

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File

/**
 * Saves the reason for a crash on the phone (nothing is sent anywhere). On the next start CARO
 * offers to share it, so problems seen on the road can be fixed precisely.
 */
object CrashLog {
    private fun file(ctx: Context) = File(ctx.filesDir, "last-crash.txt")

    fun install(ctx: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
                val rt = Runtime.getRuntime()
                file(ctx).writeText(buildString {
                    appendLine("CARO ${app.caro.BuildConfig.VERSION_NAME} crash at ${java.time.ZonedDateTime.now()}")
                    appendLine("Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                    appendLine("RAM: ${mi.totalMem / 1_048_576} MB total, ${mi.availMem / 1_048_576} MB free, low=${mi.lowMemory}; " +
                        "app heap ${(rt.totalMemory() - rt.freeMemory()) / 1_048_576}/${rt.maxMemory() / 1_048_576} MB")
                    appendLine("Thread: ${t.name}")
                    appendLine(); append(e.stackTraceToString().take(12_000))
                })
            }
            previous?.uncaughtException(t, e)
        }
    }

    fun take(ctx: Context): String? = file(ctx).takeIf { it.exists() }?.let { f -> f.readText().also { f.delete() } }
}
