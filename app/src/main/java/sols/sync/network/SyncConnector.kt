package sols.sync.network

import sols.sync.AppLog
import android.content.Context
import android.util.Log
import sols.sync.network.discovery.DiscoveryScanner
import sols.sync.network.model.BroadcastMessage
import sols.sync.network.tcp.TcpClient
import sols.sync.network.tls.PinnedTls
import sols.sync.system.DeviceInfo
import sols.sync.system.TrustedPeersStore
import sols.sync.network.protocol.ClientMessage
import sols.sync.network.protocol.ServerMessage
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import android.os.SystemClock
import sols.sync.system.TrustedPeer

/**
 * High-level façade that wires UDP discovery to the TCP client.
 *
 * Usage:
 * ```
 * val connector = SyncConnector { event -> /* update UI */ }
 * connector.start()
 * // ...
 * connector.stop()
 * ```
 */
class SyncConnector(
    context: Context,
    private val listener: (Event) -> Unit,
) {
    sealed class Event {
        /** Emitted the first time a peer is seen. */
        data class DeviceDiscovered(val device: BroadcastMessage, val paired: Boolean) : Event()
        /** Emitted when a first-time pair request is waiting for desktop approval. */
        data class PairingRequested(val device: BroadcastMessage, val code: String) : Event()
        /** Emitted after a successful authenticated connection. */
        data class Connected(val device: BroadcastMessage, val pairedBefore: Boolean) : Event()
        /** Emitted when the desktop rejects pairing. */
        data class PairRejected(val device: BroadcastMessage, val reason: String) : Event()
        /** Emitted on connection failure. */
        data class ConnectFailed(val device: BroadcastMessage, val reason: String) : Event()
        /** Emitted when desktop sends a new clipboard content. */
        data class ClipboardUpdate(val device: BroadcastMessage, val text: String) : Event()
        data class FileTransferStarted(val device: BroadcastMessage, val filename: String, val totalBytes: Long) : Event()
        data class FileTransferProgress(val device: BroadcastMessage, val filename: String, val bytesReceived: Long, val totalBytes: Long) : Event()
        data class FileTransferFinished(val device: BroadcastMessage, val filename: String, val success: Boolean) : Event()
        /** Emitted when the desktop sends media state. */
        data class MediaStateUpdate(val device: BroadcastMessage, val state: ServerMessage.MediaState) : Event()
        /** Emitted when the desktop sends system volume update. */
        data class SystemVolumeUpdate(val device: BroadcastMessage, val volume: Double, val muted: Boolean) : Event()
        /** Emitted when the desktop sends terminal server info. */
        data class TerminalAccessUpdated(
            val device: BroadcastMessage,
            val enabled: Boolean,
            val port: Int,
            val username: String,
            val password: String?
        ) : Event()
        object StartCameraStream : Event()
        object StopCameraStream : Event()
        object StartMicStream : Event()
        object StopMicStream : Event()
        data class AudioStreamInfo(val device: BroadcastMessage, val enabled: Boolean, val port: Int, val token: String?) : Event()
        data class UpdateCameraConfig(
            val isFront: Boolean?,
            val resolution: String?,
            val fps: Int?,
            val rotation: Int?,
            val useAdb: Boolean?
        ) : Event()
    }

    private val appContext = context.applicationContext
    private val trustedPeers = TrustedPeersStore(appContext)
    private val phoneDeviceId = DeviceInfo.getOrCreateDeviceId(appContext)
    private val phoneName = DeviceInfo.getDeviceName()
    /** `ip:port` each desktop was last announced at, so a moved desktop is reported again. */
    private val seenTargets = ConcurrentHashMap<String, String>()
    private val peerAddresses = PeerAddressStore(appContext)
    private val backoff = ReconnectBackoff(SystemClock::elapsedRealtime)
    /** True while a Wi-Fi/Ethernet/USB network is up; remembered-address retries need one. */
    @Volatile private var lanAvailable = false
    private val connecting = ConcurrentHashMap.newKeySet<String>()
    private val pairAttempted = ConcurrentHashMap.newKeySet<String>()
    private val activeConnections = ConcurrentHashMap<String, TcpClient>()
    /** Address each connected desktop was reached at (used to restrict stream servers). */
    private val connectedIps = ConcurrentHashMap<String, String>()
    private val connectedPorts = ConcurrentHashMap<String, Int>()
    private var ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val scanner = DiscoveryScanner(NetworkConfig.DISCOVERY_PORT) { device ->
        if (device.deviceId.isBlank()) {
            AppLog.w(TAG, "Ignoring desktop broadcast without deviceId: $device")
            return@DiscoveryScanner
        }
        val paired = trustedPeers.get(device.deviceId) != null
        val target = "${device.ip}:${device.port}"
        if (seenTargets.put(device.deviceId, target) != target) {
            Log.i(TAG, "Discovered $device")
            listener(Event.DeviceDiscovered(device, paired))
        }
        if (shouldConnect(device.deviceId, paired)) {
            ioScope.launch { connect(device, manual = false) }
        }
    }

    /**
     * Begin looking for desktops. Cheap to call repeatedly. Actual connecting is driven
     * by events: a broadcast from the desktop, [onNetworkAvailable] and [onScreenOn].
     */
    fun start() {
        updateScanner()
    }

    fun stop() {
        scanner.stop()
        activeConnections.values.forEach { it.close() }
        activeConnections.clear()
        connectedIps.clear()
        connectedPorts.clear()
        connecting.clear()
        seenTargets.clear()
        pairAttempted.clear()
        backoff.resetAll()
        ioScope.cancel()
    }

    /** A LAN-capable network appeared: forget old failures and go straight to known desktops. */
    fun onNetworkAvailable() {
        lanAvailable = true
        backoff.resetAll()
        updateScanner(rebind = true)
        reconnectKnownPeers()
    }

    /**
     * Every LAN-capable network is gone. The sockets are dead even though the kernel
     * would take a while to say so, so close them now and let the monitors clean up.
     */
    fun onAllNetworksLost() {
        lanAvailable = false
        activeConnections.values.forEach { it.close() }
    }

    /** The phone was picked up: retry any desktop that is not connected right now. */
    fun onScreenOn() {
        backoff.resetAll()
        reconnectKnownPeers()
    }

    /**
     * Run discovery only while it can help: when there are no paired desktops yet, or a
     * paired one is not connected. With everyone connected the socket is closed, so the
     * desktops' periodic broadcasts are dropped by the kernel without waking this app.
     */
    private fun updateScanner(rebind: Boolean = false) {
        val peers = trustedPeers.all()
        val needed = peers.isEmpty() || peers.any { activeConnections[it.deviceId]?.isConnected != true }
        when {
            !needed -> scanner.stop()
            rebind -> scanner.restart()
            else -> scanner.start()
        }
    }

    /** Try every paired desktop at the address it was last reached at; no broadcast needed. */
    private fun reconnectKnownPeers() {
        ioScope.launch {
            trustedPeers.all().forEach { peer -> launch { reconnectPeer(peer) } }
        }
    }

    private fun reconnectPeer(peer: TrustedPeer) {
        // Without a LAN network these attempts would only probe private addresses over cellular.
        if (!lanAvailable) return
        val address = peerAddresses.get(peer.deviceId) ?: return
        if (!shouldConnect(peer.deviceId, paired = true)) return
        val device = BroadcastMessage(
            ip = address.ip,
            name = peer.name,
            port = address.port,
            deviceId = peer.deviceId,
            os = peer.os,
        )
        connect(device, manual = false, quietUnreachable = true)
    }

    /**
     * Connect to [device]. [manual] attempts (the user asked) ignore and reset the
     * retry throttle. [quietUnreachable] hides "could not connect" for speculative
     * attempts to a remembered address, which usually just means the desktop is off.
     */
    fun connect(device: BroadcastMessage, manual: Boolean = true, quietUnreachable: Boolean = false) {
        val id = device.deviceId
        val target = "${device.ip}:${device.port}"
        if (manual) backoff.reset(id) else if (!backoff.canAttempt(id, target)) return
        if (!connecting.add(id)) return
        try {
            attemptConnect(device, target, quietUnreachable)
        } finally {
            connecting.remove(id)
        }
    }

    private fun attemptConnect(device: BroadcastMessage, target: String, quietUnreachable: Boolean) {
        if (activeConnections[device.deviceId]?.isConnected == true) return

        // Pairings made before certificate pinning existed have nothing to pin to. Drop
        // them so the user pairs again over the encrypted channel.
        val stored = trustedPeers.get(device.deviceId)
        if (stored != null && stored.certFingerprint.isEmpty()) {
            trustedPeers.remove(device.deviceId)
            listener(Event.ConnectFailed(device, "Security upgrade: please pair with this desktop again."))
            return
        }
        val pin = stored?.certFingerprint?.let { PinnedTls.hexToBytes(it) }

        val tcp = TcpClient()
        if (tcp.connect(device.ip, device.port, pin)) {
            val session = PairingSession(tcp, trustedPeers, phoneDeviceId, phoneName)
            when (val result = session.run(device) { code ->
                listener(Event.PairingRequested(device, code))
            }) {
                is PairingSession.Result.Connected -> {
                    tcp.markEstablished()
                    backoff.onSuccess(device.deviceId)
                    peerAddresses.put(device.deviceId, device.ip, device.port)
                    // A connection reached through a remembered address was never announced.
                    if (seenTargets.put(device.deviceId, target) != target) {
                        listener(Event.DeviceDiscovered(device, true))
                    }
                    activeConnections[device.deviceId]?.close()
                    activeConnections[device.deviceId] = tcp
                    connectedIps[device.deviceId] = device.ip
                    connectedPorts[device.deviceId] = device.port
                    listener(Event.Connected(device, result.pairedBefore))
                    updateScanner()
                    ioScope.launch {
                        monitorConnection(device, tcp)
                    }
                }
                is PairingSession.Result.PairRejected -> {
                    backoff.onFailure(device.deviceId, target)
                    listener(Event.PairRejected(device, result.reason))
                    tcp.close()
                }
                is PairingSession.Result.Failed -> {
                    backoff.onFailure(device.deviceId, target)
                    listener(Event.ConnectFailed(device, result.reason))
                    tcp.close()
                }
            }
        } else {
            backoff.onFailure(device.deviceId, target)
            // A remembered address is a guess: the desktop may be off, or the address may
            // now belong to another machine (which also fails the certificate pin). Only
            // an address the desktop announced itself is worth telling the user about.
            if (!quietUnreachable) {
                listener(Event.ConnectFailed(device, tcp.failure ?: "Could not open secure connection"))
            }
        }
    }

    fun unpair(deviceId: String) {
        val payload = ClientMessage.Unpair.toJson()
        val tcp = activeConnections[deviceId]
        if (tcp != null) {
            ioScope.launch {
                tcp.writeLine(payload)
                try { kotlinx.coroutines.delay(100) } catch (_: Exception) {}
                tcp.close()
            }
        }
        trustedPeers.remove(deviceId)
        peerAddresses.remove(deviceId)
        backoff.reset(deviceId)
        updateScanner()
    }

    /** [onResult] gets true if the text was written to at least one connected desktop. */
    fun sendClipboard(text: String, onResult: ((Boolean) -> Unit)? = null) {
        val payload = ClientMessage.ClipboardUpdate(text).toJson()
        ioScope.launch {
            val written = activeConnections.values.map { it.writeLine(payload) }
            onResult?.invoke(written.any { it })
        }
    }

    fun sendClipboardImage(base64Data: String) {
        val payload = ClientMessage.ClipboardImage(base64Data).toJson()
        activeConnections.values.forEach { tcp ->
            ioScope.launch {
                tcp.writeLine(payload)
            }
        }
    }

    fun sendMediaCommand(deviceId: String, command: String, value: Double? = null) {
        val payload = ClientMessage.MediaCommand(command, value).toJson()
        activeConnections[deviceId]?.let { tcp ->
            ioScope.launch {
                tcp.writeLine(payload)
            }
        }
    }

    /** True if [host] is the address of a currently connected desktop. */
    fun isConnectedPeerAddress(host: String?): Boolean {
        if (host == null) return false
        return connectedIps.values.any { it == host }
    }

    /** Pinned TLS endpoint of the currently connected desktop for encrypted media streams. */
    fun currentTlsStreamTarget(): sols.sync.system.StreamAuth.TlsStreamTarget? {
        val entry = connectedIps.entries.firstOrNull() ?: return null
        val deviceId = entry.key
        val ip = entry.value
        val port = connectedPorts[deviceId] ?: NetworkConfig.DEFAULT_TCP_PORT
        val pin = trustedPeers.get(deviceId)?.certFingerprint?.let { PinnedTls.hexToBytes(it) } ?: return null
        return sols.sync.system.StreamAuth.TlsStreamTarget(ip, port, pin)
    }

    fun sendCameraStreamStarted(port: Int, useAdb: Boolean = false, token: String = ""): Boolean {
        val payload = ClientMessage.CameraStreamStarted(port, useAdb, token).toJson()
        val active = activeConnections.values.firstOrNull() ?: return false
        return active.writeLine(payload)
    }

    fun sendCameraStreamStopped(): Boolean {
        val payload = ClientMessage.CameraStreamStopped.toJson()
        val active = activeConnections.values.firstOrNull() ?: return false
        return active.writeLine(payload)
    }

    fun sendCameraConfigState(isFront: Boolean, resolution: String, fps: Int, rotation: Int, useAdb: Boolean): Boolean {
        val payload = ClientMessage.CameraConfigState(isFront, resolution, fps, rotation, useAdb).toJson()
        val active = activeConnections.values.firstOrNull() ?: return false
        return active.writeLine(payload)
    }

    fun sendMicStreamStarted(port: Int, sampleRate: Int = 44100, channels: Int = 1, useAdb: Boolean = false, token: String = ""): Boolean {
        val payload = ClientMessage.MicStreamStarted(port, sampleRate, channels, useAdb, token).toJson()
        val active = activeConnections.values.firstOrNull() ?: return false
        return active.writeLine(payload)
    }

    fun sendMicStreamStopped(): Boolean {
        val payload = ClientMessage.MicStreamStopped.toJson()
        val active = activeConnections.values.firstOrNull() ?: return false
        return active.writeLine(payload)
    }

    fun sendAudioStreamRequest(deviceId: String, start: Boolean) {
        val payload = ClientMessage.AudioStreamRequest(start).toJson()
        activeConnections[deviceId]?.let { tcp ->
            ioScope.launch {
                tcp.writeLine(payload)
            }
        }
    }

    /** Transfer ids of our uploads that the desktop asked us to stop. */
    private val abortedUploads = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Upload [uri] as small `FileChunk` messages. Memory use is one chunk, other
     * traffic can interleave between chunks, and the stream stays in sync if the
     * upload is cancelled or fails. The SHA-256 is computed while sending.
     */
    fun sendFileChunked(
        deviceId: String,
        filename: String,
        uri: android.net.Uri,
        contentResolver: android.content.ContentResolver,
        fileSize: Long,
        onProgress: ((sentBytes: Long) -> Unit)? = null,
        cancelCheck: (() -> Boolean)? = null
    ): Boolean {
        val tcp = activeConnections[deviceId] ?: return false
        val transferId = java.util.UUID.randomUUID().toString()
        if (!tcp.writeLine(ClientMessage.FileStart(transferId, filename, fileSize).toJson())) return false
        return try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val input = contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException()
            input.use {
                val buffer = ByteArray(FILE_CHUNK_BYTES)
                var sent = 0L
                while (sent < fileSize) {
                    if (cancelCheck?.invoke() == true || Thread.currentThread().isInterrupted) {
                        throw java.io.IOException("Upload cancelled")
                    }
                    if (abortedUploads.remove(transferId)) {
                        throw java.io.IOException("Desktop aborted the transfer")
                    }
                    val want = minOf(buffer.size.toLong(), fileSize - sent).toInt()
                    var filled = 0
                    while (filled < want) {
                        val n = it.read(buffer, filled, want - filled)
                        if (n < 0) throw java.io.IOException("File ended early")
                        filled += n
                    }
                    digest.update(buffer, 0, filled)
                    val chunk = android.util.Base64.encodeToString(buffer, 0, filled, android.util.Base64.NO_WRAP)
                    if (!tcp.writeLine(ClientMessage.FileChunk(transferId, chunk).toJson())) {
                        throw java.io.IOException("Connection lost")
                    }
                    sent += filled
                    onProgress?.invoke(sent)
                }
            }
            val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
            tcp.writeLine(ClientMessage.FileEnd(transferId, sha256).toJson())
        } catch (e: Exception) {
            AppLog.e(TAG, "File upload failed", e)
            tcp.writeLine(ClientMessage.FileAbort(transferId).toJson())
            false
        } finally {
            abortedUploads.remove(transferId)
        }
    }

    /** A file being received from the desktop, written straight to disk. */
    private class IncomingFile(
        val id: String,
        val file: java.io.File,
        val out: java.io.FileOutputStream,
        val total: Long,
    ) {
        val digest: java.security.MessageDigest = java.security.MessageDigest.getInstance("SHA-256")
        var received = 0L
        var lastPercent = -1
        var lastEmitAt = 0L

        fun discard() {
            try { out.close() } catch (_: Exception) {}
            file.delete()
        }
    }

    private fun monitorConnection(device: BroadcastMessage, tcp: TcpClient) {
        try {
            // Send initial camera config state on connection
            try {
                val prefs = appContext.getSharedPreferences("sync_prefs", Context.MODE_PRIVATE)
                val isFront = prefs.getBoolean("camera_facing_front", false)
                val res = prefs.getString("camera_resolution", "1920x1080") ?: "1920x1080"
                val fps = prefs.getInt("camera_fps", 30)
                val rot = prefs.getInt("camera_rotation", 0)
                val useAdb = prefs.getString("camera_connection_mode", "wifi") == "adb"
                tcp.writeLine(ClientMessage.CameraConfigState(isFront, res, fps, rot, useAdb).toJson())
            } catch (_: Exception) {}

            var incoming: IncomingFile? = null
            try {
            while (tcp.isConnected) {
                val line = tcp.readLine() ?: break
                when (val msg = ServerMessage.parse(line)) {
                    is ServerMessage.ClipboardUpdate -> {
                        listener(Event.ClipboardUpdate(device, msg.text))
                    }
                    is ServerMessage.FileStart -> {
                        incoming?.discard()
                        incoming = null
                        val receiveEnabled = appContext.getSharedPreferences("sync_prefs", Context.MODE_PRIVATE)
                            .getBoolean("receive_files_enabled", true)
                        if (!receiveEnabled) {
                            tcp.writeLine(ClientMessage.FileAbort(msg.transferId).toJson())
                        } else {
                            incoming = beginIncoming(device, tcp, msg)
                        }
                    }
                    is ServerMessage.FileChunk -> {
                        val current = incoming
                        if (current != null && current.id == msg.transferId) {
                            try {
                                val bytes = android.util.Base64.decode(msg.base64Data, android.util.Base64.DEFAULT)
                                current.received += bytes.size
                                if (current.received > current.total) throw java.io.IOException("More data than announced")
                                current.out.write(bytes)
                                current.digest.update(bytes)
                                val pct = if (current.total > 0) ((current.received * 100) / current.total).toInt() else 100
                                val now = android.os.SystemClock.elapsedRealtime()
                                // Also refresh by time so speed stays live on slow links.
                                if (pct != current.lastPercent || now - current.lastEmitAt >= 500) {
                                    current.lastEmitAt = now
                                    current.lastPercent = pct
                                    listener(Event.FileTransferProgress(device, current.file.name, current.received, current.total))
                                }
                            } catch (e: Exception) {
                                AppLog.e(TAG, "Receiving file failed", e)
                                current.discard()
                                incoming = null
                                tcp.writeLine(ClientMessage.FileAbort(current.id).toJson())
                                listener(Event.FileTransferFinished(device, current.file.name, false))
                            }
                        }
                    }
                    is ServerMessage.FileEnd -> {
                        val current = incoming
                        if (current != null && current.id == msg.transferId) {
                            incoming = null
                            var success = false
                            try {
                                current.out.flush()
                                current.out.fd.sync()
                                current.out.close()
                                val computed = current.digest.digest().joinToString("") { "%02x".format(it) }
                                if (current.received == current.total && computed.equals(msg.sha256, ignoreCase = true)) {
                                    success = true
                                    sols.sync.ui.ReceivedFilesActivity.addReceivedFile(appContext, current.file.absolutePath)
                                } else {
                                    AppLog.w(TAG, "Received file failed verification (${current.received}/${current.total} bytes)")
                                }
                            } catch (e: Exception) {
                                AppLog.e(TAG, "Finishing received file failed", e)
                            }
                            if (!success) {
                                current.discard()
                                tcp.writeLine(ClientMessage.FileAbort(current.id).toJson())
                            }
                            listener(Event.FileTransferFinished(device, current.file.name, success))
                        }
                    }
                    is ServerMessage.FileAbort -> {
                        abortedUploads.add(msg.transferId)
                        val current = incoming
                        if (current != null && current.id == msg.transferId) {
                            current.discard()
                            incoming = null
                            listener(Event.FileTransferFinished(device, current.file.name, false))
                        }
                    }
                    is ServerMessage.MediaState -> {
                        listener(Event.MediaStateUpdate(device, msg))
                    }
                    is ServerMessage.SystemVolumeUpdate -> {
                        listener(Event.SystemVolumeUpdate(device, msg.volume, msg.muted))
                    }
                    is ServerMessage.TerminalServerInfo -> {
                        listener(Event.TerminalAccessUpdated(device, msg.enabled, msg.port, msg.username, msg.password))
                    }
                    is ServerMessage.StartCameraStream -> {
                        listener(Event.StartCameraStream)
                    }
                    is ServerMessage.StopCameraStream -> {
                        listener(Event.StopCameraStream)
                    }
                    is ServerMessage.UpdateCameraConfig -> {
                        listener(Event.UpdateCameraConfig(msg.isFront, msg.resolution, msg.fps, msg.rotation, msg.useAdb))
                    }
                    is ServerMessage.RequestCameraConfig -> {
                        val prefs = appContext.getSharedPreferences("sync_prefs", Context.MODE_PRIVATE)
                        val isFront = prefs.getBoolean("camera_facing_front", false)
                        val res = prefs.getString("camera_resolution", "1920x1080") ?: "1920x1080"
                        val fps = prefs.getInt("camera_fps", 30)
                        val rot = prefs.getInt("camera_rotation", 0)
                        val useAdb = prefs.getString("camera_connection_mode", "wifi") == "adb"
                        sendCameraConfigState(isFront, res, fps, rot, useAdb)
                    }
                    is ServerMessage.StartMicStream -> {
                        listener(Event.StartMicStream)
                    }
                    is ServerMessage.StopMicStream -> {
                        listener(Event.StopMicStream)
                    }
                    is ServerMessage.AudioStreamInfo -> {
                        listener(Event.AudioStreamInfo(device, msg.enabled, msg.port, msg.token))
                    }
                    is ServerMessage.Unpair -> {
                        Log.i(TAG, "Received Unpair from desktop")
                        trustedPeers.remove(device.deviceId)
                        peerAddresses.remove(device.deviceId)
                        tcp.close()
                        break
                    }
                    else -> {
                        // Never log payloads: they can hold clipboard text or credentials.
                        Log.d(TAG, "Ignoring unexpected message from desktop")
                    }
                }
            }
            } finally {
                // Connection ended mid-transfer: don't leave a truncated file behind.
                incoming?.let {
                    it.discard()
                    listener(Event.FileTransferFinished(device, it.file.name, false))
                }
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "Connection monitor error for ${device.deviceId}", e)
        } finally {
            tcp.close()
            // Only clean up if this connection is still the current one; a newer
            // connection to the same desktop must not be torn down by an old monitor.
            if (activeConnections.remove(device.deviceId, tcp)) {
                connectedIps.remove(device.deviceId)
                connectedPorts.remove(device.deviceId)
                updateScanner()
                listener(Event.ConnectFailed(device, "Connection lost"))
                scheduleReconnect(device.deviceId)
            }
        }
    }

    /** One quick retry after a drop (desktop restarted, Wi-Fi blip); later retries are event-driven. */
    private fun scheduleReconnect(deviceId: String) {
        ioScope.launch {
            delay(RECONNECT_DELAY_MS)
            trustedPeers.get(deviceId)?.let { reconnectPeer(it) }
        }
    }

    /** Create the target file and announce the transfer; null (after aborting) if it can't be received. */
    private fun beginIncoming(device: BroadcastMessage, tcp: TcpClient, msg: ServerMessage.FileStart): IncomingFile? {
        val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
        if (!downloadsDir.exists()) downloadsDir.mkdirs()

        // The name is chosen by the sender: keep only its last path component.
        val safeName = java.io.File(msg.filename.replace('\\', '/')).name
            .filter { !it.isISOControl() }
            .trim()
            .trimStart('.')
            .ifEmpty { "file" }
        var file = java.io.File(downloadsDir, safeName)
        var count = 1
        val nameWithoutExt = file.nameWithoutExtension
        val ext = file.extension.let { if (it.isNotEmpty()) ".$it" else "" }
        while (file.exists()) {
            file = java.io.File(downloadsDir, "${nameWithoutExt}_${count}${ext}")
            count++
        }

        val stat = android.os.StatFs(downloadsDir.absolutePath)
        if (stat.availableBlocksLong * stat.blockSizeLong < msg.totalBytes) {
            tcp.writeLine(ClientMessage.FileAbort(msg.transferId).toJson())
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(appContext, "Not enough disk space to receive ${msg.filename}", android.widget.Toast.LENGTH_LONG).show()
            }
            return null
        }
        return try {
            val incoming = IncomingFile(msg.transferId, file, java.io.FileOutputStream(file), msg.totalBytes)
            listener(Event.FileTransferStarted(device, file.name, msg.totalBytes))
            incoming
        } catch (e: Exception) {
            AppLog.e(TAG, "Could not create ${file.name}", e)
            tcp.writeLine(ClientMessage.FileAbort(msg.transferId).toJson())
            null
        }
    }

    private fun shouldConnect(deviceId: String, paired: Boolean): Boolean {
        if (connecting.contains(deviceId)) return false
        if (activeConnections[deviceId]?.isConnected == true) return false
        return paired
    }

    private companion object {
        const val TAG = "SyncConnector"
        const val RECONNECT_DELAY_MS = 1_500L
        /** Raw file bytes per FileChunk message. */
        const val FILE_CHUNK_BYTES = 256 * 1024
    }
}
