package com.reflexcortex.client

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AccessibilityService executing compact RIL tokens from /ws/reflex:
 *   - «tap!x,y»             (360x800 * 2f -> clamped 0..719, 0..1599, 35 ms stroke)
 *   - «swipe!x1,y1,x2,y2,ms» (coordinates * 2f -> clamped)
 *   - «back»                (GLOBAL_ACTION_BACK)
 *   - «home»                (GLOBAL_ACTION_HOME)
 *   - «wait»                (no-op)
 *
 * Also renders a persistent floating STOP overlay (TYPE_ACCESSIBILITY_OVERLAY)
 * that cancels running gestures, pauses frame streaming, and clears queued tokens.
 */
class FastTapService : AccessibilityService() {

    private val tag = "FastTapService"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tokenQueue = ConcurrentLinkedQueue<String>()
    private val gestureInFlight = AtomicBoolean(false)

    private var windowManager: WindowManager? = null
    private var stopOverlayView: View? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AppState.setAccessibilityReady(true)
        showStopOverlay()
        Log.i(tag, "FastTapService connected; STOP overlay active.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Zero UI tree scraping to keep CPU and RAM tiny on Helio G81-Ultra.
    }

    override fun onInterrupt() {
        cancelAndClear()
    }

    override fun onDestroy() {
        instance = null
        AppState.setAccessibilityReady(false)
        removeStopOverlay()
        super.onDestroy()
    }

    fun enqueueRilToken(rawToken: String) {
        if (AppState.isPaused.get()) return
        tokenQueue.offer(rawToken.trim())
        mainHandler.post(::drainNextToken)
    }

    fun cancelAndClear() {
        tokenQueue.clear()
        mainHandler.removeCallbacksAndMessages(null)
        gestureInFlight.set(false)
        Log.w(tag, "Emergency STOP: cleared token queue and cancelled pending gestures.")
    }

    private fun drainNextToken() {
        if (AppState.isPaused.get()) {
            tokenQueue.clear()
            return
        }
        if (gestureInFlight.get()) return
        val token = tokenQueue.poll() ?: return
        executeRilToken(token)
    }

    private fun executeRilToken(token: String) {
        TAP_REGEX.matchEntire(token)?.let { match ->
            val x = (match.groupValues[1].toFloat() * SCALE_FACTOR).coerceIn(0f, MAX_X)
            val y = (match.groupValues[2].toFloat() * SCALE_FACTOR).coerceIn(0f, MAX_Y)
            dispatchTap(x, y)
            return
        }

        SWIPE_REGEX.matchEntire(token)?.let { match ->
            val x1 = (match.groupValues[1].toFloat() * SCALE_FACTOR).coerceIn(0f, MAX_X)
            val y1 = (match.groupValues[2].toFloat() * SCALE_FACTOR).coerceIn(0f, MAX_Y)
            val x2 = (match.groupValues[3].toFloat() * SCALE_FACTOR).coerceIn(0f, MAX_X)
            val y2 = (match.groupValues[4].toFloat() * SCALE_FACTOR).coerceIn(0f, MAX_Y)
            val ms = match.groupValues[5].toLong().coerceIn(50L, 2000L)
            dispatchSwipe(x1, y1, x2, y2, ms)
            return
        }

        when (token) {
            "«back»" -> {
                performGlobalAction(GLOBAL_ACTION_BACK)
                drainNextToken()
            }
            "«home»" -> {
                performGlobalAction(GLOBAL_ACTION_HOME)
                drainNextToken()
            }
            "«wait»" -> {
                drainNextToken()
            }
            else -> {
                Log.d(tag, "Ignoring unrecognized RIL token: $token")
                drainNextToken()
            }
        }
    }

    private fun dispatchTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchWithCallback(gesture)
    }

    private fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchWithCallback(gesture)
    }

    private fun dispatchWithCallback(gesture: GestureDescription) {
        if (!gestureInFlight.compareAndSet(false, true)) return
        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    gestureInFlight.set(false)
                    mainHandler.post(::drainNextToken)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    gestureInFlight.set(false)
                    mainHandler.post(::drainNextToken)
                }
            },
            mainHandler
        )
        if (!accepted) {
            gestureInFlight.set(false)
            Log.w(tag, "Gesture rejected by system.")
        }
    }

    private fun showStopOverlay() {
        if (stopOverlayView != null) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val button = TextView(this).apply {
            text = getString(R.string.stop_label)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.ic_stop)
            setPadding(28, 16, 28, 16)
            setOnClickListener {
                AppState.triggerEmergencyStop()
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 180
        }

        // Allow dragging the floating STOP pill vertically/horizontally
        button.setOnTouchListener(object : View.OnTouchListener {
            private var startX = 0
            private var startY = 0
            private var touchX = 0f
            private var touchY = 0f
            private var moved = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = params.x
                        startY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        moved = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (touchX - event.rawX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (kotlin.math.abs(dx) > 10 || kotlin.math.abs(dy) > 10) moved = true
                        params.x = startX + dx
                        params.y = startY + dy
                        wm.updateViewLayout(button, params)
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) v.performClick()
                        return true
                    }
                }
                return false
            }
        })

        try {
            wm.addView(button, params)
            stopOverlayView = button
        } catch (t: Throwable) {
            Log.e(tag, "Unable to add STOP overlay", t)
        }
    }

    private fun removeStopOverlay() {
        val view = stopOverlayView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Throwable) {
        }
        stopOverlayView = null
    }

    companion object {
        @Volatile
        var instance: FastTapService? = null
            private set

        private const val SCALE_FACTOR = 2f
        private const val MAX_X = 719f
        private const val MAX_Y = 1599f
        private const val TAP_DURATION_MS = 35L

        private val TAP_REGEX = Regex("""«tap!(-?\d+),(-?\d+)»""")
        private val SWIPE_REGEX = Regex("""«swipe!(-?\d+),(-?\d+),(-?\d+),(-?\d+),(\d+)»""")
    }
}
