package sols.sync.network.discovery

import sols.sync.AppLog
import android.util.Log
import sols.sync.network.NetworkConfig
import sols.sync.network.model.BroadcastMessage
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * Listens for UDP discovery broadcasts emitted by the desktop and
 * surfaces every discovered peer through [DeviceListener].
 *
 * Mirrors `desktop/src-tauri/src/network/discovery.rs` (the receiving
 * side instead of the broadcasting one).
 *
 * The worker blocks in `receive()` with no timeout, so while nothing is announced it
 * is asleep in the kernel and costs no CPU. It is stopped by closing the socket.
 * The scanner is only run while some paired desktop is not connected (see
 * `SyncConnector`), which is when its packets are actually useful.
 */
class DiscoveryScanner(
    private val port: Int = NetworkConfig.DISCOVERY_PORT,
    private val listener: DeviceListener,
) {
    /** Callback fired on a worker thread whenever a peer is heard. */
    fun interface DeviceListener {
        fun onDeviceFound(device: BroadcastMessage)
    }

    private val lock = Any()
    private var socket: DatagramSocket? = null
    private var worker: Thread? = null

    val isRunning: Boolean get() = synchronized(lock) { worker != null }

    /** Start listening. A no-op while already listening; restarts after a failure. */
    fun start() {
        synchronized(lock) {
            if (worker != null) return
            val thread = Thread({ listen() }, "sync-discovery").apply { isDaemon = true }
            worker = thread
            thread.start()
        }
    }

    /** Stop listening and release the socket. */
    fun stop() {
        synchronized(lock) {
            worker = null
            socket?.close()
            socket = null
        }
    }

    /** Re-bind, e.g. after the active network changed. */
    fun restart() {
        stop()
        start()
    }

    private fun listen() {
        val me = Thread.currentThread()
        val listenPort = port // not `port` inside apply{}: that would be DatagramSocket.getPort() (-1)
        val sock = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(listenPort))
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "Could not listen on UDP $listenPort", e)
            finish(me)
            return
        }
        synchronized(lock) {
            if (worker !== me) { // stopped while we were binding
                sock.close()
                return
            }
            socket = sock
        }
        Log.i(TAG, "Listening for discovery broadcasts on UDP $port")

        try {
            val buffer = ByteArray(2048)
            while (true) {
                val packet = DatagramPacket(buffer, buffer.size)
                sock.receive(packet)
                val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val msg = BroadcastMessage.fromJson(raw)
                if (msg != null) {
                    listener.onDeviceFound(msg)
                } else {
                    AppLog.w(TAG, "Ignoring malformed broadcast")
                }
            }
        } catch (e: Exception) {
            // Closing the socket (stop) lands here too; only an unexpected failure is worth a log.
            if (synchronized(lock) { worker === me }) AppLog.e(TAG, "Discovery scanner error", e)
        } finally {
            sock.close()
            finish(me)
        }
    }

    /** Mark this worker as gone so a later [start] can try again. */
    private fun finish(me: Thread) {
        synchronized(lock) {
            if (worker === me) {
                worker = null
                socket = null
            }
        }
    }

    private companion object {
        const val TAG = "DiscoveryScanner"
    }
}
