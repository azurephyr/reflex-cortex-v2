package com.reflexcortex.client

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Restores persisted server URL state on boot/update. MediaProjection and
 * AccessibilityService require explicit user consent on Android 17 / HyperOS 4.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val prefs = context.getSharedPreferences(ReflexApp.PREFS_NAME, Context.MODE_PRIVATE)
            AppState.serverUrl =
                prefs.getString(ReflexApp.KEY_SERVER_URL, ReflexApp.DEFAULT_SERVER_URL)
                    ?: ReflexApp.DEFAULT_SERVER_URL
            Log.i("BootReceiver", "Initialized server URL: ${AppState.serverUrl}")
        }
    }
}
