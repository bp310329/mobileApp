package com.example.mobileapp.ui.settings

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * App-wide debug mode switch, saved across launches (off by default).
 *
 * Debug mode shows the full route generation details (POI search progress, every found POI, AI
 * picks, straight-line routes); normal mode shows only the finished routes along real roads.
 */
object DebugMode {

    private const val PREFS_NAME = "app_settings"
    private const val KEY_DEBUG_MODE = "debugMode"

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private var loaded = false

    /** Reads the saved value; call before observing [enabled] (e.g. in Activity.onCreate). */
    fun load(context: Context) {
        if (loaded) return
        _enabled.value = prefs(context).getBoolean(KEY_DEBUG_MODE, false)
        loaded = true
    }

    fun set(context: Context, enabled: Boolean) {
        prefs(context).edit { putBoolean(KEY_DEBUG_MODE, enabled) }
        _enabled.value = enabled
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
