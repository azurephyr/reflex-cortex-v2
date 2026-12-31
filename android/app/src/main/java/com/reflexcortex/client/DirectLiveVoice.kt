package com.reflexcortex.client

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

/**
 * Direct phone -> gemini-4-live (v1beta) voice stream with zero Python audio proxy hop.
 *
 * - Fetches a short-lived ephemeral token from POST /token and refreshes before expiry.
 * - Connects directly to gemini-4-live with thinking_level="MINIMAL" and
 *   automatic_activity_detection disabled.
 * - Streams 20 ms 16 kHz PCM frames (320 samples / 640 bytes) upstream.
 * - Uses LocalVadAndCue to send ActivityStart / ActivityEnd and play a preloaded cue in <100 ms.
 * - Drops empty or <= 4-byte leading all-zero PCM frames before writing 24 kHz audio to AudioTrack.
 */
class DirectLiveVoice(private val context: Context) {

    private val tag = "DirectLiveVoice"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .socketFactory(TcpNoDelaySocketFactory())
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val running = AtomicBoolean(false)
    private var liveSocket: WebSocket? = null
    private var micJob: Job? = null
    private var refreshJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var vadAndCue: LocalVadAndCue? = null

    @Volatile
    private var activeToken: TokenPayload? = null

    data class TokenPayload(
        val token: String,
        val model: String,
        val apiVersion: String,
        val wsUrl: String,
        val expiresAtMs: Long,
        val refreshAfterMs: Long,
        val isMock: Boolean
    )

    fun start() {
        if (!running.compareAndSet(false, true)) return
        AppState.setVoiceActive(true)
        AppState.setVoiceStatus("Fetching token…")

        vadAndCue = LocalVadAndCue(context)
        initAudioTrack()

        scope.launch {
            val token = fetchEphemeralToken()
            if (token == null) {
                AppState.setVoiceStatus("Token fetch failed")
                stop()
                return@launch
            }
            activeToken = token
            if (token.isMock) {
                AppState.setVoiceStatus("Mock token (no live audio key)")
                startMicCaptureLoop(sendToSocket = false)
            } else {
                connectLiveSocket(token)
                scheduleTokenRefresh(token)
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        micJob?.cancel()
        micJob = null
        refreshJob?.cancel()
        refreshJob = null

        liveSocket?.close(1000, "client_stop")
        liveSocket = null

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Throwable) {
        }
        audioRecord = null

        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Throwable) {
        }
        audioTrack = null

        vadAndCue?.release()
        vadAndCue = null

        AppState.setVoiceActive(false)
        AppState.setVoiceStatus("Disconnected")
    }

