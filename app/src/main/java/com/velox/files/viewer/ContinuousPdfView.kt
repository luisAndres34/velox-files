package com.velox.files.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.math.floor

/**
 * True continuous 2D scrolling PDF viewport with a single unified coordinate space `(scrollX, scrollY, scale)`.
 *
 * - Stacks all pages vertically using precomputed `(pageW, pageH, pageY)` geometry so variable-size
 *   PDFs scroll smoothly across page boundaries (rendering page N and N+1 simultaneously).
 * - Multi-page LRU base layer cache (`visible - 1 .. visible + 2`) with instant cancellation of
 *   off-screen render jobs during rapid flings.
 * - Multi-page HD vector overlays (`hayro::render_into` / `PdfRenderer` matrix) covering ONLY the
 *   visible viewport slice of every visible page at 1:1 screen pixel sharpness.
 * - Exact geometric search highlight boxes & focal centering preserving current zoom.
 */
class ContinuousPdfView(context: Context) : View(context) {

    interface PageRenderer {
        fun renderBasePage(pageIndex: Int, targetWidthPx: Int): Bitmap?
        fun renderBasePage(pageIndex: Int, targetWidthPx: Int, highPriority: Boolean): Bitmap? =
            renderBasePage(pageIndex, targetWidthPx)
        fun renderBasePage(pageIndex: Int, targetWidthPx: Int, highPriority: Boolean, expectedGen: Long): Bitmap? =
            renderBasePage(pageIndex, targetWidthPx, highPriority)
        fun renderPageRegion(
            pageIndex: Int,
            scalePxPerPt: Float,
            viewportX: Float,
            viewportY: Float,
            viewportW: Int,
            viewportH: Int
        ): Bitmap?
        fun renderPageRegion(
            pageIndex: Int,
            scalePxPerPt: Float,
            viewportX: Float,
            viewportY: Float,
            viewportW: Int,
            viewportH: Int,
            expectedGen: Long
        ): Bitmap? = renderPageRegion(pageIndex, scalePxPerPt, viewportX, viewportY, viewportW, viewportH)
        fun getPageHighlights(pageIndex: Int): FloatArray?
        fun hasActiveSearch(): Boolean = false
        fun bumpRenderGen(): Long = 0L
    }

    private data class HdOverlay(
        val bitmap: Bitmap,
        /** Region in page PDF points covered by `bitmap`. */
        val ptRect: RectF,
        val scalePxPerPt: Float
    )

    private val density = resources.displayMetrics.density
    private val sideMarginPx = 6f * density
    private var topMarginPx = 8f * density
    private var bottomMarginPx = 8f * density

    var onSingleTap: (() -> Unit)? = null
    var onLongPressPagePoint: ((pageIndex: Int, ptX: Float, ptY: Float) -> Unit)? = null
    var onDragSelectionHandle: ((pageIndex: Int, isEndHandle: Boolean, ptX: Float, ptY: Float) -> Unit)? = null
    var onSelectionCleared: (() -> Unit)? = null

