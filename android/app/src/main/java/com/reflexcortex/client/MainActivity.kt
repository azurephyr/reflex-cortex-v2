package com.reflexcortex.client

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

/**
 * HyperOS 4 (Android 17) setup and telemetry screen for POCO C85.
 * Provides status badges and intent buttons for:
 *  - Accessibility Service
 *  - MediaProjection consent
 *  - Background autostart (HyperOS / MIUI)
 *  - Battery ("No restrictions")
 *  - Reminder to keep Memory Extension off & lock app card in Recents
 *  - Editable server URL & live round-trip capture-to-tap latency readout (ms)
 */
class MainActivity : AppCompatActivity() {

    private lateinit var serverUrlInput: EditText
    private lateinit var rttValueText: TextView
    private lateinit var lastTokenText: TextView
    private lateinit var frameStatsText: TextView
    private lateinit var voiceStatusText: TextView
    private lateinit var reflexStatusText: TextView

    private lateinit var badgeAccessibility: TextView
    private lateinit var badgeProjection: TextView
    private lateinit var badgeBattery: TextView
    private lateinit var badgeAutostart: TextView

    private var directVoice: DirectLiveVoice? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            ReflexApp.saveServerUrl(this, serverUrlInput.text.toString())
            val intent = Intent(this, ScreenDeltaService::class.java).apply {
                action = ScreenDeltaService.ACTION_START
                putExtra(ScreenDeltaService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenDeltaService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            Toast.makeText(this, "MediaProjection denied", Toast.LENGTH_SHORT).show()
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startVoiceSession()
        } else {
            Toast.makeText(this, "Microphone permission required for direct voice", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        directVoice = DirectLiveVoice(this)
        setContentView(buildUi())
        observeState()
        requestNotificationPermissionIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionBadges()
    }

    override fun onDestroy() {
        directVoice?.stop()
        directVoice = null
        super.onDestroy()
    }

    private fun buildUi(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0E1117"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 48, 40, 64)
        }
        scroll.addView(root)

        // Header
        root.addView(TextView(this).apply {
            text = "Reflex + Cortex v2"
            textSize = 24f
            setTextColor(Color.WHITE)
        })
        root.addView(TextView(this).apply {
            text = "POCO C85 • 720×1600 • Direct gemini-4-live + 360×800 Reflex"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 4, 0, 28)
        })

        // Live telemetry card
        val metricsCard = makeCard().apply {
            rttValueText = TextView(this@MainActivity).apply {
                text = "RTT: — ms"
                textSize = 28f
                setTextColor(Color.parseColor("#34D399"))
            }
            lastTokenText = TextView(this@MainActivity).apply {
                text = "Last RIL: —"
                textSize = 14f
                setTextColor(Color.parseColor("#E2E8F0"))
                setPadding(0, 8, 0, 0)
            }
            frameStatsText = TextView(this@MainActivity).apply {
                text = "Frames sent: 0 • dropped (<1.5% delta): 0"
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, 4, 0, 0)
            }
            voiceStatusText = TextView(this@MainActivity).apply {
                text = "Voice: Disconnected"
                textSize = 12f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, 8, 0, 0)
            }
            reflexStatusText = TextView(this@MainActivity).apply {
                text = "Reflex: Idle"
                textSize = 12f
                setTextColor(Color.parseColor("#CBD5E1"))
            }
            addView(rttValueText)
            addView(lastTokenText)
            addView(frameStatsText)
            addView(voiceStatusText)
            addView(reflexStatusText)
        }
        root.addView(metricsCard)

        // Editable Server URL card
        val urlCard = makeCard().apply {
            addView(TextView(this@MainActivity).apply {
                text = "Control Server URL (LAN GPU IP or Cloud Host)"
                textSize = 13f
                setTextColor(Color.parseColor("#CBD5E1"))
            })
            serverUrlInput = EditText(this@MainActivity).apply {
                setText(AppState.serverUrl)
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#64748B"))
                hint = "http://192.168.1.50:8080"
                isSingleLine = true
            }
            val saveBtn = Button(this@MainActivity).apply {
                text = "Save Server URL"
                setOnClickListener {
                    ReflexApp.saveServerUrl(this@MainActivity, serverUrlInput.text.toString())
                    Toast.makeText(this@MainActivity, "Saved ${AppState.serverUrl}", Toast.LENGTH_SHORT).show()
                }
            }
            addView(serverUrlInput)
            addView(saveBtn)
        }
        root.addView(urlCard)

        // Start / Stop controls
        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 20)
        }
        controlsRow.addView(Button(this).apply {
            text = "Start Screen"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                ReflexApp.saveServerUrl(this@MainActivity, serverUrlInput.text.toString())
                requestMediaProjection()
            }
        })
        controlsRow.addView(Button(this).apply {
            text = "Start Voice"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                ReflexApp.saveServerUrl(this@MainActivity, serverUrlInput.text.toString())
                startVoiceWithPermission()
            }
        })
        controlsRow.addView(Button(this).apply {
            text = "Stop All"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                AppState.triggerEmergencyStop()
                directVoice?.stop()
                stopService(Intent(this@MainActivity, ScreenDeltaService::class.java))
            }
        })
        root.addView(controlsRow)

        // HyperOS 4 Setup Checklist
        val setupCard = makeCard().apply {
            addView(TextView(this@MainActivity).apply {
                text = "HyperOS 4 Setup & Permissions"
                textSize = 15f
                setTextColor(Color.WHITE)
                setPadding(0, 0, 0, 12)
            })

            badgeAccessibility = makeBadge("Accessibility Service")
            addView(makeSetupRow(badgeAccessibility, "Open Accessibility") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            })

            badgeProjection = makeBadge("MediaProjection Capture")
            addView(makeSetupRow(badgeProjection, "Grant Capture") {
                requestMediaProjection()
            })

            badgeAutostart = makeBadge("Background Autostart")
            addView(makeSetupRow(badgeAutostart, "Open Autostart") {
                openHyperOsAutostart()
            })

            badgeBattery = makeBadge("Battery: No restrictions")
            addView(makeSetupRow(badgeBattery, "Set Unrestricted") {
                openBatteryNoRestrictions()
            })
        }
        root.addView(setupCard)

        // HyperOS 4 Memory & Recents Reminder Card
        val reminderCard = makeCard("#1E293B").apply {
            addView(TextView(this@MainActivity).apply {
                text = "POCO C85 / HyperOS 4 Performance Note"
                textSize = 14f
                setTextColor(Color.parseColor("#FBBF24"))
            })
            addView(TextView(this@MainActivity).apply {
                text = "• Keep Memory Extension OFF (avoids eMMC 5.1 swap stalls).\n" +
                    "• Lock this app card in Recents so HyperOS won't kill the delta stream."
                textSize = 13f
                setTextColor(Color.parseColor("#E2E8F0"))
                setPadding(0, 8, 0, 0)
            })
        }
        root.addView(reminderCard)

        return scroll
    }

    private fun makeCard(bgHex: String = "#161B22"): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor(bgHex))
        setPadding(32, 24, 32, 24)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = 24
        }
    }

    private fun makeBadge(label: String): TextView = TextView(this).apply {
        text = "● $label"
        textSize = 13f
        setTextColor(Color.parseColor("#F87171"))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }

    private fun makeSetupRow(badge: TextView, buttonLabel: String, onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 6, 0, 6)
            addView(badge)
            addView(Button(this@MainActivity).apply {
                text = buttonLabel
                textSize = 11f
                setOnClickListener { onClick() }
            })
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    AppState.lastRttMs.collect { rtt ->
                        rttValueText.text = if (rtt >= 0) "RTT: $rtt ms" else "RTT: — ms"
                    }
                }
                launch {
                    AppState.lastToken.collect { token ->
                        lastTokenText.text = "Last RIL: $token"
                    }
                }
                launch {
                    AppState.sentFrames.collect { sent ->
                        frameStatsText.text =
                            "Frames sent: $sent • dropped (<1.5% delta): ${AppState.droppedFrames.value}"
                    }
                }
                launch {
                    AppState.droppedFrames.collect { dropped ->
                        frameStatsText.text =
                            "Frames sent: ${AppState.sentFrames.value} • dropped (<1.5% delta): $dropped"
                    }
                }
                launch {
                    AppState.voiceStatus.collect { status ->
                        voiceStatusText.text = "Voice: $status"
                    }
                }
                launch {
                    AppState.reflexStatus.collect { status ->
                        reflexStatusText.text = "Reflex: $status"
                    }
                }
                launch {
                    AppState.isAccessibilityReady.collect { refreshPermissionBadges() }
                }
                launch {
                    AppState.isProjectionReady.collect { refreshPermissionBadges() }
                }
            }
        }
    }

    private fun refreshPermissionBadges() {
        val accOk = isAccessibilityServiceEnabled()
        setBadgeStatus(badgeAccessibility, "Accessibility Service", accOk)

        val projOk = AppState.isProjectionReady.value || AppState.isStreaming.value
        setBadgeStatus(badgeProjection, "MediaProjection Capture", projOk)

        val batOk = isIgnoringBatteryOptimizations()
        setBadgeStatus(badgeBattery, "Battery: No restrictions", batOk)

        // HyperOS autostart has no public read API; show manual indicator.
        badgeAutostart.text = "● Background Autostart (Verify)"
        badgeAutostart.setTextColor(Color.parseColor("#FBBF24"))
    }

    private fun setBadgeStatus(view: TextView, label: String, ok: Boolean) {
        view.text = if (ok) "● $label (OK)" else "● $label (Off)"
        view.setTextColor(Color.parseColor(if (ok) "#34D399" else "#F87171"))
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expected = ComponentName(this, FastTapService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        while (splitter.hasNext()) {
            if (splitter.next().equals(expected, ignoreCase = true)) return true
        }
        return false
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestMediaProjection() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun startVoiceWithPermission() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            startVoiceSession()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startVoiceSession() {
        if (AppState.isVoiceActive.value) {
            directVoice?.stop()
        } else {
            directVoice?.start()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private fun openHyperOsAutostart() {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            ),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(
                Uri.fromParts("package", packageName, null)
            )
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                return
            } catch (_: Throwable) {
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryNoRestrictions() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        try {
            startActivity(intent)
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}
