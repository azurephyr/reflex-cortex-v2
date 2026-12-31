package com.reflexcortex.client

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lightweight on-device Silero VAD (CPU ONNX Runtime, optional asset `silero_vad.onnx`)
 * paired with a zero-allocation RMS+ZCR fallback detector, plus a preloaded <100 ms
 * local PCM acknowledgment chime played immediately on speech start.
 */
class LocalVadAndCue(private val context: Context) {

    private val tag = "LocalVadAndCue"
    private val sampleRate = 16000
    private val frameSamples = 320 // 20 ms at 16 kHz

    // Silero VAD ONNX state (used when app/src/main/assets/silero_vad.onnx is bundled)
    private var ortEnv: OrtEnvironment? = null
    private var ortSession: OrtSession? = null
    private val sileroWindow = FloatArray(512)
    private var sileroWindowFill = 0
    private val sileroState = FloatArray(2 * 1 * 128) // [2, 1, 128]
    private val srArray = longArrayOf(sampleRate.toLong())

    // Reusable float conversion buffer for zero-GC audio loop
    private val floatFrame = FloatArray(frameSamples)

    // Preloaded short PCM acknowledgment cue (45 ms soft chime at 24 kHz)
    private val cueSampleRate = 24000
    private val cuePcm: ShortArray = synthesizeAckChime(cueSampleRate, durationMs = 45)
    private var cueTrack: AudioTrack? = null

    // Hysteresis parameters
    private var isSpeaking = false
    private var speechFrames = 0
    private var silenceFrames = 0
    private val speechStartFrames = 2   // 40 ms
    private val speechEndFrames = 18    // 360 ms
    private var noiseFloorRms = 0.006f

    enum class VadEvent {
        NONE,
        SPEECH_START,
        SPEECH_END
    }

    init {
        initSileroIfAvailable()
        initPreloadedCueTrack()
    }

