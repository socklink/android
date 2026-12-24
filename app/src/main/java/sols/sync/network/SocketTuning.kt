package sols.sync.network

import sols.sync.AppLog
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.net.Socket

/**
 * Socket options that keep a long-lived, mostly idle desktop connection cheap.
 *
 * The session has no application-level heartbeat and no read timeout. Instead the
 * kernel probes the peer: while the link is healthy this costs a tiny ACK exchange
 * once per [KEEPALIVE_IDLE_S]; when the desktop vanishes (Wi-Fi off, laptop asleep) the
 * blocked read fails after about [DEAD_PEER_BUDGET_S] seconds and the service
 * reconnects. Nothing in the app is woken up in the meantime.
 */
object SocketTuning {
    private const val TAG = "SocketTuning"

    /** Idle seconds before the first probe. */
    const val KEEPALIVE_IDLE_S = 45

    /** Seconds between unanswered probes. */
    const val KEEPALIVE_INTERVAL_S = 10

    /** Unanswered probes before the connection is dropped. */
    const val KEEPALIVE_PROBES = 3

    /** Worst-case time to notice a dead peer. */
    const val DEAD_PEER_BUDGET_S = KEEPALIVE_IDLE_S + KEEPALIVE_INTERVAL_S * KEEPALIVE_PROBES

    // Linux values; OsConstants does not expose all of them.
    private const val TCP_KEEPIDLE = 4
    private const val TCP_KEEPINTVL = 5
    private const val TCP_KEEPCNT = 6
    private const val TCP_USER_TIMEOUT = 18

    /** Apply to a *connected* plain socket (before it is wrapped in TLS). */
    fun enableKeepAlive(socket: Socket) {
        try {
            socket.keepAlive = true
            socket.tcpNoDelay = true
        } catch (e: Exception) {
            AppLog.w(TAG, "Could not enable keepalive", e)
            return
        }
        // Before Android 10 fromSocket() wraps the socket's own descriptor instead of
        // duplicating it, so closing the wrapper would close the socket. Leave the
        // system defaults in place there; the service still closes connections when
        // the network goes away.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            ParcelFileDescriptor.fromSocket(socket).use { pfd ->
                val fd = pfd.fileDescriptor
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPIDLE, KEEPALIVE_IDLE_S)
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPINTVL, KEEPALIVE_INTERVAL_S)
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPCNT, KEEPALIVE_PROBES)
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_USER_TIMEOUT, DEAD_PEER_BUDGET_S * 1000)
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "Could not tune keepalive", e)
        }
    }
}
