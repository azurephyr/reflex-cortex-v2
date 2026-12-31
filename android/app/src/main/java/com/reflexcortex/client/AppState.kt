package com.reflexcortex.client

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

object AppState {
    @Volatile
    var serverUrl: String = ReflexApp.DEFAULT_SERVER_URL

    val isPaused = AtomicBoolean(false)

    private val _isStreaming = MutableStateFlow(false)
    val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _isVoiceActive = MutableStateFlow(false)
    val isVoiceActive: StateFlow<Boolean> = _isVoiceActive.asStateFlow()

    private val _isAccessibilityReady = MutableStateFlow(false)
    val isAccessibilityReady: StateFlow<Boolean> = _isAccessibilityReady.asStateFlow()

    private val _isProjectionReady = MutableStateFlow(false)
    val isProjectionReady: StateFlow<Boolean> = _isProjectionReady.asStateFlow()

    private val _lastRttMs = MutableStateFlow<Long>(-1L)
    val lastRttMs: StateFlow<Long> = _lastRttMs.asStateFlow()

    private val _lastToken = MutableStateFlow("—")
    val lastToken: StateFlow<String> = _lastToken.asStateFlow()

    private val _voiceStatus = MutableStateFlow("Disconnected")
    val voiceStatus: StateFlow<String> = _voiceStatus.asStateFlow()

    private val _reflexStatus = MutableStateFlow("Idle")
    val reflexStatus: StateFlow<String> = _reflexStatus.asStateFlow()

    private val _droppedFrames = MutableStateFlow(0L)
    val droppedFrames: StateFlow<Long> = _droppedFrames.asStateFlow()

    private val _sentFrames = MutableStateFlow(0L)
    val sentFrames: StateFlow<Long> = _sentFrames.asStateFlow()

    fun setStreaming(active: Boolean) {
        _isStreaming.value = active
        if (!active) _reflexStatus.value = if (isPaused.get()) "Paused (STOP)" else "Idle"
    }

    fun setVoiceActive(active: Boolean) {
        _isVoiceActive.value = active
    }

    fun setAccessibilityReady(ready: Boolean) {
        _isAccessibilityReady.value = ready
    }

    fun setProjectionReady(ready: Boolean) {
        _isProjectionReady.value = ready
    }

    fun setVoiceStatus(status: String) {
        _voiceStatus.value = status
    }

    fun setReflexStatus(status: String) {
        _reflexStatus.value = status
    }

    fun recordRtt(echoedTimestampMs: Long, token: String) {
        val nowMs = SystemClock.elapsedRealtime()
        if (echoedTimestampMs in 1..nowMs) {
            _lastRttMs.value = nowMs - echoedTimestampMs
        }
        _lastToken.value = token
    }

    fun incrementDroppedFrame() {
        _droppedFrames.value = _droppedFrames.value + 1L
    }

    fun incrementSentFrame() {
        _sentFrames.value = _sentFrames.value + 1L
    }

    fun triggerEmergencyStop() {
        isPaused.set(true)
        _reflexStatus.value = "STOPPED"
        FastTapService.instance?.cancelAndClear()
        ScreenDeltaService.instance?.clearQueuedFrames()
    }

    fun resumeStreaming() {
        isPaused.set(false)
        if (_isStreaming.value) {
            _reflexStatus.value = "Streaming"
        }
    }
}
