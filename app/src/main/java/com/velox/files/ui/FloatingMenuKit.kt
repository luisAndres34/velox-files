package com.velox.files.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.min

object FloatingPalette {
    var BG = 0xFF0D1117.toInt()
    var SURFACE = 0xFF161B22.toInt()
    var DOCK_BG = 0xEB161B22.toInt()
    var DOCK_ELEVATED = 0xF21F2630.toInt()
    var DOCK_BORDER = 0xFF364150.toInt()
    var DOCK_ACTIVE_BG = 0x2938BDF8
    var ACCENT = 0xFF38BDF8.toInt()
    var TEXT_PRIMARY = 0xFFF0F6FC.toInt()
    var TEXT_SECONDARY = 0xFF8B949E.toInt()
    var DIVIDER = 0xFF1F2731.toInt()
    var SELECTED_BG = 0xFF1C3144.toInt()
    var ON_ACCENT = 0xFF04131D.toInt()
    var isLightTheme = false
    const val DANGER = 0xFFF85149.toInt()
    const val SUCCESS = 0xFF3FB950.toInt()
    var CHIP_BG = 0xFF1F2630.toInt()
    var RIPPLE = 0x3338BDF8

    fun applyTheme(context: Context) {
        val mode = com.velox.files.util.VeloxPrefs.themeMode(context)
        when (mode) {
            com.velox.files.util.VeloxPrefs.THEME_LIGHT -> {
                isLightTheme = true
                BG = 0xFFF6F8FA.toInt()
                SURFACE = 0xFFFFFFFF.toInt()
                DOCK_BG = 0xF2FFFFFF.toInt()
                DOCK_ELEVATED = 0xFAFFFFFF.toInt()
                DOCK_BORDER = 0xFFD0D7DE.toInt()
                CHIP_BG = 0xFFEAEFF5.toInt()
                ACCENT = 0xFF0284C7.toInt()
                TEXT_PRIMARY = 0xFF0F172A.toInt()
                TEXT_SECONDARY = 0xFF475569.toInt()
                DIVIDER = 0xFFE2E8F0.toInt()
                SELECTED_BG = 0xFFDBEAFE.toInt()
                ON_ACCENT = Color.WHITE
            }
            com.velox.files.util.VeloxPrefs.THEME_AMOLED -> {
                isLightTheme = false
                BG = 0xFF000000.toInt()
                SURFACE = 0xFF0A0D12.toInt()
                DOCK_BG = 0xF00B0F14.toInt()
                DOCK_ELEVATED = 0xF6131820.toInt()
                DOCK_BORDER = 0xFF28313D.toInt()
                CHIP_BG = 0xFF141A22.toInt()
                ACCENT = 0xFF38BDF8.toInt()
                TEXT_PRIMARY = 0xFFF0F6FC.toInt()
                TEXT_SECONDARY = 0xFF8B949E.toInt()
                DIVIDER = 0xFF161B22.toInt()
                SELECTED_BG = 0xFF132536.toInt()
                ON_ACCENT = 0xFF04131D.toInt()
            }
            com.velox.files.util.VeloxPrefs.THEME_DYNAMIC -> {
                isLightTheme = false
                BG = 0xFF0D1117.toInt()
                SURFACE = 0xFF161B22.toInt()
                DOCK_BG = 0xEB161B22.toInt()
                DOCK_ELEVATED = 0xF21F2630.toInt()
                DOCK_BORDER = 0xFF364150.toInt()
                CHIP_BG = 0xFF1F2630.toInt()
                ACCENT = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    context.getColor(android.R.color.system_accent1_300)
                } else {
                    0xFF38BDF8.toInt()
                }
                TEXT_PRIMARY = 0xFFF0F6FC.toInt()
                TEXT_SECONDARY = 0xFF8B949E.toInt()
                DIVIDER = 0xFF1F2731.toInt()
                SELECTED_BG = (ACCENT and 0x00FFFFFF) or 0x30000000
                ON_ACCENT = 0xFF04131D.toInt()
            }
            else -> {
                isLightTheme = false
                BG = 0xFF0D1117.toInt()
                SURFACE = 0xFF161B22.toInt()
                DOCK_BG = 0xEB161B22.toInt()
                DOCK_ELEVATED = 0xF21F2630.toInt()
                DOCK_BORDER = 0xFF364150.toInt()
                CHIP_BG = 0xFF1F2630.toInt()
                ACCENT = 0xFF38BDF8.toInt()
                TEXT_PRIMARY = 0xFFF0F6FC.toInt()
                TEXT_SECONDARY = 0xFF8B949E.toInt()
                DIVIDER = 0xFF1F2731.toInt()
                SELECTED_BG = 0xFF1C3144.toInt()
                ON_ACCENT = 0xFF04131D.toInt()
            }
        }
        DOCK_ACTIVE_BG = (ACCENT and 0x00FFFFFF) or 0x29000000
        RIPPLE = (ACCENT and 0x00FFFFFF) or 0x33000000
    }
}

enum class FloatingIcon {
    HOME, SEARCH, SORT, NEW_FOLDER, MORE, BACK, SHARE, ROTATE, HEX, WRAP, JUMP,
    REFLOW, NOTES, VIEW_MODE, COPY, CUT, DELETE, RENAME, SELECT_ALL, CLOSE, PASTE,
    ZOOM_FIT, INFO, PREV, NEXT, LIST, FORMULA, UP,
    GRID, THEME, ARCHIVE, ANALYZE, BOOKMARK, EDIT, TABS,
    DUAL_PANE, SWAP, CROP, PRINT, PIP, SUBTITLE, UNDO, REDO
}

/**
 * Crisp 2dp-stroke anti-aliased vector icon drawn directly onto Canvas in a normalized 24x24 grid.
 * Zero bitmap or XML vector allocation overhead.
 */
