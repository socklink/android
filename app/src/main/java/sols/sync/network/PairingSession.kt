package sols.sync.network

import sols.sync.network.model.BroadcastMessage
import sols.sync.network.protocol.ClientMessage
import sols.sync.network.protocol.ServerMessage
import sols.sync.network.tcp.TcpClient
import sols.sync.network.tls.PinnedTls
import sols.sync.system.TrustedPeer
import sols.sync.system.TrustedPeersStore
import java.security.MessageDigest
import java.security.SecureRandom

class PairingSession(
    private val tcp: TcpClient,
    private val trustedPeers: TrustedPeersStore,
    private val phoneDeviceId: String,
    private val phoneName: String,
) {
    sealed class Result {
        data class Connected(val pairedBefore: Boolean) : Result()
        data class PairRejected(val reason: String) : Result()
        data class Failed(val reason: String) : Result()
    }

    fun run(device: BroadcastMessage, onPairingCode: (String) -> Unit): Result {
        val fingerprint = tcp.serverFingerprint
            ?: return Result.Failed("No secure connection to the desktop")
        // The stored token is only ever sent over a connection whose certificate matched
        // the one pinned at pairing time (the connection was opened with that pin).
        val existing = trustedPeers.get(device.deviceId)
            ?.takeIf { it.certFingerprint.isNotEmpty() }
        val hello = ClientMessage.Hello(
            deviceId = phoneDeviceId,
            name = phoneName,
            token = existing?.token,
        )
        if (!tcp.writeLine(hello.toJson())) return Result.Failed("Could not send hello")

        return when (val first = readServerMessage()) {
            is ServerMessage.HelloOk -> Result.Connected(pairedBefore = true)
            is ServerMessage.PairRequired -> {
                // If we sent a stored token but the desktop no longer recognises it,
                // the desktop's trusted store was cleared — auto-unpair on our side too.
                if (existing != null) {
                    trustedPeers.remove(device.deviceId)
                    return Result.Failed("Desktop no longer trusts this device. Unpaired automatically.")
                }
                pair(device, fingerprint, onPairingCode)
            }
            is ServerMessage.PairRejected -> Result.PairRejected(first.reason)
            is ServerMessage.PairAccepted -> {
                savePeer(first, device.os, fingerprint)
                Result.Connected(pairedBefore = false)
            }
            is ServerMessage.ClipboardUpdate -> Result.Failed("Unexpected ClipboardUpdate")
            is ServerMessage.FileStart, is ServerMessage.FileChunk, is ServerMessage.FileEnd,
            is ServerMessage.FileAbort -> Result.Failed("Unexpected file transfer message")
            is ServerMessage.MediaState -> Result.Failed("Unexpected MediaState")
            is ServerMessage.SystemVolumeUpdate -> Result.Failed("Unexpected SystemVolumeUpdate")
            is ServerMessage.TerminalServerInfo -> Result.Failed("Unexpected TerminalServerInfo")
            is ServerMessage.StartCameraStream -> Result.Failed("Unexpected StartCameraStream")
            is ServerMessage.StopCameraStream -> Result.Failed("Unexpected StopCameraStream")
            is ServerMessage.StartMicStream -> Result.Failed("Unexpected StartMicStream")
            is ServerMessage.StopMicStream -> Result.Failed("Unexpected StopMicStream")
            is ServerMessage.AudioStreamInfo -> Result.Failed("Unexpected AudioStreamInfo")
            is ServerMessage.Unpair -> Result.Failed("Unexpected Unpair")
            else -> Result.Failed("Unexpected message during handshake")
        }
    }
 
    private fun pair(device: BroadcastMessage, fingerprint: ByteArray, onPairingCode: (String) -> Unit): Result {
        // Commit to our nonce first, then reveal it after seeing the desktop's. This stops
        // an active man-in-the-middle from searching for nonces that make the codes match.
        val nonce = newNonce()
        val request = ClientMessage.PairRequest(
            deviceId = phoneDeviceId,
            name = phoneName,
            commit = sha256Hex(nonce.toByteArray(Charsets.UTF_8)),
        )
        if (!tcp.writeLine(request.toJson())) return Result.Failed("Could not send pair request")

        val challenge = when (val m = readServerMessage()) {
            is ServerMessage.PairChallenge -> m
            is ServerMessage.PairRejected -> return Result.PairRejected(m.reason)
            else -> return Result.Failed("Unexpected message during pairing")
        }
        if (!tcp.writeLine(ClientMessage.PairReveal(nonce).toJson())) {
            return Result.Failed("Could not send pairing nonce")
        }

        // Shown to the user, who compares it with the code on the desktop. It binds the
        // certificate we actually connected to, so a MITM produces a different code.
        onPairingCode(sasCode(phoneDeviceId, device.deviceId, nonce, challenge.nonce, fingerprint))

        return when (val response = readServerMessage()) {
            is ServerMessage.PairAccepted -> {
                savePeer(response, device.os, fingerprint)
                Result.Connected(pairedBefore = false)
            }
            is ServerMessage.PairRejected -> Result.PairRejected(response.reason)
            is ServerMessage.PairRequired -> Result.Failed("Desktop requested pairing again")
            else -> Result.Failed("Unexpected message during pairing")
        }
    }

    private fun readServerMessage(): ServerMessage? {
        val line = tcp.readLine() ?: return null
        return ServerMessage.parse(line)
    }

    private fun savePeer(message: ServerMessage.PairAccepted, os: String, fingerprint: ByteArray) {
        trustedPeers.put(
            TrustedPeer(
                deviceId = message.deviceId,
                name = message.name,
                token = message.token,
                os = os,
                certFingerprint = PinnedTls.sha256Hex(fingerprint),
            )
        )
    }

    private fun newNonce(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        /**
         * Short authentication string; must stay identical to `sas_code` in the desktop
         * app (`network/pairing.rs`). Length-prefixed fields avoid ambiguity.
         */
        fun sasCode(
            phoneId: String,
            desktopId: String,
            phoneNonce: String,
            desktopNonce: String,
            desktopCertFingerprint: ByteArray,
        ): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update("pzync-sas-v1\u0000".toByteArray(Charsets.UTF_8))
            for (field in listOf(
                phoneId.toByteArray(Charsets.UTF_8),
                desktopId.toByteArray(Charsets.UTF_8),
                phoneNonce.toByteArray(Charsets.UTF_8),
                desktopNonce.toByteArray(Charsets.UTF_8),
                desktopCertFingerprint,
            )) {
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(field.size).array())
                digest.update(field)
            }
            val bytes = digest.digest()
            var value = 0L
            for (i in 0 until 8) {
                value = (value shl 8) or (bytes[i].toLong() and 0xff)
            }
            // The desktop computes this on an unsigned u64; use unsigned remainder here.
            return "%06d".format(java.lang.Long.remainderUnsigned(value, 1_000_000L))
        }
    }
}