    private fun fetchEphemeralToken(): TokenPayload? {
        val url = "${AppState.serverUrl.trimEnd('/')}/token"
        val req = Request.Builder()
            .url(url)
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.e(tag, "POST /token HTTP ${resp.code}")
                    return null
                }
                val json = JSONObject(resp.body?.string() ?: return null)
                TokenPayload(
                    token = json.getString("token"),
                    model = json.optString("model", "models/gemini-4-live"),
                    apiVersion = json.optString("api_version", "v1beta"),
                    wsUrl = json.getString("ws_url"),
                    expiresAtMs = json.optLong("expires_at_ms", 0L),
                    refreshAfterMs = json.optLong("refresh_after_ms", System.currentTimeMillis() + 600_000L),
                    isMock = json.optBoolean("is_mock", false)
                )
            }
        } catch (t: Throwable) {
            Log.e(tag, "Failed to fetch ephemeral token from $url", t)
            null
        }
    }

    private fun scheduleTokenRefresh(token: TokenPayload) {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val delayMs = (token.refreshAfterMs - System.currentTimeMillis()).coerceAtLeast(15_000L)
            delay(delayMs)
            if (!running.get()) return@launch
            AppState.setVoiceStatus("Refreshing token…")
            val next = fetchEphemeralToken()
            if (next != null && !next.isMock && running.get()) {
                activeToken = next
                liveSocket?.close(1000, "token_refresh")
                connectLiveSocket(next)
                scheduleTokenRefresh(next)
            }
        }
    }

    private fun connectLiveSocket(token: TokenPayload) {
        AppState.setVoiceStatus("Connecting gemini-4-live…")
        val wsUrlWithToken = "${token.wsUrl}?access_token=${token.token}"
        val req = Request.Builder().url(wsUrlWithToken).build()
        liveSocket = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(tag, "Connected directly to gemini-4-live (${token.apiVersion})")
                sendSetupMessage(webSocket, token.model)
                AppState.setVoiceStatus("Live (direct)")
                startMicCaptureLoop(sendToSocket = true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerJson(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(tag, "Live socket closing: $code $reason")
                webSocket.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(tag, "Live socket error", t)
                if (running.get()) {
                    AppState.setVoiceStatus("Socket error: ${t.message}")
                }
            }
        })
    }

    private fun sendSetupMessage(ws: WebSocket, model: String) {
        val setup = JSONObject().put(
            "setup",
            JSONObject()
                .put("model", model)
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
                )
                .put(
                    "realtimeInputConfig",
                    JSONObject().put(
                        "automaticActivityDetection",
                        JSONObject().put("disabled", true)
                    )
                )
        )
        ws.send(setup.toString())
    }

    private fun sendActivitySignal(eventKey: String) {
        val ws = liveSocket ?: return
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(eventKey, JSONObject())
        )
        ws.send(msg.toString())
    }

    private fun sendAudioFrame(pcmBytes: ByteArray, length: Int) {
        val ws = liveSocket ?: return
        val b64 = Base64.encodeToString(pcmBytes, 0, length, Base64.NO_WRAP)
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", b64)
            )
        )
        ws.send(msg.toString())
    }

    private fun initAudioTrack() {
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, 4800))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().also { it.play() }
    }

    @SuppressLint("MissingPermission")
    private fun startMicCaptureLoop(sendToSocket: Boolean) {
        micJob?.cancel()
        micJob = scope.launch(Dispatchers.Default) {
            val sampleRate = 16000
            val frameSamples = 320 // 20 ms at 16 kHz
            val frameBytes = frameSamples * 2 // 640 bytes
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, frameBytes * 4)
            )
            audioRecord = recorder

            val pcmShorts = ShortArray(frameSamples)
            val pcmBytes = ByteArray(frameBytes)
            val vad = vadAndCue ?: return@launch

            try {
                recorder.startRecording()
                while (isActive && running.get()) {
                    val read = recorder.read(pcmShorts, 0, frameSamples, AudioRecord.READ_BLOCKING)
                    if (read <= 0) continue

                    when (vad.processFrame(pcmShorts, read)) {
                        LocalVadAndCue.VadEvent.SPEECH_START -> {
                            vad.playInstantAckCue()
                            if (sendToSocket) sendActivitySignal("activityStart")
                        }
                        LocalVadAndCue.VadEvent.SPEECH_END -> {
                            if (sendToSocket) sendActivitySignal("activityEnd")
                        }
                        LocalVadAndCue.VadEvent.NONE -> Unit
                    }

                    if (sendToSocket) {
                        var byteIdx = 0
                        for (i in 0 until read) {
                            val s = pcmShorts[i].toInt()
                            pcmBytes[byteIdx++] = (s and 0xFF).toByte()
                            pcmBytes[byteIdx++] = ((s shr 8) and 0xFF).toByte()
                        }
                        sendAudioFrame(pcmBytes, byteIdx)
                    }
                }
            } catch (t: Throwable) {
                Log.e(tag, "Mic capture loop failed", t)
            } finally {
                try {
                    recorder.stop()
                    recorder.release()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun handleServerJson(text: String) {
        try {
            val root = JSONObject(text)
            val serverContent = root.optJSONObject("serverContent") ?: return
            val modelTurn = serverContent.optJSONObject("modelTurn") ?: return
            val parts = modelTurn.optJSONArray("parts") ?: return

            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val inlineData = part.optJSONObject("inlineData") ?: continue
                val mime = inlineData.optString("mimeType", "")
                if (!mime.startsWith("audio/pcm")) continue
                val b64 = inlineData.optString("data", "")
                if (b64.isEmpty()) continue
                val pcm = Base64.decode(b64, Base64.DEFAULT)
                writeCleanPcmToTrack(pcm)
            }
        } catch (t: Throwable) {
            Log.w(tag, "Failed to parse live server JSON", t)
        }
    }

    /**
     * Drop empty or <= 4-byte leading all-zero PCM frames before writing incoming
     * 24 kHz audio to AudioTrack (avoids click/stall artifacts on Helio G81 AudioFlinger).
     */
    private fun writeCleanPcmToTrack(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        if (pcm.size <= 4) {
            var allZero = true
            for (b in pcm) {
                if (b.toInt() != 0) {
                    allZero = false
                    break
                }
            }
            if (allZero) return
        }
        audioTrack?.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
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
}
