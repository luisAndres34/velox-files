package com.velox.files.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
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

/**
 * High-FPS Canvas-drawn grid card for Grid view mode (Photos, Videos, Documents, Folders).
 * Uses cached BitmapShader for rounded thumbnails with zero Canvas.clipPath() overhead.
 */
class FastFileGridCardView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val dm = resources.displayMetrics
    private fun spPx(sp: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, dm)

    private val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FloatingPalette.SURFACE }
    private val cardSelectedBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FloatingPalette.SELECTED_BG }
    private val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FloatingPalette.DOCK_BORDER
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val iconBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FloatingPalette.TEXT_PRIMARY
        textSize = spPx(12.5f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }
    private val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FloatingPalette.TEXT_SECONDARY
        textSize = spPx(10.5f)
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = spPx(12f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val checkFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FloatingPalette.ACCENT }
    private val checkStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FloatingPalette.TEXT_SECONDARY
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }
    private val checkTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (FloatingPalette.isLightTheme) 0xFFFFFFFF.toInt() else 0xFF04131D.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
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

    /** Returns true if user tapped the top-right selection badge or icon preview area. */
    fun wasLastTouchOnIcon(): Boolean {
        if (lastTouchX < 0f || previewRect.width() <= 0f) return false
        val cornerSize = 36f * density
        return lastTouchX >= previewRect.right - cornerSize &&
            lastTouchX <= previewRect.right + 6f * density &&
            lastTouchY >= previewRect.top - 6f * density &&
            lastTouchY <= previewRect.top + cornerSize
    }

    private val cardRect = RectF()
    private val previewRect = RectF()

    private var rawTitle: String = ""
    private var ellipsizedTitle: CharSequence = ""
    private var subtitle: String = ""
    private var ellipsizedSubtitle: CharSequence = ""
    private var category: Int = VeloxNative.CAT_BINARY
    private var isDir: Boolean = false
    private var isHidden: Boolean = false
    private var isSelected: Boolean = false
    private var selectionMode: Boolean = false
    private var thumbnail: Bitmap? = null
    private var lastW: Int = 0

    var boundFullPath: String = ""
        private set

    init {
        isClickable = true
        isFocusable = true
    }

    fun bind(
        fullPath: String,
        name: String,
        size: Long,
        fileType: Int,
        category: Int,
        statState: Int,
        flags: Int,
        thumb: Bitmap?,
        selected: Boolean,
        inSelectionMode: Boolean
    ) {
        this.boundFullPath = fullPath
        this.rawTitle = name
        this.category = category
        this.isDir = fileType == VeloxNative.FTYPE_DIR || (flags and VeloxNative.FLAG_SYMLINK_DIR) != 0
        this.isHidden = (flags and VeloxNative.FLAG_HIDDEN) != 0
        this.thumbnail = thumb
        this.isSelected = selected
        this.selectionMode = inSelectionMode
        this.subtitle = when {
            isDir -> "Carpeta"
            statState == VeloxNative.STAT_READY -> Formatters.formatBytes(size)
            else -> ""
        }
        if (width > 0) {
            recomputeEllipsis(width)
            updateThumbShader()
        }
        invalidate()
    }

    fun setSelectionState(selected: Boolean, inSelectionMode: Boolean) {
        if (this.isSelected == selected && this.selectionMode == inSelectionMode) return
        this.isSelected = selected
        this.selectionMode = inSelectionMode
        invalidate()
    }

    fun setThumbnailIfMatching(path: String, bmp: Bitmap?) {
        if (boundFullPath == path && bmp != null) {
            thumbnail = bmp
            updateThumbShader()
            invalidate()
        }
    }

    private fun recomputeEllipsis(w: Int) {
        val avail = (w - 20f * density).coerceAtLeast(32f)
        ellipsizedTitle = if (titlePaint.measureText(rawTitle) <= avail) {
            rawTitle
        } else {
            TextUtils.ellipsize(rawTitle, titlePaint, avail, TextUtils.TruncateAt.END)
        }
        ellipsizedSubtitle = if (subtitle.isEmpty() || subPaint.measureText(subtitle) <= avail) {
            subtitle
        } else {
            TextUtils.ellipsize(subtitle, subPaint, avail, TextUtils.TruncateAt.END)
        }
        lastW = w
    }

    private fun updateThumbShader() {
        val bmp = thumbnail
        if (bmp == null || bmp.isRecycled || previewRect.width() <= 0f) {
            thumbShaderPaint.shader = null
            shaderBitmap = null
            return
        }
        val bw = bmp.width.toFloat().coerceAtLeast(1f)
        val bh = bmp.height.toFloat().coerceAtLeast(1f)
        val scale = maxOf(previewRect.width() / bw, previewRect.height() / bh)
        val dx = previewRect.left + (previewRect.width() - bw * scale) * 0.5f
        val dy = previewRect.top + (previewRect.height() - bh * scale) * 0.5f
        val shader = if (shaderBitmap === bmp && thumbShaderPaint.shader != null) {
            thumbShaderPaint.shader as BitmapShader
        } else {
            shaderBitmap = bmp
            BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).also {
                thumbShaderPaint.shader = it
            }
        }
        thumbMatrix.setScale(scale, scale)
        thumbMatrix.postTranslate(dx, dy)
        shader.setLocalMatrix(thumbMatrix)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w * 1.18f).toInt().coerceAtLeast((132f * density).toInt())
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val pad = 4f * density
        cardRect.set(pad, pad, w - pad, h - pad)
        val innerPad = 6f * density
        val titleFm = titlePaint.fontMetrics
        val subFm = subPaint.fontMetrics
        val titleH = titleFm.descent - titleFm.ascent
        val subH = subFm.descent - subFm.ascent
        val textZone = (titleH + subH + 14f * density).coerceAtLeast(42f * density)
        previewRect.set(
            cardRect.left + innerPad,
            cardRect.top + innerPad,
            cardRect.right - innerPad,
            (cardRect.bottom - textZone).coerceAtLeast(cardRect.top + 48f * density)
        )
        recomputeEllipsis(w)
        updateThumbShader()
    }

    override fun onDraw(canvas: Canvas) {
        val r = 16f * density
        cardBgPaint.color = FloatingPalette.SURFACE
        canvas.drawRoundRect(cardRect, r, r, if (isSelected) cardSelectedBgPaint else cardBgPaint)
        canvas.drawRoundRect(cardRect, r, r, cardBorderPaint)

        val pr = 12f * density
        val bmp = thumbnail
        if (bmp != null && !bmp.isRecycled && thumbShaderPaint.shader != null) {
            canvas.drawRoundRect(previewRect, pr, pr, thumbShaderPaint)
        } else {
            iconBgPaint.color = when {
                isDir -> 0xFF1F3A5F.toInt()
                category == VeloxNative.CAT_IMAGE -> 0xFF1E3A3A.toInt()
                category == VeloxNative.CAT_PDF -> 0xFF4A1D24.toInt()
                category == VeloxNative.CAT_ARCHIVE -> 0xFF3E2D16.toInt()
                category == VeloxNative.CAT_VIDEO -> 0xFF35204D.toInt()
                category == VeloxNative.CAT_APK -> 0xFF1B3B2B.toInt()
                else -> 0xFF212936.toInt()
            }
            canvas.drawRoundRect(previewRect, pr, pr, iconBgPaint)
            vectorIconDrawer.draw(canvas, previewRect, category, isDir)
        }

        if (selectionMode) {
            val cr = 10f * density
            val cx = previewRect.right - 14f * density
            val cy = previewRect.top + 14f * density
            if (isSelected) {
                checkFillPaint.color = FloatingPalette.ACCENT
                canvas.drawCircle(cx, cy, cr, checkFillPaint)
                canvas.drawLine(cx - 4f * density, cy, cx - 1f * density, cy + 3.5f * density, checkTickPaint)
                canvas.drawLine(cx - 1f * density, cy + 3.5f * density, cx + 4.5f * density, cy - 3.5f * density, checkTickPaint)
            } else {
                canvas.drawCircle(cx, cy, cr, checkStrokePaint)
            }
        }

        titlePaint.alpha = if (isHidden) 150 else 255
        val tx = cardRect.left + 10f * density
        val titleFm = titlePaint.fontMetrics
        val subFm = subPaint.fontMetrics
        val ty = previewRect.bottom + 5f * density - titleFm.ascent
        canvas.drawText(ellipsizedTitle, 0, ellipsizedTitle.length, tx, ty, titlePaint)
        if (ellipsizedSubtitle.isNotEmpty()) {
            val subY = ty + titleFm.descent + 2f * density - subFm.ascent
            canvas.drawText(ellipsizedSubtitle, 0, ellipsizedSubtitle.length, tx, subY, subPaint)
        }
    }
}