class FloatingIconView(
    context: Context,
    var icon: FloatingIcon,
    color: Int = FloatingPalette.TEXT_PRIMARY,
    sizeDp: Int = 20
) : View(context) {

    private val density = context.resources.displayMetrics.density
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.9f * density
        this.color = color
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        this.color = color
    }
    private val path = Path()
    private val rectF = RectF()
    private val targetPx = (sizeDp * density).toInt()

    var iconColor: Int = color
        set(value) {
            if (field != value) {
                field = value
                strokePaint.color = value
                fillPaint.color = value
                invalidate()
            }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize(targetPx + paddingLeft + paddingRight, widthMeasureSpec)
        val h = resolveSize(targetPx + paddingTop + paddingBottom, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val availW = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(1f)
        val availH = (height - paddingTop - paddingBottom).toFloat().coerceAtLeast(1f)
        val box = min(availW, availH)
        val s = box / 24f
        val ox = paddingLeft + (availW - box) * 0.5f
        val oy = paddingTop + (availH - box) * 0.5f

        strokePaint.strokeWidth = (1.85f * density).coerceIn(1.5f * density, 2.2f * density)

        fun px(x: Float) = ox + x * s
        fun py(y: Float) = oy + y * s

        path.reset()
        when (icon) {
            FloatingIcon.HOME -> {
                path.moveTo(px(3f), py(10.5f))
                path.lineTo(px(12f), py(3f))
                path.lineTo(px(21f), py(10.5f))
                path.moveTo(px(5.5f), py(9.5f))
                path.lineTo(px(5.5f), py(20f))
                path.lineTo(px(10f), py(20f))
                path.lineTo(px(10f), py(14.5f))
                path.lineTo(px(14f), py(14.5f))
                path.lineTo(px(14f), py(20f))
                path.lineTo(px(18.5f), py(20f))
                path.lineTo(px(18.5f), py(9.5f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.SEARCH -> {
                canvas.drawCircle(px(10.5f), py(10.5f), 6.2f * s, strokePaint)
                canvas.drawLine(px(15.2f), py(15.2f), px(20.5f), py(20.5f), strokePaint)
            }
            FloatingIcon.SORT -> {
                canvas.drawLine(px(4f), py(6f), px(20f), py(6f), strokePaint)
                canvas.drawLine(px(6f), py(12f), px(18f), py(12f), strokePaint)
                canvas.drawLine(px(9f), py(18f), px(15f), py(18f), strokePaint)
            }
            FloatingIcon.NEW_FOLDER -> {
                path.moveTo(px(3f), py(6f))
                path.lineTo(px(9f), py(6f))
                path.lineTo(px(11f), py(8.5f))
                path.lineTo(px(21f), py(8.5f))
                path.lineTo(px(21f), py(19f))
                path.lineTo(px(3f), py(19f))
                path.close()
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(px(12f), py(11.5f), px(12f), py(16.5f), strokePaint)
                canvas.drawLine(px(9.5f), py(14f), px(14.5f), py(14f), strokePaint)
            }
            FloatingIcon.MORE -> {
                val r = 1.6f * s
                canvas.drawCircle(px(6f), py(12f), r, fillPaint)
                canvas.drawCircle(px(12f), py(12f), r, fillPaint)
                canvas.drawCircle(px(18f), py(12f), r, fillPaint)
            }
            FloatingIcon.BACK -> {
                canvas.drawLine(px(19f), py(12f), px(5.5f), py(12f), strokePaint)
                path.moveTo(px(11.5f), py(6f))
                path.lineTo(px(5f), py(12f))
                path.lineTo(px(11.5f), py(18f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.SHARE -> {
                canvas.drawCircle(px(17.5f), py(5.5f), 2.3f * s, strokePaint)
                canvas.drawCircle(px(6.5f), py(12f), 2.3f * s, strokePaint)
                canvas.drawCircle(px(17.5f), py(18.5f), 2.3f * s, strokePaint)
                canvas.drawLine(px(8.5f), py(10.8f), px(15.4f), py(6.7f), strokePaint)
                canvas.drawLine(px(8.5f), py(13.2f), px(15.4f), py(17.3f), strokePaint)
            }
            FloatingIcon.ROTATE -> {
                rectF.set(px(5f), py(5f), px(19f), py(19f))
                path.arcTo(rectF, -60f, 290f, true)
                canvas.drawPath(path, strokePaint)
                path.reset()
                path.moveTo(px(15.5f), py(3.5f))
                path.lineTo(px(18.5f), py(6.8f))
                path.lineTo(px(14.5f), py(8f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.HEX -> {
                // Hash/hex glyph (# / 0x style crisp grid)
                canvas.drawLine(px(9f), py(4.5f), px(7.5f), py(19.5f), strokePaint)
                canvas.drawLine(px(16.5f), py(4.5f), px(15f), py(19.5f), strokePaint)
                canvas.drawLine(px(4.5f), py(9.5f), px(19.5f), py(9.5f), strokePaint)
                canvas.drawLine(px(4f), py(15f), px(19f), py(15f), strokePaint)
            }
            FloatingIcon.WRAP -> {
                canvas.drawLine(px(4f), py(6.5f), px(20f), py(6.5f), strokePaint)
                path.moveTo(px(4f), py(12f))
                path.lineTo(px(16.5f), py(12f))
                rectF.set(px(13.5f), py(12f), px(19.5f), py(17.5f))
                path.arcTo(rectF, -90f, 180f, false)
                path.lineTo(px(11.5f), py(17.5f))
                canvas.drawPath(path, strokePaint)
                path.reset()
                path.moveTo(px(13.8f), py(15.3f))
                path.lineTo(px(11f), py(17.5f))
                path.lineTo(px(13.8f), py(19.7f))
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(px(4f), py(17.5f), px(8.5f), py(17.5f), strokePaint)
            }
            FloatingIcon.JUMP -> {
                canvas.drawLine(px(5f), py(19f), px(19f), py(5f), strokePaint)
                path.moveTo(px(11f), py(5f))
                path.lineTo(px(19f), py(5f))
                path.lineTo(px(19f), py(13f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.REFLOW -> {
                canvas.drawLine(px(4f), py(6f), px(20f), py(6f), strokePaint)
                canvas.drawLine(px(4f), py(10.5f), px(16f), py(10.5f), strokePaint)
                canvas.drawLine(px(4f), py(15f), px(20f), py(15f), strokePaint)
                canvas.drawLine(px(4f), py(19.5f), px(13f), py(19.5f), strokePaint)
            }
            FloatingIcon.NOTES -> {
                rectF.set(px(5f), py(4f), px(19f), py(20f))
                canvas.drawRoundRect(rectF, 2.5f * s, 2.5f * s, strokePaint)
                canvas.drawLine(px(8.5f), py(9f), px(15.5f), py(9f), strokePaint)
                canvas.drawLine(px(8.5f), py(12.5f), px(15.5f), py(12.5f), strokePaint)
                canvas.drawLine(px(8.5f), py(16f), px(13f), py(16f), strokePaint)
            }
            FloatingIcon.VIEW_MODE -> {
                rectF.set(px(4f), py(4.5f), px(10.5f), py(11f))
                canvas.drawRoundRect(rectF, 1.5f * s, 1.5f * s, strokePaint)
                rectF.set(px(13.5f), py(4.5f), px(20f), py(11f))
                canvas.drawRoundRect(rectF, 1.5f * s, 1.5f * s, strokePaint)
                rectF.set(px(4f), py(13.5f), px(10.5f), py(20f))
                canvas.drawRoundRect(rectF, 1.5f * s, 1.5f * s, strokePaint)
                rectF.set(px(13.5f), py(13.5f), px(20f), py(20f))
                canvas.drawRoundRect(rectF, 1.5f * s, 1.5f * s, strokePaint)
            }
            FloatingIcon.COPY -> {
                rectF.set(px(9f), py(8f), px(19f), py(20f))
                canvas.drawRoundRect(rectF, 2f * s, 2f * s, strokePaint)
                path.moveTo(px(15f), py(8f))
                path.lineTo(px(15f), py(5.5f))
                path.lineTo(px(6.5f), py(5.5f))
                path.lineTo(px(6.5f), py(15.5f))
                path.lineTo(px(9f), py(15.5f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.CUT -> {
                canvas.drawCircle(px(7f), py(17f), 2.5f * s, strokePaint)
                canvas.drawCircle(px(17f), py(17f), 2.5f * s, strokePaint)
                canvas.drawLine(px(8.6f), py(15f), px(16.5f), py(5f), strokePaint)
                canvas.drawLine(px(15.4f), py(15f), px(7.5f), py(5f), strokePaint)
            }
            FloatingIcon.DELETE -> {
                canvas.drawLine(px(4.5f), py(7f), px(19.5f), py(7f), strokePaint)
                path.moveTo(px(9f), py(7f))
                path.lineTo(px(9.5f), py(4.5f))
                path.lineTo(px(14.5f), py(4.5f))
                path.lineTo(px(15f), py(7f))
                canvas.drawPath(path, strokePaint)
                path.reset()
                path.moveTo(px(6.5f), py(7f))
                path.lineTo(px(7.5f), py(19.5f))
                path.lineTo(px(16.5f), py(19.5f))
                path.lineTo(px(17.5f), py(7f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.RENAME -> {
                path.moveTo(px(15f), py(5f))
                path.lineTo(px(19f), py(9f))
                path.lineTo(px(8.5f), py(19.5f))
                path.lineTo(px(4.5f), py(19.5f))
                path.lineTo(px(4.5f), py(15.5f))
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.SELECT_ALL -> {
                rectF.set(px(4.5f), py(4.5f), px(19.5f), py(19.5f))
                canvas.drawRoundRect(rectF, 3f * s, 3f * s, strokePaint)
                path.moveTo(px(8f), py(12.2f))
                path.lineTo(px(10.8f), py(15f))
                path.lineTo(px(16.2f), py(9.2f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.CLOSE -> {
                canvas.drawLine(px(6f), py(6f), px(18f), py(18f), strokePaint)
                canvas.drawLine(px(18f), py(6f), px(6f), py(18f), strokePaint)
            }
            FloatingIcon.PASTE -> {
                rectF.set(px(5.5f), py(6f), px(18.5f), py(20f))
                canvas.drawRoundRect(rectF, 2f * s, 2f * s, strokePaint)
                rectF.set(px(9f), py(4f), px(15f), py(7.2f))
                canvas.drawRoundRect(rectF, 1f * s, 1f * s, strokePaint)
                canvas.drawLine(px(9f), py(11.5f), px(15f), py(11.5f), strokePaint)
                canvas.drawLine(px(9f), py(15.5f), px(15f), py(15.5f), strokePaint)
            }
            FloatingIcon.ZOOM_FIT -> {
                // Four corner brackets
                path.moveTo(px(4.5f), py(8.5f))
                path.lineTo(px(4.5f), py(4.5f))
                path.lineTo(px(8.5f), py(4.5f))
                path.moveTo(px(15.5f), py(4.5f))
                path.lineTo(px(19.5f), py(4.5f))
                path.lineTo(px(19.5f), py(8.5f))
                path.moveTo(px(19.5f), py(15.5f))
                path.lineTo(px(19.5f), py(19.5f))
                path.lineTo(px(15.5f), py(19.5f))
                path.moveTo(px(8.5f), py(19.5f))
                path.lineTo(px(4.5f), py(19.5f))
                path.lineTo(px(4.5f), py(15.5f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.INFO -> {
                canvas.drawCircle(px(12f), py(12f), 8f * s, strokePaint)
                canvas.drawLine(px(12f), py(11f), px(12f), py(16f), strokePaint)
                canvas.drawCircle(px(12f), py(8f), 1.1f * s, fillPaint)
            }
            FloatingIcon.PREV -> {
                path.moveTo(px(6f), py(15f))
                path.lineTo(px(12f), py(9f))
                path.lineTo(px(18f), py(15f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.NEXT -> {
                path.moveTo(px(6f), py(9f))
                path.lineTo(px(12f), py(15f))
                path.lineTo(px(18f), py(9f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.LIST -> {
                canvas.drawCircle(px(5.5f), py(7f), 1.2f * s, fillPaint)
                canvas.drawCircle(px(5.5f), py(12f), 1.2f * s, fillPaint)
                canvas.drawCircle(px(5.5f), py(17f), 1.2f * s, fillPaint)
                canvas.drawLine(px(9.5f), py(7f), px(19.5f), py(7f), strokePaint)
                canvas.drawLine(px(9.5f), py(12f), px(19.5f), py(12f), strokePaint)
                canvas.drawLine(px(9.5f), py(17f), px(19.5f), py(17f), strokePaint)
            }
            FloatingIcon.FORMULA -> {
                // Italic/bold f(x) curve + cross
                path.moveTo(px(14.5f), py(5.5f))
                path.quadTo(px(11f), py(4.5f), px(10.5f), py(9f))
                path.lineTo(px(9.5f), py(18f))
                path.quadTo(px(9f), py(20.5f), px(6.5f), py(20f))
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(px(7.5f), py(11f), px(13.5f), py(11f), strokePaint)
                canvas.drawLine(px(15f), py(13.5f), px(19.5f), py(18.5f), strokePaint)
                canvas.drawLine(px(19.5f), py(13.5f), px(15f), py(18.5f), strokePaint)
            }
            FloatingIcon.UP -> {
                canvas.drawLine(px(12f), py(19f), px(12f), py(5.5f), strokePaint)
                path.moveTo(px(6f), py(11.5f))
                path.lineTo(px(12f), py(5f))
                path.lineTo(px(18f), py(11.5f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.GRID -> {
                val r = 2f * s
                rectF.set(px(4f), py(4f), px(10.5f), py(10.5f))
                canvas.drawRoundRect(rectF, r, r, strokePaint)
                rectF.set(px(13.5f), py(4f), px(20f), py(10.5f))
                canvas.drawRoundRect(rectF, r, r, strokePaint)
                rectF.set(px(4f), py(13.5f), px(10.5f), py(20f))
                canvas.drawRoundRect(rectF, r, r, strokePaint)
                rectF.set(px(13.5f), py(13.5f), px(20f), py(20f))
                canvas.drawRoundRect(rectF, r, r, strokePaint)
            }
            FloatingIcon.THEME -> {
                canvas.drawCircle(px(12f), py(12f), 7f * s, strokePaint)
                rectF.set(px(12f), py(5f), px(19f), py(19f))
                canvas.drawArc(rectF, -90f, 180f, true, fillPaint)
            }
            FloatingIcon.ARCHIVE -> {
                rectF.set(px(4f), py(4.5f), px(20f), py(19.5f))
                canvas.drawRoundRect(rectF, 2.5f * s, 2.5f * s, strokePaint)
                canvas.drawLine(px(12f), py(5f), px(12f), py(19f), strokePaint)
                canvas.drawLine(px(9.5f), py(9f), px(14.5f), py(9f), strokePaint)
                canvas.drawLine(px(9.5f), py(13f), px(14.5f), py(13f), strokePaint)
            }
            FloatingIcon.ANALYZE -> {
                canvas.drawCircle(px(12f), py(12f), 7.5f * s, strokePaint)
                canvas.drawLine(px(12f), py(12f), px(12f), py(4.5f), strokePaint)
                canvas.drawLine(px(12f), py(12f), px(18.5f), py(15.5f), strokePaint)
            }
            FloatingIcon.BOOKMARK -> {
                path.moveTo(px(6f), py(4.5f))
                path.lineTo(px(18f), py(4.5f))
                path.lineTo(px(18f), py(19.5f))
                path.lineTo(px(12f), py(15f))
                path.lineTo(px(6f), py(19.5f))
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.EDIT -> {
                path.moveTo(px(4.5f), py(19.5f))
                path.lineTo(px(8.5f), py(18.5f))
                path.lineTo(px(18.5f), py(8.5f))
                path.lineTo(px(15.5f), py(5.5f))
                path.lineTo(px(5.5f), py(15.5f))
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.TABS -> {
                rectF.set(px(4f), py(6f), px(16f), py(18f))
                canvas.drawRoundRect(rectF, 2f * s, 2f * s, strokePaint)
                path.moveTo(px(8f), py(6f))
                path.lineTo(px(8f), py(4f))
                path.lineTo(px(20f), py(4f))
                path.lineTo(px(20f), py(16f))
                path.lineTo(px(16f), py(16f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.DUAL_PANE -> {
                rectF.set(px(3.5f), py(4.5f), px(20.5f), py(19.5f))
                canvas.drawRoundRect(rectF, 2.2f * s, 2.2f * s, strokePaint)
                canvas.drawLine(px(12f), py(4.5f), px(12f), py(19.5f), strokePaint)
            }
            FloatingIcon.SWAP -> {
                path.moveTo(px(4f), py(8.5f))
                path.lineTo(px(19f), py(8.5f))
                path.moveTo(px(15.5f), py(5f))
                path.lineTo(px(19f), py(8.5f))
                path.lineTo(px(15.5f), py(12f))
                path.moveTo(px(20f), py(15.5f))
                path.lineTo(px(5f), py(15.5f))
                path.moveTo(px(8.5f), py(12f))
                path.lineTo(px(5f), py(15.5f))
                path.lineTo(px(8.5f), py(19f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.CROP -> {
                path.moveTo(px(7f), py(3.5f))
                path.lineTo(px(7f), py(17f))
                path.lineTo(px(20.5f), py(17f))
                path.moveTo(px(3.5f), py(7f))
                path.lineTo(px(17f), py(7f))
                path.lineTo(px(17f), py(20.5f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.PRINT -> {
                rectF.set(px(6.5f), py(4f), px(17.5f), py(9f))
                canvas.drawRect(rectF, strokePaint)
                rectF.set(px(4f), py(9f), px(20f), py(16f))
                canvas.drawRoundRect(rectF, 2f * s, 2f * s, strokePaint)
                rectF.set(px(7f), py(14f), px(17f), py(20f))
                canvas.drawRect(rectF, strokePaint)
            }
            FloatingIcon.PIP -> {
                rectF.set(px(3.5f), py(5f), px(20.5f), py(19f))
                canvas.drawRoundRect(rectF, 2.2f * s, 2.2f * s, strokePaint)
                rectF.set(px(11.5f), py(11.5f), px(18.5f), py(17f))
                canvas.drawRoundRect(rectF, 1.4f * s, 1.4f * s, fillPaint)
            }
            FloatingIcon.SUBTITLE -> {
                rectF.set(px(3.5f), py(5.5f), px(20.5f), py(18.5f))
                canvas.drawRoundRect(rectF, 2.2f * s, 2.2f * s, strokePaint)
                canvas.drawLine(px(6.5f), py(13.5f), px(13.5f), py(13.5f), strokePaint)
                canvas.drawLine(px(15.5f), py(13.5f), px(17.5f), py(13.5f), strokePaint)
                canvas.drawLine(px(6.5f), py(16f), px(11f), py(16f), strokePaint)
                canvas.drawLine(px(13f), py(16f), px(17.5f), py(16f), strokePaint)
            }
            FloatingIcon.UNDO -> {
                path.moveTo(px(9f), py(7f))
                path.lineTo(px(5f), py(11f))
                path.lineTo(px(9f), py(15f))
                path.moveTo(px(5.5f), py(11f))
                path.lineTo(px(14.5f), py(11f))
                path.quadTo(px(19f), py(11f), px(19f), py(15.5f))
                path.quadTo(px(19f), py(19f), px(14.5f), py(19f))
                canvas.drawPath(path, strokePaint)
            }
            FloatingIcon.REDO -> {
                path.moveTo(px(15f), py(7f))
                path.lineTo(px(19f), py(11f))
                path.lineTo(px(15f), py(15f))
                path.moveTo(px(18.5f), py(11f))
                path.lineTo(px(9.5f), py(11f))
                path.quadTo(px(5f), py(11f), px(5f), py(15.5f))
                path.quadTo(px(5f), py(19f), px(9.5f), py(19f))
                canvas.drawPath(path, strokePaint)
            }
        }
    }
}

class FloatingDockButton(
    context: Context,
    icon: FloatingIcon,
    label: String,
    private var defaultTint: Int = FloatingPalette.TEXT_PRIMARY,
    private val compact: Boolean = false
) : LinearLayout(context) {

    private val density = context.resources.displayMetrics.density
    private val iconView: FloatingIconView
    private val labelView: TextView?

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        background = FloatingMenuKit.createInteractivePillDrawable(
            context,
            Color.TRANSPARENT,
            Color.TRANSPARENT,
            radiusDp = 22f,
            strokeDp = 0f
        )
        val padH = if (compact) (10 * density).toInt() else (6 * density).toInt()
        val padV = (4 * density).toInt()
        setPadding(padH, padV, padH, padV)

        iconView = FloatingIconView(
            context,
            icon,
            defaultTint,
            sizeDp = if (compact || label.isEmpty()) 20 else 18
        )
        addView(iconView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        if (label.isNotEmpty()) {
            labelView = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }
            addView(
                labelView,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = (2 * density).toInt()
                }
            )
        } else {
            labelView = null
        }
    }

    fun setActive(active: Boolean) {
        val fill = if (active) FloatingPalette.DOCK_ACTIVE_BG else Color.TRANSPARENT
        val stroke = if (active) ((FloatingPalette.ACCENT and 0x00FFFFFF) or 0x55000000) else Color.TRANSPARENT
        background = FloatingMenuKit.createInteractivePillDrawable(
            context,
            fill,
            stroke,
            radiusDp = 22f,
            strokeDp = if (active) 1f else 0f
        )
        val iconTint = if (active) FloatingPalette.ACCENT else defaultTint
        iconView.iconColor = iconTint
        labelView?.setTextColor(if (active) FloatingPalette.ACCENT else FloatingPalette.TEXT_SECONDARY)
    }

    fun setLabel(text: String) {
        labelView?.text = text
    }

    fun setTint(color: Int) {
        defaultTint = color
        iconView.iconColor = color
        labelView?.setTextColor(color)
    }

    fun setIcon(icon: FloatingIcon) {
        iconView.icon = icon
        iconView.invalidate()
    }
}

class FloatingDock(
    context: Context,
    private val compact: Boolean = false
) : LinearLayout(context) {

    private val density = context.resources.displayMetrics.density

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        elevation = 10f * density
        clipToOutline = true
        background = FloatingMenuKit.createCapsuleBackground(
            context,
            FloatingPalette.DOCK_BG,
            FloatingPalette.DOCK_BORDER,
            radiusDp = 28f,
            strokeDp = 1f
        )
        val padH = if (compact) (8 * density).toInt() else (8 * density).toInt()
        val padV = (4 * density).toInt()
        setPadding(padH, padV, padH, padV)
        minimumHeight = (56 * density).toInt()
    }

    fun addAction(
        icon: FloatingIcon,
        label: String,
        tint: Int = FloatingPalette.TEXT_PRIMARY,
        onClick: () -> Unit
    ): FloatingDockButton {
        val btn = FloatingDockButton(context, icon, label, tint, compact).apply {
            contentDescription = label.ifEmpty { icon.name }
            setOnClickListener { onClick() }
        }
        val lp = if (compact || label.isEmpty()) {
            LayoutParams(LayoutParams.WRAP_CONTENT, (48 * density).toInt()).apply {
                marginStart = (1 * density).toInt()
                marginEnd = (1 * density).toInt()
            }
        } else {
            LayoutParams(0, (48 * density).toInt(), 1f).apply {
                marginStart = (1 * density).toInt()
                marginEnd = (1 * density).toInt()
            }
        }
        addView(btn, lp)
        return btn
    }

    fun addPillTextAction(
        text: String,
        bgColor: Int = Color.TRANSPARENT,
        textColor: Int = FloatingPalette.TEXT_PRIMARY,
        onClick: () -> Unit
    ): TextView {
        val tv = TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(textColor)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding((12 * density).toInt(), (7 * density).toInt(), (12 * density).toInt(), (7 * density).toInt())
            background = FloatingMenuKit.createInteractivePillDrawable(
                context,
                bgColor,
                Color.TRANSPARENT,
                radiusDp = 18f,
                strokeDp = 0f
            )
            setOnClickListener { onClick() }
        }
        addView(
            tv,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = (3 * density).toInt()
                marginEnd = (3 * density).toInt()
            }
        )
        return tv
    }
}

class FloatingTopBar(
    context: Context,
    title: String = "",
    subtitle: String = "",
    onBack: () -> Unit
) : LinearLayout(context) {

    private val density = context.resources.displayMetrics.density
    val titleTv: TextView
    val subtitleTv: TextView
    val trailingBadgeTv: TextView
    val trailingActionsRow: LinearLayout

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        elevation = 8f * density
        clipToOutline = true
        background = FloatingMenuKit.createCapsuleBackground(
            context,
            FloatingPalette.DOCK_BG,
            FloatingPalette.DOCK_BORDER,
            radiusDp = 26f,
            strokeDp = 1f
        )
        setPadding((6 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
        minimumHeight = (50 * density).toInt()

        val backBtn = FloatingDockButton(context, FloatingIcon.BACK, "", FloatingPalette.TEXT_PRIMARY, compact = true).apply {
            contentDescription = "Volver"
            setOnClickListener { onBack() }
        }
        addView(backBtn, LayoutParams((40 * density).toInt(), (40 * density).toInt()))

        val titleCol = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding((6 * density).toInt(), 0, (8 * density).toInt(), 0)
        }
        titleTv = TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        subtitleTv = TextView(context).apply {
            text = subtitle
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = if (subtitle.isEmpty()) GONE else VISIBLE
        }
        titleCol.addView(titleTv)
        titleCol.addView(subtitleTv)
        addView(titleCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        trailingActionsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = GONE
        }
        addView(trailingActionsRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        trailingBadgeTv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(FloatingPalette.ACCENT)
            setPadding((10 * density).toInt(), (5 * density).toInt(), (10 * density).toInt(), (5 * density).toInt())
            background = FloatingMenuKit.createCapsuleBackground(
                context,
                FloatingPalette.DOCK_ACTIVE_BG,
                0x4438BDF8,
                radiusDp = 16f,
                strokeDp = 1f
            )
            visibility = GONE
        }
        addView(
            trailingBadgeTv,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = (4 * density).toInt()
            }
        )
    }

    fun setTitle(text: String) {
        titleTv.text = text
    }

    fun setSubtitle(text: String) {
        subtitleTv.text = text
        subtitleTv.visibility = if (text.isEmpty()) GONE else VISIBLE
    }

    fun setTrailingBadge(text: String?, onClick: (() -> Unit)? = null) {
        if (text.isNullOrEmpty()) {
            trailingBadgeTv.visibility = GONE
            trailingBadgeTv.setOnClickListener(null)
        } else {
            trailingBadgeTv.text = text
            trailingBadgeTv.visibility = VISIBLE
            if (onClick != null) {
                trailingBadgeTv.isClickable = true
                trailingBadgeTv.setOnClickListener { onClick() }
            }
        }
    }

    fun addTrailingIcon(icon: FloatingIcon, tint: Int = FloatingPalette.TEXT_PRIMARY, onClick: () -> Unit): FloatingDockButton {
        trailingActionsRow.visibility = VISIBLE
        val btn = FloatingDockButton(context, icon, "", tint, compact = true).apply {
            setOnClickListener { onClick() }
        }
        trailingActionsRow.addView(btn, LayoutParams((38 * density).toInt(), (38 * density).toInt()))
        return btn
    }
}

class FloatingSearchCapsule(
    context: Context,
    hint: String = "Buscar...",
    showNavArrows: Boolean = true,
    onClose: () -> Unit
) : LinearLayout(context) {

    private val density = context.resources.displayMetrics.density
    val input: EditText
    val countTv: TextView
    val prevBtn: FloatingDockButton
    val nextBtn: FloatingDockButton
    val closeBtn: FloatingDockButton
    val chipsRow: LinearLayout

    init {
        orientation = VERTICAL
        elevation = 9f * density
        clipToOutline = true
        background = FloatingMenuKit.createCapsuleBackground(
            context,
            FloatingPalette.DOCK_ELEVATED,
            FloatingPalette.DOCK_BORDER,
            radiusDp = 24f,
            strokeDp = 1f
        )
        setPadding((12 * density).toInt(), (6 * density).toInt(), (8 * density).toInt(), (6 * density).toInt())

        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val searchGlyph = FloatingIconView(context, FloatingIcon.SEARCH, FloatingPalette.ACCENT, 18)
        topRow.addView(
            searchGlyph,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = (8 * density).toInt()
            }
        )

        input = EditText(context).apply {
            this.hint = hint
            setHintTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setBackgroundColor(Color.TRANSPARENT)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(0, (6 * density).toInt(), (6 * density).toInt(), (6 * density).toInt())
        }
        topRow.addView(input, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        countTv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setPadding((6 * density).toInt(), 0, (4 * density).toInt(), 0)
            visibility = if (showNavArrows) VISIBLE else GONE
        }
        topRow.addView(countTv)

        prevBtn = FloatingDockButton(context, FloatingIcon.PREV, "", FloatingPalette.TEXT_PRIMARY, compact = true).apply {
            contentDescription = "Anterior"
            visibility = if (showNavArrows) VISIBLE else GONE
        }
        nextBtn = FloatingDockButton(context, FloatingIcon.NEXT, "", FloatingPalette.TEXT_PRIMARY, compact = true).apply {
            contentDescription = "Siguiente"
            visibility = if (showNavArrows) VISIBLE else GONE
        }
        closeBtn = FloatingDockButton(context, FloatingIcon.CLOSE, "", FloatingPalette.TEXT_SECONDARY, compact = true).apply {
            contentDescription = "Cerrar búsqueda"
            setOnClickListener { onClose() }
        }
        topRow.addView(prevBtn, LayoutParams((36 * density).toInt(), (36 * density).toInt()))
        topRow.addView(nextBtn, LayoutParams((36 * density).toInt(), (36 * density).toInt()))
        topRow.addView(closeBtn, LayoutParams((36 * density).toInt(), (36 * density).toInt()))
        addView(topRow)

        val chipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        chipsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (4 * density).toInt(), 0, (2 * density).toInt())
        }
        chipScroll.addView(chipsRow)
        chipScroll.visibility = GONE
        addView(chipScroll)
    }

    fun addChip(label: String, activeInitially: Boolean = false, onToggle: (Boolean) -> Unit): TextView {
        (chipsRow.parent as View).visibility = VISIBLE
        val chip = TextView(context).apply {
            text = label
            textSize = 11.5f
            setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
            isClickable = true
            isFocusable = true
            isActivated = activeInitially
        }
        val render = {
            val active = chip.isActivated
            chip.setTextColor(if (active) FloatingPalette.ACCENT else FloatingPalette.TEXT_SECONDARY)
            chip.background = FloatingMenuKit.createCapsuleBackground(
                context,
                if (active) FloatingPalette.DOCK_ACTIVE_BG else FloatingPalette.CHIP_BG,
                if (active) FloatingPalette.ACCENT else FloatingPalette.DOCK_BORDER,
                radiusDp = 14f,
                strokeDp = 1f
            )
        }
        chip.tag = render
        render()
        chip.setOnClickListener {
            chip.isActivated = !chip.isActivated
            render()
            onToggle(chip.isActivated)
        }
        chipsRow.addView(
            chip,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = (6 * density).toInt()
            }
        )
        return chip
    }

    @Suppress("UNCHECKED_CAST")
    fun setChipActive(chip: TextView, active: Boolean, newLabel: String? = null) {
        chip.isActivated = active
        if (newLabel != null) chip.text = newLabel
        (chip.tag as? (() -> Unit))?.invoke()
    }

    fun setOnQueryChanged(block: (String) -> Unit) {
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                block(s?.toString().orEmpty())
            }
        })
    }
}

class FloatingScrollHideController(
    private val target: View,
    context: Context
) : RecyclerView.OnScrollListener() {

    private val density = context.resources.displayMetrics.density
    private val hideThresholdPx = (18 * density).toInt()
    private val showThresholdPx = (10 * density).toInt()
    private var accumulatedDy = 0
    private var dockShown = true

    var isPaused: Boolean = false
        set(value) {
            field = value
            if (value) {
                accumulatedDy = 0
                show()
            }
        }

    fun show() {
        if (!dockShown) {
            dockShown = true
            target.setFloatingVisible(true, animate = true, fromTop = false)
        }
    }

    fun hide() {
        if (dockShown && !isPaused) {
            dockShown = false
            target.setFloatingVisible(false, animate = true, fromTop = false)
        }
    }

    override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
        if (isPaused) return
        if (!recyclerView.canScrollVertically(-1)) {
            accumulatedDy = 0
            show()
            return
        }
        if ((dy > 0 && accumulatedDy < 0) || (dy < 0 && accumulatedDy > 0)) {
            accumulatedDy = 0
        }
        accumulatedDy += dy
        if (accumulatedDy > hideThresholdPx && dockShown) {
            accumulatedDy = 0
            hide()
        } else if (accumulatedDy < -showThresholdPx && !dockShown) {
            accumulatedDy = 0
            show()
        }
    }
}

fun View.setFloatingVisible(visible: Boolean, animate: Boolean = true, fromTop: Boolean = false) {
    val density = resources.displayMetrics.density
    val hiddenOffset = (if (fromTop) -44f else 48f) * density
    animate().cancel()
    if (!animate) {
        alpha = if (visible) 1f else 0f
        translationY = if (visible) 0f else hiddenOffset
        visibility = if (visible) View.VISIBLE else View.GONE
        return
    }
    if (visible) {
        if (visibility != View.VISIBLE) {
            alpha = 0f
            translationY = hiddenOffset
            visibility = View.VISIBLE
        }
        animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(190L)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .withEndAction(null)
            .start()
    } else {
        if (visibility != View.VISIBLE) return
        animate()
            .alpha(0f)
            .translationY(hiddenOffset)
            .setDuration(165L)
            .setInterpolator(DecelerateInterpolator(1.4f))
            .withEndAction {
                visibility = View.GONE
            }
            .start()
    }
}

object FloatingMenuKit {

    fun enableVeloxEdgeToEdge(activity: ComponentActivity) {
        val barStyle = if (FloatingPalette.isLightTheme) {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        } else {
            SystemBarStyle.dark(Color.TRANSPARENT)
        }
        activity.enableEdgeToEdge(
            statusBarStyle = barStyle,
            navigationBarStyle = barStyle
        )
    }

    /**
     * Closes a viewer cleanly: if launched externally into its own isolated task (`ACTION_VIEW` +
     * `isTaskRoot`), removes the temporary task so Android returns straight to the external caller app
     * instead of revealing an already-open `MainActivity` or leaving a ghost entry in Recents.
     */
    fun finishViewer(activity: ComponentActivity) {
        if (activity.isTaskRoot && activity.intent?.action == android.content.Intent.ACTION_VIEW) {
            activity.finishAndRemoveTask()
        } else {
            activity.finish()
        }
    }

    fun installViewerBackHandler(activity: ComponentActivity) {
        activity.onBackPressedDispatcher.addCallback(
            activity,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    finishViewer(activity)
                }
            }
        )
    }

    fun applySystemAndImeInsets(
        root: View,
        onInsets: (top: Int, bottom: Int, imeBottom: Int) -> Unit
    ) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            onInsets(sys.top, sys.bottom, maxOf(sys.bottom, ime.bottom))
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    fun createCapsuleBackground(
        context: Context,
        fillColor: Int,
        strokeColor: Int,
        radiusDp: Float = 26f,
        strokeDp: Float = 1f
    ): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(fillColor)
            if (strokeDp > 0f && strokeColor != Color.TRANSPARENT) {
                setStroke((strokeDp * density).toInt().coerceAtLeast(1), strokeColor)
            }
        }
    }

    fun createInteractivePillDrawable(
        context: Context,
        fillColor: Int,
        strokeColor: Int,
        radiusDp: Float = 24f,
        strokeDp: Float = 1f
    ): RippleDrawable {
        val density = context.resources.displayMetrics.density
        val content = createCapsuleBackground(context, fillColor, strokeColor, radiusDp, strokeDp)
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(FloatingPalette.RIPPLE), content, mask)
    }

    fun bottomFloatingDockLayoutParams(context: Context, bottomMarginDp: Int = 14): FrameLayout.LayoutParams {
        val density = context.resources.displayMetrics.density
        return FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            marginStart = (12 * density).toInt()
            marginEnd = (12 * density).toInt()
            bottomMargin = (bottomMarginDp * density).toInt()
        }
    }

    fun topFloatingBarLayoutParams(context: Context): FrameLayout.LayoutParams {
        val density = context.resources.displayMetrics.density
        return FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ).apply {
            marginStart = (12 * density).toInt()
            marginEnd = (12 * density).toInt()
            topMargin = (8 * density).toInt()
        }
    }

    // ========================================================================
    // Unified Floating Dialog / Sheet System (replaces native AlertDialog)
    // ========================================================================

    fun showFloatingCustom(
        context: Context,
        title: String,
        subtitle: String? = null,
        cancelable: Boolean = true,
        positiveLabel: String? = null,
        positiveDanger: Boolean = false,
        negativeLabel: String? = null,
        onNegative: (() -> Unit)? = null,
        onPositive: ((android.app.Dialog) -> Unit)? = null,
        contentBuilder: (LinearLayout, android.app.Dialog) -> Unit
    ): android.app.Dialog {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val dialog = android.app.Dialog(context)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setCancelable(cancelable)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = createCapsuleBackground(
                context,
                FloatingPalette.DOCK_ELEVATED,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 24f,
                strokeDp = 1f
            )
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }

        card.addView(TextView(context).apply {
            text = title
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
        })

        if (!subtitle.isNullOrEmpty()) {
            card.addView(TextView(context).apply {
                text = subtitle
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, dp(4), 0, 0)
            })
        }

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(6))
        }
        contentBuilder(body, dialog)
        val maxScrollH = (context.resources.displayMetrics.heightPixels * 0.62f).toInt().coerceAtLeast(dp(220))
        val scroll = object : android.widget.ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedH = View.MeasureSpec.makeMeasureSpec(maxScrollH, View.MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedH)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
            addView(body)
        }
        card.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        if (positiveLabel != null || negativeLabel != null) {
            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, 0)
            }
            if (negativeLabel != null) {
                btnRow.addView(makeDialogActionPill(context, negativeLabel, FloatingPalette.CHIP_BG, FloatingPalette.TEXT_PRIMARY) {
                    dialog.dismiss()
                    onNegative?.invoke()
                })
            }
            if (positiveLabel != null) {
                val fill = if (positiveDanger) FloatingPalette.DANGER else FloatingPalette.ACCENT
                val txtCol = if (positiveDanger) 0xFFFFFFFF.toInt() else FloatingPalette.ON_ACCENT
                val posBtn = makeDialogActionPill(context, positiveLabel, fill, txtCol) {
                    if (onPositive != null) onPositive(dialog) else dialog.dismiss()
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(10) }
                btnRow.addView(posBtn, lp)
            }
            card.addView(btnRow)
        }

        dialog.setContentView(card)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            val maxW = (context.resources.displayMetrics.widthPixels * 0.90f).toInt()
                .coerceAtMost(dp(440))
            setLayout(maxW, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.CENTER)
        }
        dialog.show()
        return dialog
    }

    private fun makeDialogActionPill(
        context: Context,
        label: String,
        fillColor: Int,
        textColor: Int,
        onClick: () -> Unit
    ): TextView {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        return TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = createInteractivePillDrawable(context, fillColor, Color.TRANSPARENT, radiusDp = 18f, strokeDp = 0f)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    data class FloatingActionItem(
        val label: String,
        val icon: FloatingIcon,
        val danger: Boolean = false
    )

    fun showFloatingActionMenu(
        context: Context,
        title: String,
        items: List<FloatingActionItem>,
        subtitle: String? = null,
        onSelected: (Int) -> Unit
    ): android.app.Dialog {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        return showFloatingCustom(
            context = context,
            title = title,
            subtitle = subtitle,
            negativeLabel = "Cerrar"
        ) { body, dialog ->
            items.forEachIndexed { idx, item ->
                val tint = if (item.danger) FloatingPalette.DANGER else FloatingPalette.TEXT_PRIMARY
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(11), dp(14), dp(11))
                    background = createInteractivePillDrawable(
                        context,
                        FloatingPalette.CHIP_BG,
                        Color.TRANSPARENT,
                        radiusDp = 14f,
                        strokeDp = 0f
                    )
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dialog.dismiss()
                        onSelected(idx)
                    }
                }
                row.addView(
                    FloatingIconView(context, item.icon, tint, sizeDp = 19),
                    LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) }
                )
                row.addView(TextView(context).apply {
                    text = item.label
                    setTextColor(tint)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                body.addView(
                    row,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                )
            }
        }
    }

    fun showFloatingChoices(
        context: Context,
        title: String,
        items: List<String>,
        subtitle: String? = null,
        selectedIndex: Int = -1,
        onSelected: (Int) -> Unit
    ): android.app.Dialog {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        return showFloatingCustom(
            context = context,
            title = title,
            subtitle = subtitle,
            negativeLabel = "Cerrar"
        ) { body, dialog ->
            items.forEachIndexed { idx, label ->
                val isSel = idx == selectedIndex
                val row = TextView(context).apply {
                    text = if (isSel) "✓  $label" else label
                    setTextColor(if (isSel) FloatingPalette.ACCENT else FloatingPalette.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    typeface = if (isSel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    background = createInteractivePillDrawable(
                        context,
                        if (isSel) FloatingPalette.DOCK_ACTIVE_BG else FloatingPalette.CHIP_BG,
                        if (isSel) FloatingPalette.ACCENT else Color.TRANSPARENT,
                        radiusDp = 14f,
                        strokeDp = if (isSel) 1f else 0f
                    )
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dialog.dismiss()
                        onSelected(idx)
                    }
                }
                body.addView(
                    row,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                )
            }
        }
    }

    fun showFloatingInput(
        context: Context,
        title: String,
        hint: String,
        initialText: String = "",
        subtitle: String? = null,
        inputType: Int = android.text.InputType.TYPE_CLASS_TEXT,
        positiveLabel: String = "Aceptar",
        cancelable: Boolean = true,
        onCancel: (() -> Unit)? = null,
        onConfirm: (String) -> Unit
    ): android.app.Dialog {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        lateinit var edit: EditText
        return showFloatingCustom(
            context = context,
            title = title,
            subtitle = subtitle,
            cancelable = cancelable,
            positiveLabel = positiveLabel,
            negativeLabel = "Cancelar",
            onNegative = onCancel,
            onPositive = { dlg ->
                val v = edit.text?.toString() ?: ""
                dlg.dismiss()
                onConfirm(v)
            }
        ) { body, _ ->
            edit = EditText(context).apply {
                this.hint = hint
                setText(initialText)
                setSelection(initialText.length)
                setSingleLine(true)
                this.inputType = inputType
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                setHintTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = createCapsuleBackground(
                    context,
                    FloatingPalette.CHIP_BG,
                    FloatingPalette.DOCK_BORDER,
                    radiusDp = 14f,
                    strokeDp = 1f
                )
            }
            body.addView(
                edit,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    fun showFloatingConfirm(
        context: Context,
        title: String,
        message: String,
        positiveLabel: String = "Confirmar",
        danger: Boolean = false,
        onConfirm: () -> Unit
    ): android.app.Dialog {
        return showFloatingCustom(
            context = context,
            title = title,
            positiveLabel = positiveLabel,
            positiveDanger = danger,
            negativeLabel = "Cancelar",
            onPositive = { dlg ->
                dlg.dismiss()
                onConfirm()
            }
        ) { body, _ ->
            body.addView(TextView(context).apply {
                text = message
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            })
        }
    }

    fun showFloatingInfo(
        context: Context,
        title: String,
        message: String,
        extraActionLabel: String? = null,
        onExtraAction: (() -> Unit)? = null
    ): android.app.Dialog {
        return showFloatingCustom(
            context = context,
            title = title,
            positiveLabel = extraActionLabel,
            negativeLabel = "Cerrar",
            onPositive = { dlg ->
                dlg.dismiss()
                onExtraAction?.invoke()
            }
        ) { body, _ ->
            body.addView(TextView(context).apply {
                text = message
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextIsSelectable(true)
            })
        }
    }
}