    private fun initSileroIfAvailable() {
        try {
            val assetNames = context.assets.list("") ?: emptyArray()
            if (!assetNames.contains(SILERO_ASSET_NAME)) {
                Log.i(tag, "$SILERO_ASSET_NAME not found in assets; using fast RMS+ZCR VAD.")
                return
            }
            val modelBytes = context.assets.open(SILERO_ASSET_NAME).use { it.readBytes() }
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(1)
                setInterOpNumThreads(1)
            }
            ortEnv = env
            ortSession = env.createSession(modelBytes, opts)
            Log.i(tag, "Loaded Silero VAD ONNX model (${modelBytes.size / 1024} KB).")
        } catch (t: Throwable) {
            Log.w(tag, "Silero VAD init failed; falling back to RMS+ZCR VAD.", t)
            ortSession = null
            ortEnv = null
        }
    }

    private fun initPreloadedCueTrack() {
        val byteLen = cuePcm.size * 2
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(cueSampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(byteLen)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        track.write(cuePcm, 0, cuePcm.size, AudioTrack.WRITE_BLOCKING)
        cueTrack = track
    }

    /** Plays the preloaded static PCM cue immediately (< 100 ms, typically ~5–15 ms). */
    fun playInstantAckCue() {
        val track = cueTrack ?: return
        try {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.stop()
            }
            track.reloadStaticData()
            track.play()
        } catch (t: Throwable) {
            Log.w(tag, "Instant cue playback failed", t)
        }
    }

    /** Process one 20 ms 16 kHz 16-bit mono PCM frame (320 samples / 640 bytes). */
    fun processFrame(pcmShorts: ShortArray, sampleCount: Int): VadEvent {
        val count = minOf(sampleCount, frameSamples)
        for (i in 0 until count) {
            floatFrame[i] = pcmShorts[i] / 32768f
        }

        val prob = runSileroProbability(floatFrame, count) ?: runEnergyZcrScore(floatFrame, count)
        val detected = prob >= VAD_THRESHOLD

        if (detected) {
            silenceFrames = 0
            speechFrames++
            if (!isSpeaking && speechFrames >= speechStartFrames) {
                isSpeaking = true
                return VadEvent.SPEECH_START
            }
        } else {
            speechFrames = 0
            if (isSpeaking) {
                silenceFrames++
                if (silenceFrames >= speechEndFrames) {
                    isSpeaking = false
                    silenceFrames = 0
                    return VadEvent.SPEECH_END
                }
            }
        }
        return VadEvent.NONE
    }

    private fun runSileroProbability(samples: FloatArray, count: Int): Float? {
        val env = ortEnv ?: return null
        val session = ortSession ?: return null

        var lastProb = 0f
        var executed = false
        for (i in 0 until count) {
            sileroWindow[sileroWindowFill++] = samples[i]
            if (sileroWindowFill == sileroWindow.size) {
                sileroWindowFill = 0
                executed = true
                lastProb = evalSileroChunk(env, session)
            }
        }
        return if (executed) lastProb else if (isSpeaking) 0.65f else 0.1f
    }

    private fun evalSileroChunk(env: OrtEnvironment, session: OrtSession): Float {
        var inputTensor: OnnxTensor? = null
        var stateTensor: OnnxTensor? = null
        var srTensor: OnnxTensor? = null
        var result: OrtSession.Result? = null
        return try {
            inputTensor = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(sileroWindow),
                longArrayOf(1L, sileroWindow.size.toLong())
            )
            stateTensor = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(sileroState),
                longArrayOf(2L, 1L, 128L)
            )
            srTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(srArray), longArrayOf())

            val inputs = mapOf(
                "input" to inputTensor,
                "state" to stateTensor,
                "sr" to srTensor
            )
            result = session.run(inputs)
            val outProb = (result[0].value as Array<FloatArray>)[0][0]
            val outState = result[1].value as Array<Array<FloatArray>>
            var idx = 0
            for (d0 in 0 until 2) {
                for (d2 in 0 until 128) {
                    sileroState[idx++] = outState[d0][0][d2]
                }
            }
            outProb
        } catch (t: Throwable) {
            Log.w(tag, "Silero chunk eval error", t)
            runEnergyZcrScore(sileroWindow, sileroWindow.size)
        } finally {
            result?.close()
            inputTensor?.close()
            stateTensor?.close()
            srTensor?.close()
        }
    }

    private fun runEnergyZcrScore(samples: FloatArray, count: Int): Float {
        var sumSq = 0f
        var zc = 0
        var prev = samples[0]
        for (i in 0 until count) {
            val s = samples[i]
            sumSq += s * s
            if ((s >= 0f && prev < 0f) || (s < 0f && prev >= 0f)) zc++
            prev = s
        }
        val rms = sqrt(sumSq / count.coerceAtLeast(1))
        val zcr = zc.toFloat() / count.coerceAtLeast(1)
        if (!isSpeaking && rms < noiseFloorRms * 1.8f) {
            noiseFloorRms = noiseFloorRms * 0.96f + rms * 0.04f
        }
        val threshold = (noiseFloorRms * 3.0f).coerceIn(0.015f, 0.08f)
        val voiced = rms >= threshold && zcr in 0.01f..0.45f
        return if (voiced) 0.9f else 0.1f
    }

    fun release() {
        try {
            cueTrack?.release()
            cueTrack = null
            ortSession?.close()
            ortSession = null
            ortEnv?.close()
            ortEnv = null
        } catch (t: Throwable) {
            Log.w(tag, "Error releasing VAD/cue resources", t)
        }
    }

    private fun synthesizeAckChime(sr: Int, durationMs: Int): ShortArray {
        val total = (sr * durationMs) / 1000
        val out = ShortArray(total)
        val freqStart = 660.0
        val freqEnd = 880.0
        for (i in 0 until total) {
            val t = i.toDouble() / sr
            val progress = i.toDouble() / total
            val freq = freqStart + (freqEnd - freqStart) * progress
            val attack = (i.toDouble() / (sr * 0.004)).coerceAtMost(1.0)
            val decay = exp(-progress * 3.8)
            val sample = sin(2.0 * PI * freq * t) * attack * decay * 0.30
            out[i] = (sample * Short.MAX_VALUE).toInt().coerceIn(
                Short.MIN_VALUE.toInt(),
                Short.MAX_VALUE.toInt()
            ).toShort()
        }
        return out
    }

    companion object {
        private const val SILERO_ASSET_NAME = "silero_vad.onnx"
        private const val VAD_THRESHOLD = 0.50f
    }
}
