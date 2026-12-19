package app.caro

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AltRoute
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.School
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.caro.engine.DriveMode
import app.caro.ui.Brand
import app.caro.ui.BrandDark
import app.caro.ui.CaroTheme
import app.caro.ui.HistoryScreen
import app.caro.ui.HomeScreen
import app.caro.ui.MainViewModel
import app.caro.ui.Screen
import app.caro.ui.SearchScreen
import app.caro.ui.SettingsScreen

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    companion object {
        /** True while CARO is shown as a small floating window. */
        val inPip = kotlinx.coroutines.flow.MutableStateFlow(false)
    }

    private fun pipParams(auto: Boolean): android.app.PictureInPictureParams? {
        if (android.os.Build.VERSION.SDK_INT < 26) return null
        val b = android.app.PictureInPictureParams.Builder().setAspectRatio(android.util.Rational(3, 4))
        if (android.os.Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(auto).setSeamlessResizeEnabled(false)
        return b.build()
    }

    private fun pipAllowed() = vm.drive.value.mode != DriveMode.IDLE && vm.settings.value?.pipAuto != false &&
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    /** Enter the floating window now (button in the drive screen). */
    fun enterPip() {
        if (android.os.Build.VERSION.SDK_INT >= 26 && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE))
            runCatching { enterPictureInPictureMode(pipParams(pipAllowed())!!) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android 12+ enters automatically (setAutoEnterEnabled); older versions need this.
        if (android.os.Build.VERSION.SDK_INT in 26..30 && pipAllowed()) runCatching { enterPictureInPictureMode(pipParams(false)!!) }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip.value = isInPictureInPictureMode
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent); setIntent(intent); handleIntent(intent)
    }

    private fun handleIntent(i: android.content.Intent?) {
        // "Time to leave" reminder tapped: open that saved trip, planned from here.
        i?.getLongExtra(app.caro.engine.TripPlans.EXTRA_TRIP, -1L)?.takeIf { it > 0 }?.let { id -> vm.openTrip(id); i.removeExtra(app.caro.engine.TripPlans.EXTRA_TRIP) }
        val text = when (i?.action) {
            android.content.Intent.ACTION_SEND -> listOfNotNull(i.getStringExtra(android.content.Intent.EXTRA_SUBJECT), i.getStringExtra(android.content.Intent.EXTRA_TEXT)).joinToString("\n")
            android.content.Intent.ACTION_VIEW -> i.dataString
            else -> null
        }
        if (!text.isNullOrBlank()) { vm.handleShared(text); i?.action = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIntent(intent)
        // Screen rotation setting + keep auto-PiP in step with driving (Android 12+).
        lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(vm.settings, vm.drive) { st, d -> st to d.mode }.collect { (st, mode) ->
                requestedOrientation = when (st?.orientation) {
                    "portrait" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    "landscape" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER   // follows the phone's auto-rotate / lock
                }
                if (android.os.Build.VERSION.SDK_INT >= 31 && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE))
                    runCatching { setPictureInPictureParams(pipParams(mode != DriveMode.IDLE && st?.pipAuto != false)!!) }
            }
        }
        setContent { val st by vm.settings.collectAsState(); CaroTheme(st?.theme ?: "auto") { Root(vm) } }
    }

    override fun onStart() {
        super.onStart()
        if (hasLocation() && vm.drive.value.mode == DriveMode.IDLE) vm.startBrowsingLocation()
    }

    override fun onStop() {
        super.onStop()
        vm.stopBrowsingLocation()   // the foreground service keeps GPS during a drive
    }

    fun hasLocation() = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
}

