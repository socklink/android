package sols.sync.network

import android.content.Context

/**
 * Remembers where each paired desktop was last reached, so the app can reconnect
 * straight to it when Wi-Fi comes back instead of waiting for a broadcast (which many
 * phones filter while idle). Addresses are not secret; trust lives in `TrustedPeersStore`.
 */
class PeerAddressStore(context: Context) {
    data class Address(val ip: String, val port: Int)

    private val prefs = context.applicationContext
        .getSharedPreferences("sync_peer_addresses", Context.MODE_PRIVATE)

    fun get(deviceId: String): Address? {
        val raw = prefs.getString(deviceId, null) ?: return null
        val sep = raw.lastIndexOf(':')
        if (sep <= 0) return null
        val port = raw.substring(sep + 1).toIntOrNull() ?: return null
        return Address(raw.substring(0, sep), port)
    }

    fun put(deviceId: String, ip: String, port: Int) {
        val value = "$ip:$port"
        if (prefs.getString(deviceId, null) != value) {
            prefs.edit().putString(deviceId, value).apply()
        }
    }

    fun remove(deviceId: String) {
        prefs.edit().remove(deviceId).apply()
    }
}
