package sols.sync.network

import sols.sync.AppLog
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Tells the app when a LAN-capable network (Wi-Fi, Ethernet, USB tethering) appears or
 * the last one disappears. This replaces polling and screen on/off guesswork: the
 * system wakes us exactly when something changed.
 *
 * Cellular is deliberately not requested, since a desktop on the local network is
 * never reachable through it.
 */
class NetworkMonitor(
    context: Context,
    private val listener: Listener,
) {
    interface Listener {
        /** A usable network is present (also fired once for networks that already exist). */
        fun onNetworkAvailable()

        /** Every LAN-capable network is gone. */
        fun onAllNetworksLost()
    }

    private val connectivity =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val networks = mutableSetOf<Network>()
    @Volatile private var pendingAvailable: Job? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    @Synchronized
    fun start() {
        if (callback != null) return
        val request = NetworkRequest.Builder().apply {
            // A router with no internet is still a perfectly good LAN.
            removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                addTransportType(NetworkCapabilities.TRANSPORT_USB)
            }
        }.build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(this@NetworkMonitor) { networks.add(network) }
                scheduleAvailable()
            }

            override fun onLost(network: Network) {
                val empty = synchronized(this@NetworkMonitor) {
                    networks.remove(network)
                    networks.isEmpty()
                }
                if (empty) {
                    pendingAvailable?.cancel()
                    listener.onAllNetworksLost()
                }
            }
        }
        try {
            connectivity.registerNetworkCallback(request, cb)
            callback = cb
        } catch (e: Exception) {
            AppLog.e(TAG, "Could not watch network changes", e)
        }
    }

    @Synchronized
    fun stop() {
        callback?.let {
            try { connectivity.unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
        callback = null
        networks.clear()
        pendingAvailable?.cancel()
        scope.cancel()
    }

    /** Joining Wi-Fi often reports several callbacks in a burst; act once. */
    private fun scheduleAvailable() {
        pendingAvailable?.cancel()
        pendingAvailable = scope.launch {
            delay(DEBOUNCE_MS)
            listener.onNetworkAvailable()
        }
    }

    private companion object {
        const val TAG = "NetworkMonitor"
        const val DEBOUNCE_MS = 300L
    }
}
