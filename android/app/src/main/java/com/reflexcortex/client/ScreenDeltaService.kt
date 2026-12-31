package com.reflexcortex.client

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.math.abs

/**
 * Foreground service (`mediaProjection`) capturing the screen at 360x800 in memory:
 *  - Drops consecutive frames with < 1.5% sampled pixel change.
 *  - Reuses Bitmap, pixel sampling buffer, and ByteArrayOutputStream (never touches disk).
 *  - Encodes changed frames to WebP (quality 65), prefixed with an 8-byte monotonic
 *    timestamp (ms, big-endian), over a persistent TCP_NODELAY WebSocket to /ws/reflex.
 */
class ScreenDeltaService : Service() {

    private val tag = "ScreenDeltaService"

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var wsClient: OkHttpClient? = null
    private var reflexSocket: WebSocket? = null

    // Reused in-memory buffers (zero disk writes, minimal GC pressure)
    private var reusableBitmap: Bitmap? = null
    private val webpStream = ByteArrayOutputStream(24 * 1024)
    private val headerBytes = ByteArray(8)
    private val headerBuf: ByteBuffer = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)

    // Sampled pixel history for < 1.5% delta gating (stride 8 -> 45x100 = 4,500 samples)
    private val sampleCols = CAPTURE_WIDTH / SAMPLE_STRIDE
    private val sampleRows = CAPTURE_HEIGHT / SAMPLE_STRIDE
    private val sampleCount = sampleCols * sampleRows
    private val prevSamples = IntArray(sampleCount)
    private var hasPrevSamples = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(tag, "MediaProjection stopped by system.")
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureNotificationChannel()
        captureThread = HandlerThread("ScreenDeltaCapture").apply { start() }
        captureHandler = Handler(captureThread!!.looper)

        wsClient = OkHttpClient.Builder()
            .socketFactory(TcpNoDelaySocketFactory())
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    Log.e(tag, "Missing MediaProjection grant.")
                    stopSelf()
                    return START_NOT_STICKY
                }

                startForegroundCompat()
                startProjection(resultCode, resultData)
                connectReflexWebSocket()
                AppState.isPaused.set(false)
                AppState.setProjectionReady(true)
                AppState.setStreaming(true)
                AppState.setReflexStatus("Connecting /ws/reflex…")
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        instance = null
        AppState.setStreaming(false)
        AppState.setProjectionReady(false)

        try {
            reflexSocket?.close(1000, "service_destroyed")
        } catch (_: Throwable) {
        }
        reflexSocket = null

        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null

        reusableBitmap?.recycle()
        reusableBitmap = null

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null

        super.onDestroy()
    }

    fun clearQueuedFrames() {
        captureHandler?.removeCallbacksAndMessages(null)
        reflexSocket?.send("""{"type":"clear"}""")
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, data) ?: run {
            stopSelf()
            return
        }
        mediaProjection = projection
        projection.registerCallback(projectionCallback, captureHandler)

        val reader = ImageReader.newInstance(
            CAPTURE_WIDTH,
            CAPTURE_HEIGHT,
            PixelFormat.RGBA_8888,
            2
        )
        imageReader = reader
        reader.setOnImageAvailableListener(::onImageAvailable, captureHandler)

        val densityDpi = resources.displayMetrics.densityDpi
        virtualDisplay = projection.createVirtualDisplay(
            "ReflexDeltaDisplay",
            CAPTURE_WIDTH,
            CAPTURE_HEIGHT,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            captureHandler
        )
    }

    private fun connectReflexWebSocket() {
        val httpBase = AppState.serverUrl.trimEnd('/')
        val wsBase = when {
            httpBase.startsWith("https://") -> "wss://" + httpBase.removePrefix("https://")
            httpBase.startsWith("http://") -> "ws://" + httpBase.removePrefix("http://")
            else -> "ws://$httpBase"
        }
        val url = "$wsBase/ws/reflex"
        val req = Request.Builder().url(url).build()

        reflexSocket?.close(1000, "reconnect")
        reflexSocket = wsClient?.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(tag, "Connected to $url (TCP_NODELAY)")
                AppState.setReflexStatus(if (AppState.isPaused.get()) "STOPPED" else "Streaming")
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (bytes.size <= 8) return
                val echoedTsMs = ByteBuffer.wrap(bytes.toByteArray(0, 8))
                    .order(ByteOrder.BIG_ENDIAN)
                    .long
                val token = bytes.substring(8).utf8()
                AppState.recordRtt(echoedTsMs, token)
                if (!AppState.isPaused.get()) {
                    FastTapService.instance?.enqueueRilToken(token)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                Log.d(tag, "Control message: $text")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(tag, "Reflex WebSocket error", t)
                AppState.setReflexStatus("Disconnected (${t.message})")
            }
        })
    }

    private fun onImageAvailable(reader: ImageReader) {
        var image: Image? = null
        try {
            image = reader.acquireLatestImage() ?: return
            if (AppState.isPaused.get()) return
            val socket = reflexSocket ?: return

            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride

            if (!hasSignificantDelta(buffer, pixelStride, rowStride)) {
                AppState.incrementDroppedFrame()
                return
            }

            val bmp = ensureBitmap(rowStride, pixelStride)
            buffer.rewind()
            bmp.copyPixelsFromBuffer(buffer)

            val cropped = if (bmp.width != CAPTURE_WIDTH) {
                Bitmap.createBitmap(bmp, 0, 0, CAPTURE_WIDTH, CAPTURE_HEIGHT)
            } else {
                bmp
            }

            // Encode in memory to WebP (quality 65) using reused ByteArrayOutputStream
            webpStream.reset()
            val tsMs = SystemClock.elapsedRealtime()
            headerBuf.clear()
            headerBuf.putLong(tsMs)
            webpStream.write(headerBytes, 0, 8)

            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            cropped.compress(format, WEBP_QUALITY, webpStream)
            if (cropped !== bmp) cropped.recycle()

            val payload = webpStream.toByteArray()
            socket.send(payload.toByteString(0, payload.size))
            AppState.incrementSentFrame()
        } catch (t: Throwable) {
            Log.w(tag, "Frame capture/encode error", t)
        } finally {
            image?.close()
        }
    }

    private fun ensureBitmap(rowStride: Int, pixelStride: Int): Bitmap {
        val paddedWidth = (rowStride / pixelStride).coerceAtLeast(CAPTURE_WIDTH)
        val existing = reusableBitmap
        if (existing != null && existing.width == paddedWidth && existing.height == CAPTURE_HEIGHT) {
            return existing
        }
        existing?.recycle()
        return Bitmap.createBitmap(paddedWidth, CAPTURE_HEIGHT, Bitmap.Config.ARGB_8888).also {
            reusableBitmap = it
        }
    }

    /** Returns true if >= 1.5% of sampled pixels changed noticeably since the previous frame. */
    private fun hasSignificantDelta(buffer: ByteBuffer, pixelStride: Int, rowStride: Int): Boolean {
        var changed = 0
        var idx = 0
        val limit = buffer.limit()
        val thresholdCount = (sampleCount * MIN_DELTA_RATIO).toInt().coerceAtLeast(1)

        for (y in 0 until CAPTURE_HEIGHT step SAMPLE_STRIDE) {
            val rowOffset = y * rowStride
            for (x in 0 until CAPTURE_WIDTH step SAMPLE_STRIDE) {
                val pos = rowOffset + x * pixelStride
                if (pos + 2 >= limit) {
                    idx++
                    continue
                }
                val r = buffer.get(pos).toInt() and 0xFF
                val g = buffer.get(pos + 1).toInt() and 0xFF
                val b = buffer.get(pos + 2).toInt() and 0xFF
                val packed = (r shl 16) or (g shl 8) or b

                if (hasPrevSamples) {
                    val prev = prevSamples[idx]
                    val dr = abs(r - ((prev ushr 16) and 0xFF))
                    val dg = abs(g - ((prev ushr 8) and 0xFF))
                    val db = abs(b - (prev and 0xFF))
                    if (dr + dg + db > PIXEL_DIFF_THRESHOLD) {
                        changed++
                    }
                }
                prevSamples[idx] = packed
                idx++
            }
        }

        if (!hasPrevSamples) {
            hasPrevSamples = true
            return true
        }
        return changed >= thresholdCount
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Reflex + Cortex v2")
            .setContentText("Streaming 360x800 deltas to ${AppState.serverUrl}")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
    }

    private class TcpNoDelaySocketFactory : SocketFactory() {
        private val delegate = getDefault()
        private fun configure(s: Socket): Socket = s.apply { tcpNoDelay = true }
        override fun createSocket(): Socket = configure(delegate.createSocket())
        override fun createSocket(host: String?, port: Int): Socket =
            configure(delegate.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            configure(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress?, port: Int): Socket =
            configure(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            configure(delegate.createSocket(address, port, localAddress, localPort))
    }

    companion object {
        @Volatile
        var instance: ScreenDeltaService? = null
            private set

        const val ACTION_START = "com.reflexcortex.client.ACTION_START_PROJECTION"
        const val ACTION_STOP = "com.reflexcortex.client.ACTION_STOP_PROJECTION"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "reflex_screen_delta"
        private const val NOTIFICATION_ID = 2001

        const val CAPTURE_WIDTH = 360
        const val CAPTURE_HEIGHT = 800
        private const val WEBP_QUALITY = 65
        private const val SAMPLE_STRIDE = 8
        private const val MIN_DELTA_RATIO = 0.015f // 1.5%
        private const val PIXEL_DIFF_THRESHOLD = 24
    }
}
