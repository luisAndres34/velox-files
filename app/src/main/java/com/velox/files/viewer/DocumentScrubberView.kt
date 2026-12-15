package com.velox.files.viewer

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View

/**
 * Ergonomic floating document scrubber (shared by PDF and Text/Hex viewers).
 *
 * - Wide 48 dp invisible touch target on the right edge with a sleek thin visual thumb that
 *   auto-fades after 1.8 s of inactivity.
 * - Real-time floating bubble next to the user's finger (plus optional quick thumbnail preview
 *   for PDF pages when briefly paused).
 * - Decouples logical drag position from heavy rasterization via a short 75 ms settle debounce.
 * - Provides subtle haptic ticks on page transitions and start/end boundaries.
 */
class DocumentScrubberView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val touchZoneWidthPx = 48f * density
    private val thumbIdleWidth = 5f * density
    private val thumbDragWidth = 8f * density
    private val thumbHeight = 46f * density
    private val thumbRightMargin = 5f * density
    private val verticalPad = 14f * density

    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF38BDF8.toInt()
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x338B949E
    }
    private val bubbleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xEE161B22.toInt()
    }
    private val bubbleBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF38BDF8.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val bubbleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF0F6FC.toInt()
        textSize = 12.5f * density
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val previewPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    private val thumbRect = RectF()
    private val trackRect = RectF()
    private val bubbleRect = RectF()
    private val previewDst = RectF()
    private val previewSrc = Rect()

    private var fraction: Float = 0f
    private var enabledScrub: Boolean = false
    private var isDragging: Boolean = false
    private var thumbAlpha: Float = 0f
    private var bubbleLabel: String = ""
    private var previewBitmap: Bitmap? = null
    private var lastHapticStep: Int = -1
    private var hitBoundaryHaptic: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var fadeAnimator: ValueAnimator? = null
    private val hideRunnable = Runnable { animateAlphaTo(0f) }
    private var settleRunnable: Runnable? = null

    /** Called on every touch move to update logical scroll/bubble label instantly at 120/144 FPS. */
    var onScrubMove: ((fraction: Float) -> ScrubFeedback)? = null

    /** Called after brief deceleration pause (75 ms) or finger release for heavy PDF/JNI renders. */
    var onScrubSettled: ((fraction: Float, isReleased: Boolean) -> Unit)? = null

    /** Optional hook to request a tiny thumbnail preview when user pauses briefly during scrub. */
    var onRequestPreview: ((fraction: Float) -> Unit)? = null

    data class ScrubFeedback(
        val label: String,
        val hapticStep: Int
    )

    fun setScrubEnabled(enabled: Boolean) {
        enabledScrub = enabled
        if (!enabled) {
            isDragging = false
            thumbAlpha = 0f
            invalidate()
        }
    }

    fun updateFromDocumentScroll(newFraction: Float) {
        if (isDragging || !enabledScrub) return
        fraction = newFraction.coerceIn(0f, 1f)
        wakeIndicator()
        invalidate()
    }

    fun setPreviewBitmap(bmp: Bitmap?) {
        previewBitmap = bmp
        if (isDragging) invalidate()
    }

    fun isScrubbing(): Boolean = isDragging

    private fun wakeIndicator() {
        mainHandler.removeCallbacks(hideRunnable)
        if (thumbAlpha < 0.95f) {
            animateAlphaTo(1f)
        }
        if (!isDragging) {
            mainHandler.postDelayed(hideRunnable, 1800L)
        }
    }

    private fun animateAlphaTo(target: Float) {
        fadeAnimator?.cancel()
        fadeAnimator = ValueAnimator.ofFloat(thumbAlpha, target).apply {
            duration = if (target > thumbAlpha) 120L else 280L
            addUpdateListener {
                thumbAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!enabledScrub || height <= 0) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.x >= width - touchZoneWidthPx) {
                    isDragging = true
                    lastHapticStep = -1
                    hitBoundaryHaptic = false
                    previewBitmap = null
                    mainHandler.removeCallbacks(hideRunnable)
                    animateAlphaTo(1f)
                    handleDragY(event.y)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDragging) return false
                handleDragY(event.y)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!isDragging) return false
                isDragging = false
                previewBitmap = null
                settleRunnable?.let { mainHandler.removeCallbacks(it) }
                settleRunnable = null
                onScrubSettled?.invoke(fraction, true)
                mainHandler.postDelayed(hideRunnable, 1800L)
                invalidate()
                return true
            }
        }
        return isDragging
    }

    private fun handleDragY(y: Float) {
        val usableH = (height - 2f * verticalPad - thumbHeight).coerceAtLeast(1f)
        val rawFrac = ((y - verticalPad - thumbHeight * 0.5f) / usableH).coerceIn(0f, 1f)
        fraction = rawFrac

        val fb = onScrubMove?.invoke(fraction)
        if (fb != null) {
            bubbleLabel = fb.label
            if (fb.hapticStep != lastHapticStep) {
                lastHapticStep = fb.hapticStep
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
        }

        val atBoundary = fraction <= 0.001f || fraction >= 0.999f
        if (atBoundary && !hitBoundaryHaptic) {
            hitBoundaryHaptic = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        } else if (!atBoundary) {
            hitBoundaryHaptic = false
        }

        // Decoupled settle callback (75 ms) so rapid scrubbing doesn't flood PDF render queue
        settleRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (isDragging) {
                onScrubSettled?.invoke(fraction, false)
                onRequestPreview?.invoke(fraction)
            }
        }
        settleRunnable = r
        mainHandler.postDelayed(r, 75L)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!enabledScrub || thumbAlpha <= 0.01f || height <= 0) return

        val usableH = (height - 2f * verticalPad - thumbHeight).coerceAtLeast(1f)
        val thumbTop = verticalPad + fraction * usableH
        val tw = if (isDragging) thumbDragWidth else thumbIdleWidth
        val right = width - thumbRightMargin
        val left = right - tw

        // Subtle track while dragging
        if (isDragging) {
            trackRect.set(right - 2.5f * density, verticalPad, right - 0.5f * density, height - verticalPad)
            canvas.drawRoundRect(trackRect, 2f * density, 2f * density, trackPaint)
        }

        thumbPaint.alpha = (thumbAlpha * 235).toInt().coerceIn(0, 255)
        thumbRect.set(left, thumbTop, right, thumbTop + thumbHeight)
        canvas.drawRoundRect(thumbRect, tw * 0.5f, tw * 0.5f, thumbPaint)

        // Floating live bubble next to the user's finger
        if (isDragging && bubbleLabel.isNotEmpty()) {
            val padH = 12f * density
            val padV = 8f * density
            val textW = bubbleTextPaint.measureText(bubbleLabel)
            val fm = bubbleTextPaint.fontMetrics
            val textH = fm.descent - fm.ascent

            val prev = previewBitmap?.takeIf { !it.isRecycled }
            val prevW = if (prev != null) 78f * density else 0f
            val prevH = if (prev != null) (prevW * (prev.height.toFloat() / prev.width.coerceAtLeast(1))).coerceIn(48f * density, 118f * density) else 0f

            val boxW = maxOf(textW + 2f * padH, prevW + 2f * padH)
            val boxH = textH + 2f * padV + if (prev != null) prevH + 8f * density else 0f

            val boxRight = left - 14f * density
            val boxLeft = (boxRight - boxW).coerceAtLeast(12f * density)
            val centerY = (thumbTop + thumbHeight * 0.5f).coerceIn(verticalPad + boxH * 0.5f, height - verticalPad - boxH * 0.5f)
            val boxTop = centerY - boxH * 0.5f

            bubbleRect.set(boxLeft, boxTop, boxLeft + boxW, boxTop + boxH)
            canvas.drawRoundRect(bubbleRect, 12f * density, 12f * density, bubbleBgPaint)
            canvas.drawRoundRect(bubbleRect, 12f * density, 12f * density, bubbleBorderPaint)

            var curY = boxTop + padV
            if (prev != null) {
                val pLeft = boxLeft + (boxW - prevW) * 0.5f
                previewSrc.set(0, 0, prev.width, prev.height)
                previewDst.set(pLeft, curY, pLeft + prevW, curY + prevH)
                canvas.drawBitmap(prev, previewSrc, previewDst, previewPaint)
                curY += prevH + 8f * density
            }

            val textX = boxLeft + (boxW - textW) * 0.5f
            val textY = curY - fm.ascent
            canvas.drawText(bubbleLabel, textX, textY, bubbleTextPaint)
        }
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacksAndMessages(null)
        fadeAnimator?.cancel()
        super.onDetachedFromWindow()
    }
}
