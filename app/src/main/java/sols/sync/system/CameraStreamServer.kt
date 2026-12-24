package sols.sync.system

import sols.sync.AppLog
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.*
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class CameraStreamServer(
    private val context: Context,
    private val isFrontCamera: Boolean = false,
    private val width: Int = 640,
    private val height: Int = 480,
    private val targetFps: Int = 30,
    private val rotation: Int = 0,
    private val useAdb: Boolean = false,
    private val tlsTarget: StreamAuth.TlsStreamTarget? = null,
    /** Only these peers may connect on the local ADB loopback listener. */
    private val isAllowedPeer: (java.net.InetAddress) -> Boolean,
    private val onStarted: (port: Int, token: String) -> Unit,
    private val onStopped: () -> Unit
) {
    companion object {
        private const val TAG = "CameraStreamServer"
    }

    /** Secret presented on the stream handshake. */
    private val token: String = StreamAuth.newToken()

    private var serverSocket: ServerSocket? = null
    private val clients = ConcurrentHashMap.newKeySet<ClientHandler>()
    private var serverThread: Thread? = null
    @Volatile
    private var isRunning = false

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile
    private var isProcessing = false

    fun start() {
        if (isRunning) return
        isRunning = true

        if (useAdb) {
            // ADB mode: bind strictly to 127.0.0.1 so the stream is never exposed on Wi-Fi.
            serverThread = Thread {
                try {
                    val server = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
                    serverSocket = server
                    val port = server.localPort
                    Log.i(TAG, "ADB MJPEG Server started on 127.0.0.1:$port")
                    onStarted(port, token)

                    while (isRunning) {
                        val socket = server.accept()
                        handleClient(socket)
                    }
                } catch (e: Exception) {
                    Log.i(TAG, "Server socket closed: ${e.message}")
                }
            }.apply { start() }
        } else {
            val target = tlsTarget
            if (target == null) {
                AppLog.e(TAG, "Missing pinned TLS target for Wi-Fi camera stream")
                isRunning = false
                onStopped()
                return
            }
            serverThread = Thread {
                // Announce token over the encrypted control channel first so the desktop
                // registers its stream slot before we dial `:8080`.
                onStarted(0, token)
                val attachJson = sols.sync.network.protocol.ClientMessage.CameraStreamAttach(token).toJson()
                var attempts = 0
                while (isRunning && attempts < 3) {
                    try {
                        val ssl = StreamAuth.openTlsStreamSocket(target, attachJson)
                        if (!isRunning) {
                            ssl.close()
                            break
                        }
                        ssl.sendBufferSize = 524288
                        ssl.soTimeout = 0
                        val client = ClientHandler(ssl)
                        clients.add(client)
                        Log.i(TAG, "Encrypted TLS camera stream connected to ${target.host}:${target.port}")
                        break
                    } catch (e: Exception) {
                        attempts++
                        AppLog.w(TAG, "TLS camera stream attach attempt $attempts failed: ${e.message}")
                        if (isRunning && attempts < 3) {
                            try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                        } else if (isRunning) {
                            onStopped()
                        }
                    }
                }
            }.apply { start() }
        }

        // Start background thread for camera
        cameraThread = HandlerThread("CameraThread").apply { start() }
        cameraHandler = Handler(cameraThread!!.looper)

        startCamera()
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false

        // Close server socket and clients
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null

        for (client in clients) {
            client.stop()
        }
        clients.clear()

        // Stop camera
        stopCamera()

        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null

        executor.shutdown()
        onStopped()
    }

    @SuppressLint("MissingPermission")
    private fun startCamera() {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val cameraId = findCameraId(manager) ?: return
            val chars = manager.getCameraCharacteristics(cameraId)
            val bestSize = findBestSize(chars, width, height)
            val finalWidth = bestSize.width
            val finalHeight = bestSize.height
            Log.i(TAG, "Target resolution: ${width}x${height}, chosen size: ${finalWidth}x${finalHeight}")

            imageReader = ImageReader.newInstance(finalWidth, finalHeight, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        if (isRunning && clients.isNotEmpty()) {
                            val buffer = image.planes[0].buffer
                            val bytes = ByteArray(buffer.remaining())
                            buffer.get(bytes)
                            broadcastFrame(bytes)
                        }
                    } catch (e: Exception) {
                        AppLog.e(TAG, "Error processing camera image", e)
                    } finally {
                        image.close()
                    }
                }, cameraHandler)
            }

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createCaptureSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, Handler(Looper.getMainLooper()))

        } catch (e: Exception) {
            AppLog.e(TAG, "Failed to start camera", e)
        }
    }

    private fun stopCamera() {
        try {
            captureSession?.stopRepeating()
            captureSession?.close()
        } catch (_: Exception) {}
        captureSession = null

        try {
            cameraDevice?.close()
        } catch (_: Exception) {}
        cameraDevice = null

        try {
            imageReader?.close()
        } catch (_: Exception) {}
        imageReader = null
    }

    private fun findCameraId(manager: CameraManager): String? {
        val targetFacing = if (isFrontCamera) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        for (id in manager.cameraIdList) {
            val chars = manager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing == targetFacing) {
                return id
            }
        }
        return manager.cameraIdList.firstOrNull()
    }

    private fun findBestSize(chars: CameraCharacteristics, targetWidth: Int, targetHeight: Int): android.util.Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.JPEG) ?: emptyArray()

        for (size in sizes) {
            if (size.width == targetWidth && size.height == targetHeight) {
                return size
            }
        }

        val targetRatio = targetWidth.toDouble() / targetHeight.toDouble()
        var bestSize = sizes.firstOrNull() ?: android.util.Size(640, 480)
        var minDiff = Double.MAX_VALUE

        for (size in sizes) {
            val ratio = size.width.toDouble() / size.height.toDouble()
            val ratioDiff = Math.abs(ratio - targetRatio)
            val areaDiff = Math.abs((size.width * size.height) - (targetWidth * targetHeight))

            val score = ratioDiff * 1000000.0 + areaDiff
            if (score < minDiff) {
                minDiff = score
                bestSize = size
            }
        }
        return bestSize
    }

    private fun findBestFpsRange(chars: CameraCharacteristics, targetFps: Int): android.util.Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        var bestRange: android.util.Range<Int>? = null
        var bestDiff = Int.MAX_VALUE
        for (range in ranges) {
            val diff = Math.abs(range.upper - targetFps)
            if (diff < bestDiff) {
                bestDiff = diff
                bestRange = range
            } else if (diff == bestDiff) {
                if (bestRange == null || Math.abs(range.lower - targetFps) < Math.abs(bestRange.lower - targetFps)) {
                    bestRange = range
                }
            }
        }
        return bestRange
    }

    private fun createCaptureSession() {
        val camera = cameraDevice ?: return
        val reader = imageReader ?: return
        val surface = reader.surface

        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                
                // Set target FPS range dynamically
                val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val chars = manager.getCameraCharacteristics(camera.id)
                val fpsRange = findBestFpsRange(chars, targetFps)
                if (fpsRange != null) {
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                }

                // Hardware JPEG rotation
                set(CaptureRequest.JPEG_ORIENTATION, rotation)
                
                // Lower JPEG quality to ensure smooth 30fps streaming even at 4K resolution
                set(CaptureRequest.JPEG_QUALITY, 50.toByte())
            }

            camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    try {
                        session.setRepeatingRequest(builder.build(), null, cameraHandler)
                    } catch (e: Exception) {
                        AppLog.e(TAG, "Failed to set repeating request", e)
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    AppLog.e(TAG, "Configure failed")
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            AppLog.e(TAG, "Failed to create capture session", e)
        }
    }

    private fun handleClient(socket: Socket) {
        Thread {
            try {
                socket.tcpNoDelay = true
                socket.sendBufferSize = 524288
                socket.soTimeout = 5000
                if (!isAllowedPeer(socket.inetAddress)) {
                    AppLog.w(TAG, "Rejected connection from unexpected address")
                    socket.close()
                    return@Thread
                }
                val input = socket.getInputStream().bufferedReader()
                val line = StreamAuth.readLineLimited(input, 512) ?: return@Thread
                val path = line.removePrefix("GET /").substringBefore(' ')
                if (line.startsWith("GET /") && StreamAuth.matches(path, token)) {
                    socket.soTimeout = 0
                    val client = ClientHandler(socket)
                    clients.add(client)
                    Log.i(TAG, "Client connected: ${socket.remoteSocketAddress}. Active clients: ${clients.size}")
                } else {
                    AppLog.w(TAG, "Rejected unauthenticated stream request")
                    try { socket.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()) } catch (_: Exception) {}
                    socket.close()
                }
            } catch (e: Exception) {
                try { socket.close() } catch (_: Exception) {}
            }
        }.start()
    }

    private fun broadcastFrame(jpeg: ByteArray) {
        val iterator = clients.iterator()
        val now = System.currentTimeMillis()
        while (iterator.hasNext()) {
            val client = iterator.next()
            
            // Watchdog check: only disconnect if client write has been blocked for > 15 seconds
            val writeStart = client.lastWriteStart
            if (writeStart > 0 && (now - writeStart > 15000)) {
                AppLog.w(TAG, "Client write timed out (>15s), disconnecting: ${client.socket.remoteSocketAddress}")
                client.stop()
                iterator.remove()
                continue
            }

            if (client.socket.isClosed || !client.isRunning || client.socket.isOutputShutdown) {
                client.stop()
                iterator.remove()
                Log.i(TAG, "Client disconnected. Active clients: ${clients.size}")
                continue
            }
            client.offerFrame(jpeg)
        }
    }

    class ClientHandler(val socket: Socket) {
        private val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>(1)
        private var thread: Thread? = null
        @Volatile var isRunning = true
        @Volatile var lastWriteStart: Long = 0

        init {
            thread = Thread {
                try {
                    val out = java.io.BufferedOutputStream(socket.getOutputStream(), 65536)
                    // Write HTTP headers
                    out.write(
                        ("HTTP/1.1 200 OK\r\n" +
                         "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                         "Connection: close\r\n" +
                         "Pragma: no-cache\r\n" +
                         "Cache-Control: no-cache, no-store, must-revalidate\r\n\r\n").toByteArray()
                    )
                    out.flush()

                    val boundaryPrefix = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ".toByteArray()
                    val crlf2 = "\r\n\r\n".toByteArray()

                    while (isRunning) {
                        val jpeg = queue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                        lastWriteStart = System.currentTimeMillis()
                        out.write(boundaryPrefix)
                        out.write(jpeg.size.toString().toByteArray())
                        out.write(crlf2)
                        out.write(jpeg)
                        out.write(crlf2)
                        out.flush()
                        lastWriteStart = 0
                    }
                } catch (_: Exception) {
                } finally {
                    isRunning = false
                    lastWriteStart = 0
                    try { socket.close() } catch (_: Exception) {}
                }
            }.apply { start() }
        }

        fun offerFrame(jpeg: ByteArray) {
            while (queue.size >= 1) {
                queue.poll()
            }
            queue.offer(jpeg)
        }

        fun stop() {
            isRunning = false
            thread?.interrupt()
            try { socket.close() } catch (_: Exception) {}
        }
    }


}
