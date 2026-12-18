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
    private const val KEY_GRID_MODE = "grid_view_mode"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_USE_TRASH = "use_trash_bin"
    private const val KEY_TRASH_AUTO_CLEAN_30D = "trash_auto_clean_30d"
    private const val KEY_BOOKMARKS = "folder_bookmarks"
    private const val KEY_READING_POS_PREFIX = "read_pos_"
    private const val KEY_TEXT_LINE_NUMBERS = "text_show_line_numbers"
    private const val KEY_TEXT_WORD_WRAP = "text_default_word_wrap"
    private const val KEY_TEXT_RENDER_MD = "text_render_markdown"
    private const val KEY_TEXT_SYNTAX = "text_syntax_highlight"
    private const val KEY_PRIVILEGED_ACCESS = "privileged_android_data_access"
    private const val KEY_VAULT_AUTOLOCK_SEC = "vault_auto_lock_seconds"

    const val THEME_DARK = 0
    const val THEME_AMOLED = 1
    const val THEME_DYNAMIC = 2
    const val THEME_LIGHT = 3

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

    fun isGridMode(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_GRID_MODE, false)

    fun setGridMode(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_GRID_MODE, enabled).apply()
    }

    fun themeMode(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_THEME_MODE, THEME_DARK)

    fun setThemeMode(context: Context, mode: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_THEME_MODE, mode).apply()
    }

    fun useTrash(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_USE_TRASH, false)

    fun setUseTrash(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_USE_TRASH, enabled).apply()
    }

    fun trashAutoClean30d(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_TRASH_AUTO_CLEAN_30D, true)

    fun setTrashAutoClean30d(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_TRASH_AUTO_CLEAN_30D, enabled).apply()
    }

    fun getBookmarks(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BOOKMARKS, "") ?: ""
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun toggleBookmark(context: Context, path: String): Boolean {
        val cur = getBookmarks(context).toMutableList()
        val added = if (cur.contains(path)) {
            cur.remove(path)
            false
        } else {
            cur.add(0, path)
            true
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_BOOKMARKS, cur.take(24).joinToString("\n")).apply()
        return added
    }

    fun saveReadingFraction(context: Context, docKey: String, fraction: Float) {
        val key = KEY_READING_POS_PREFIX + docKey.hashCode().toString(16)
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putFloat(key, fraction.coerceIn(0f, 1f)).apply()
    }

    fun loadReadingFraction(context: Context, docKey: String): Float {
        val key = KEY_READING_POS_PREFIX + docKey.hashCode().toString(16)
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getFloat(key, 0f)
    }

    /** Line numbers are OFF by default for a cleaner reading experience. */
    fun showLineNumbers(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_TEXT_LINE_NUMBERS, false)

    fun setShowLineNumbers(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_TEXT_LINE_NUMBERS, enabled).apply()
    }

    /** Word-wrap is ON by default so text automatically adapts to mobile screen width. */
    fun defaultWordWrap(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_TEXT_WORD_WRAP, true)

    fun setDefaultWordWrap(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_TEXT_WORD_WRAP, enabled).apply()
    }

    /** Render .md Markdown files nicely by default. */
    fun renderMarkdownByDefault(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_TEXT_RENDER_MD, true)

    fun setRenderMarkdownByDefault(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_TEXT_RENDER_MD, enabled).apply()
    }

    fun syntaxHighlight(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_TEXT_SYNTAX, true)

    fun setSyntaxHighlight(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_TEXT_SYNTAX, enabled).apply()
    }

    /** Optional Root (`su`) / Shizuku access for restricted Android/data & Android/obb folders. */
    fun privilegedAccessEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PRIVILEGED_ACCESS, false)

    fun setPrivilegedAccessEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PRIVILEGED_ACCESS, enabled).apply()
    }

    /** Vault auto-lock timeout in seconds: 0 = immediate on exit, 120 = 2m (default), 300 = 5m, -1 = manual. */
    fun vaultAutoLockSeconds(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_VAULT_AUTOLOCK_SEC, 120)

    fun setVaultAutoLockSeconds(context: Context, seconds: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_VAULT_AUTOLOCK_SEC, seconds).apply()
    }
}
