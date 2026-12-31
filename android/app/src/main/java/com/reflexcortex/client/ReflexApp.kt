package com.reflexcortex.client

import android.app.Application
import android.content.Context

class ReflexApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        AppState.serverUrl = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
    }

    companion object {
        const val PREFS_NAME = "reflex_cortex_prefs"
        const val KEY_SERVER_URL = "server_url"
        const val DEFAULT_SERVER_URL = "http://192.168.1.50:8080"

        fun saveServerUrl(context: Context, url: String) {
            val cleaned = url.trim().trimEnd('/')
            AppState.serverUrl = cleaned
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SERVER_URL, cleaned)
                .apply()
        }
    }
}
