package com.velox.files.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import com.velox.files.nativecore.VeloxNative
import com.velox.files.util.Formatters
import kotlin.math.ceil
import kotlin.math.max

/**
 * Custom flat View for 120/144 FPS file listing.
 *
 * Replaces XML layout inflation and nested ConstraintLayouts with a single flat Canvas draw pass.
 * Respects system font scale (`sp`) and computes uniform row height from real FontMetrics so
 * `RecyclerView.setHasFixedSize(true)` stays 100% accurate across all accessibility font scales.
 */
class FastFileRowView(context: Context) : View(context) {

    private val dm = resources.displayMetrics
    private val density = dm.density
    private fun spPx(sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, dm)

    private val padH = 14f * density
    private val iconSize = 44f * density
    private val iconRadius = 11f * density
    private val textLeft = padH + iconSize + 14f * density
    private val rightPad = 14f * density

    private val bgSelectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FloatingPalette.SELECTED_BG
    }
    private val dividerPaint = Paint().apply {
        color = FloatingPalette.DIVIDER
        strokeWidth = (0.75f * density).coerceAtLeast(1f)
    }
    private val iconBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = spPx(12f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FloatingPalette.TEXT_PRIMARY
        textSize = spPx(16.5f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FloatingPalette.TEXT_SECONDARY
        textSize = spPx(13f)
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FloatingPalette.CHIP_BG
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FloatingPalette.ACCENT
        textSize = spPx(11f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    // Dynamic uniform row height derived from real sp FontMetrics (uniform for setHasFixedSize)
    private val titleFm = titlePaint.fontMetrics
    private val subFm = subtitlePaint.fontMetrics
    private val titleLineH = titleFm.descent - titleFm.ascent
    private val subLineH = subFm.descent - subFm.ascent
    private val textGapPx = 3f * density
    private val rowHeightPx = max(
        (68f * density).toInt(),
        ceil(titleLineH + subLineH + textGapPx + 22f * density).toInt()
    )
    private val pillW = max(38f * density, badgeTextPaint.measureText("XLSX") + 12f * density)
    private val pillH = max(22f * density, (badgeTextPaint.descent() - badgeTextPaint.ascent()) + 7f * density)

    private val checkFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FloatingPalette.ACCENT
    }
    private val checkStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FloatingPalette.TEXT_SECONDARY
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }
    private val checkTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (FloatingPalette.isLightTheme) Color.WHITE else 0xFF04131D.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    // Pre-allocated geometry objects (zero allocation in onDraw)
    private val iconRect = RectF()
    private val badgeRect = RectF()

    // Bound row state
    private var rawTitle: String = ""
    private var ellipsizedTitle: CharSequence = ""
    private var rawSubtitle: String = ""
    private var ellipsizedSubtitle: CharSequence = ""
    private var category: Int = VeloxNative.CAT_BINARY
    private var isDir: Boolean = false
    private var isHidden: Boolean = false
    private var isSymlink: Boolean = false
    private var isSelected: Boolean = false
    private var selectionMode: Boolean = false
    private var thumbnail: Bitmap? = null
    private var lastEllipsizeWidth: Float = -1f

    var boundEntryId: Int = -1
        private set
    var boundFullPath: String = ""
        private set

    init {
        isClickable = true
        isFocusable = true
    }

    fun bind(
        entryId: Int,
        fullPath: String,
        name: String,
        size: Long,
        mtime: Long,
        fileType: Int,
        category: Int,
        statState: Int,
        flags: Int,
        thumb: Bitmap?,
        selected: Boolean,
        inSelectionMode: Boolean,
        customSubtitle: String? = null
    ) {
        this.boundEntryId = entryId
        this.boundFullPath = fullPath
        this.category = category
        this.isDir = fileType == VeloxNative.FTYPE_DIR || (flags and VeloxNative.FLAG_SYMLINK_DIR) != 0
        this.isHidden = (flags and VeloxNative.FLAG_HIDDEN) != 0
        this.isSymlink = fileType == VeloxNative.FTYPE_SYMLINK
        this.thumbnail = thumb
        if (thumb == null || thumb.isRecycled) {
            shaderBitmap = null
            thumbShaderPaint.shader = null
        }
        this.isSelected = selected
        this.selectionMode = inSelectionMode

        val newSub = customSubtitle ?: when {
            isDir -> {
                val ts = if (statState == VeloxNative.STAT_READY && mtime > 0L) {
                    " • ${Formatters.formatEpochSeconds(mtime)}"
                } else ""
                if (isSymlink) "Enlace a carpeta$ts" else "Carpeta$ts"
            }
            statState == VeloxNative.STAT_PENDING -> "…"
            statState == VeloxNative.STAT_ERROR -> "Sin metadatos"
            else -> {
                val sym = if (isSymlink) "↗ " else ""
                "$sym${Formatters.formatBytes(size)} • ${Formatters.formatEpochSeconds(mtime)}"
            }
        }

        if (rawTitle != name || rawSubtitle != newSub) {
            rawTitle = name
            rawSubtitle = newSub
            lastEllipsizeWidth = -1f
        }

        titlePaint.alpha = if (isHidden) 155 else 255
        subtitlePaint.alpha = if (isHidden) 140 else 255

        if (width > 0) {
            recomputeEllipsis(width)
        }
        invalidate()
    }

    fun setSelectionState(selected: Boolean, inSelectionMode: Boolean) {
        if (this.isSelected == selected && this.selectionMode == inSelectionMode) return
        this.isSelected = selected
        this.selectionMode = inSelectionMode
        invalidate()
    }

    private val thumbShaderPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val thumbMatrix = Matrix()
    private var shaderBitmap: Bitmap? = null
    private val vectorIconDrawer = FileVectorIconDrawer(density)
    private var lastTouchX: Float = -1f
    private var lastTouchY: Float = -1f

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN ||
            event.actionMasked == android.view.MotionEvent.ACTION_UP
        ) {
            lastTouchX = event.x
            lastTouchY = event.y
        }
        return super.onTouchEvent(event)
    }

    /** Returns true ONLY if the user tapped directly on the left file/folder icon. */
    fun wasLastTouchOnIcon(): Boolean {
        if (lastTouchX < 0f || iconRect.width() <= 0f) return false
        val slop = 6f * density
        return lastTouchX >= iconRect.left - slop &&
            lastTouchX <= iconRect.right + slop &&
            lastTouchY >= iconRect.top - slop &&
            lastTouchY <= iconRect.bottom + slop
    }

    private fun updateThumbShader() {
        val bmp = thumbnail
        if (bmp == null || bmp.isRecycled || iconRect.width() <= 0f) {
            thumbShaderPaint.shader = null
            shaderBitmap = null
            return
        }
        val bw = bmp.width.toFloat().coerceAtLeast(1f)
        val bh = bmp.height.toFloat().coerceAtLeast(1f)
        val side = minOf(bw, bh)
        val sx = (bw - side) * 0.5f
        val sy = (bh - side) * 0.5f
        val scale = iconRect.width() / side
        val shader = if (shaderBitmap === bmp && thumbShaderPaint.shader != null) {
            thumbShaderPaint.shader as BitmapShader
        } else {
            shaderBitmap = bmp
            BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).also {
                thumbShaderPaint.shader = it
            }
        }
        thumbMatrix.setTranslate(-sx, -sy)
        thumbMatrix.postScale(scale, scale)
        thumbMatrix.postTranslate(iconRect.left, iconRect.top)
        shader.setLocalMatrix(thumbMatrix)
    }

    fun setThumbnailIfMatching(fullPath: String, bmp: Bitmap) {
        if (this.boundFullPath == fullPath) {
            this.thumbnail = bmp
            updateThumbShader()
            invalidate()
        }
    }

    private fun recomputeEllipsis(viewWidth: Int) {
        val rightReserved = if (selectionMode) {
            rightPad + 34f * density
        } else if (isDir) {
            rightPad + 8f * density
        } else {
            rightPad + pillW + 10f * density
        }
        val avail = (viewWidth - textLeft - rightReserved).coerceAtLeast(48f * density)
        if (avail != lastEllipsizeWidth || ellipsizedTitle.isEmpty()) {
            lastEllipsizeWidth = avail
            ellipsizedTitle = if (titlePaint.measureText(rawTitle) <= avail) {
                rawTitle
            } else {
                TextUtils.ellipsize(rawTitle, titlePaint, avail, TextUtils.TruncateAt.END)
            }
            ellipsizedSubtitle = if (subtitlePaint.measureText(rawSubtitle) <= avail) {
                rawSubtitle
            } else {
                TextUtils.ellipsize(rawSubtitle, subtitlePaint, avail, TextUtils.TruncateAt.END)
            }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, rowHeightPx)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val iconTop = (h - iconSize) * 0.5f
        iconRect.set(padH, iconTop, padH + iconSize, iconTop + iconSize)
        updateThumbShader()
        recomputeEllipsis(w)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()

        if (isSelected) {
            canvas.drawRect(0f, 0f, w, h, bgSelectedPaint)
        }

        // Left icon or decoded thumbnail (BitmapShader avoids HWUI clipPath stencil overhead!)
        val bmp = thumbnail
        if (bmp != null && !bmp.isRecycled) {
            if (shaderBitmap !== bmp || thumbShaderPaint.shader == null) {
                updateThumbShader()
            }
            canvas.drawRoundRect(iconRect, iconRadius, iconRadius, thumbShaderPaint)
        } else {
            iconBgPaint.color = categoryColor(category, isDir)
            canvas.drawRoundRect(iconRect, iconRadius, iconRadius, iconBgPaint)
            vectorIconDrawer.draw(canvas, iconRect, category, isDir)
        }

        // Vertically centered Title & Subtitle derived from exact sp FontMetrics (never overlaps!)
        val textBlockH = titleLineH + textGapPx + subLineH
        val blockTop = (h - textBlockH) * 0.5f
        val titleY = blockTop - titleFm.ascent
        val subY = blockTop + titleLineH + textGapPx - subFm.ascent
        canvas.drawText(ellipsizedTitle, 0, ellipsizedTitle.length, textLeft, titleY, titlePaint)
        canvas.drawText(ellipsizedSubtitle, 0, ellipsizedSubtitle.length, textLeft, subY, subtitlePaint)

        // Right-hand selection circle or quick type pill
        if (selectionMode) {
            val cx = w - rightPad - 12f * density
            val cy = h * 0.5f
            val r = 11f * density
            if (isSelected) {
                canvas.drawCircle(cx, cy, r, checkFillPaint)
                canvas.drawLine(cx - 4.5f * density, cy, cx - 1f * density, cy + 3.5f * density, checkTickPaint)
                canvas.drawLine(cx - 1f * density, cy + 3.5f * density, cx + 5f * density, cy - 3.5f * density, checkTickPaint)
            } else {
                canvas.drawCircle(cx, cy, r, checkStrokePaint)
            }
        } else if (!isDir) {
            val px = w - rightPad - pillW
            val py = (h - pillH) * 0.5f
            badgeRect.set(px, py, px + pillW, py + pillH)
            canvas.drawRoundRect(badgeRect, 6f * density, 6f * density, badgeBgPaint)
            val badgeLabel = Formatters.categoryLabel(category)
            val by = badgeRect.centerY() - (badgeTextPaint.descent() + badgeTextPaint.ascent()) * 0.5f
            canvas.drawText(badgeLabel, badgeRect.centerX(), by, badgeTextPaint)
        }

        // Hairline bottom divider
        canvas.drawLine(textLeft, h - dividerPaint.strokeWidth, w, h - dividerPaint.strokeWidth, dividerPaint)
    }

    private fun categoryColor(cat: Int, dir: Boolean): Int {
        if (dir) return 0xFF1D4ED8.toInt()
        return when (cat) {
            VeloxNative.CAT_IMAGE -> 0xFF0E7490.toInt()
            VeloxNative.CAT_TEXT -> 0xFF047857.toInt()
            VeloxNative.CAT_PDF -> 0xFFB91C1C.toInt()
            VeloxNative.CAT_VIDEO -> 0xFF6D28D9.toInt()
            VeloxNative.CAT_AUDIO -> 0xFFBE185D.toInt()
            VeloxNative.CAT_ARCHIVE -> 0xFFB45309.toInt()
            VeloxNative.CAT_APK -> 0xFF15803D.toInt()
            VeloxNative.CAT_SHEET -> 0xFF15803D.toInt()
            VeloxNative.CAT_WORD -> 0xFF1D4ED8.toInt()
            VeloxNative.CAT_SLIDE -> 0xFFC2410C.toInt()
            else -> 0xFF334155.toInt()
        }
    }
}
