package sols.sync.system

import sols.sync.AppLog
import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

class MicStreamServer(
    private val sampleRate: Int = 44100,
    private val channels: Int = 1,
    private val enableNoiseSuppressor: Boolean = true,
    private val useAdb: Boolean = false,
    private val tlsTarget: StreamAuth.TlsStreamTarget? = null,
    /** Only these peers may connect on the local ADB loopback listener. */
    private val isAllowedPeer: (java.net.InetAddress) -> Boolean,
    private val onStarted: (port: Int, token: String) -> Unit,
    private val onStopped: () -> Unit
) {
    companion object {
        private const val TAG = "MicStreamServer"
    }

    /** Secret presented on the stream handshake. */
    private val token: String = StreamAuth.newToken()

    private var serverSocket: ServerSocket? = null
    @Volatile
    private var isRunning = false
    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    private var recordThread: Thread? = null
    private var serverThread: Thread? = null
    private val activeClients = ConcurrentHashMap.newKeySet<Socket>()

    @SuppressLint("MissingPermission")
    fun start() {
        if (isRunning) return
        isRunning = true

        val channelConfig = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        val minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        val bufferSize = (minBufferSize * 2).coerceAtLeast(4096)

        var record: AudioRecord? = null
        try {
            record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                channelConfig,
                audioFormat,
                bufferSize
            )
        } catch (_: Exception) {
            try {
                record = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    channelConfig,
                    audioFormat,
                    bufferSize
                )
            } catch (e: Exception) {
                AppLog.e(TAG, "Failed to initialize AudioRecord: ${e.message}")
            }
        }

        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            AppLog.e(TAG, "AudioRecord not initialized properly")
            isRunning = false
            onStopped()
            return
        }

        audioRecord = record

        if (enableNoiseSuppressor) {
            try {
                val audioSessionId = record.audioSessionId
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(audioSessionId)?.apply {
                        enabled = true
                    }
                }
                if (AutomaticGainControl.isAvailable()) {
                    agc = AutomaticGainControl.create(audioSessionId)?.apply {
                        enabled = true
                    }
                }
            } catch (e: Exception) {
                AppLog.w(TAG, "Failed to enable audio FX: ${e.message}")
            }
        }

        if (useAdb) {
            serverThread = Thread {
                try {
                    val server = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
                    serverSocket = server
                    val port = server.localPort
                    Log.i(TAG, "ADB MicStreamServer bound to 127.0.0.1:$port")
                    onStarted(port, token)

                    while (isRunning) {
                        val socket = server.accept()
                        Thread {
                            try {
                                if (!isAllowedPeer(socket.inetAddress)) {
                                    AppLog.w(TAG, "Rejected connection from unexpected address")
                                    socket.close()
                                    return@Thread
                                }
                                socket.soTimeout = 3000
                                val presented = StreamAuth.readLineLimited(
                                    socket.getInputStream().bufferedReader(), 128
                                )
                                if (presented == null || !StreamAuth.matches(presented, token)) {
                                    AppLog.w(TAG, "Rejected unauthenticated mic client")
                                    socket.close()
                                    return@Thread
                                }
                                socket.soTimeout = 0
                                socket.tcpNoDelay = true
                                activeClients.add(socket)
                                Log.i(TAG, "Authenticated ADB client connected to MicStreamServer")
                            } catch (_: Exception) {
                                try { socket.close() } catch (_: Exception) {}
                            }
                        }.start()
                    }
                } catch (e: Exception) {
                    Log.i(TAG, "Server socket closed: ${e.message}")
                }
            }.apply { start() }
        } else {
            val target = tlsTarget
            if (target == null) {
                AppLog.e(TAG, "Missing pinned TLS target for Wi-Fi microphone stream")
                isRunning = false
                try { record.release() } catch (_: Exception) {}
                audioRecord = null
                onStopped()
                return
            }
            serverThread = Thread {
                onStarted(0, token)
                val attachJson = sols.sync.network.protocol.ClientMessage.MicStreamAttach(token).toJson()
                var attempts = 0
                while (isRunning && attempts < 3) {
                    try {
                        val ssl = StreamAuth.openTlsStreamSocket(target, attachJson)
                        if (!isRunning) {
                            ssl.close()
                            break
                        }
                        ssl.soTimeout = 0
                        ssl.tcpNoDelay = true
                        activeClients.add(ssl)
                        Log.i(TAG, "Encrypted TLS microphone stream connected to ${target.host}:${target.port}")
                        break
                    } catch (e: Exception) {
                        attempts++
                        AppLog.w(TAG, "TLS mic stream attach attempt $attempts failed: ${e.message}")
                        if (isRunning && attempts < 3) {
                            try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                        } else if (isRunning) {
                            stop()
                        }
                    }
                }
            }.apply { start() }
        }

        recordThread = Thread {
            try {
                record.startRecording()
                val pcmBuffer = ByteArray(bufferSize)

                while (isRunning) {
                    val readBytes = record.read(pcmBuffer, 0, pcmBuffer.size)
                    if (readBytes > 0 && isRunning) {
                        val iterator = activeClients.iterator()
                        while (iterator.hasNext()) {
                            val client = iterator.next()
                            try {
                                val out = client.getOutputStream()
                                out.write(pcmBuffer, 0, readBytes)
                                out.flush()
                            } catch (_: Exception) {
                                try { client.close() } catch (_: Exception) {}
                                iterator.remove()
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    record.stop()
                } catch (_: Exception) {}
            }
        }.apply { start() }
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false

        try {
            audioRecord?.stop()
        } catch (_: Exception) {}

        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null

        for (client in activeClients) {
            try { client.close() } catch (_: Exception) {}
        }
        activeClients.clear()

        try {
            recordThread?.interrupt()
            recordThread = null
        } catch (_: Exception) {}

        try {
            serverThread?.interrupt()
            serverThread = null
        } catch (_: Exception) {}

        try {
            noiseSuppressor?.release()
        } catch (_: Exception) {}
        noiseSuppressor = null

        try {
            agc?.release()
        } catch (_: Exception) {}
        agc = null

        try {
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null

        onStopped()
    }
}