    // Interactive PDF text selection state
    private var selPage: Int = -1
    private var selRects: FloatArray = FloatArray(0)
    private var draggingHandle: Int = 0 // 0=none, 1=start, 2=end
    private var startHandleScreenX: Float = -1000f
    private var startHandleScreenY: Float = -1000f
    private var endHandleScreenX: Float = -1000f
    private var endHandleScreenY: Float = -1000f
    private val selFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = (com.velox.files.ui.FloatingPalette.ACCENT and 0x00FFFFFF) or 0x55000000
    }
    private val selHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = com.velox.files.ui.FloatingPalette.ACCENT
    }
    private val selHandleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }

    // Document geometry (PDF points)
    private var pageCount: Int = 0
    private var pageWidths = FloatArray(0)
    private var pageHeights = FloatArray(0)
    private var pageYOffsets = FloatArray(0)
    private var maxPageW: Float = 612f
    private var totalDocHeightPt: Float = 792f

    // Single unified camera
    private var fitScale: Float = 1f
    private var scalePxPerPt: Float = 1f
    private var minScale: Float = 1f
    private var maxScale: Float = 25f
    private var scrollX: Float = 0f
    private var scrollY: Float = 0f
    private var currentPrimaryPage: Int = 0
    private var isScrubbingFast: Boolean = false

    private var renderer: PageRenderer? = null
    private var currentRenderGen: Long = 0L

    // Multi-page LRU base layer cache (~40 MB max) + fast live-scrub cache (~16 MB max)
    private val baseCache = object : LruCache<Int, Bitmap>(40 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.allocationByteCount / 1024
    }
    private val scrubCache = object : LruCache<Int, Bitmap>(16 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.allocationByteCount / 1024
    }
    private val pendingBaseJobs = ConcurrentHashMap<Int, Future<*>>()
    private val pendingScrubJobs = ConcurrentHashMap<Int, Future<*>>()
    private val hdOverlays = ConcurrentHashMap<Int, HdOverlay>()
    private val highlightCache = ConcurrentHashMap<Int, FloatArray>()
    private val highlightPending = ConcurrentHashMap<Int, Boolean>()
    private val highlightGen = AtomicLong(0L)
    private val docGen = AtomicLong(0L)

    private val renderExecutor: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "velox-pdf-tile").apply { priority = Thread.NORM_PRIORITY }
    }
    private var hdFuture: Future<*>? = null
    private val hdGen = AtomicLong(0L)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var hdDebounceRunnable: Runnable? = null

    // Reusable Paints & Rects (zero allocation in onDraw)
    private val bgPaint = Paint().apply { color = com.velox.files.ui.FloatingPalette.BG }
    private val paperPaint = Paint().apply { color = 0xFFFFFFFF.toInt() }
    private val paperBorderPaint = Paint().apply {
        color = com.velox.files.ui.FloatingPalette.DOCK_BORDER
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val hlOtherPaint = Paint().apply { color = 0x66F5C431 }
    private val hlActivePaint = Paint().apply { color = 0xAAFF6D00.toInt() }
    private val hlActiveStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF9100.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }

    private val dstRectF = RectF()
    private val srcRect = Rect()
    private val hlRectF = RectF()

    private val scroller = OverScroller(context)

    var onScrollChanged: ((primaryPage: Int, pageCount: Int, fraction: Float) -> Unit)? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (pageCount == 0) return false
                val oldScale = scalePxPerPt
                val newScale = (oldScale * detector.scaleFactor).coerceIn(minScale, maxScale)
                if (newScale == oldScale) return true

                // Anchor pinch zoom exactly on (focusX, focusY) in global document point space
                val oldOriginX = docOriginX(oldScale)
                val focusDocX = (detector.focusX + scrollX - oldOriginX) / oldScale
                val focusDocY = (detector.focusY + scrollY - topMarginPx) / oldScale

                scalePxPerPt = newScale
                val newOriginX = docOriginX(newScale)
                scrollX = focusDocX * newScale + newOriginX - detector.focusX
                scrollY = focusDocY * newScale + topMarginPx - detector.focusY
                clampScroll()

                notifyScrollChanged()
                invalidate()
                scheduleHdRefresh()
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                scroller.forceFinished(true)
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                scrollX += distanceX
                scrollY += distanceY
                clampScroll()
                notifyScrollChanged()
                invalidate()
                scheduleHdRefresh()
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                val maxX = maxScrollX().toInt().coerceAtLeast(0)
                val maxY = maxScrollY().toInt().coerceAtLeast(0)
                scroller.fling(
                    scrollX.toInt(),
                    scrollY.toInt(),
                    (-velocityX).toInt(),
                    (-velocityY).toInt(),
                    0,
                    maxX,
                    0,
                    maxY
                )
                postInvalidateOnAnimation()
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (selPage >= 0) {
                    clearSelection(notify = true)
                    return true
                }
                onSingleTap?.invoke()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (pageCount == 0) return
                val hit = screenToPagePoint(e.x, e.y) ?: return
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                onLongPressPagePoint?.invoke(hit.first, hit.second, hit.third)
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (pageCount == 0) return true
                val targetScale = if (scalePxPerPt > fitScale * 1.45f) {
                    fitScale
                } else {
                    (fitScale * 2.75f).coerceAtMost(maxScale)
                }
                val oldScale = scalePxPerPt
                val oldOriginX = docOriginX(oldScale)
                val focusDocX = (e.x + scrollX - oldOriginX) / oldScale
                val focusDocY = (e.y + scrollY - topMarginPx) / oldScale

                scalePxPerPt = targetScale
                val newOriginX = docOriginX(targetScale)
                scrollX = focusDocX * targetScale + newOriginX - e.x
                scrollY = focusDocY * targetScale + topMarginPx - e.y
                clampScroll()

                notifyScrollChanged()
                invalidate()
                scheduleHdRefresh(immediate = true)
                return true
            }
        }
    )

    fun bindDocument(
        pageCount: Int,
        flatGeometry: FloatArray,
        pageRenderer: PageRenderer
    ) {
        docGen.incrementAndGet()
        clearAllCaches()
        this.renderer = pageRenderer
        this.currentRenderGen = pageRenderer.bumpRenderGen()
        this.pageCount = pageCount
        this.pageWidths = FloatArray(pageCount)
        this.pageHeights = FloatArray(pageCount)
        this.pageYOffsets = FloatArray(pageCount)

        var maxW = 1f
        var endY = 1f
        for (i in 0 until pageCount) {
            val base = i * 3
            val pw = flatGeometry.getOrElse(base) { 612f }.coerceAtLeast(1f)
            val ph = flatGeometry.getOrElse(base + 1) { 792f }.coerceAtLeast(1f)
            val py = flatGeometry.getOrElse(base + 2) { i * 804f }
            pageWidths[i] = pw
            pageHeights[i] = ph
            pageYOffsets[i] = py
            if (pw > maxW) maxW = pw
            val bot = py + ph
            if (bot > endY) endY = bot
        }
        maxPageW = maxW
        totalDocHeightPt = endY
        scrollX = 0f
        scrollY = 0f
        currentPrimaryPage = 0

        recomputeScaleBounds(resetScale = true)
        notifyScrollChanged()
        invalidate()
        scheduleHdRefresh(immediate = true)
    }

    fun invalidateHighlights() {
        highlightGen.incrementAndGet()
        highlightCache.clear()
        highlightPending.clear()
        invalidate()
    }

    fun setSelection(pageIndex: Int, flatRects: FloatArray) {
        selPage = if (flatRects.size >= 4) pageIndex else -1
        selRects = if (flatRects.size >= 4) flatRects else FloatArray(0)
        invalidate()
    }

    fun clearSelection(notify: Boolean = false) {
        if (selPage >= 0 || selRects.isNotEmpty()) {
            selPage = -1
            selRects = FloatArray(0)
            draggingHandle = 0
            invalidate()
            if (notify) onSelectionCleared?.invoke()
        }
    }

    fun hasSelection(): Boolean = selPage >= 0 && selRects.size >= 4

    private fun screenToPagePoint(sx: Float, sy: Float): Triple<Int, Float, Float>? {
        if (pageCount == 0 || scalePxPerPt <= 0f) return null
        val originX = docOriginX(scalePxPerPt)
        val (firstVis, lastVis) = visiblePageRange()
        for (p in firstVis..lastVis) {
            val pxLeft = originX + pageLeftPt(p) * scalePxPerPt - scrollX
            val pxTop = topMarginPx + pageYOffsets[p] * scalePxPerPt - scrollY
            val pxRight = pxLeft + pageWidths[p] * scalePxPerPt
            val pxBottom = pxTop + pageHeights[p] * scalePxPerPt
            if (sx >= pxLeft - 16f * density && sx <= pxRight + 16f * density &&
                sy >= pxTop - 16f * density && sy <= pxBottom + 16f * density
            ) {
                val ptX = ((sx - pxLeft) / scalePxPerPt).coerceIn(0f, pageWidths[p])
                val ptY = ((sy - pxTop) / scalePxPerPt).coerceIn(0f, pageHeights[p])
                return Triple(p, ptX, ptY)
            }
        }
        return null
    }

    private fun screenToSpecificPagePoint(pageIndex: Int, sx: Float, sy: Float): Pair<Float, Float>? {
        if (pageIndex !in 0 until pageCount || scalePxPerPt <= 0f) return null
        val originX = docOriginX(scalePxPerPt)
        val pxLeft = originX + pageLeftPt(pageIndex) * scalePxPerPt - scrollX
        val pxTop = topMarginPx + pageYOffsets[pageIndex] * scalePxPerPt - scrollY
        val ptX = ((sx - pxLeft) / scalePxPerPt).coerceIn(0f, pageWidths[pageIndex])
        val ptY = ((sy - pxTop) / scalePxPerPt).coerceIn(0f, pageHeights[pageIndex])
        return ptX to ptY
    }

    fun getCurrentPage(): Int = currentPrimaryPage

    enum class ReadingTheme { LIGHT, SEPIA, DARK_INVERT }

    private var readingTheme: ReadingTheme = ReadingTheme.LIGHT

    private val sepiaFilter = android.graphics.ColorMatrixColorFilter(
        floatArrayOf(
            0.96f, 0.04f, 0f, 0f, 0f,
            0.03f, 0.90f, 0.02f, 0f, 0f,
            0.01f, 0.04f, 0.78f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        )
    )
    private val darkInvertFilter = android.graphics.ColorMatrixColorFilter(
        floatArrayOf(
            -0.88f, 0f, 0f, 0f, 236f,
            0f, -0.88f, 0f, 0f, 238f,
            0f, 0f, -0.88f, 0f, 242f,
            0f, 0f, 0f, 1f, 0f
        )
    )

    fun cycleReadingTheme(): ReadingTheme {
        readingTheme = when (readingTheme) {
            ReadingTheme.LIGHT -> ReadingTheme.SEPIA
            ReadingTheme.SEPIA -> ReadingTheme.DARK_INVERT
            ReadingTheme.DARK_INVERT -> ReadingTheme.LIGHT
        }
        applyReadingTheme()
        return readingTheme
    }

    fun getReadingTheme(): ReadingTheme = readingTheme

    private fun applyReadingTheme() {
        when (readingTheme) {
            ReadingTheme.LIGHT -> {
                bitmapPaint.colorFilter = null
                paperPaint.color = 0xFFFFFFFF.toInt()
            }
            ReadingTheme.SEPIA -> {
                bitmapPaint.colorFilter = sepiaFilter
                paperPaint.color = 0xFFF5ECD7.toInt()
            }
            ReadingTheme.DARK_INVERT -> {
                bitmapPaint.colorFilter = darkInvertFilter
                paperPaint.color = 0xFF14181F.toInt()
            }
        }
        invalidate()
    }

    fun resetZoom() {
        if (pageCount == 0 || fitScale <= 0f) return
        scroller.forceFinished(true)
        currentRenderGen = renderer?.bumpRenderGen() ?: 0L
        val anchorCenterY = ((scrollY + height * 0.45f - topMarginPx) / scalePxPerPt).coerceAtLeast(0f)
        scalePxPerPt = fitScale
        scrollX = 0f
        scrollY = topMarginPx + anchorCenterY * scalePxPerPt - height * 0.45f
        clampScroll()
        notifyScrollChanged()
        invalidate()
        scheduleHdRefresh(immediate = true)
    }

    fun setFastScrubbing(active: Boolean) {
        if (isScrubbingFast != active) {
            currentRenderGen = renderer?.bumpRenderGen() ?: 0L
        }
        isScrubbingFast = active
        if (!active) {
            invalidate()
            scheduleHdRefresh(immediate = true)
        }
    }

    /** Jumps proportionally to `fraction` [0..1] across total document height and returns landing page index. */
    fun scrollToFraction(fraction: Float, deferRender: Boolean): Int {
        scroller.forceFinished(true)
        if (!isScrubbingFast && deferRender) {
            currentRenderGen = renderer?.bumpRenderGen() ?: 0L
        }
        isScrubbingFast = deferRender
        scrollY = fraction.coerceIn(0f, 1f) * maxScrollY()
        clampScroll()
        val page = computePrimaryPage()
        currentPrimaryPage = page
        if (!deferRender) {
            currentRenderGen = renderer?.bumpRenderGen() ?: 0L
            invalidate()
            scheduleHdRefresh(immediate = true)
        } else {
            invalidate()
        }
        return page
    }

    fun jumpToPage(pageIndex: Int) {
        if (pageCount == 0) return
        scroller.forceFinished(true)
        currentRenderGen = renderer?.bumpRenderGen() ?: 0L
        val p = pageIndex.coerceIn(0, pageCount - 1)
        scrollY = (pageYOffsets[p] * scalePxPerPt).coerceIn(0f, maxScrollY())
        clampScroll()
        notifyScrollChanged()
        invalidate()
        scheduleHdRefresh(immediate = true)
    }

    /**
     * Centers the exact search highlight box `(x0, y0, x1, y1)` on `pageIndex` vertically AND
     * horizontally in the viewport while preserving the user's current zoom level!
     */
    fun scrollToHighlight(pageIndex: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
        if (pageIndex !in 0 until pageCount || width <= 0 || height <= 0) return
        scroller.forceFinished(true)
        currentRenderGen = renderer?.bumpRenderGen() ?: 0L

        val centerPtX = pageLeftPt(pageIndex) + (x0 + x1) * 0.5f
        val centerPtY = pageYOffsets[pageIndex] + (y0 + y1) * 0.5f

        val originX = docOriginX(scalePxPerPt)
        scrollX = originX + centerPtX * scalePxPerPt - width * 0.5f
        scrollY = topMarginPx + centerPtY * scalePxPerPt - height * 0.45f
        clampScroll()

        highlightCache.clear()
        notifyScrollChanged()
        invalidate()
        scheduleHdRefresh(immediate = true)
    }

    fun release() {
        hdDebounceRunnable?.let { mainHandler.removeCallbacks(it) }
        hdFuture?.cancel(true)
        clearAllCaches()
        renderExecutor.shutdownNow()
    }

    private fun clearAllCaches() {
        for (f in pendingBaseJobs.values) f.cancel(true)
        pendingBaseJobs.clear()
        for (f in pendingScrubJobs.values) f.cancel(true)
        pendingScrubJobs.clear()
        baseCache.evictAll()
        scrubCache.evictAll()
        // Never call Bitmap.recycle() manually on Android 8+ (minSdk = 26): ART's NativeAllocationRegistry
        // frees Bitmaps safely once the UI thread & HWUI RenderThread finish drawing them.
        hdOverlays.clear()
        highlightGen.incrementAndGet()
        highlightCache.clear()
        highlightPending.clear()
    }

    private fun pageLeftPt(pageIndex: Int): Float = (maxPageW - pageWidths[pageIndex]) * 0.5f

    private fun docOriginX(scale: Float): Float {
        val docW = maxPageW * scale
        return if (docW + 2f * sideMarginPx <= width) {
            (width - docW) * 0.5f
        } else {
            sideMarginPx
        }
    }

    fun setContentInsets(topPx: Float, bottomPx: Float) {
        val newTop = (8f * density) + topPx.coerceAtLeast(0f)
        val newBottom = (8f * density) + bottomPx.coerceAtLeast(0f)
        if (kotlin.math.abs(newTop - topMarginPx) < 0.5f && kotlin.math.abs(newBottom - bottomMarginPx) < 0.5f) {
            return
        }
        topMarginPx = newTop
        bottomMarginPx = newBottom
        clampScroll()
        invalidate()
    }

    private fun maxScrollX(): Float {
        val docW = maxPageW * scalePxPerPt + 2f * sideMarginPx
        return (docW - width).coerceAtLeast(0f)
    }

    private fun maxScrollY(): Float {
        val docH = totalDocHeightPt * scalePxPerPt + topMarginPx + bottomMarginPx
        return (docH - height).coerceAtLeast(0f)
    }

    private fun clampScroll() {
        scrollX = scrollX.coerceIn(0f, maxScrollX())
        scrollY = scrollY.coerceIn(0f, maxScrollY())
    }

    private fun recomputeScaleBounds(resetScale: Boolean) {
        if (width <= 0 || maxPageW <= 0f) return
        val oldFit = fitScale
        fitScale = ((width - 2f * sideMarginPx).coerceAtLeast(64f)) / maxPageW
        minScale = fitScale
        maxScale = (fitScale * 25f).coerceAtLeast(10f)
        scalePxPerPt = if (resetScale || oldFit <= 0f) {
            fitScale
        } else {
            (scalePxPerPt * (fitScale / oldFit)).coerceIn(minScale, maxScale)
        }
        clampScroll()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recomputeScaleBounds(resetScale = oldw == 0)
        invalidate()
        scheduleHdRefresh(immediate = true)
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollX = scroller.currX.toFloat()
            scrollY = scroller.currY.toFloat()
            clampScroll()
            notifyScrollChanged()
            postInvalidateOnAnimation()
            if (scroller.isFinished) {
                scheduleHdRefresh()
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (selPage >= 0 && selRects.size >= 4) {
            val touchRad = 28f * density
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val dStart = kotlin.math.hypot(
                        (event.x - startHandleScreenX).toDouble(),
                        (event.y - startHandleScreenY).toDouble()
                    ).toFloat()
                    val dEnd = kotlin.math.hypot(
                        (event.x - endHandleScreenX).toDouble(),
                        (event.y - endHandleScreenY).toDouble()
                    ).toFloat()
                    if (dStart <= touchRad || dEnd <= touchRad) {
                        draggingHandle = if (dStart <= dEnd) 1 else 2
                        scroller.forceFinished(true)
                        return true
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (draggingHandle != 0) {
                        val pt = screenToSpecificPagePoint(selPage, event.x, event.y)
                        if (pt != null) {
                            onDragSelectionHandle?.invoke(selPage, draggingHandle == 2, pt.first, pt.second)
                        }
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (draggingHandle != 0) {
                        draggingHandle = 0
                        return true
                    }
                }
            }
        }
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress) {
            gestureDetector.onTouchEvent(event)
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            scheduleHdRefresh()
        }
        return true
    }

    private fun visiblePageRange(): Pair<Int, Int> {
        if (pageCount == 0) return 0 to -1
        val topPt = ((scrollY - topMarginPx) / scalePxPerPt).coerceAtLeast(0f)
        val botPt = ((scrollY + height - topMarginPx) / scalePxPerPt).coerceAtLeast(topPt)

        // Binary search first page whose bottom >= topPt
        var lo = 0
        var hi = pageCount - 1
        var first = pageCount - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (pageYOffsets[mid] + pageHeights[mid] >= topPt) {
                first = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        var last = first
        while (last + 1 < pageCount && pageYOffsets[last + 1] <= botPt) {
            last++
        }
        return first to last
    }

    private fun computePrimaryPage(): Int {
        if (pageCount == 0) return 0
        val centerPt = ((scrollY + height * 0.45f - topMarginPx) / scalePxPerPt).coerceAtLeast(0f)
        var lo = 0
        var hi = pageCount - 1
        var best = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (pageYOffsets[mid] <= centerPt) {
                best = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return best
    }

    private fun notifyScrollChanged() {
        currentPrimaryPage = computePrimaryPage()
        val maxY = maxScrollY()
        val frac = if (maxY > 0f) (scrollY / maxY).coerceIn(0f, 1f) else 0f
        onScrollChanged?.invoke(currentPrimaryPage, pageCount, frac)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        if (pageCount == 0 || width <= 0 || height <= 0) return

        val (firstVis, lastVis) = visiblePageRange()
        if (firstVis > lastVis) return

        // Cancel off-screen jobs and request either live fast-scrub renders or full-res base renders
        if (isScrubbingFast) {
            val baseIt = pendingBaseJobs.entries.iterator()
            while (baseIt.hasNext()) {
                val entry = baseIt.next()
                if (entry.key < firstVis || entry.key > lastVis) {
                    entry.value.cancel(true)
                    baseIt.remove()
                }
            }
            val scrubIt = pendingScrubJobs.entries.iterator()
            while (scrubIt.hasNext()) {
                val entry = scrubIt.next()
                if (entry.key < firstVis || entry.key > lastVis) {
                    entry.value.cancel(true)
                    scrubIt.remove()
                }
            }
            for (p in firstVis..lastVis) {
                if (baseCache.get(p) == null && scrubCache.get(p) == null) {
                    ensureScrubPageRequested(p)
                }
            }
        } else {
            val keepMin = (firstVis - 1).coerceAtLeast(0)
            val keepMax = (lastVis + 2).coerceAtMost(pageCount - 1)
            val it = pendingBaseJobs.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key < keepMin || entry.key > keepMax) {
                    entry.value.cancel(true)
                    it.remove()
                }
            }
            val scrubIt = pendingScrubJobs.entries.iterator()
            while (scrubIt.hasNext()) {
                scrubIt.next().value.cancel(true)
                scrubIt.remove()
            }
            for (p in firstVis..lastVis) ensureBasePageRequested(p, highPriority = true)
            if (keepMin < firstVis) ensureBasePageRequested(keepMin, highPriority = false)
            for (p in (lastVis + 1)..keepMax) ensureBasePageRequested(p, highPriority = false)
        }

        val originX = docOriginX(scalePxPerPt)
        for (p in firstVis..lastVis) {
            val pxLeft = originX + pageLeftPt(p) * scalePxPerPt - scrollX
            val pxTop = topMarginPx + pageYOffsets[p] * scalePxPerPt - scrollY
            val pxRight = pxLeft + pageWidths[p] * scalePxPerPt
            val pxBottom = pxTop + pageHeights[p] * scalePxPerPt

            dstRectF.set(pxLeft, pxTop, pxRight, pxBottom)
            canvas.drawRect(dstRectF, paperPaint)

            val baseBmp = baseCache.get(p) ?: scrubCache.get(p)
            if (baseBmp != null && !baseBmp.isRecycled) {
                srcRect.set(0, 0, baseBmp.width, baseBmp.height)
                canvas.drawBitmap(baseBmp, srcRect, dstRectF, bitmapPaint)
            }

            // Draw HD vector overlay seamlessly aligned to this page's visible PDF point rect
            val hd = hdOverlays[p]
            if (hd != null && !hd.bitmap.isRecycled && scalePxPerPt > fitScale * 1.12f) {
                val ovLeft = pxLeft + hd.ptRect.left * scalePxPerPt
                val ovTop = pxTop + hd.ptRect.top * scalePxPerPt
                val ovRight = pxLeft + hd.ptRect.right * scalePxPerPt
                val ovBottom = pxTop + hd.ptRect.bottom * scalePxPerPt
                dstRectF.set(ovLeft, ovTop, ovRight, ovBottom)
                srcRect.set(0, 0, hd.bitmap.width, hd.bitmap.height)
                canvas.drawBitmap(hd.bitmap, srcRect, dstRectF, bitmapPaint)
            }

            // Draw exact geometric search highlights over the page only when a search is active
            if (renderer?.hasActiveSearch() == true) {
                val hl = highlightCache[p]
                if (hl == null) {
                    requestPageHighlightsAsync(p)
                } else if (hl.size >= 5) {
                    var i = 0
                    while (i + 4 < hl.size) {
                        val hx0 = pxLeft + hl[i] * scalePxPerPt
                        val hy0 = pxTop + hl[i + 1] * scalePxPerPt
                        val hx1 = pxLeft + hl[i + 2] * scalePxPerPt
                        val hy1 = pxTop + hl[i + 3] * scalePxPerPt
                        val isAct = hl[i + 4] > 0.5f
                        hlRectF.set(hx0 - 1f * density, hy0 - 1f * density, hx1 + 1f * density, hy1 + 1f * density)
                        canvas.drawRoundRect(hlRectF, 2f * density, 2f * density, if (isAct) hlActivePaint else hlOtherPaint)
                        if (isAct) {
                            canvas.drawRoundRect(hlRectF, 2f * density, 2f * density, hlActiveStroke)
                        }
                        i += 5
                    }
                }
            }

            // Draw interactive text selection highlight & drag handles
            if (p == selPage && selRects.size >= 4) {
                var si = 0
                while (si + 3 < selRects.size) {
                    val sx0 = pxLeft + selRects[si] * scalePxPerPt
                    val sy0 = pxTop + selRects[si + 1] * scalePxPerPt
                    val sx1 = pxLeft + selRects[si + 2] * scalePxPerPt
                    val sy1 = pxTop + selRects[si + 3] * scalePxPerPt
                    hlRectF.set(sx0 - 1f * density, sy0 - 1f * density, sx1 + 1f * density, sy1 + 1f * density)
                    canvas.drawRoundRect(hlRectF, 2.5f * density, 2.5f * density, selFillPaint)
                    si += 4
                }
                val hRad = 7.5f * density
                val firstX = pxLeft + selRects[0] * scalePxPerPt
                val firstBottom = pxTop + selRects[3] * scalePxPerPt
                val lastIdx = selRects.size - 4
                val lastX = pxLeft + selRects[lastIdx + 2] * scalePxPerPt
                val lastBottom = pxTop + selRects[lastIdx + 3] * scalePxPerPt
                startHandleScreenX = firstX
                startHandleScreenY = firstBottom + hRad
                endHandleScreenX = lastX
                endHandleScreenY = lastBottom + hRad

                canvas.drawLine(firstX, pxTop + selRects[1] * scalePxPerPt, firstX, firstBottom, selHandlePaint)
                canvas.drawCircle(startHandleScreenX, startHandleScreenY, hRad, selHandlePaint)
                canvas.drawCircle(startHandleScreenX, startHandleScreenY, hRad, selHandleStroke)

                canvas.drawLine(lastX, pxTop + selRects[lastIdx + 1] * scalePxPerPt, lastX, lastBottom, selHandlePaint)
                canvas.drawCircle(endHandleScreenX, endHandleScreenY, hRad, selHandlePaint)
                canvas.drawCircle(endHandleScreenX, endHandleScreenY, hRad, selHandleStroke)
            }

            dstRectF.set(pxLeft, pxTop, pxRight, pxBottom)
            canvas.drawRect(dstRectF, paperBorderPaint)
        }
    }

    private fun requestPageHighlightsAsync(pageIndex: Int) {
        val r = renderer ?: return
        if (renderExecutor.isShutdown) return
        if (highlightPending.putIfAbsent(pageIndex, true) != null) return
        val gen = highlightGen.get()
        val myDocGen = docGen.get()
        try {
            renderExecutor.submit {
                try {
                    if (highlightGen.get() != gen || docGen.get() != myDocGen) return@submit
                    val hl = r.getPageHighlights(pageIndex) ?: FloatArray(0)
                    if (highlightGen.get() == gen && docGen.get() == myDocGen) {
                        highlightCache[pageIndex] = hl
                        if (hl.isNotEmpty()) {
                            mainHandler.post { invalidate() }
                        }
                    }
                } finally {
                    highlightPending.remove(pageIndex)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            highlightPending.remove(pageIndex)
        }
    }

    private fun ensureScrubPageRequested(pageIndex: Int) {
        if (baseCache.get(pageIndex) != null || scrubCache.get(pageIndex) != null ||
            pendingScrubJobs.containsKey(pageIndex) || renderExecutor.isShutdown
        ) return
        val r = renderer ?: return
        val scrubW = ((width - 2f * sideMarginPx) * 0.42f).toInt().coerceIn(280, 480)
        val genSnap = currentRenderGen
        val myDocGen = docGen.get()
        val future = try {
            renderExecutor.submit {
                try {
                    if (Thread.currentThread().isInterrupted || docGen.get() != myDocGen) return@submit
                    val bmp = r.renderBasePage(pageIndex, scrubW, true, genSnap)
                    if (bmp != null) {
                        if (docGen.get() == myDocGen) {
                            scrubCache.put(pageIndex, bmp)
                            mainHandler.post { invalidate() }
                        } else {
                            bmp.recycle()
                        }
                    }
                } finally {
                    pendingScrubJobs.remove(pageIndex)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            return
        }
        pendingScrubJobs[pageIndex] = future
    }

    private fun ensureBasePageRequested(pageIndex: Int, highPriority: Boolean = true) {
        if (baseCache.get(pageIndex) != null || pendingBaseJobs.containsKey(pageIndex) || renderExecutor.isShutdown) return
        val r = renderer ?: return
        val targetW = (width - 2f * sideMarginPx).toInt().coerceIn(540, 1440)
        // Visible high-priority renders use expectedGen = 0L so a global bump never blanks visible pages;
        // low-priority prefetches carry currentRenderGen so stale prefetches drop cleanly on jumps.
        val genSnap = if (highPriority) 0L else currentRenderGen
        val myDocGen = docGen.get()
        val future = try {
            renderExecutor.submit {
                try {
                    if (Thread.currentThread().isInterrupted || docGen.get() != myDocGen) return@submit
                    val bmp = r.renderBasePage(pageIndex, targetW, highPriority, genSnap)
                    if (bmp != null) {
                        if (docGen.get() == myDocGen) {
                            baseCache.put(pageIndex, bmp)
                            mainHandler.post { invalidate() }
                        } else {
                            bmp.recycle()
                        }
                    }
                } finally {
                    pendingBaseJobs.remove(pageIndex)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            return
        }
        pendingBaseJobs[pageIndex] = future
    }

    private fun scheduleHdRefresh(immediate: Boolean = false) {
        hdDebounceRunnable?.let { mainHandler.removeCallbacks(it) }
        if (isScrubbingFast || pageCount == 0) return

        // If zoomed back down to base resolution, drop HD overlays to save RAM
        if (scalePxPerPt <= fitScale * 1.15f) {
            hdGen.incrementAndGet()
            hdFuture?.cancel(true)
            hdOverlays.clear()
            invalidate()
            return
        }

        val task = Runnable { launchHdViewportRender() }
        hdDebounceRunnable = task
        if (immediate) {
            mainHandler.post(task)
        } else {
            mainHandler.postDelayed(task, 60L)
        }
    }

    /**
     * Renders razor-sharp 1:1 display-pixel vector regions for EVERY page currently intersecting
     * the viewport — seamlessly crisp even across the boundary between page N and page N+1!
     */
    private fun launchHdViewportRender() {
        val r = renderer ?: return
        if (width <= 0 || height <= 0 || isScrubbingFast) return

        val (firstVis, lastVis) = visiblePageRange()
        if (firstVis > lastVis) return

        val snapScale = scalePxPerPt
        val snapScrollX = scrollX
        val snapScrollY = scrollY
        val originX = docOriginX(snapScale)
        val myGen = hdGen.incrementAndGet()

        data class RegionSpec(
            val page: Int,
            val ptRect: RectF,
            val vx: Float,
            val vy: Float,
            val vw: Int,
            val vh: Int
        )

        val specs = ArrayList<RegionSpec>(lastVis - firstVis + 1)
        val overW = width * 0.18f
        val overH = height * 0.18f
        val maxTileW = (width * 1.4f).toInt().coerceAtMost(4096)
        val maxTileH = (height * 1.4f).toInt().coerceAtMost(4096)
        for (p in firstVis..lastVis) {
            val pxLeft = originX + pageLeftPt(p) * snapScale - snapScrollX
            val pxTop = topMarginPx + pageYOffsets[p] * snapScale - snapScrollY
            val pxRight = pxLeft + pageWidths[p] * snapScale
            val pxBottom = pxTop + pageHeights[p] * snapScale

            val visLeft = maxOf(0f, pxLeft)
            val visTop = maxOf(0f, pxTop)
            val visRight = minOf(width.toFloat(), pxRight)
            val visBottom = minOf(height.toFloat(), pxBottom)
            if (visRight - visLeft < 16f || visBottom - visTop < 16f) continue

            val visPtLeft = ((visLeft - pxLeft) / snapScale).coerceIn(0f, pageWidths[p])
            val visPtTop = ((visTop - pxTop) / snapScale).coerceIn(0f, pageHeights[p])
            val visPtRight = ((visRight - pxLeft) / snapScale).coerceIn(visPtLeft + 1f, pageWidths[p])
            val visPtBottom = ((visBottom - pxTop) / snapScale).coerceIn(visPtTop + 1f, pageHeights[p])

            // Overscan reuse: skip re-render if existing HD overlay already covers visible rect at same scale
            val existing = hdOverlays[p]
            if (existing != null && !existing.bitmap.isRecycled &&
                kotlin.math.abs(existing.scalePxPerPt - snapScale) / snapScale < 0.02f &&
                existing.ptRect.left <= visPtLeft + 0.5f &&
                existing.ptRect.top <= visPtTop + 0.5f &&
                existing.ptRect.right >= visPtRight - 0.5f &&
                existing.ptRect.bottom >= visPtBottom - 0.5f
            ) {
                continue
            }

            // Expand tile by 18% overscan margin in all directions, clamped to page bounds
            val reqLeft = maxOf(-overW, pxLeft)
            val reqTop = maxOf(-overH, pxTop)
            val reqRight = minOf(width.toFloat() + overW, pxRight)
            val reqBottom = minOf(height.toFloat() + overH, pxBottom)

            val ptLeft = ((reqLeft - pxLeft) / snapScale).coerceIn(0f, pageWidths[p])
            val ptTop = ((reqTop - pxTop) / snapScale).coerceIn(0f, pageHeights[p])
            val ptRight = ((reqRight - pxLeft) / snapScale).coerceIn(ptLeft + 1f, pageWidths[p])
            val ptBottom = ((reqBottom - pxTop) / snapScale).coerceIn(ptTop + 1f, pageHeights[p])

            val vw = ceil((ptRight - ptLeft) * snapScale).toInt().coerceIn(16, maxTileW)
            val vh = ceil((ptBottom - ptTop) * snapScale).toInt().coerceIn(16, maxTileH)
            val vx = ptLeft * snapScale
            val vy = ptTop * snapScale

            specs.add(RegionSpec(p, RectF(ptLeft, ptTop, ptRight, ptBottom), vx, vy, vw, vh))
        }
        if (specs.isEmpty()) return

        if (renderExecutor.isShutdown) return
        val genSnap = currentRenderGen
        val myDocGen = docGen.get()
        hdFuture?.cancel(true)
        hdFuture = try {
            renderExecutor.submit {
                // Remove HD overlays for pages no longer visible
                val visSet = (firstVis..lastVis).toSet()
                val it = hdOverlays.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (e.key !in visSet) {
                        it.remove()
                    }
                }

                for (spec in specs) {
                    if (hdGen.get() != myGen || docGen.get() != myDocGen || Thread.currentThread().isInterrupted) return@submit
                    val bmp = r.renderPageRegion(
                        spec.page,
                        snapScale,
                        spec.vx,
                        spec.vy,
                        spec.vw,
                        spec.vh,
                        genSnap
                    ) ?: continue
                    if (hdGen.get() != myGen || docGen.get() != myDocGen) {
                        bmp.recycle()
                        return@submit
                    }
                    hdOverlays[spec.page] = HdOverlay(bmp, spec.ptRect, snapScale)
                    mainHandler.post { invalidate() }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            null
        }
    }
}
