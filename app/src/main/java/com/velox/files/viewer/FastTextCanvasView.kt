package com.velox.files.viewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import com.velox.files.nativecore.VeloxNative
import kotlin.math.ceil
import kotlin.math.floor

/**
 * High-FPS (120/144 Hz) virtualized Canvas renderer for multi-GB `mmap` files.
 *
 * Features:
 * - Toggleable virtualized Word-Wrap computed strictly for visible lines (zero multi-GB slowdown).
 * - No silent 4 KB line truncation (reads up to 256 KB per line) and dynamic horizontal max scroll.
 * - Focus-anchored pinch-to-zoom so text under your fingers never jumps.
 * - Exact substring search highlighting (distinct active match vs other matches) + automatic
 *   horizontal centering when jumping to off-screen hits.
 */
class FastTextCanvasView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private var docId: Long = 0L
    private var fileSize: Long = 0L
    private var totalLines: Long = 1L
    private var hexMode: Boolean = false
    private var wordWrap: Boolean = true
    var showLineNumbers: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                wrapSegLru.clear()
                invalidate()
            }
        }

    // Active native search state for exact substring highlighting
    private var activeSearchGen: Long = 0L
    private var activeHitIndex: Int = -1
    private var highlightedRow: Long = -1L

    private var fontSizeSp: Float = 12.5f
    private var lineHeightPx: Float = 18f * density
    private var scrollLine: Double = 0.0
    private var wrapSubLineOffset: Double = 0.0
    private var lastFlingY: Int = 0
    private var flingWrapMode: Boolean = false
    private var scrollXOffset: Float = 0f
    private var maxScrollXDynamic: Float = 0f
    private var bottomContentInsetPx: Float = 0f

    var onSingleTap: (() -> Unit)? = null
    var onLineLongPress: ((lineNum: Long, lineText: String) -> Unit)? = null
    var syntaxHighlightEnabled: Boolean = true

    // 96-entry LRU wrapped-segment cache keyed by lineNum for current (textAreaWidth, textSize)
    private var cachedSegAreaWidth: Float = -1f
    private var cachedSegTextSize: Float = -1f
    private val wrapSegLru = object : LinkedHashMap<Long, IntArray>(96, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, IntArray>?): Boolean = size > 96
    }

    // Cached highlight array over entire text window so 1-row scrolling doesn't hit JNI
    private var hlCachedGen: Long = -1L
    private var hlCachedActiveIdx: Int = -2
    private var hlCachedStartLine: Long = -1L
    private var hlCachedLineCount: Int = 0
    private var hlCachedArray: LongArray? = null

    // Precomputed hex column widths & zero-alloc hex offset buffer
    private var hexOffsetColW: Float = 0f
    private var hexDataColW: Float = 0f
    private val hexOffsetChars = CharArray(8)

    // Cached viewport window + precomputed line syntax colors
    private var cachedStartLine: Long = -1L
    private var cachedLines: Array<String> = emptyArray()
    private var cachedLineColors: IntArray = IntArray(0)
    private var cachedHexStartRow: Long = -1L
    private var cachedHexBytes: ByteArray = ByteArray(0)

    // Reusable Paints
    private val bgPaint = Paint().apply { color = 0xFF0D1117.toInt() }
    private val gutterBgPaint = Paint().apply { color = 0xFF11161D.toInt() }
    private val gutterLinePaint = Paint().apply {
        color = 0xFF21262D.toInt()
        strokeWidth = (1f * density)
    }
    private val highlightRowPaint = Paint().apply { color = 0xFF172536.toInt() }
    private val matchOtherPaint = Paint().apply { color = 0x66E3B341 }
    private val matchActivePaint = Paint().apply { color = 0xBBFF7B00.toInt() }
    private val gutterTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6E7681.toInt()
        typeface = Typeface.MONOSPACE
    }
    private val codeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE6EDF3.toInt()
        typeface = Typeface.MONOSPACE
    }
    private val hexAsciiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF79C0FF.toInt()
        typeface = Typeface.MONOSPACE
    }

    private val scroller = OverScroller(context)
    private val hexChars = "0123456789ABCDEF".toCharArray()
    private val hexLineBuilder = StringBuilder(96)

    var onScrollLineChanged: ((currentRow: Long, totalRows: Long, fraction: Float) -> Unit)? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val oldLineH = lineHeightPx
                val relFocusY = (detector.focusY - paddingTop).coerceAtLeast(0f)
                val focusedLine = scrollLine + (relFocusY / oldLineH)
                fontSizeSp = (fontSizeSp * detector.scaleFactor).coerceIn(8.5f, 26f)
                applyFontMetrics()
                wrapSegLru.clear()
                if (!hexMode && wordWrap) {
                    val topLine = floor(scrollLine).toLong().coerceIn(0L, (totalLines - 1L).coerceAtLeast(0L))
                    val segCount = (getWrappedSegmentsForLine(topLine, currentTextAreaWidth()).size / 2).coerceAtLeast(1)
                    wrapSubLineOffset = wrapSubLineOffset.coerceIn(0.0, (segCount - 1).coerceAtLeast(0).toDouble())
                } else {
                    val maxRow = maxScrollRow()
                    scrollLine = (focusedLine - (relFocusY / lineHeightPx)).coerceIn(0.0, maxRow)
                }
                notifyScrollPosition()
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

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap?.invoke()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (hexMode || docId == 0L) return
                val relY = (e.y - paddingTop).coerceAtLeast(0f)
                val row = if (wordWrap) {
                    val startSubInt = floor(wrapSubLineOffset).toInt().coerceAtLeast(0)
                    val subFracPx = ((wrapSubLineOffset - startSubInt) * lineHeightPx).toFloat()
                    var curY = -subFracPx
                    var lineNum = floor(scrollLine).toLong().coerceAtLeast(0L)
                    val textW = currentTextAreaWidth()
                    var hitRow = lineNum
                    while (lineNum < totalLines) {
                        val segCount = (getWrappedSegmentsForLine(lineNum, textW).size / 2).coerceAtLeast(1)
                        val firstSeg = if (lineNum == floor(scrollLine).toLong()) startSubInt.coerceIn(0, segCount - 1) else 0
                        val visSegs = (segCount - firstSeg).coerceAtLeast(1)
                        val nextY = curY + visSegs * lineHeightPx
                        hitRow = lineNum
                        if (relY < nextY) break
                        curY = nextY
                        lineNum++
                    }
                    hitRow.coerceIn(0L, (totalLines - 1L).coerceAtLeast(0L))
                } else {
                    val firstRow = floor(scrollLine).toLong().coerceAtLeast(0L)
                    val fracOffsetPx = ((scrollLine - firstRow) * lineHeightPx).toFloat()
                    (firstRow + floor(((relY + fracOffsetPx) / lineHeightPx).toDouble()).toLong())
                        .coerceIn(0L, (totalLines - 1L).coerceAtLeast(0L))
                }
                val line = ensureLineInCache(row)
                if (line.isNotEmpty()) {
                    highlightedRow = row
                    invalidate()
                    onLineLongPress?.invoke(row, line)
                }
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (!hexMode && wordWrap) {
                    advanceWrapScroll((distanceY / lineHeightPx).toDouble())
                } else {
                    val maxRow = maxScrollRow()
                    scrollLine = (scrollLine + distanceY / lineHeightPx).coerceIn(0.0, maxRow)
                    if (!hexMode) {
                        scrollXOffset = (scrollXOffset + distanceX).coerceIn(0f, maxScrollXDynamic)
                    }
                }
                notifyScrollPosition()
                invalidate()
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (!hexMode && wordWrap) {
                    flingWrapMode = true
                    lastFlingY = 0
                    scroller.fling(
                        0,
                        0,
                        0,
                        (-velocityY).toInt(),
                        0,
                        0,
                        Int.MIN_VALUE / 2,
                        Int.MAX_VALUE / 2
                    )
                    postInvalidateOnAnimation()
                    return true
                }
                flingWrapMode = false
                val maxPx = (maxScrollRow() * lineHeightPx)
                    .coerceAtMost(Int.MAX_VALUE.toFloat().toDouble()).toInt()
                val curPx = (scrollLine * lineHeightPx)
                    .coerceIn(0.0, maxPx.toDouble()).toInt()
                val allowX = !hexMode && maxScrollXDynamic > 0f
                scroller.fling(
                    scrollXOffset.toInt(),
                    curPx,
                    if (allowX) (-velocityX).toInt() else 0,
                    (-velocityY).toInt(),
                    0,
                    if (allowX) maxScrollXDynamic.toInt() else 0,
                    0,
                    maxPx
                )
                postInvalidateOnAnimation()
                return true
            }
        }
    )

    init {
        applyFontMetrics()
    }

    private fun applyFontMetrics() {
        val px = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            fontSizeSp,
            resources.displayMetrics
        )
        codeTextPaint.textSize = px
        gutterTextPaint.textSize = px * 0.92f
        hexAsciiPaint.textSize = px
        val fm = codeTextPaint.fontMetrics
        lineHeightPx = (fm.descent - fm.ascent + 5f * density).coerceAtLeast(14f * density)
        hexOffsetColW = gutterTextPaint.measureText("00000000  ")
        hexDataColW = codeTextPaint.measureText("FF FF FF FF FF FF FF FF  FF FF FF FF FF FF FF FF ")
    }

    fun bindDocument(docId: Long, fileSize: Long, totalLines: Long, hexMode: Boolean) {
        this.docId = docId
        this.fileSize = fileSize
        this.totalLines = totalLines.coerceAtLeast(1L)
        this.hexMode = hexMode
        this.scrollLine = 0.0
        this.wrapSubLineOffset = 0.0
        this.scrollXOffset = 0f
        this.maxScrollXDynamic = 0f
        this.highlightedRow = -1L
        this.activeSearchGen = 0L
        this.activeHitIndex = -1
        invalidateCache()
        notifyScrollPosition()
        invalidate()
    }

    fun updateTotalLines(totalLines: Long) {
        this.totalLines = totalLines.coerceAtLeast(1L)
        notifyScrollPosition()
        invalidate()
    }

    fun setHexMode(enabled: Boolean) {
        if (this.hexMode == enabled) return
        this.hexMode = enabled
        this.scrollLine = 0.0
        this.wrapSubLineOffset = 0.0
        this.scrollXOffset = 0f
        invalidateCache()
        notifyScrollPosition()
        invalidate()
    }

    fun isHexMode(): Boolean = hexMode

    fun setWordWrap(enabled: Boolean) {
        if (this.wordWrap == enabled) return
        this.wordWrap = enabled
        this.wrapSubLineOffset = 0.0
        this.scrollLine = floor(this.scrollLine)
        this.wrapSegLru.clear()
        if (enabled) scrollXOffset = 0f
        invalidate()
    }

    fun isWordWrap(): Boolean = wordWrap

    fun setSearchHighlights(searchGen: Long, activeHitIdx: Int) {
        this.activeSearchGen = searchGen
        this.activeHitIndex = activeHitIdx
        this.hlCachedGen = -1L
        invalidate()
    }

    fun jumpToLine(lineZeroBased: Long, highlight: Boolean = true) {
        val maxRow = (totalRows() - 1L).coerceAtLeast(0L)
        val clamped = lineZeroBased.coerceIn(0L, maxRow)
        scrollLine = clamped.toDouble()
        wrapSubLineOffset = 0.0
        highlightedRow = if (highlight) clamped else -1L
        invalidateCache()
        notifyScrollPosition()
        invalidate()
    }

    /**
     * Jumps directly to a text search hit, highlighting the exact matched substring AND
     * automatically centering horizontal scroll (or wrapped sub-line) when off-screen!
     */
    fun jumpToSearchHit(
        lineZeroBased: Long,
        colCharStart: Int,
        colCharEnd: Int,
        searchGen: Long,
        activeHitIdx: Int
    ) {
        this.activeSearchGen = searchGen
        this.activeHitIndex = activeHitIdx
        highlightedRow = lineZeroBased
        invalidateCache()

        if (!hexMode && wordWrap && docId != 0L && width > 0) {
            val lineStr = VeloxNative.readTextLines(docId, lineZeroBased, 1, 262_144)?.firstOrNull().orEmpty()
            val textW = currentTextAreaWidth()
            val segs = computeWrappedSegments(lineStr, textW)
            var hitSeg = 0
            val segCount = segs.size / 2
            for (s in 0 until segCount) {
                if (colCharStart < segs[s * 2 + 1]) {
                    hitSeg = s
                    break
                }
            }
            if (hitSeg >= 2) {
                scrollLine = lineZeroBased.toDouble()
                wrapSubLineOffset = (hitSeg - 2).toDouble()
            } else {
                val vis = visibleRowCount()
                scrollLine = (lineZeroBased - (vis / 4L).coerceAtMost(4L)).coerceAtLeast(0L).toDouble()
                wrapSubLineOffset = 0.0
            }
        } else {
            val vis = visibleRowCount()
            val centeredLine = (lineZeroBased - vis / 4L).coerceAtLeast(0L)
            val maxRow = maxScrollRow()
            scrollLine = centeredLine.toDouble().coerceIn(0.0, maxRow)
            wrapSubLineOffset = 0.0

            // Center horizontally on the matched substring when Word-Wrap is off
            if (!hexMode && !wordWrap && docId != 0L && width > 0) {
                val lineArr = VeloxNative.readTextLines(docId, lineZeroBased, 1, 262_144)
                val lineStr = lineArr?.firstOrNull().orEmpty()
                if (lineStr.isNotEmpty()) {
                    val s = colCharStart.coerceIn(0, lineStr.length)
                    val e = colCharEnd.coerceIn(s, lineStr.length)
                    val matchX0 = codeTextPaint.measureText(lineStr, 0, s)
                    val matchX1 = codeTextPaint.measureText(lineStr, 0, e)
                    val lineFullW = codeTextPaint.measureText(lineStr)
                    val availW = (width - computeGutterWidth() - 16f * density).coerceAtLeast(80f * density)
                    maxScrollXDynamic = maxOf(maxScrollXDynamic, (lineFullW - availW + 48f * density).coerceAtLeast(0f))
                    val matchCenterX = (matchX0 + matchX1) * 0.5f
                    scrollXOffset = (matchCenterX - availW * 0.5f).coerceIn(0f, maxScrollXDynamic)
                }
            }
        }

        notifyScrollPosition()
        invalidate()
    }

    fun jumpToByteOffset(offset: Long) {
        val row = (offset / 16L).coerceIn(0L, (totalRows() - 1L).coerceAtLeast(0L))
        scrollLine = row.toDouble()
        wrapSubLineOffset = 0.0
        highlightedRow = row
        invalidateCache()
        notifyScrollPosition()
        invalidate()
    }

    fun scrubToFraction(frac: Float) {
        scroller.forceFinished(true)
        val f = frac.coerceIn(0f, 1f).toDouble()
        if (!hexMode && wordWrap) {
            if (totalLines <= 1L) {
                val segCount = (getWrappedSegmentsForLine(0L, currentTextAreaWidth()).size / 2).coerceAtLeast(1)
                val visRows = (height / lineHeightPx).toDouble().coerceAtLeast(1.0)
                val maxSub = (segCount - (visRows * 0.5).coerceAtMost(segCount.toDouble())).coerceAtLeast(0.0)
                scrollLine = 0.0
                wrapSubLineOffset = f * maxSub
            } else {
                val scaled = f * (totalLines - 1L).toDouble()
                val targetLine = floor(scaled).toLong().coerceIn(0L, totalLines - 1L)
                val lineFrac = scaled - targetLine.toDouble()
                val segCount = (getWrappedSegmentsForLine(targetLine, currentTextAreaWidth()).size / 2).coerceAtLeast(1)
                scrollLine = targetLine.toDouble()
                wrapSubLineOffset = (lineFrac * segCount.toDouble()).coerceIn(0.0, (segCount - 1).coerceAtLeast(0).toDouble())
            }
        } else {
            val maxRow = maxScrollRow()
            scrollLine = f * maxRow
            wrapSubLineOffset = 0.0
        }
        notifyScrollPosition()
        invalidate()
    }

    fun totalRows(): Long {
        return if (hexMode) {
            ((fileSize + 15L) / 16L).coerceAtLeast(1L)
        } else {
            totalLines
        }
    }

    fun setBottomContentInset(px: Float) {
        val clamped = px.coerceAtLeast(0f)
        if (kotlin.math.abs(clamped - bottomContentInsetPx) < 0.5f) return
        bottomContentInsetPx = clamped
        invalidate()
    }

    private fun maxScrollRow(): Double {
        val extraRows = if (lineHeightPx > 0f && bottomContentInsetPx > 0f) {
            kotlin.math.ceil((bottomContentInsetPx / lineHeightPx).toDouble()).toLong()
        } else {
            0L
        }
        return (totalRows() + extraRows - visibleRowCount()).coerceAtLeast(0L).toDouble()
    }

    private fun invalidateCache() {
        cachedStartLine = -1L
        cachedLines = emptyArray()
        cachedLineColors = IntArray(0)
        cachedHexStartRow = -1L
        cachedHexBytes = ByteArray(0)
        wrapSegLru.clear()
        hlCachedGen = -1L
        hlCachedStartLine = -1L
        hlCachedLineCount = 0
        hlCachedArray = null
    }

    private fun fetchTextWindow(fetchStart: Long, fetchCount: Int) {
        cachedLines = VeloxNative.readTextLines(docId, fetchStart, fetchCount, 262_144) ?: emptyArray()
        cachedStartLine = fetchStart
        cachedLineColors = IntArray(cachedLines.size) { resolveLineSyntaxColor(cachedLines[it]) }
    }

    private fun getCachedLineColor(idx: Int): Int {
        if (!syntaxHighlightEnabled) return 0xFFE6EDF3.toInt()
        return if (idx in cachedLineColors.indices) cachedLineColors[idx] else 0xFFE6EDF3.toInt()
    }

    private fun currentTextAreaWidth(): Float {
        val gutterW = computeGutterWidth()
        val w = if (width > 0) width.toFloat() else resources.displayMetrics.widthPixels.toFloat()
        return (w - (gutterW + 8f * density) - 12f * density).coerceAtLeast(60f * density)
    }

    private fun ensureLineInCache(lineNum: Long): String {
        if (docId == 0L || lineNum < 0L || lineNum >= totalLines) return ""
        if (cachedStartLine < 0L || lineNum < cachedStartLine || lineNum >= cachedStartLine + cachedLines.size) {
            val visCount = visibleRowCount()
            val fetchStart = (lineNum - 16L).coerceAtLeast(0L)
            val fetchCount = (visCount + 48).coerceAtLeast(72)
            fetchTextWindow(fetchStart, fetchCount)
        }
        val idx = (lineNum - cachedStartLine).toInt()
        return if (idx in cachedLines.indices) cachedLines[idx] else ""
    }

    private fun computeWrappedSegments(line: String, textAreaWidth: Float): IntArray {
        if (line.isEmpty()) return intArrayOf(0, 0)
        var cap = 16
        var out = IntArray(cap)
        var n = 0
        var charPos = 0
        val len = line.length
        while (charPos < len) {
            val fitCount = codeTextPaint.breakText(line, charPos, len, true, textAreaWidth, null)
                .coerceAtLeast(1)
            var endPos = (charPos + fitCount).coerceAtMost(len)
            if (endPos < len && !line[endPos].isWhitespace()) {
                val lastSpace = line.lastIndexOf(' ', endPos - 1)
                if (lastSpace > charPos + fitCount / 3) {
                    endPos = lastSpace + 1
                }
            }
            if (n + 2 > cap) {
                cap *= 2
                out = out.copyOf(cap)
            }
            out[n++] = charPos
            out[n++] = endPos
            charPos = endPos
        }
        return if (n == out.size) out else out.copyOf(n)
    }

    private fun getWrappedSegmentsForLine(lineNum: Long, textAreaWidth: Float): IntArray {
        if (cachedSegAreaWidth != textAreaWidth || cachedSegTextSize != codeTextPaint.textSize) {
            wrapSegLru.clear()
            cachedSegAreaWidth = textAreaWidth
            cachedSegTextSize = codeTextPaint.textSize
        }
        wrapSegLru[lineNum]?.let { return it }
        val line = ensureLineInCache(lineNum)
        val segs = computeWrappedSegments(line, textAreaWidth)
        wrapSegLru[lineNum] = segs
        return segs
    }

    private fun advanceWrapScroll(deltaVisualRows: Double) {
        if (totalLines <= 0L || deltaVisualRows == 0.0) return
        val textW = currentTextAreaWidth()
        var topLine = floor(scrollLine).toLong().coerceIn(0L, (totalLines - 1L).coerceAtLeast(0L))
        var sub = wrapSubLineOffset + deltaVisualRows

        var steps = 0
        while (sub >= 0.0 && steps < 4096) {
            val segCount = (getWrappedSegmentsForLine(topLine, textW).size / 2).coerceAtLeast(1).toDouble()
            if (sub < segCount) break
            if (topLine + 1L >= totalLines) {
                val visRows = (height / lineHeightPx).toDouble().coerceAtLeast(1.0)
                val maxSub = (segCount - (visRows * 0.5).coerceAtMost(segCount)).coerceAtLeast(0.0)
                sub = sub.coerceAtMost(maxSub)
                break
            }
            sub -= segCount
            topLine++
            steps++
        }

        while (sub < 0.0 && steps < 4096) {
            if (topLine <= 0L) {
                sub = 0.0
                break
            }
            topLine--
            val segCount = (getWrappedSegmentsForLine(topLine, textW).size / 2).coerceAtLeast(1).toDouble()
            sub += segCount
            steps++
        }

        scrollLine = topLine.toDouble()
        wrapSubLineOffset = sub.coerceAtLeast(0.0)
    }

    private fun visibleRowCount(): Int {
        val availH = (height - paddingTop - paddingBottom).coerceAtLeast(0)
        if (availH <= 0) return 40
        return ceil(availH / lineHeightPx).toInt() + 2
    }

    private fun computeGutterWidth(): Float {
        if (!showLineNumbers) return 0f
        val digits = totalLines.toString().length.coerceAtLeast(4)
        return gutterTextPaint.measureText("0".repeat(digits + 2)) + 10f * density
    }

    private fun notifyScrollPosition() {
        val frac = if (!hexMode && wordWrap) {
            val topLine = floor(scrollLine).toLong().coerceIn(0L, (totalLines - 1L).coerceAtLeast(0L))
            val segCount = (getWrappedSegmentsForLine(topLine, currentTextAreaWidth()).size / 2).coerceAtLeast(1)
            if (totalLines <= 1L) {
                val visRows = (height / lineHeightPx).toDouble().coerceAtLeast(1.0)
                val maxSub = (segCount - (visRows * 0.5).coerceAtMost(segCount.toDouble())).coerceAtLeast(0.0)
                if (maxSub > 0.0) (wrapSubLineOffset / maxSub).toFloat().coerceIn(0f, 1f) else 0f
            } else {
                val pos = scrollLine + (wrapSubLineOffset / segCount.toDouble()).coerceIn(0.0, 0.999)
                (pos / (totalLines - 1L).toDouble()).toFloat().coerceIn(0f, 1f)
            }
        } else {
            val maxRow = maxScrollRow()
            if (maxRow > 0.0) (scrollLine / maxRow).toFloat().coerceIn(0f, 1f) else 0f
        }
        onScrollLineChanged?.invoke(scrollLine.toLong(), totalRows(), frac)
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            if (flingWrapMode && !hexMode && wordWrap) {
                val curY = scroller.currY
                val dy = curY - lastFlingY
                lastFlingY = curY
                if (dy != 0) {
                    val prevLine = scrollLine
                    val prevSub = wrapSubLineOffset
                    advanceWrapScroll((dy / lineHeightPx).toDouble())
                    if (scrollLine == prevLine && wrapSubLineOffset == prevSub) {
                        scroller.forceFinished(true)
                    }
                }
            } else {
                scrollLine = (scroller.currY / lineHeightPx).toDouble().coerceIn(0.0, maxScrollRow())
                if (!hexMode && !wordWrap) {
                    scrollXOffset = scroller.currX.toFloat().coerceIn(0f, maxScrollXDynamic)
                }
            }
            notifyScrollPosition()
            postInvalidateOnAnimation()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress) {
            gestureDetector.onTouchEvent(event)
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        if (docId == 0L) return

        val firstRow = floor(scrollLine).toLong().coerceAtLeast(0L)
        val fracOffsetPx = ((scrollLine - firstRow) * lineHeightPx).toFloat()
        val visCount = visibleRowCount()
        val baselineOffset = -codeTextPaint.fontMetrics.ascent + 2f * density

        if (hexMode) {
            drawHexMode(canvas, w, h, firstRow, fracOffsetPx, visCount, baselineOffset)
        } else {
            drawTextMode(canvas, w, h, firstRow, fracOffsetPx, visCount, baselineOffset)
        }
    }

    private fun drawTextMode(
        canvas: Canvas,
        w: Float,
        h: Float,
        firstRow: Long,
        fracOffsetPx: Float,
        visCount: Int,
        baselineOffset: Float
    ) {
        val gutterWidth = computeGutterWidth()
        if (showLineNumbers && gutterWidth > 0f) {
            canvas.drawRect(0f, 0f, gutterWidth, h, gutterBgPaint)
            canvas.drawLine(gutterWidth, 0f, gutterWidth, h, gutterLinePaint)
        }

        val requiredEndLine = minOf(firstRow + visCount, totalLines)
        if (cachedStartLine < 0L || firstRow < cachedStartLine ||
            requiredEndLine > cachedStartLine + cachedLines.size
        ) {
            val fetchStart = (firstRow - 16L).coerceAtLeast(0L)
            val fetchCount = (visCount + 48).coerceAtLeast(72)
            // Support real long lines (up to 256 KB, no silent 4 KB truncation!)
            fetchTextWindow(fetchStart, fetchCount)
        }

        // Fetch exact substring highlight spans across the cached line window so 1-row scrolling is JNI-free
        val highlights = if (activeSearchGen != 0L) {
            if (hlCachedGen != activeSearchGen ||
                hlCachedActiveIdx != activeHitIndex ||
                hlCachedStartLine < 0L ||
                firstRow < hlCachedStartLine ||
                requiredEndLine > hlCachedStartLine + hlCachedLineCount
            ) {
                val hlStart = if (cachedStartLine >= 0L) cachedStartLine else firstRow
                val hlCount = maxOf(cachedLines.size, visCount)
                hlCachedArray = VeloxNative.getTextLineHighlights(
                    docId, activeSearchGen, hlStart, hlCount, activeHitIndex
                )
                hlCachedGen = activeSearchGen
                hlCachedActiveIdx = activeHitIndex
                hlCachedStartLine = hlStart
                hlCachedLineCount = hlCount
            }
            hlCachedArray
        } else null

        val textAreaLeft = gutterWidth + 8f * density
        val textAreaWidth = (w - textAreaLeft - 12f * density).coerceAtLeast(60f * density)

        val padTop = paddingTop.toFloat()
        val save = canvas.save()
        canvas.clipRect(gutterWidth, padTop, w, h)

        if (wordWrap) {
            drawWrappedLines(
                canvas, w, h, gutterWidth, textAreaLeft, textAreaWidth,
                firstRow, fracOffsetPx, baselineOffset, highlights
            )
            canvas.restoreToCount(save)
            return
        }

        // Unwrapped mode: compute dynamic max horizontal width from visible lines
        var widestPx = 0f
        for (i in 0 until visCount) {
            val lineNum = firstRow + i
            if (lineNum >= totalLines) break
            val topY = padTop + i * lineHeightPx - fracOffsetPx
            if (lineNum == highlightedRow) {
                canvas.drawRect(gutterWidth, topY, w, topY + lineHeightPx, highlightRowPaint)
            }
            val idx = (lineNum - cachedStartLine).toInt()
            if (idx !in cachedLines.indices) continue
            val line = cachedLines[idx]

            // Draw exact substring highlight boxes behind text
            if (highlights != null && highlights.isNotEmpty()) {
                var hi = 0
                while (hi + 3 < highlights.size) {
                    if (highlights[hi] == lineNum) {
                        val c0 = highlights[hi + 1].toInt().coerceIn(0, line.length)
                        val c1 = highlights[hi + 2].toInt().coerceIn(c0, line.length)
                        val isAct = highlights[hi + 3] == 1L
                        if (c1 > c0) {
                            val x0 = textAreaLeft - scrollXOffset + codeTextPaint.measureText(line, 0, c0)
                            val x1 = textAreaLeft - scrollXOffset + codeTextPaint.measureText(line, 0, c1)
                            canvas.drawRect(
                                x0,
                                topY + 1f * density,
                                x1,
                                topY + lineHeightPx - 1f * density,
                                if (isAct) matchActivePaint else matchOtherPaint
                            )
                        }
                    }
                    hi += 4
                }
            }

            if (line.isNotEmpty()) {
                val measuredW = codeTextPaint.measureText(line)
                if (measuredW > widestPx) widestPx = measuredW
                codeTextPaint.color = getCachedLineColor(idx)
                canvas.drawText(line, textAreaLeft - scrollXOffset, topY + baselineOffset, codeTextPaint)
            }
        }
        codeTextPaint.color = 0xFFE6EDF3.toInt()
        maxScrollXDynamic = (widestPx - textAreaWidth + 48f * density).coerceAtLeast(0f)
        if (scrollXOffset > maxScrollXDynamic) {
            scrollXOffset = maxScrollXDynamic
        }
        canvas.restoreToCount(save)

        // Draw line numbers in gutter only when enabled
        if (showLineNumbers && gutterWidth > 0f) {
            val gutterSave = canvas.save()
            canvas.clipRect(0f, padTop, gutterWidth, h)
            gutterTextPaint.textAlign = Paint.Align.RIGHT
            for (i in 0 until visCount) {
                val lineNum = firstRow + i
                if (lineNum >= totalLines) break
                val topY = padTop + i * lineHeightPx - fracOffsetPx
                canvas.drawText(
                    (lineNum + 1L).toString(),
                    gutterWidth - 6f * density,
                    topY + baselineOffset,
                    gutterTextPaint
                )
            }
            canvas.restoreToCount(gutterSave)
        }
    }

    /**
     * Virtualized Word-Wrap renderer with true visual sub-line scrolling: wraps ONLY lines
     * currently filling the viewport height while smoothly scrolling through arbitrarily long
     * wrapped paragraphs (e.g. 80 MB single-line JSON or dense logs) + exact highlights!
     */
    private fun drawWrappedLines(
        canvas: Canvas,
        w: Float,
        h: Float,
        gutterWidth: Float,
        textAreaLeft: Float,
        textAreaWidth: Float,
        firstRow: Long,
        fracOffsetPx: Float,
        baselineOffset: Float,
        highlights: LongArray?
    ) {
        val startSubInt = floor(wrapSubLineOffset).toInt().coerceAtLeast(0)
        val subFracPx = ((wrapSubLineOffset - startSubInt) * lineHeightPx).toFloat()
        var curY = paddingTop.toFloat() - subFracPx
        var lineNum = firstRow
        val gutterPairs = ArrayList<Pair<Long, Float>>(64)

        while (curY < h && lineNum < totalLines) {
            val idx = (lineNum - cachedStartLine).toInt()
            if (idx !in cachedLines.indices) break
            val line = cachedLines[idx]

            val segs = getWrappedSegmentsForLine(lineNum, textAreaWidth)
            val segCount = (segs.size / 2).coerceAtLeast(1)
            val firstSeg = if (lineNum == firstRow) startSubInt.coerceIn(0, segCount - 1) else 0

            if (line.isEmpty()) {
                gutterPairs.add(lineNum to curY)
                if (lineNum == highlightedRow) {
                    canvas.drawRect(gutterWidth, curY, w, curY + lineHeightPx, highlightRowPaint)
                }
                curY += lineHeightPx
                lineNum++
                continue
            }

            gutterPairs.add(lineNum to curY)

            var segIdx = firstSeg
            while (segIdx < segCount && curY < h) {
                val charPos = segs[segIdx * 2]
                val endPos = segs[segIdx * 2 + 1]
                if (lineNum == highlightedRow) {
                    canvas.drawRect(gutterWidth, curY, w, curY + lineHeightPx, highlightRowPaint)
                }

                // Draw exact substring highlights intersecting this wrapped segment
                if (highlights != null && highlights.isNotEmpty()) {
                    var hi = 0
                    while (hi + 3 < highlights.size) {
                        if (highlights[hi] == lineNum) {
                            val hs = highlights[hi + 1].toInt().coerceIn(charPos, endPos)
                            val he = highlights[hi + 2].toInt().coerceIn(charPos, endPos)
                            val isAct = highlights[hi + 3] == 1L
                            if (he > hs) {
                                val x0 = textAreaLeft + codeTextPaint.measureText(line, charPos, hs)
                                val x1 = textAreaLeft + codeTextPaint.measureText(line, charPos, he)
                                canvas.drawRect(
                                    x0,
                                    curY + 1f * density,
                                    x1,
                                    curY + lineHeightPx - 1f * density,
                                    if (isAct) matchActivePaint else matchOtherPaint
                                )
                            }
                        }
                        hi += 4
                    }
                }

                codeTextPaint.color = getCachedLineColor(idx)
                canvas.drawText(line, charPos, endPos, textAreaLeft, curY + baselineOffset, codeTextPaint)
                curY += lineHeightPx
                segIdx++
            }
            codeTextPaint.color = 0xFFE6EDF3.toInt()
            lineNum++
        }

        // Draw gutter line numbers outside text clip only when enabled
        canvas.restore()
        canvas.save()
        if (showLineNumbers && gutterWidth > 0f) {
            gutterTextPaint.textAlign = Paint.Align.RIGHT
            for ((ln, yTop) in gutterPairs) {
                canvas.drawText(
                    (ln + 1L).toString(),
                    gutterWidth - 6f * density,
                    yTop + baselineOffset,
                    gutterTextPaint
                )
            }
        }
    }

    private fun resolveLineSyntaxColor(line: String): Int {
        val len = line.length
        var s = 0
        while (s < len && line[s].isWhitespace()) s++
        if (s >= len) return 0xFFE6EDF3.toInt()

        // Comments (code / config / shell)
        if (line.startsWith("//", s) || line.startsWith("#", s) || line.startsWith("/*", s) || line.startsWith("--", s)) {
            return 0xFF7D8590.toInt()
        }

        // Bound substring scans to the first ~256 chars so huge minified lines don't stall UI
        val scanEnd = minOf(len, s + 256)
        fun hasToken(tok: String): Boolean {
            val found = line.indexOf(tok, s)
            return found in s until scanEnd
        }

        // Log levels
        if (hasToken("ERROR") || hasToken("FATAL") || hasToken("Exception")) {
            return 0xFFFF7B72.toInt()
        }
        if (hasToken("WARN")) {
            return 0xFFD29922.toInt()
        }
        if (hasToken("INFO")) {
            return 0xFF79C0FF.toInt()
        }
        if (hasToken("DEBUG") || hasToken("TRACE")) {
            return 0xFF8B949E.toInt()
        }

        // JSON / YAML / XML / Markdown structural cues
        if (line[s] == '"' && hasToken("\":")) {
            return 0xFFA5D6FF.toInt()
        }
        var e = len
        while (e > s && line[e - 1].isWhitespace()) e--
        if (line[s] == '<' && e > s && line[e - 1] == '>') {
            return 0xFF7EE787.toInt()
        }
        if (line.startsWith("fun ", s) || line.startsWith("fn ", s) || line.startsWith("def ", s) ||
            line.startsWith("class ", s) || line.startsWith("struct ", s) || line.startsWith("import ", s)
        ) {
            return 0xFFD2A8FF.toInt()
        }
        return 0xFFE6EDF3.toInt()
    }

    private fun drawHexMode(
        canvas: Canvas,
        w: Float,
        h: Float,
        firstRow: Long,
        fracOffsetPx: Float,
        visCount: Int,
        baselineOffset: Float
    ) {
        val total = totalRows()
        val requiredEndByte = minOf((firstRow + visCount) * 16L, fileSize)
        val cachedEndByte = if (cachedHexStartRow >= 0L) cachedHexStartRow * 16L + cachedHexBytes.size else -1L
        if (cachedHexStartRow < 0L || firstRow < cachedHexStartRow || requiredEndByte > cachedEndByte) {
            val fetchRow = (firstRow - 16L).coerceAtLeast(0L)
            val fetchBytes = (visCount + 48) * 16
            cachedHexBytes = VeloxNative.readHexSlice(docId, fetchRow * 16L, fetchBytes) ?: ByteArray(0)
            cachedHexStartRow = fetchRow
        }

        gutterTextPaint.textAlign = Paint.Align.LEFT
        val padL = 8f * density
        val hexColX = padL + hexOffsetColW
        val asciiX = hexColX + hexDataColW

        val padTop = paddingTop.toFloat()
        val hexSave = canvas.save()
        canvas.clipRect(0f, padTop, w, h)
        for (i in 0 until visCount) {
            val row = firstRow + i
            if (row >= total) break
            val topY = padTop + i * lineHeightPx - fracOffsetPx
            if (row == highlightedRow) {
                canvas.drawRect(0f, topY, w, topY + lineHeightPx, highlightRowPaint)
            }
            val byteOff = row * 16L
            for (d in 0 until 8) {
                hexOffsetChars[7 - d] = hexChars[((byteOff ushr (d * 4)) and 0xFL).toInt()]
            }
            canvas.drawText(
                hexOffsetChars,
                0,
                8,
                padL,
                topY + baselineOffset,
                gutterTextPaint
            )

            val relByte = ((row - cachedHexStartRow) * 16L).toInt()
            if (relByte < 0 || relByte >= cachedHexBytes.size) continue
            val rowLen = (cachedHexBytes.size - relByte).coerceAtMost(16)

            hexLineBuilder.setLength(0)
            for (b in 0 until 16) {
                if (b < rowLen) {
                    val v = cachedHexBytes[relByte + b].toInt() and 0xFF
                    hexLineBuilder.append(hexChars[v ushr 4])
                    hexLineBuilder.append(hexChars[v and 0x0F])
                    hexLineBuilder.append(' ')
                } else {
                    hexLineBuilder.append("   ")
                }
                if (b == 7) hexLineBuilder.append(' ')
            }
            canvas.drawText(hexLineBuilder, 0, hexLineBuilder.length, hexColX, topY + baselineOffset, codeTextPaint)

            hexLineBuilder.setLength(0)
            for (b in 0 until rowLen) {
                val c = cachedHexBytes[relByte + b].toInt() and 0xFF
                hexLineBuilder.append(if (c in 32..126) c.toChar() else '.')
            }
            canvas.drawText(hexLineBuilder, 0, hexLineBuilder.length, asciiX, topY + baselineOffset, hexAsciiPaint)
        }
        canvas.restoreToCount(hexSave)
    }
}
