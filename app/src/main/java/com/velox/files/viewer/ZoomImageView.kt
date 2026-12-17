package com.velox.files.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

/**
 * Two-layer hardware-accelerated pinch-to-zoom & pan view:
 * 1. Base layer (`baseBitmap`) always draws at 120/144 FPS during active touch gestures.
 * 2. High-detail overlay (`detailBitmap`) covers the exact visible region (`detailBaseRect`
 *    in base-bitmap coordinates), triggered after a 50 ms debounce whenever zoom exceeds base resolution.
 */
class ZoomImageView(context: Context) : View(context) {

    data class ViewportRequest(
        /** Visible region expressed in `baseBitmap` pixel coordinates, clamped to [0..baseW, 0..baseH]. */
        val baseVisibleRect: RectF,
        /** Exact target pixel dimensions of that region on screen. */
        val screenRegionWidth: Int,
        val screenRegionHeight: Int,
        /** Current scale factor: screen pixels per 1 baseBitmap pixel. */
        val screenPixelsPerBasePixel: Float
    )

    private var baseBitmap: Bitmap? = null
    private var detailBitmap: Bitmap? = null
    private val detailBaseRect = RectF()
    private val detailMatrix = Matrix()
    private val detailSrcRect = RectF()

    private val drawMatrix = Matrix()
    private val invMatrix = Matrix()
    private val matrixVals = FloatArray(9)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    private var minScale = 1f
    private var maxZoomMultiplier = 18f
    private var maxScale = 18f
    private var currentScale = 1f
    private var rotationDegrees = 0
    private var swipeDragX = 0f
    private var isHorizontalSwiping = false
    private val density = context.resources.displayMetrics.density

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingViewportRunnable: Runnable? = null

    var onViewportSettled: ((ViewportRequest) -> Unit)? = null
    var onHorizontalSwipe: ((delta: Int) -> Unit)? = null
    var canSwipeGallery: Boolean = false

