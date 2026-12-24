package sols.sync.agent.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import sols.sync.SyncApp
import sols.sync.network.tls.PinnedTls
import sols.sync.system.TrustedPeersStore

/** Where the channel to a computer comes from. */
fun interface AgentLink {
    /** Throws a [DesktopProblem] that says what the user can do. */
    suspend fun open(): AgentChannel
}

/** Opens an [AgentChannel] to a paired computer, over the same pinned TLS port as the terminal. */
class DesktopLink(private val app: SyncApp, private val deviceId: String) : AgentLink {

    override suspend fun open(): AgentChannel = withContext(Dispatchers.IO) {
        val info = app.terminalInfos[deviceId]
        val live = app.discoveredCache[deviceId]
        if (info == null || live == null) throw DesktopProblem("Your computer is offline.")
        if (!info.enabled) throw DesktopProblem("Terminal access is turned off for this phone in the desktop app.")
        val pin = TrustedPeersStore(app).get(deviceId)?.certFingerprint?.let { PinnedTls.hexToBytes(it) }
            ?: throw DesktopProblem("This computer has no pinned certificate. Pair it again.")
        val socket = PinnedTls.connect(live.ip, info.port, 10_000, pin).socket
        try {
            socket.soTimeout = 10_000
            // The desktop keys its grant by this phone's id, which it sends as `username`.
            AgentChannel(socket.getInputStream(), socket.getOutputStream(), socket).apply {
                open(info.password.orEmpty(), info.username.orEmpty())
                socket.soTimeout = 0
                listen()
            }
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }
}
