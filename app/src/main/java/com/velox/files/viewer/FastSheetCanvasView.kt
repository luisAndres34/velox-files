package com.velox.files.viewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Fase 2: 120/144 FPS 2D Spreadsheet Grid rendered directly on Canvas from Rust's Zero-Copy
 * `DirectByteBuffer` (`VSH1` binary window).
 *
 * Features:
 * - Sticky column (`A..Z`) and row (`1..N`) headers + Excel freeze panes (`freezeRows`, `freezeCols`)
 * - Merged cells spanning columns/rows seamlessly
 * - Smooth 2D pan + `OverScroller` fling + focus-anchored vector pinch-zoom
 * - Selected cell & active search hit highlights with zero per-frame object allocations
 */
class FastSheetCanvasView(context: Context) : View(context) {

    interface DataProvider {
        fun fetchViewportBuffer(
            firstRow: Int,
            rowCount: Int,
            firstCol: Int,
            colCount: Int
        ): ByteBuffer?
        fun fillViewportBuffer(
            firstRow: Int,
            rowCount: Int,
            firstCol: Int,
            colCount: Int,
            outBuf: ByteBuffer
        ): Int = 0
        fun fetchColWidths(startCol: Int, count: Int): FloatArray?
        fun fetchRowHeights(startRow: Int, count: Int): FloatArray?
    }

    companion object {
        private const val SHEET_WINDOW_MAGIC = 0x5653_4831 // "VSH1"
        private const val HEADER_BYTES = 32
        private const val CELL_STRIDE = 28
        private const val MERGE_STRIDE = 16

        private const val ALIGN_LEFT = 0
        private const val ALIGN_CENTER = 1
        private const val ALIGN_RIGHT = 2

        private const val STYLE_BOLD = 1
        private const val STYLE_ITALIC = 2

        fun colToLetters(colIndex: Int): String {
            var c = colIndex
            val sb = StringBuilder(4)
            while (true) {
                sb.append(('A'.code + (c % 26)).toChar())
                if (c < 26) break
                c = c / 26 - 1
            }
            return sb.reverse().toString()
        }
    }

    private val density = resources.displayMetrics.density
    private val defaultColW = 104f * density
    private val defaultRowH = 30f * density
    private val rowHeaderBaseW = 48f * density
    private val colHeaderBaseH = 26f * density

    private var provider: DataProvider? = null
    private var maxRows: Int = 1
    private var maxCols: Int = 1
    private var freezeRows: Int = 0
    private var freezeCols: Int = 0

    // Cached column widths & row heights with O(1) prefix sums
    private var colWidths = FloatArray(0)
    private var colPrefixX = FloatArray(1)
    private var rowHeights = FloatArray(0)
    private var rowPrefixY = FloatArray(1)

    // 2D camera state
    private var zoom: Float = 1f
    private val minZoom = 0.55f
    private val maxZoom = 2.8f
    private var scrollX: Float = 0f
    private var scrollY: Float = 0f
    private var bottomContentInsetPx: Float = 64f * density

    // Selection & Search highlight
    var selectedRow: Int = 0
        private set
    var selectedCol: Int = 0
        private set
    private var searchHitRow: Int = -1
    private var searchHitCol: Int = -1

    // Cached unpacked window from Rust DirectByteBuffer (reused arrays, zero GC churn!)
    private var winFirstRow = -1
    private var winRowCount = 0
    private var winFirstCol = -1
    private var winColCount = 0

    private var cellCount = 0
    private var cellRows = IntArray(256)
    private var cellCols = IntArray(256)
    private var cellTexts = arrayOfNulls<String>(256)
    private var cellAligns = ByteArray(256)
    private var cellStyles = ByteArray(256)
    private var cellTextColors = IntArray(256)
    private var cellFillColors = IntArray(256)
    // Precomputed merge spans & ellipsized text cache (eliminates O(cells*merges) & TextUtils.ellipsize per frame)
    private var cellSpanR1 = IntArray(256)
    private var cellSpanC1 = IntArray(256)
    private var cellHiddenByMerge = BooleanArray(256)
    private var cellEllipTexts = arrayOfNulls<CharSequence>(256)
    private var cellEllipWidths = FloatArray(256)
    private var ellipCacheZoom = -1f

    private var mergeCount = 0
    private var mergeR0 = IntArray(32)
    private var mergeC0 = IntArray(32)
    private var mergeR1 = IntArray(32)
    private var mergeC1 = IntArray(32)

    private var utf8Scratch = ByteArray(4096)
    private var reusableViewportBuf: ByteBuffer =
        ByteBuffer.allocateDirect(128 * 1024).order(ByteOrder.LITTLE_ENDIAN)

    // Non-blocking background window prefetch buffer (prevents UI jank on huge sheets)
    private var prefetchExecutor: java.util.concurrent.ExecutorService = createPrefetchExecutor()
    private val prefetchLock = Any()
    private var prefetchBuf: ByteBuffer =
        ByteBuffer.allocateDirect(128 * 1024).order(ByteOrder.LITTLE_ENDIAN)
    private var prefetchValidBytes: Int = 0
    private var prefetchFirstRow: Int = -1
    private var prefetchRowCount: Int = 0
    private var prefetchFirstCol: Int = -1
    private var prefetchColCount: Int = 0
    @Volatile
    private var sheetGen: Long = 0L
    @Volatile
    private var prefetchInFlight: Boolean = false