    fun isZoomedIn(): Boolean = currentScale > minScale * 1.05f
    fun currentRotationDegrees(): Int = ((rotationDegrees % 360) + 360) % 360

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val target = (currentScale * detector.scaleFactor).coerceIn(minScale, maxScale)
                val factor = target / currentScale
                currentScale = target
                drawMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
                clampTranslation()
                invalidate()
                scheduleViewportDetailUpdate()
                return true
            }
        }
    )

    var onSingleTap: (() -> Unit)? = null

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                isHorizontalSwiping = false
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (canSwipeGallery && !isZoomedIn()) {
                    val totalDx = if (e1 != null) e2.x - e1.x else -distanceX
                    val totalDy = if (e1 != null) e2.y - e1.y else -distanceY
                    if (isHorizontalSwiping || (kotlin.math.abs(totalDx) > 14f * density && kotlin.math.abs(totalDx) > kotlin.math.abs(totalDy) * 1.25f)) {
                        isHorizontalSwiping = true
                        swipeDragX = totalDx.coerceIn(-width * 0.45f, width * 0.45f)
                        invalidate()
                        return true
                    }
                }
                drawMatrix.postTranslate(-distanceX, -distanceY)
                clampTranslation()
                invalidate()
                scheduleViewportDetailUpdate()
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (canSwipeGallery && !isZoomedIn() && e1 != null) {
                    val dx = e2.x - e1.x
                    val dy = e2.y - e1.y
                    if (kotlin.math.abs(dx) > 48f * density &&
                        kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.25f &&
                        kotlin.math.abs(velocityX) > 380f * density
                    ) {
                        isHorizontalSwiping = false
                        swipeDragX = 0f
                        invalidate()
                        onHorizontalSwipe?.invoke(if (dx < 0f) +1 else -1)
                        return true
                    }
                }
                return false
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val target = if (currentScale > minScale * 1.6f) {
                    minScale
                } else {
                    (minScale * 3f).coerceAtMost(maxScale)
                }
                if (target <= minScale + 0.01f) {
                    fitToScreen()
                } else {
                    val factor = target / currentScale
                    currentScale = target
                    drawMatrix.postScale(factor, factor, e.x, e.y)
                    clampTranslation()
                    invalidate()
                    scheduleViewportDetailUpdate(immediate = true)
                }
                return true
            }
        }
    )

    fun setMaxZoomMultiplier(multiplier: Float) {
        maxZoomMultiplier = multiplier.coerceIn(4f, 50f)
        maxScale = (minScale * maxZoomMultiplier).coerceAtLeast(4f)
    }

    fun setBitmap(bmp: Bitmap?) {
        clearDetailOverlay()
        baseBitmap = bmp
        rotationDegrees = 0
        fitToScreen()
    }

    fun rotate90Clockwise() {
        val bmp = baseBitmap ?: return
        if (bmp.isRecycled) return
        clearDetailOverlay()
        rotationDegrees = (rotationDegrees + 90) % 360
        fitToScreen()
    }

    fun getRotationDegrees(): Int = rotationDegrees

    fun setDetailOverlay(bmp: Bitmap?, baseRegion: RectF) {
        // Never call Bitmap.recycle() manually on Android 8+ (minSdk 26): ART NativeAllocationRegistry
        // frees Bitmaps safely once HWUI RenderThread finishes drawing them.
        detailBitmap = bmp
        detailBaseRect.set(baseRegion)
        invalidate()
    }

    fun clearDetailOverlay() {
        pendingViewportRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingViewportRunnable = null
        detailBitmap = null
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fitToScreen()
    }

    fun fitToScreen() {
        val bmp = baseBitmap ?: return
        if (width <= 0 || height <= 0 || bmp.width <= 0 || bmp.height <= 0) return

        val rotated = rotationDegrees == 90 || rotationDegrees == 270
        val effW = if (rotated) bmp.height.toFloat() else bmp.width.toFloat()
        val effH = if (rotated) bmp.width.toFloat() else bmp.height.toFloat()

        val sx = width.toFloat() / effW
        val sy = height.toFloat() / effH
        minScale = minOf(sx, sy)
        maxScale = (minScale * maxZoomMultiplier).coerceAtLeast(4f)
        currentScale = minScale

        drawMatrix.reset()
        drawMatrix.postTranslate(-bmp.width * 0.5f, -bmp.height * 0.5f)
        if (rotationDegrees != 0) {
            drawMatrix.postRotate(rotationDegrees.toFloat())
        }
        drawMatrix.postScale(minScale, minScale)
        drawMatrix.postTranslate(width * 0.5f, height * 0.5f)

        clearDetailOverlay()
        invalidate()
        scheduleViewportDetailUpdate(immediate = true)
    }

    private fun clampTranslation() {
        val bmp = baseBitmap ?: return
        val bounds = RectF(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
        drawMatrix.mapRect(bounds)

        var dx = 0f
        var dy = 0f
        dx = when {
            bounds.width() <= width -> (width - bounds.width()) * 0.5f - bounds.left
            bounds.left > 0f -> -bounds.left
            bounds.right < width -> width - bounds.right
            else -> 0f
        }
        dy = when {
            bounds.height() <= height -> (height - bounds.height()) * 0.5f - bounds.top
            bounds.top > 0f -> -bounds.top
            bounds.bottom < height -> height - bounds.bottom
            else -> 0f
        }
        if (dx != 0f || dy != 0f) {
            drawMatrix.postTranslate(dx, dy)
        }
    }

    private fun scheduleViewportDetailUpdate(immediate: Boolean = false) {
        val cb = onViewportSettled ?: return
        val bmp = baseBitmap ?: return
        if (width <= 0 || height <= 0 || bmp.isRecycled) return

        pendingViewportRunnable?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            dispatchViewportRequest(cb, bmp)
        }
        pendingViewportRunnable = task
        if (immediate) {
            mainHandler.post(task)
        } else {
            mainHandler.postDelayed(task, 55L)
        }
    }

    private fun dispatchViewportRequest(cb: (ViewportRequest) -> Unit, bmp: Bitmap) {
        if (!drawMatrix.invert(invMatrix)) return
        val viewRect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val mapped = RectF()
        invMatrix.mapRect(mapped, viewRect)

        // Clamp visible rect to base bitmap bounds
        mapped.left = mapped.left.coerceIn(0f, bmp.width.toFloat())
        mapped.top = mapped.top.coerceIn(0f, bmp.height.toFloat())
        mapped.right = mapped.right.coerceIn(0f, bmp.width.toFloat())
        mapped.bottom = mapped.bottom.coerceIn(0f, bmp.height.toFloat())

        if (mapped.width() < 2f || mapped.height() < 2f) return

        // Compute exact screen-space dimensions for the visible base rect
        val screenBounds = RectF()
        drawMatrix.mapRect(screenBounds, mapped)
        val screenW = screenBounds.width().toInt().coerceIn(16, width.coerceAtLeast(16))
        val screenH = screenBounds.height().toInt().coerceIn(16, height.coerceAtLeast(16))

        drawMatrix.getValues(matrixVals)
        val scaleMag = kotlin.math.hypot(
            matrixVals[Matrix.MSCALE_X].toDouble(),
            matrixVals[Matrix.MSKEW_Y].toDouble()
        ).toFloat()

        cb(ViewportRequest(mapped, screenW, screenH, scaleMag))
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress) {
            gestureDetector.onTouchEvent(event)
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (isHorizontalSwiping) {
                val threshold = (width * 0.22f).coerceAtLeast(72f * density)
                val drag = swipeDragX
                isHorizontalSwiping = false
                swipeDragX = 0f
                invalidate()
                if (event.actionMasked == MotionEvent.ACTION_UP && kotlin.math.abs(drag) >= threshold) {
                    onHorizontalSwipe?.invoke(if (drag < 0f) +1 else -1)
                }
            } else {
                scheduleViewportDetailUpdate()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xFF06080C.toInt())
        val base = baseBitmap ?: return
        val saveCount = if (swipeDragX != 0f) {
            canvas.save().also { canvas.translate(swipeDragX, 0f) }
        } else {
            -1
        }
        if (!base.isRecycled) {
            canvas.drawBitmap(base, drawMatrix, paint)
        }

        val detail = detailBitmap
        if (detail != null && !detail.isRecycled && detailBaseRect.width() > 0f && detailBaseRect.height() > 0f) {
            detailSrcRect.set(0f, 0f, detail.width.toFloat(), detail.height.toFloat())
            detailMatrix.setRectToRect(detailSrcRect, detailBaseRect, Matrix.ScaleToFit.FILL)
            detailMatrix.postConcat(drawMatrix)
            canvas.drawBitmap(detail, detailMatrix, paint)
        }
        if (saveCount >= 0) {
            canvas.restoreToCount(saveCount)
        }
    }

    override fun onDetachedFromWindow() {
        pendingViewportRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingViewportRunnable = null
        super.onDetachedFromWindow()
    }
}
