package com.velox.files.util

import android.content.Context

/**
 * Lightweight user preferences (developer performance telemetry is OFF by default for clean UX).
 */
object VeloxPrefs {
    private const val PREF_NAME = "velox_prefs"
    private const val KEY_PERF_METRICS = "show_perf_metrics"
    private const val KEY_ROOT_FAST_PATH = "prefer_root_fast_path"
    private const val KEY_SHOW_HIDDEN = "show_hidden"

    fun showPerfMetrics(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PERF_METRICS, false)

    fun setShowPerfMetrics(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PERF_METRICS, enabled).apply()
    }

    fun preferRootFastPath(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ROOT_FAST_PATH, false)

    fun setPreferRootFastPath(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ROOT_FAST_PATH, enabled).apply()
    }

    fun showHidden(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHOW_HIDDEN, false)

    fun setShowHidden(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SHOW_HIDDEN, enabled).apply()
    }
}