    private fun createPrefetchExecutor(): java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "velox-sheet-prefetch").apply { isDaemon = true }
        }

    // Reusable Paints & Rects synced with FloatingPalette
    private val bgPaint = Paint().apply { color = com.velox.files.ui.FloatingPalette.BG }
    private val cellBgPaint = Paint().apply { color = com.velox.files.ui.FloatingPalette.SURFACE }
    private val fillPaint = Paint()
    private val gridLinePaint = Paint().apply {
        color = com.velox.files.ui.FloatingPalette.DIVIDER
        strokeWidth = max(1f, 0.75f * density)
    }
    private val freezeDividerPaint = Paint().apply {
        color = com.velox.files.ui.FloatingPalette.ACCENT
        strokeWidth = max(1.5f, 1.5f * density)
    }
    private val headerBgPaint = Paint().apply { color = com.velox.files.ui.FloatingPalette.CHIP_BG }
    private val headerActiveBgPaint = Paint().apply { color = com.velox.files.ui.FloatingPalette.SELECTED_BG }
    private val headerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = com.velox.files.ui.FloatingPalette.TEXT_SECONDARY
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val cellTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = com.velox.files.ui.FloatingPalette.TEXT_PRIMARY
    }
    private val regularTf = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    private val boldTf = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    private val italicTf = Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC)
    private val boldItalicTf = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)

    private val selFillPaint = Paint().apply {
        color = (com.velox.files.ui.FloatingPalette.ACCENT and 0x00FFFFFF) or 0x26000000
    }
    private val selStrokePaint = Paint().apply {
        color = com.velox.files.ui.FloatingPalette.ACCENT
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val hitFillPaint = Paint().apply { color = 0x55F5C431 }
    private val hitStrokePaint = Paint().apply {
        color = 0xFFFFAB00.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val tmpRect = RectF()

    private val scroller = OverScroller(context)

    var onCellSelected: ((row: Int, col: Int) -> Unit)? = null
    var onScrollRowChanged: ((firstRow: Int, maxRows: Int, fraction: Float) -> Unit)? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val oldZoom = zoom
                val newZoom = (oldZoom * detector.scaleFactor).coerceIn(minZoom, maxZoom)
                if (newZoom == oldZoom) return true
                val rHead = rowHeaderW()
                val cHead = colHeaderH()
                val docX = (detector.focusX - rHead + scrollX) / oldZoom
                val docY = (detector.focusY - cHead + scrollY) / oldZoom
                zoom = newZoom
                scrollX = docX * newZoom - (detector.focusX - rHead)
                scrollY = docY * newZoom - (detector.focusY - cHead)
                clampScroll()
                invalidateWindowCache()
                notifyRowScroll()
                invalidate()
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
                notifyRowScroll()
                invalidate()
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
                val hit = hitTestCell(e.x, e.y) ?: return false
                selectedRow = hit.first
                selectedCol = hit.second
                onCellSelected?.invoke(selectedRow, selectedCol)
                invalidate()
                return true
            }
        }
    )

    fun setSheet(
        provider: DataProvider,
        maxRows: Int,
        maxCols: Int,
        freezeRows: Int,
        freezeCols: Int
    ) {
        this.provider = provider
        this.maxRows = max(1, maxRows)
        this.maxCols = max(1, maxCols)
        this.freezeRows = freezeRows.coerceIn(0, min(32, this.maxRows))
        this.freezeCols = freezeCols.coerceIn(0, min(12, this.maxCols))
        this.scrollX = 0f
        this.scrollY = 0f
        this.selectedRow = 0
        this.selectedCol = 0
        this.searchHitRow = -1
        this.searchHitCol = -1

        // Preload column widths (capped at 512 cols for fast prefix sum)
        val colCap = min(this.maxCols, 512)
        val rawW = provider.fetchColWidths(0, colCap)
        colWidths = FloatArray(colCap) { idx ->
            val v = rawW?.getOrNull(idx) ?: 104f
            v.coerceIn(40f, 380f) * density
        }
        colPrefixX = FloatArray(colCap + 1)
        for (i in 0 until colCap) {
            colPrefixX[i + 1] = colPrefixX[i] + colWidths[i]
        }

        // Preload first 2048 row heights + O(1) prefix sums (uniform default beyond)
        val rowCap = min(this.maxRows, 2048)
        val rawH = provider.fetchRowHeights(0, rowCap)
        rowHeights = FloatArray(rowCap) { idx ->
            val v = rawH?.getOrNull(idx) ?: 30f
            v.coerceIn(22f, 220f) * density
        }
        rowPrefixY = FloatArray(rowCap + 1)
        for (i in 0 until rowCap) {
            rowPrefixY[i + 1] = rowPrefixY[i] + rowHeights[i]
        }

        invalidateWindowCache()
        notifyRowScroll()
        invalidate()
    }

    fun setSearchHit(row: Int, col: Int) {
        searchHitRow = row
        searchHitCol = col
        invalidate()
    }

    fun resetZoom() {
        scroller.forceFinished(true)
        zoom = 1f
        clampScroll()
        invalidateWindowCache()
        notifyRowScroll()
        invalidate()
    }

    fun scrollToCell(row: Int, col: Int, select: Boolean = true) {
        val r = row.coerceIn(0, maxRows - 1)
        val c = col.coerceIn(0, maxCols - 1)
        if (select) {
            selectedRow = r
            selectedCol = c
            onCellSelected?.invoke(r, c)
        }
        val cellX = colLeftUnscaled(c) * zoom
        val cellY = rowTopUnscaled(r) * zoom
        val availW = (width - rowHeaderW() - frozenColsWidth()).coerceAtLeast(100f)
        val availH = (height - colHeaderH() - frozenRowsHeight()).coerceAtLeast(100f)
        scrollX = if (c < freezeCols) 0f else cellX - frozenColsWidth() - availW * 0.35f
        scrollY = if (r < freezeRows) 0f else cellY - frozenRowsHeight() - availH * 0.35f
        clampScroll()
        invalidateWindowCache()
        notifyRowScroll()
        invalidate()
    }

    fun scrubToFraction(fraction: Float) {
        val f = fraction.coerceIn(0f, 1f)
        scrollY = f * maxScrollY()
        clampScroll()
        notifyRowScroll()
        invalidate()
    }

    fun invalidateWindowCache() {
        winFirstRow = -1
        winFirstCol = -1
        synchronized(prefetchLock) {
            sheetGen++
            prefetchValidBytes = 0
            prefetchFirstRow = -1
            prefetchFirstCol = -1
            prefetchRowCount = 0
            prefetchColCount = 0
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress) {
            gestureDetector.onTouchEvent(event)
        }
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollX = scroller.currX.toFloat()
            scrollY = scroller.currY.toFloat()
            clampScroll()
            notifyRowScroll()
            postInvalidateOnAnimation()
        }
    }

    private fun rowHeaderW(): Float = rowHeaderBaseW * zoom.coerceIn(0.85f, 1.3f)
    private fun colHeaderH(): Float = colHeaderBaseH * zoom.coerceIn(0.85f, 1.3f)

    private fun colWidthUnscaled(c: Int): Float =
        if (c < colWidths.size) colWidths[c] else defaultColW

    private fun colLeftUnscaled(c: Int): Float = when {
        c <= 0 -> 0f
        c < colPrefixX.size -> colPrefixX[c]
        else -> colPrefixX.last() + (c - colWidths.size) * defaultColW
    }

    private fun rowHeightUnscaled(r: Int): Float =
        if (r < rowHeights.size) rowHeights[r] else defaultRowH

    private fun rowTopUnscaled(r: Int): Float = when {
        r <= 0 -> 0f
        r < rowPrefixY.size -> rowPrefixY[r]
        else -> rowPrefixY.last() + (r - rowHeights.size) * defaultRowH
    }

    private fun frozenColsWidth(): Float = colLeftUnscaled(freezeCols) * zoom
    private fun frozenRowsHeight(): Float = rowTopUnscaled(freezeRows) * zoom

    private fun totalWidthScaled(): Float = colLeftUnscaled(maxCols) * zoom
    private fun totalHeightScaled(): Float = rowTopUnscaled(maxRows) * zoom

    private fun maxScrollX(): Float {
        val avail = (width - rowHeaderW()).coerceAtLeast(1f)
        return (totalWidthScaled() - avail + 48f * density).coerceAtLeast(0f)
    }

    fun setBottomContentInset(px: Float) {
        val clamped = px.coerceAtLeast(64f * density)
        if (kotlin.math.abs(clamped - bottomContentInsetPx) < 0.5f) return
        bottomContentInsetPx = clamped
        clampScroll()
        invalidate()
    }

    private fun maxScrollY(): Float {
        val avail = (height - colHeaderH()).coerceAtLeast(1f)
        return (totalHeightScaled() - avail + bottomContentInsetPx).coerceAtLeast(0f)
    }

    private fun clampScroll() {
        scrollX = scrollX.coerceIn(0f, maxScrollX())
        scrollY = scrollY.coerceIn(0f, maxScrollY())
    }

    private fun firstVisibleCol(scrollUnscaledX: Float): Int {
        if (scrollUnscaledX <= 0f) return 0
        if (scrollUnscaledX >= colPrefixX.last()) {
            val extra = ((scrollUnscaledX - colPrefixX.last()) / defaultColW).toInt()
            return (colWidths.size + extra).coerceIn(0, maxCols - 1)
        }
        var lo = 0
        var hi = colWidths.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (colPrefixX[mid] <= scrollUnscaledX) lo = mid else hi = mid - 1
        }
        return lo.coerceIn(0, maxCols - 1)
    }

    private fun firstVisibleRow(scrollUnscaledY: Float): Int {
        if (scrollUnscaledY <= 0f || rowHeights.isEmpty()) return 0
        val lastPref = rowPrefixY.last()
        if (scrollUnscaledY >= lastPref) {
            val extra = ((scrollUnscaledY - lastPref) / defaultRowH).toInt()
            return (rowHeights.size + extra).coerceIn(0, maxRows - 1)
        }
        var lo = 0
        var hi = rowHeights.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (rowPrefixY[mid] <= scrollUnscaledY) lo = mid else hi = mid - 1
        }
        return lo.coerceIn(0, maxRows - 1)
    }

    private fun notifyRowScroll() {
        val maxY = maxScrollY()
        val frac = if (maxY > 0f) (scrollY / maxY).coerceIn(0f, 1f) else 0f
        val r0 = firstVisibleRow(scrollY / zoom)
        onScrollRowChanged?.invoke(r0, maxRows, frac)
    }

    private fun hitTestCell(touchX: Float, touchY: Float): Pair<Int, Int>? {
        val rHead = rowHeaderW()
        val cHead = colHeaderH()
        if (touchX < rHead || touchY < cHead) return null

        val fColsW = frozenColsWidth()
        val fRowsH = frozenRowsHeight()

        val col = if (freezeCols > 0 && touchX < rHead + fColsW) {
            firstVisibleCol((touchX - rHead) / zoom)
        } else {
            firstVisibleCol((touchX - rHead + scrollX) / zoom)
        }

        val row = if (freezeRows > 0 && touchY < cHead + fRowsH) {
            firstVisibleRow((touchY - cHead) / zoom)
        } else {
            firstVisibleRow((touchY - cHead + scrollY) / zoom)
        }

        return Pair(row.coerceIn(0, maxRows - 1), col.coerceIn(0, maxCols - 1))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (prefetchExecutor.isShutdown) {
            prefetchExecutor = createPrefetchExecutor()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        prefetchExecutor.shutdownNow()
    }

    private fun scheduleAsyncPrefetch(targetRow: Int, targetRows: Int, targetCol: Int, targetCols: Int) {
        val p = provider ?: return
        if (prefetchInFlight || prefetchExecutor.isShutdown) return
        val r0 = targetRow.coerceIn(0, (maxRows - 1).coerceAtLeast(0))
        val c0 = targetCol.coerceIn(0, (maxCols - 1).coerceAtLeast(0))
        val expectedGen: Long
        synchronized(prefetchLock) {
            expectedGen = sheetGen
            if (prefetchValidBytes > 0 &&
                r0 >= prefetchFirstRow && r0 + targetRows <= prefetchFirstRow + prefetchRowCount &&
                c0 >= prefetchFirstCol && c0 + targetCols <= prefetchFirstCol + prefetchColCount
            ) {
                return
            }
        }
        prefetchInFlight = true
        try {
            prefetchExecutor.execute {
                try {
                    synchronized(prefetchLock) {
                        if (sheetGen != expectedGen) return@execute
                        var written = p.fillViewportBuffer(r0, targetRows, c0, targetCols, prefetchBuf)
                        if (written < 0) {
                            val needed = (-written).coerceAtLeast(128 * 1024)
                            prefetchBuf = ByteBuffer.allocateDirect(needed + 32 * 1024).order(ByteOrder.LITTLE_ENDIAN)
                            written = p.fillViewportBuffer(r0, targetRows, c0, targetCols, prefetchBuf)
                        }
                        if (written > 0 && sheetGen == expectedGen) {
                            prefetchValidBytes = written
                            prefetchFirstRow = r0
                            prefetchRowCount = targetRows
                            prefetchFirstCol = c0
                            prefetchColCount = targetCols
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    prefetchInFlight = false
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            prefetchInFlight = false
        }
    }

    private fun ensureWindow(firstRow: Int, rowCount: Int, firstCol: Int, colCount: Int) {
        val reqRows = min(rowCount, 512)
        val reqCols = min(colCount, 128)
        if (winFirstRow >= 0 &&
            firstRow >= winFirstRow &&
            firstRow + reqRows <= winFirstRow + winRowCount &&
            firstCol >= winFirstCol &&
            firstCol + reqCols <= winFirstCol + winColCount
        ) {
            // Proactively prefetch next window in background when approaching edge!
            val nearBottom = (winFirstRow + winRowCount) - (firstRow + reqRows) < 16
            val nearTop = firstRow > 0 && (firstRow - winFirstRow) < 10
            val nearRight = (winFirstCol + winColCount) - (firstCol + reqCols) < 4
            if (nearBottom || nearTop || nearRight) {
                val padR = max(reqRows + 32, 80).coerceAtMost(512)
                val padC = max(reqCols + 10, 28).coerceAtMost(128)
                val nextR = when {
                    nearBottom -> (firstRow + reqRows / 2).coerceAtLeast(0)
                    nearTop -> (firstRow - padR / 2).coerceAtLeast(0)
                    else -> (firstRow - 8).coerceAtLeast(0)
                }
                val nextC = if (nearRight) (firstCol + reqCols / 2).coerceAtLeast(0) else (firstCol - 3).coerceAtLeast(0)
                scheduleAsyncPrefetch(nextR, padR, nextC, padC)
            }
            return
        }

        // Check if our background-prefetched buffer already covers the requested viewport!
        val usedPrefetch = synchronized(prefetchLock) {
            if (prefetchValidBytes > 0 &&
                firstRow >= prefetchFirstRow &&
                firstRow + reqRows <= prefetchFirstRow + prefetchRowCount &&
                firstCol >= prefetchFirstCol &&
                firstCol + reqCols <= prefetchFirstCol + prefetchColCount
            ) {
                unpackDirectBuffer(prefetchBuf, prefetchValidBytes)
                winFirstRow = prefetchFirstRow
                winRowCount = prefetchRowCount
                winFirstCol = prefetchFirstCol
                winColCount = prefetchColCount
                prefetchValidBytes = 0
                true
            } else {
                false
            }
        }
        if (usedPrefetch) return

        val padRows = max(reqRows + 32, 80).coerceAtMost(512)
        val padCols = max(reqCols + 10, 28).coerceAtMost(128)
        val fetchR = if (reqRows + 16 > 512) firstRow else (firstRow - 8).coerceAtLeast(0)
        val fetchC = if (reqCols + 6 > 128) firstCol else (firstCol - 3).coerceAtLeast(0)

        val p = provider ?: return
        var written = p.fillViewportBuffer(fetchR, padRows, fetchC, padCols, reusableViewportBuf)
        if (written < 0) {
            val needed = (-written).coerceAtLeast(128 * 1024)
            reusableViewportBuf = ByteBuffer.allocateDirect(needed + 32 * 1024).order(ByteOrder.LITTLE_ENDIAN)
            written = p.fillViewportBuffer(fetchR, padRows, fetchC, padCols, reusableViewportBuf)
        }
        if (written > 0) {
            unpackDirectBuffer(reusableViewportBuf, written)
        } else {
            val buf = p.fetchViewportBuffer(fetchR, padRows, fetchC, padCols) ?: return
            unpackDirectBuffer(buf, buf.capacity())
        }
        winFirstRow = fetchR
        winRowCount = padRows
        winFirstCol = fetchC
        winColCount = padCols
    }

    private fun unpackDirectBuffer(raw: ByteBuffer, validBytes: Int) {
        val buf = raw.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        if (validBytes < HEADER_BYTES) {
            cellCount = 0
            mergeCount = 0
            return
        }
        val magic = buf.getInt(0)
        if (magic != SHEET_WINDOW_MAGIC) {
            cellCount = 0
            mergeCount = 0
            return
        }
        val nCells = buf.getInt(4).coerceAtLeast(0)
        val nMerges = buf.getInt(8).coerceAtLeast(0)
        val requiredBytes = HEADER_BYTES.toLong() +
            nCells.toLong() * CELL_STRIDE +
            nMerges.toLong() * MERGE_STRIDE
        if (requiredBytes > validBytes.toLong() || validBytes > buf.capacity()) {
            cellCount = 0
            mergeCount = 0
            return
        }

        if (cellRows.size < nCells) {
            val cap = max(nCells, cellRows.size * 2)
            cellRows = IntArray(cap)
            cellCols = IntArray(cap)
            cellTexts = arrayOfNulls(cap)
            cellAligns = ByteArray(cap)
            cellStyles = ByteArray(cap)
            cellTextColors = IntArray(cap)
            cellFillColors = IntArray(cap)
            cellSpanR1 = IntArray(cap)
            cellSpanC1 = IntArray(cap)
            cellHiddenByMerge = BooleanArray(cap)
            cellEllipTexts = arrayOfNulls(cap)
            cellEllipWidths = FloatArray(cap)
        }
        if (mergeR0.size < nMerges) {
            val cap = max(nMerges, mergeR0.size * 2)
            mergeR0 = IntArray(cap)
            mergeC0 = IntArray(cap)
            mergeR1 = IntArray(cap)
            mergeC1 = IntArray(cap)
        }

        var off = HEADER_BYTES
        for (i in 0 until nCells) {
            cellRows[i] = buf.getInt(off)
            cellCols[i] = buf.getInt(off + 4)
            val strOff = buf.getInt(off + 8)
            val strLen = buf.getShort(off + 12).toInt() and 0xFFFF
            // kind at +14
            cellAligns[i] = buf.get(off + 15)
            cellStyles[i] = buf.get(off + 16)
            cellTextColors[i] = buf.getInt(off + 20)
            cellFillColors[i] = buf.getInt(off + 24)

            if (strLen > 0 && strOff >= HEADER_BYTES && strOff.toLong() + strLen.toLong() <= validBytes.toLong()) {
                if (utf8Scratch.size < strLen) {
                    utf8Scratch = ByteArray(max(strLen, utf8Scratch.size * 2))
                }
                buf.position(strOff)
                buf.get(utf8Scratch, 0, strLen)
                cellTexts[i] = String(utf8Scratch, 0, strLen, Charsets.UTF_8)
            } else {
                cellTexts[i] = ""
            }
            cellEllipTexts[i] = null
            off += CELL_STRIDE
        }
        cellCount = nCells

        for (i in 0 until nMerges) {
            mergeR0[i] = buf.getInt(off)
            mergeC0[i] = buf.getInt(off + 4)
            mergeR1[i] = buf.getInt(off + 8)
            mergeC1[i] = buf.getInt(off + 12)
            off += MERGE_STRIDE
        }
        mergeCount = nMerges
        ellipCacheZoom = -1f

        // Precompute merge spans once per window unpack (O(1) lookup in onDraw!)
        for (i in 0 until nCells) {
            val r = cellRows[i]
            val c = cellCols[i]
            var sR1 = r
            var sC1 = c
            var hidden = false
            for (m in 0 until nMerges) {
                if (r >= mergeR0[m] && r <= mergeR1[m] && c >= mergeC0[m] && c <= mergeC1[m]) {
                    if (r == mergeR0[m] && c == mergeC0[m]) {
                        sR1 = mergeR1[m]
                        sC1 = mergeC1[m]
                    } else {
                        hidden = true
                    }
                    break
                }
            }
            cellSpanR1[i] = sR1
            cellSpanC1[i] = sC1
            cellHiddenByMerge[i] = hidden
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        if (provider == null || maxRows <= 0 || maxCols <= 0) return

        val rHead = rowHeaderW()
        val cHead = colHeaderH()
        val fColsW = frozenColsWidth()
        val fRowsH = frozenRowsHeight()

        val firstR = firstVisibleRow(scrollY / zoom)
        val firstC = firstVisibleCol(scrollX / zoom)
        // Compute exact last visible row/col from actual cumulative heights/widths (supports narrow rows/cols)
        val bottomYUnscaled = (scrollY + (h - cHead).coerceAtLeast(0f)) / zoom
        val rightXUnscaled = (scrollX + (w - rHead).coerceAtLeast(0f)) / zoom
        val lastR = min(maxRows - 1, firstVisibleRow(bottomYUnscaled) + 4)
        val lastC = min(maxCols - 1, firstVisibleCol(rightXUnscaled) + 3)
        val visRows = (lastR - firstR + 1).coerceIn(1, 512)
        val visCols = (lastC - firstC + 1).coerceIn(1, 128)
        ensureWindow(firstR, visRows, firstC, visCols)

        cellTextPaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            13f * zoom,
            resources.displayMetrics
        )
        headerTextPaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            11f * zoom.coerceIn(0.8f, 1.25f),
            resources.displayMetrics
        )
        if (ellipCacheZoom != zoom) {
            for (i in 0 until cellCount) cellEllipTexts[i] = null
            ellipCacheZoom = zoom
        }

        // 1. Main scrollable quadrant
        canvas.save()
        canvas.clipRect(rHead + fColsW, cHead + fRowsH, w, h)
        drawGridQuadrant(
            canvas,
            rowStart = max(freezeRows, firstR),
            rowEnd = lastR,
            colStart = max(freezeCols, firstC),
            colEnd = lastC,
            originX = rHead - scrollX,
            originY = cHead - scrollY
        )
        canvas.restore()

        // 2. Frozen top rows (scrolls horizontally only)
        if (freezeRows > 0) {
            canvas.save()
            canvas.clipRect(rHead + fColsW, cHead, w, cHead + fRowsH)
            drawGridQuadrant(
                canvas,
                rowStart = 0,
                rowEnd = freezeRows - 1,
                colStart = max(freezeCols, firstC),
                colEnd = lastC,
                originX = rHead - scrollX,
                originY = cHead
            )
            canvas.restore()
        }

        // 3. Frozen left columns (scrolls vertically only)
        if (freezeCols > 0) {
            canvas.save()
            canvas.clipRect(rHead, cHead + fRowsH, rHead + fColsW, h)
            drawGridQuadrant(
                canvas,
                rowStart = max(freezeRows, firstR),
                rowEnd = lastR,
                colStart = 0,
                colEnd = freezeCols - 1,
                originX = rHead,
                originY = cHead - scrollY
            )
            canvas.restore()
        }

        // 4. Frozen top-left corner
        if (freezeRows > 0 && freezeCols > 0) {
            canvas.save()
            canvas.clipRect(rHead, cHead, rHead + fColsW, cHead + fRowsH)
            drawGridQuadrant(
                canvas,
                rowStart = 0,
                rowEnd = freezeRows - 1,
                colStart = 0,
                colEnd = freezeCols - 1,
                originX = rHead,
                originY = cHead
            )
            canvas.restore()
        }

        // Freeze pane separator hairlines
        if (freezeRows > 0) {
            canvas.drawLine(0f, cHead + fRowsH, w, cHead + fRowsH, freezeDividerPaint)
        }
        if (freezeCols > 0) {
            canvas.drawLine(rHead + fColsW, 0f, rHead + fColsW, h, freezeDividerPaint)
        }

        // 5. Sticky Column Headers (A, B, C...)
        drawColumnHeaders(canvas, rHead, cHead, fColsW, firstC, lastC, w)

        // 6. Sticky Row Headers (1, 2, 3...)
        drawRowHeaders(canvas, rHead, cHead, fRowsH, firstR, lastR, h)

        // 7. Top-left corner cap
        canvas.drawRect(0f, 0f, rHead, cHead, headerBgPaint)
        canvas.drawLine(rHead, 0f, rHead, h, gridLinePaint)
        canvas.drawLine(0f, cHead, w, cHead, gridLinePaint)
    }

    private fun drawGridQuadrant(
        canvas: Canvas,
        rowStart: Int,
        rowEnd: Int,
        colStart: Int,
        colEnd: Int,
        originX: Float,
        originY: Float
    ) {
        if (rowStart > rowEnd || colStart > colEnd) return

        // Base grid lines
        val xLeft = originX + colLeftUnscaled(colStart) * zoom
        val xRight = originX + colLeftUnscaled(colEnd + 1) * zoom
        val yTop = originY + rowTopUnscaled(rowStart) * zoom
        val yBottom = originY + rowTopUnscaled(rowEnd + 1) * zoom

        canvas.drawRect(xLeft, yTop, xRight, yBottom, cellBgPaint)

        var ry = yTop
        for (r in rowStart..rowEnd) {
            val rh = rowHeightUnscaled(r) * zoom
            canvas.drawLine(xLeft, ry + rh, xRight, ry + rh, gridLinePaint)
            ry += rh
        }
        for (c in colStart..colEnd + 1) {
            val cx = originX + colLeftUnscaled(c) * zoom
            canvas.drawLine(cx, yTop, cx, yBottom, gridLinePaint)
        }

        val padX = 6f * density * zoom
        val textBaselineOff = -(cellTextPaint.ascent() + cellTextPaint.descent()) * 0.5f

        // Paint non-empty cells from Zero-Copy Rust buffer
        for (i in 0 until cellCount) {
            if (cellHiddenByMerge[i]) continue
            val r = cellRows[i]
            val c = cellCols[i]
            if (r < rowStart || r > rowEnd || c < colStart || c > colEnd) continue

            val spanR1 = cellSpanR1[i]
            val spanC1 = cellSpanC1[i]

            val cx0 = originX + colLeftUnscaled(c) * zoom
            val cy0 = originY + rowTopUnscaled(r) * zoom
            val cx1 = originX + colLeftUnscaled(spanC1 + 1) * zoom
            val cy1 = originY + rowTopUnscaled(spanR1 + 1) * zoom

            val fillArgb = cellFillColors[i]
            if (fillArgb != 0) {
                fillPaint.color = fillArgb
                canvas.drawRect(cx0 + 0.5f, cy0 + 0.5f, cx1 - 0.5f, cy1 - 0.5f, fillPaint)
            } else if (spanR1 > r || spanC1 > c) {
                // Merged cell clears interior grid lines
                canvas.drawRect(cx0 + 0.5f, cy0 + 0.5f, cx1 - 0.5f, cy1 - 0.5f, cellBgPaint)
            }

            val text = cellTexts[i]
            if (!text.isNullOrEmpty()) {
                val st = cellStyles[i].toInt()
                cellTextPaint.typeface = when {
                    (st and STYLE_BOLD) != 0 && (st and STYLE_ITALIC) != 0 -> boldItalicTf
                    (st and STYLE_BOLD) != 0 -> boldTf
                    (st and STYLE_ITALIC) != 0 -> italicTf
                    else -> regularTf
                }
                val txtCol = cellTextColors[i]
                val lightTheme = com.velox.files.ui.FloatingPalette.isLightTheme
                cellTextPaint.color = if (txtCol != 0) {
                    when {
                        fillArgb == 0 && !lightTheme && isVeryDark(txtCol) -> 0xFFE6EDF3.toInt()
                        fillArgb == 0 && lightTheme && isVeryLight(txtCol) -> 0xFF0F172A.toInt()
                        else -> txtCol
                    }
                } else {
                    if (fillArgb != 0) {
                        if (isVeryDark(fillArgb)) 0xFFE6EDF3.toInt() else 0xFF111827.toInt()
                    } else {
                        com.velox.files.ui.FloatingPalette.TEXT_PRIMARY
                    }
                }

                val maxW = (cx1 - cx0 - padX * 2f).coerceAtLeast(4f)
                var ellipsized = cellEllipTexts[i]
                val drawW: Float
                if (ellipsized == null) {
                    val rawW = cellTextPaint.measureText(text)
                    if (rawW <= maxW) {
                        ellipsized = text
                        drawW = rawW
                    } else {
                        ellipsized = TextUtils.ellipsize(text, cellTextPaint, maxW, TextUtils.TruncateAt.END)
                        drawW = cellTextPaint.measureText(ellipsized, 0, ellipsized.length)
                    }
                    cellEllipTexts[i] = ellipsized
                    cellEllipWidths[i] = drawW
                } else {
                    drawW = cellEllipWidths[i]
                }
                val tx = when (cellAligns[i].toInt()) {
                    ALIGN_RIGHT -> (cx1 - padX - drawW).coerceAtLeast(cx0 + padX)
                    ALIGN_CENTER -> cx0 + ((cx1 - cx0 - drawW) * 0.5f).coerceAtLeast(padX)
                    else -> cx0 + padX
                }
                val ty = (cy0 + cy1) * 0.5f + textBaselineOff
                canvas.drawText(ellipsized, 0, ellipsized.length, tx, ty, cellTextPaint)
            }
        }

        // Active Search Hit highlight
        if (searchHitRow in rowStart..rowEnd && searchHitCol in colStart..colEnd) {
            val hx0 = originX + colLeftUnscaled(searchHitCol) * zoom
            val hy0 = originY + rowTopUnscaled(searchHitRow) * zoom
            val hx1 = hx0 + colWidthUnscaled(searchHitCol) * zoom
            val hy1 = hy0 + rowHeightUnscaled(searchHitRow) * zoom
            tmpRect.set(hx0, hy0, hx1, hy1)
            canvas.drawRect(tmpRect, hitFillPaint)
            canvas.drawRect(tmpRect, hitStrokePaint)
        }

        // Selected cell highlight
        if (selectedRow in rowStart..rowEnd && selectedCol in colStart..colEnd) {
            val sx0 = originX + colLeftUnscaled(selectedCol) * zoom
            val sy0 = originY + rowTopUnscaled(selectedRow) * zoom
            val sx1 = sx0 + colWidthUnscaled(selectedCol) * zoom
            val sy1 = sy0 + rowHeightUnscaled(selectedRow) * zoom
            tmpRect.set(sx0, sy0, sx1, sy1)
            canvas.drawRect(tmpRect, selFillPaint)
            canvas.drawRect(tmpRect, selStrokePaint)
        }
    }

    private fun drawColumnHeaders(
        canvas: Canvas,
        rHead: Float,
        cHead: Float,
        fColsW: Float,
        firstC: Int,
        lastC: Int,
        viewW: Float
    ) {
        val textY = cHead * 0.5f - (headerTextPaint.ascent() + headerTextPaint.descent()) * 0.5f

        // Scrollable column headers
        canvas.save()
        canvas.clipRect(rHead + fColsW, 0f, viewW, cHead)
        for (c in max(freezeCols, firstC)..lastC) {
            val x0 = rHead - scrollX + colLeftUnscaled(c) * zoom
            val x1 = x0 + colWidthUnscaled(c) * zoom
            canvas.drawRect(x0, 0f, x1, cHead, if (c == selectedCol) headerActiveBgPaint else headerBgPaint)
            canvas.drawLine(x1, 0f, x1, cHead, gridLinePaint)
            headerTextPaint.color = if (c == selectedCol) com.velox.files.ui.FloatingPalette.ACCENT else com.velox.files.ui.FloatingPalette.TEXT_SECONDARY
            canvas.drawText(colToLetters(c), (x0 + x1) * 0.5f, textY, headerTextPaint)
        }
        canvas.restore()

        // Frozen column headers
        if (freezeCols > 0) {
            canvas.save()
            canvas.clipRect(rHead, 0f, rHead + fColsW, cHead)
            for (c in 0 until freezeCols) {
                val x0 = rHead + colLeftUnscaled(c) * zoom
                val x1 = x0 + colWidthUnscaled(c) * zoom
                canvas.drawRect(x0, 0f, x1, cHead, if (c == selectedCol) headerActiveBgPaint else headerBgPaint)
                canvas.drawLine(x1, 0f, x1, cHead, gridLinePaint)
                headerTextPaint.color = if (c == selectedCol) com.velox.files.ui.FloatingPalette.ACCENT else com.velox.files.ui.FloatingPalette.TEXT_SECONDARY
                canvas.drawText(colToLetters(c), (x0 + x1) * 0.5f, textY, headerTextPaint)
            }
            canvas.restore()
        }
    }

    private fun drawRowHeaders(
        canvas: Canvas,
        rHead: Float,
        cHead: Float,
        fRowsH: Float,
        firstR: Int,
        lastR: Int,
        viewH: Float
    ) {
        val baseOff = -(headerTextPaint.ascent() + headerTextPaint.descent()) * 0.5f

        // Scrollable row headers
        canvas.save()
        canvas.clipRect(0f, cHead + fRowsH, rHead, viewH)
        for (r in max(freezeRows, firstR)..lastR) {
            val y0 = cHead - scrollY + rowTopUnscaled(r) * zoom
            val y1 = y0 + rowHeightUnscaled(r) * zoom
            canvas.drawRect(0f, y0, rHead, y1, if (r == selectedRow) headerActiveBgPaint else headerBgPaint)
            canvas.drawLine(0f, y1, rHead, y1, gridLinePaint)
            headerTextPaint.color = if (r == selectedRow) com.velox.files.ui.FloatingPalette.ACCENT else com.velox.files.ui.FloatingPalette.TEXT_SECONDARY
            canvas.drawText("${r + 1}", rHead * 0.5f, (y0 + y1) * 0.5f + baseOff, headerTextPaint)
        }
        canvas.restore()

        // Frozen row headers
        if (freezeRows > 0) {
            canvas.save()
            canvas.clipRect(0f, cHead, rHead, cHead + fRowsH)
            for (r in 0 until freezeRows) {
                val y0 = cHead + rowTopUnscaled(r) * zoom
                val y1 = y0 + rowHeightUnscaled(r) * zoom
                canvas.drawRect(0f, y0, rHead, y1, if (r == selectedRow) headerActiveBgPaint else headerBgPaint)
                canvas.drawLine(0f, y1, rHead, y1, gridLinePaint)
                headerTextPaint.color = if (r == selectedRow) com.velox.files.ui.FloatingPalette.ACCENT else com.velox.files.ui.FloatingPalette.TEXT_SECONDARY
                canvas.drawText("${r + 1}", rHead * 0.5f, (y0 + y1) * 0.5f + baseOff, headerTextPaint)
            }
            canvas.restore()
        }
    }

    private fun isVeryDark(argb: Int): Boolean {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (0.299 * r + 0.587 * g + 0.114 * b) < 72.0
    }

    private fun isVeryLight(argb: Int): Boolean {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (0.299 * r + 0.587 * g + 0.114 * b) > 205.0
    }
}