@Composable
private fun Root(vm: MainViewModel) {
    val settings by vm.settings.collectAsState()
    val screen by vm.screen.collectAsState()
    val drive by vm.drive.collectAsState()
    val toast by vm.toast.collectAsState()
    val favorites by vm.favorites.collectAsState()
    val recents by vm.recents.collectAsState()
    val ctx = LocalContext.current
    val activity = ctx as MainActivity
    var granted by remember { mutableStateOf(activity.hasLocation()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        granted = r[Manifest.permission.ACCESS_FINE_LOCATION] == true
        if (granted) vm.startBrowsingLocation()
    }
    LaunchedEffect(toast) { toast?.let { Toast.makeText(ctx, it, Toast.LENGTH_LONG).show(); vm.toast(null) } }
    // Keep the screen on while driving.
    DisposableEffect(drive.mode) {
        if (drive.mode != DriveMode.IDLE) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { }
    }

    val s = settings ?: return
    if (!s.consentGiven || !granted) {
        Welcome(consented = s.consentGiven, onContinue = {
            vm.setConsent(true)
            launcher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.POST_NOTIFICATIONS))
        })
        return
    }

    // If CARO crashed last time: the report goes to the shared database (decoded into a GitHub issue each night)
    // and can also be shared by hand.
    var crash by remember { mutableStateOf(app.caro.engine.CrashLog.take(ctx)?.let { r -> vm.sendCrashReport(r); app.caro.engine.CrashLog.text(r) }) }
    LaunchedEffect(screen) { app.caro.engine.CrashLog.screen = screen.name; app.caro.engine.CrashLog.note("screen ${screen.name}") }
    crash?.let { text ->
        androidx.compose.material3.AlertDialog(onDismissRequest = { crash = null },
            title = { Text("CARO closed unexpectedly last time") },
            text = { Text("Sorry about that. The technical report (no location data) has been sent so it can be fixed. You can also share it.\n\n" + text.lineSequence().take(10).joinToString("\n"),
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall) },
            confirmButton = { androidx.compose.material3.TextButton(onClick = {
                ctx.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(android.content.Intent.EXTRA_SUBJECT, "CARO crash report").putExtra(android.content.Intent.EXTRA_TEXT, text), "Share crash report"))
                crash = null
            }) { Text("Share report") } },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { crash = null }) { Text("Close") } })
    }

    BackHandler(enabled = screen != Screen.HOME) { vm.go(Screen.HOME) }
    when (screen) {
        Screen.HOME -> HomeScreen(vm)
        Screen.SEARCH -> SearchScreen(vm, favorites, recents, onBack = { vm.go(Screen.HOME) }, onPickOnMap = { vm.go(Screen.HOME); vm.toast("Long-press on the map to choose a place") })
        Screen.HISTORY -> HistoryScreen(vm) { vm.go(Screen.HOME) }
        Screen.SETTINGS -> SettingsScreen(vm) { vm.go(Screen.HOME) }
    }
}

@Composable
private fun Welcome(consented: Boolean, onContinue: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Brand, BrandDark)))) {
        Column(Modifier.systemBarsPadding().verticalScroll(rememberScrollState()).padding(28.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Spacer(Modifier.height(30.dp))
            Text("CARO", color = Color.White, style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Black)
            Text("Continuous Adaptive Route Optimisation", color = Color(0xFFDCE7FF), style = MaterialTheme.typography.titleMedium)
            Point(Icons.Filled.AltRoute, "Compares 3 or more real routes", "Every road segment is predicted for the moment you'll reach it, and the reasons are shown.")
            Point(Icons.Filled.School, "Learns from your drives", "Each trip teaches CARO real travel times, even when you navigate with another app.")
            Point(Icons.Filled.Lock, "Your location stays private", "GPS trips stay on this phone. Only anonymous per-road summaries are shared, and only if you allow it in Settings. Nothing is sold.")
            Text("CARO needs your location to show where you are, guide you, and record drives. While driving it keeps a notification visible so you always know it's on.",
                color = Color(0xFFDCE7FF), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onContinue, modifier = Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(16.dp),
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = BrandDark)) {
                Text(if (consented) "Allow location" else "I agree, continue", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
private fun Point(icon: ImageVector, title: String, body: String) {
    Row(verticalAlignment = Alignment.Top) {
        Icon(icon, null, tint = Color(0xFFFFC531), modifier = Modifier.size(30.dp))
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(body, color = Color(0xFFDCE7FF), style = MaterialTheme.typography.bodyMedium)
        }
    }
}
