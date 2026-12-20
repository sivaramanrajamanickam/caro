package app.caro.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Online / offline, for the small green-red dot while driving. "Online" means Android has checked the connection
 * really reaches the internet (not just "has signal"). When it drops, the map switches to the route's offline copy
 * at once (no waiting for timeouts), and switches back when the internet returns.
 */
class NetworkMonitor(ctx: Context) {
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private val _online = MutableStateFlow(current())
    val online: StateFlow<Boolean> = _online

    /** Requests to our servers failing in a row (very weak signal often still says "connected"). */
    @Volatile private var failures = 0

    /** What the default network's last callback said; null before the first callback (then Android is asked). */
    @Volatile private var tracked: Boolean? = null

    private fun query(): Boolean = runCatching {
        cm.getNetworkCapabilities(cm.activeNetwork)?.let { valid(it) } == true
    }.getOrDefault(true)

    private fun valid(c: NetworkCapabilities) =
        c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

    // Asking Android "what's active now" inside onLost can still return the network that was just lost (so the dot
    // stayed green after Wi-Fi was turned off). The callbacks themselves are trusted instead.
    private fun current(): Boolean = tracked ?: query()

    init {
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { tracked = valid(caps); update() }
                override fun onLost(network: Network) { tracked = false; update() }
                override fun onUnavailable() { tracked = false; update() }
            })
        }
    }

    private fun update() { if (current()) failures = 0; publish() }
    private fun publish() {
        val on = current() && failures < 3
        if (_online.value != on) {
            _online.value = on
            runCatching { org.maplibre.android.MapLibre.setConnected(on) }   // offline: draw from the saved route map right away
        }
    }

    /** Called by the app after each request to a server: three failures in a row count as "poor signal = offline". */
    fun reportRequest(ok: Boolean) { failures = if (ok) 0 else failures + 1; publish() }
}
