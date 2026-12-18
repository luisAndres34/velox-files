package com.velox.files.viewer

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.velox.files.nativecore.VeloxNative
import com.velox.files.ui.FloatingDock
import com.velox.files.ui.FloatingDockButton
import com.velox.files.ui.FloatingIcon
import com.velox.files.ui.FloatingMenuKit
import com.velox.files.ui.FloatingPalette
import com.velox.files.ui.FloatingSearchCapsule
import com.velox.files.ui.FloatingTopBar
import com.velox.files.ui.setFloatingVisible
import com.velox.files.util.Formatters
import com.velox.files.util.OpenedSource
import com.velox.files.util.UriOpener
import com.velox.files.util.VeloxPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Multi-GB Text, Code, Log & Binary Viewer with:
 * - Zero-Copy `content://` FD `mmap` + ARM NEON indexing
 * - Virtualized Word-Wrap toggle (`Ajuste`) & dynamic horizontal scrolling
 * - Ergonomic `DocumentScrubberView` with live line/percentage bubble & haptics
 * - Live cancelable Unicode / accent-insensitive / Whole-Word / Regex search with unlimited count
 *   and exact substring highlighting + automatic horizontal centering.
 */
class TextViewerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "extra_path"
        const val EXTRA_HEX_MODE = "extra_hex_mode"
        const val EXTRA_START_IN_EDIT = "extra_start_in_edit"
        const val EXTRA_INITIAL_LINE = "extra_initial_line"
    }

    private lateinit var canvasView: FastTextCanvasView
    private lateinit var markdownScrollView: android.widget.ScrollView
    private lateinit var markdownTextView: TextView
    private lateinit var inlineEditorScroll: android.widget.ScrollView
    private lateinit var inlineEditor: EditText
    private lateinit var editorActionBar: LinearLayout
    private lateinit var scrubberView: DocumentScrubberView
    private lateinit var floatingTopBar: FloatingTopBar
    private lateinit var floatingDock: FloatingDock
    private lateinit var wrapDockBtn: FloatingDockButton
    private lateinit var modeDockBtn: FloatingDockButton
    private lateinit var searchDockBtn: FloatingDockButton
    private var mdDockBtn: FloatingDockButton? = null
    private lateinit var searchCapsule: FloatingSearchCapsule
    private lateinit var searchInput: EditText
    private lateinit var searchResultText: TextView

    private var chromeVisible: Boolean = true
    private var topBarHeightEstimatePx = 0
    private var isMarkdownFile: Boolean = false
    private var markdownPreviewActive: Boolean = false
    private var charsetReaderActive: Boolean = false
    private var isInlineEditing: Boolean = false
    private var startInEditMode: Boolean = false
    private var initialLineOneBased: Long = 0L
    private var selectedCharset: java.nio.charset.Charset = Charsets.UTF_8
    private var selectedCharsetLabel: String = "UTF-8"
    private var originalEditContent: String = ""
    private val undoStack = ArrayDeque<String>()
    private val redoStack = ArrayDeque<String>()
    private var undoTotalChars: Int = 0
    private var suppressHistoryRecord = false
    private var lastRecordedSnapshot: String = ""
    private var lastHistoryRecordMs: Long = 0L
    private var lastEditorLineCount: Int = 0
    private lateinit var editorLineNumbersTv: TextView
    private lateinit var undoEditBtn: FloatingDockButton
    private lateinit var redoEditBtn: FloatingDockButton

    private var source: OpenedSource? = null
    private var docId: Long = 0L
    private var lastInfo: LongArray? = null
    private var currentScrollRow: Long = 0L

    // Live cancelable search state
    private var activeSearchGen: Long = 0L
    private var totalSearchHits: Int = 0
    private var currentHitIdx: Int = -1
    private var optCaseSensitive: Boolean = false
    private var optWholeWord: Boolean = false
    private var optRegex: Boolean = false
    private var optIgnoreAccents: Boolean = true
    private var searchDebounceJob: Job? = null
    private var searchPollJob: Job? = null

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleBackRequest()
                }
            }
        )
        source = UriOpener.openFromIntent(this, intent, EXTRA_PATH)
        if (source == null) {
            Toast.makeText(this, "No se pudo abrir el archivo", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val startHex = intent.getBooleanExtra(EXTRA_HEX_MODE, false)
        startInEditMode = intent.getBooleanExtra(EXTRA_START_IN_EDIT, false)
        initialLineOneBased = intent.getLongExtra(EXTRA_INITIAL_LINE, 0L)
        val dispLower = source?.displayName?.lowercase().orEmpty()
        isMarkdownFile = !startHex && (dispLower.endsWith(".md") || dispLower.endsWith(".markdown"))

        buildUi()
        openMappedFile(startHex)
    }

    override fun onDestroy() {
        searchDebounceJob?.cancel()
        searchPollJob?.cancel()
        if (docId != 0L) {
            VeloxNative.closeTextDocument(docId)
            docId = 0L
        }
        source?.close(releaseStaged = !isChangingConfigurations)
        super.onDestroy()
    }

    private fun buildUi() {
        topBarHeightEstimatePx = 66.dpPx()
        val root = FrameLayout(this).apply {
            setBackgroundColor(FloatingPalette.BG)
        }

        // 1. Edge-to-Edge Canvas + Floating Scrubber
        canvasView = FastTextCanvasView(this).apply {
            showLineNumbers = VeloxPrefs.showLineNumbers(this@TextViewerActivity)
            syntaxHighlightEnabled = VeloxPrefs.syntaxHighlight(this@TextViewerActivity)
            setWordWrap(VeloxPrefs.defaultWordWrap(this@TextViewerActivity))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onScrollLineChanged = { cur, _, frac ->
                currentScrollRow = cur
                lastInfo?.let { updateSubtitle(it) }
                scrubberView.updateFromDocumentScroll(frac)
            }
            onSingleTap = {
                if (searchCapsule.visibility != View.VISIBLE) {
                    toggleChrome()
                }
            }
            onLineLongPress = { lineNum, text ->
                val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Línea ${lineNum + 1}", text))
                Toast.makeText(this@TextViewerActivity, "Línea ${lineNum + 1} copiada", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(canvasView)

        // 1b. Full-screen Markdown rendered preview (for .md / .markdown files)
        markdownTextView = TextView(this).apply {
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(4f * dp, 1.18f)
            setTextIsSelectable(true)
            setPadding(18.dpPx(), 78.dpPx(), 18.dpPx(), 104.dpPx())
            setOnClickListener { toggleChrome() }
        }
        markdownScrollView = android.widget.ScrollView(this).apply {
            visibility = View.GONE
            setBackgroundColor(FloatingPalette.BG)
            addView(
                markdownTextView,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        root.addView(
            markdownScrollView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 1c. Full-screen direct inline text editor with live line-numbers gutter + Undo/Redo
        val editorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(FloatingPalette.BG)
        }
        editorLineNumbersTv = TextView(this).apply {
            text = "1"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setBackgroundColor(FloatingPalette.SURFACE)
            typeface = android.graphics.Typeface.MONOSPACE
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.TOP or Gravity.END
            setPadding(8.dpPx(), 78.dpPx(), 8.dpPx(), 110.dpPx())
            minWidth = 42.dpPx()
        }
        inlineEditor = EditText(this).apply {
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setHintTextColor(FloatingPalette.TEXT_SECONDARY)
            setBackgroundColor(FloatingPalette.BG)
            typeface = android.graphics.Typeface.MONOSPACE
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.TOP or Gravity.START
            setPadding(12.dpPx(), 78.dpPx(), 16.dpPx(), 110.dpPx())
            isVerticalScrollBarEnabled = false
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val cur = s?.toString().orEmpty()
                    updateEditorLineNumbers(cur)
                    if (!suppressHistoryRecord && isInlineEditing && cur != lastRecordedSnapshot) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        val deltaLen = kotlin.math.abs(cur.length - lastRecordedSnapshot.length)
                        // Group rapid typing bursts (600 ms window) and bound memory to ~4M chars (~8 MB)
                        if (undoStack.isEmpty() || (now - lastHistoryRecordMs) >= 600L || deltaLen >= 8) {
                            while ((undoStack.size >= 30 || undoTotalChars + lastRecordedSnapshot.length > 4_000_000) && undoStack.isNotEmpty()) {
                                undoTotalChars -= undoStack.removeFirst().length
                            }
                            undoStack.addLast(lastRecordedSnapshot)
                            undoTotalChars += lastRecordedSnapshot.length
                            redoStack.clear()
                            lastHistoryRecordMs = now
                            lastRecordedSnapshot = cur
                            updateUndoRedoButtons()
                        }
                    }
                }
            })
        }
        editorRow.addView(
            editorLineNumbersTv,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        editorRow.addView(
            inlineEditor,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        inlineEditorScroll = android.widget.ScrollView(this).apply {
            visibility = View.GONE
            isFillViewport = true
            setBackgroundColor(FloatingPalette.BG)
            addView(
                editorRow,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        root.addView(
            inlineEditorScroll,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        scrubberView = DocumentScrubberView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onScrubMove = { frac ->
                val total = canvasView.totalRows().coerceAtLeast(1L)
                val targetRow = (frac.toDouble() * (total - 1L)).toLong().coerceIn(0L, total - 1L)
                val pct = (frac * 100f).toInt()
                val label = if (canvasView.isHexMode()) {
                    "0x${java.lang.Long.toHexString(targetRow * 16L).uppercase()} • $pct%"
                } else {
                    "Línea ${targetRow + 1} / $total • $pct%"
                }
                canvasView.scrubToFraction(frac)
                DocumentScrubberView.ScrubFeedback(label, pct / 2)
            }
            onScrubSettled = { frac, _ ->
                canvasView.scrubToFraction(frac)
            }
        }
        root.addView(scrubberView)

        // 2. Floating Top Capsule Bar
        floatingTopBar = FloatingTopBar(
            this,
            title = source?.displayName ?: "Archivo",
            subtitle = "Abriendo…",
            onBack = { handleBackRequest() }
        ).apply {
            if (source?.path != null) {
                addTrailingIcon(FloatingIcon.MORE) { showCharsetPickerDialog() }
            }
            addTrailingIcon(FloatingIcon.SHARE) {
                source?.let { UriOpener.share(this@TextViewerActivity, it, "text/plain") }
            }
        }
        root.addView(floatingTopBar, FloatingMenuKit.topFloatingBarLayoutParams(this))

        // 3. Collapsible Floating Search Capsule (Aa / Palabra / Regex / Acentos)
        searchCapsule = FloatingSearchCapsule(
            this,
            hint = "Buscar en tiempo real…",
            showNavArrows = true,
            onClose = { closeSearch() }
        ).apply {
            visibility = View.GONE
            prevBtn.setOnClickListener { stepSearchHit(-1) }
            nextBtn.setOnClickListener { stepSearchHit(1) }
            addChip("Aa", activeInitially = false) { active ->
                optCaseSensitive = active
                scheduleLiveSearch(immediate = true)
            }
            addChip("Palabra", activeInitially = false) { active ->
                optWholeWord = active
                scheduleLiveSearch(immediate = true)
            }
            addChip("Regex", activeInitially = false) { active ->
                optRegex = active
                scheduleLiveSearch(immediate = true)
            }
            addChip("Acentos", activeInitially = true) { active ->
                optIgnoreAccents = active
                scheduleLiveSearch(immediate = true)
            }
            setOnQueryChanged { scheduleLiveSearch() }
            input.setOnEditorActionListener { _, _, _ ->
                stepSearchHit(1)
                true
            }
        }
        searchInput = searchCapsule.input
        searchResultText = searchCapsule.countTv
        root.addView(
            searchCapsule,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply {
                marginStart = 12.dpPx()
                marginEnd = 12.dpPx()
                topMargin = 70.dpPx()
            }
        )

        // 4. Floating Bottom Tool Dock
        floatingDock = FloatingDock(this).apply {
            searchDockBtn = addAction(FloatingIcon.SEARCH, "Buscar") { toggleSearchBar() }
            if (isMarkdownFile) {
                mdDockBtn = addAction(FloatingIcon.VIEW_MODE, "Texto") { toggleMarkdownPreview() }
            }
            wrapDockBtn = addAction(FloatingIcon.WRAP, "Ajuste") { toggleWordWrap() }
            modeDockBtn = addAction(FloatingIcon.HEX, "Binario") { toggleHexMode() }
            if (source?.path != null) {
                addAction(FloatingIcon.EDIT, "Editar") { enterDirectFullScreenEdit() }
            }
            addAction(FloatingIcon.JUMP, "Ir a") { showJumpDialog() }
        }
        root.addView(
            floatingDock,
            FloatingMenuKit.bottomFloatingDockLayoutParams(this, bottomMarginDp = 14)
        )

        // 4b. Floating Save/Cancel Pill Bar for Direct Full-Screen Editing
        editorActionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 12f * dp
            visibility = View.GONE
            background = FloatingMenuKit.createCapsuleBackground(
                this@TextViewerActivity,
                FloatingPalette.DOCK_ELEVATED,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 24f,
                strokeDp = 1f
            )
            setPadding(10.dpPx(), 6.dpPx(), 10.dpPx(), 6.dpPx())
        }
        val cancelEditBtn = TextView(this).apply {
            text = "Cancelar"
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(12.dpPx(), 8.dpPx(), 12.dpPx(), 8.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@TextViewerActivity,
                FloatingPalette.CHIP_BG,
                android.graphics.Color.TRANSPARENT,
                radiusDp = 16f,
                strokeDp = 0f
            )
            setOnClickListener { confirmDiscardOrExitEdit() }
        }
        undoEditBtn = FloatingDockButton(this, FloatingIcon.UNDO, "", FloatingPalette.TEXT_PRIMARY, compact = true).apply {
            contentDescription = "Deshacer"
            setOnClickListener { performEditorUndo() }
        }
        redoEditBtn = FloatingDockButton(this, FloatingIcon.REDO, "", FloatingPalette.TEXT_PRIMARY, compact = true).apply {
            contentDescription = "Rehacer"
            setOnClickListener { performEditorRedo() }
        }
        val replaceBtn = TextView(this).apply {
            text = "Reemp."
            setTextColor(FloatingPalette.ACCENT)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(10.dpPx(), 8.dpPx(), 10.dpPx(), 8.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@TextViewerActivity,
                FloatingPalette.DOCK_ACTIVE_BG,
                android.graphics.Color.TRANSPARENT,
                radiusDp = 16f,
                strokeDp = 0f
            )
            setOnClickListener { showFindAndReplaceDialog() }
        }
        val saveEditBtn = TextView(this).apply {
            text = "Guardar"
            setTextColor(if (FloatingPalette.isLightTheme) android.graphics.Color.WHITE else 0xFF04131D.toInt())
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(14.dpPx(), 8.dpPx(), 14.dpPx(), 8.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@TextViewerActivity,
                FloatingPalette.ACCENT,
                android.graphics.Color.TRANSPARENT,
                radiusDp = 16f,
                strokeDp = 0f
            )
            setOnClickListener { exitDirectEdit(save = true) }
        }
        editorActionBar.addView(cancelEditBtn)
        editorActionBar.addView(undoEditBtn, LinearLayout.LayoutParams(34.dpPx(), 34.dpPx()).apply { marginStart = 4.dpPx() })
        editorActionBar.addView(redoEditBtn, LinearLayout.LayoutParams(34.dpPx(), 34.dpPx()).apply { marginStart = 2.dpPx() })
        editorActionBar.addView(
            replaceBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 4.dpPx() }
        )
        editorActionBar.addView(
            saveEditBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 6.dpPx() }
        )
        root.addView(
            editorActionBar,
            FloatingMenuKit.bottomFloatingDockLayoutParams(this, bottomMarginDp = 14)
        )

        setContentView(root)
        wrapDockBtn.setActive(canvasView.isWordWrap())

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, imeBottom ->
            val topPad = top + 10.dpPx()
            (floatingTopBar.layoutParams as FrameLayout.LayoutParams).topMargin = topPad
            floatingTopBar.requestLayout()

            (searchCapsule.layoutParams as FrameLayout.LayoutParams).topMargin = top + 66.dpPx()
            searchCapsule.requestLayout()

            (floatingDock.layoutParams as FrameLayout.LayoutParams).bottomMargin = imeBottom + 14.dpPx()
            floatingDock.requestLayout()

            (editorActionBar.layoutParams as FrameLayout.LayoutParams).bottomMargin = imeBottom + 14.dpPx()
            editorActionBar.requestLayout()

            canvasView.setPadding(0, top + 62.dpPx(), 0, 0)
            canvasView.setBottomContentInset((bottom + 90.dpPx()).toFloat())
            markdownTextView.setPadding(18.dpPx(), top + 74.dpPx(), 18.dpPx(), bottom + 96.dpPx())
            editorLineNumbersTv.setPadding(8.dpPx(), top + 74.dpPx(), 8.dpPx(), imeBottom + 84.dpPx())
            inlineEditor.setPadding(12.dpPx(), top + 74.dpPx(), 16.dpPx(), imeBottom + 84.dpPx())
            scrubberView.setPadding(0, top + 64.dpPx(), 0, bottom + 82.dpPx())
        }
    }

    private fun toggleChrome() {
        chromeVisible = !chromeVisible
        floatingTopBar.setFloatingVisible(chromeVisible, animate = true, fromTop = true)
        floatingDock.setFloatingVisible(chromeVisible, animate = true, fromTop = false)
        scrubberView.visibility = if (chromeVisible) View.VISIBLE else View.GONE
    }

    private fun openMappedFile(forceHex: Boolean) {
        val src = source ?: return
        lifecycleScope.launch {
            val (handle, info) = withContext(Dispatchers.IO) {
                val h = when {
                    src.stagedToken > 0L -> VeloxNative.openTextStaged(src.stagedToken)
                    src.path != null -> VeloxNative.openTextDocument(src.path)
                    src.rawFd >= 0 -> VeloxNative.openTextDocumentFd(src.rawFd)
                    else -> 0L
                }
                val inf = if (h != 0L) VeloxNative.getTextDocumentInfo(h) else null
                h to inf
            }
            if (handle == 0L || info == null) {
                Toast.makeText(this@TextViewerActivity, "No se pudo leer el archivo", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            docId = handle
            lastInfo = info
            val fileSize = info[0]
            val lineCount = info[1]
            val isBinary = info[2] == 1L
            val isComplete = info[3] == 1L

            val useHex = forceHex || isBinary
            modeDockBtn.setLabel(if (useHex) "Texto" else "Binario")
            modeDockBtn.setActive(useHex)
            wrapDockBtn.visibility = if (useHex) View.GONE else View.VISIBLE
            wrapDockBtn.setActive(canvasView.isWordWrap())
            canvasView.bindDocument(docId, fileSize, lineCount, useHex)
            scrubberView.setScrubEnabled(true)
            updateSubtitle(info)

            if (initialLineOneBased > 1L && !useHex) {
                val targetZero = (initialLineOneBased - 1L).coerceAtLeast(0L)
                initialLineOneBased = 0L
                canvasView.post { canvasView.jumpToLine(targetZero) }
            }

            if (startInEditMode && source?.path != null) {
                startInEditMode = false
                enterDirectFullScreenEdit()
            } else if (isMarkdownFile && !useHex && fileSize <= 2 * 1024 * 1024L &&
                intent.getLongExtra(EXTRA_INITIAL_LINE, 0L) <= 0L &&
                VeloxPrefs.renderMarkdownByDefault(this@TextViewerActivity)
            ) {
                loadAndShowMarkdownPreview()
            }

            if (!isComplete) {
                launch {
                    while (isActive && docId != 0L) {
                        delay(150L)
                        val latest = VeloxNative.getTextDocumentInfo(docId) ?: break
                        lastInfo = latest
                        canvasView.updateTotalLines(latest[1])
                        updateSubtitle(latest)
                        if (latest[3] == 1L) break
                    }
                }
            }
        }
    }

    private fun updateSubtitle(info: LongArray) {
        val fileSize = info[0]
        val lineCount = info[1]
        val complete = info[3] == 1L
        val openMicros = info[4]
        val idxMicros = info[5]
        val showMetrics = VeloxPrefs.showPerfMetrics(this)

        val baseText = if (canvasView.isHexMode()) {
            "Offset 0x${java.lang.Long.toHexString(currentScrollRow * 16L).uppercase()} • ${Formatters.formatBytes(fileSize)}"
        } else {
            val suffix = if (complete) "" else "+"
            "Línea ${currentScrollRow + 1} / $lineCount$suffix • ${Formatters.formatBytes(fileSize)} • $selectedCharsetLabel"
        }

        floatingTopBar.setSubtitle(
            if (showMetrics) {
                "$baseText • mmap ${Formatters.formatMicros(openMicros)} / NEON ${Formatters.formatMicros(idxMicros)}"
            } else {
                baseText
            }
        )
    }

    private fun toggleWordWrap() {
        val next = !canvasView.isWordWrap()
        canvasView.setWordWrap(next)
        wrapDockBtn.setActive(next)
    }

    private fun toggleHexMode() {
        val next = !canvasView.isHexMode()
        canvasView.setHexMode(next)
        modeDockBtn.setLabel(if (next) "Texto" else "Binario")
        modeDockBtn.setActive(next)
        wrapDockBtn.visibility = if (next) View.GONE else View.VISIBLE
        lastInfo?.let { updateSubtitle(it) }
    }

    private fun toggleSearchBar() {
        if (searchCapsule.visibility == View.VISIBLE) {
            closeSearch()
        } else {
            // Switch from Markdown / Charset ScrollView to Canvas so Rust search highlights are visible
            if (markdownPreviewActive || charsetReaderActive) {
                markdownPreviewActive = false
                charsetReaderActive = false
                markdownScrollView.visibility = View.GONE
                canvasView.visibility = View.VISIBLE
                scrubberView.visibility = View.VISIBLE
                mdDockBtn?.setLabel("MD")
                mdDockBtn?.setActive(false)
            }
            if (!chromeVisible) toggleChrome()
            searchDockBtn.setActive(true)
            searchCapsule.setFloatingVisible(true, animate = true, fromTop = true)
            searchInput.requestFocus()
        }
    }

    private fun closeSearch() {
        searchDebounceJob?.cancel()
        searchPollJob?.cancel()
        if (docId != 0L) VeloxNative.cancelTextSearch(docId)
        activeSearchGen = 0L
        totalSearchHits = 0
        currentHitIdx = -1
        searchResultText.text = ""
        searchInput.setText("")
        searchDockBtn.setActive(false)
        searchCapsule.setFloatingVisible(false, animate = true, fromTop = true)
        canvasView.setSearchHighlights(0L, -1)
    }

    private fun scheduleLiveSearch(immediate: Boolean = false) {
        searchDebounceJob?.cancel()
        searchPollJob?.cancel()
        val query = searchInput.text?.toString().orEmpty()
        if (docId == 0L || query.isEmpty()) {
            if (docId != 0L) VeloxNative.cancelTextSearch(docId)
            activeSearchGen = 0L
            totalSearchHits = 0
            currentHitIdx = -1
            searchResultText.text = ""
            canvasView.setSearchHighlights(0L, -1)
            return
        }

        searchDebounceJob = lifecycleScope.launch {
            if (!immediate) delay(110L)
            val ignoreAccents = optIgnoreAccents && !optCaseSensitive && !optRegex
            val gen = VeloxNative.startTextSearch(
                docId,
                query,
                optCaseSensitive,
                optWholeWord,
                optRegex,
                ignoreAccents
            )
            activeSearchGen = gen
            totalSearchHits = 0
            currentHitIdx = -1
            searchResultText.text = "…"
            pollTextSearchLive(gen)
        }
    }

    private fun pollTextSearchLive(gen: Long) {
        searchPollJob?.cancel()
        searchPollJob = lifecycleScope.launch {
            var jumpedFirst = false
            while (isActive && activeSearchGen == gen && docId != 0L) {
                val st = VeloxNative.getTextSearchStatus(docId, gen) ?: break
                val count = st[0].toInt()
                val complete = st[1] == 1L
                totalSearchHits = count

                if (count > 0 && !jumpedFirst) {
                    jumpedFirst = true
                    currentHitIdx = 0
                    jumpToHitIndex(0)
                } else {
                    updateSearchCounter(complete)
                    canvasView.setSearchHighlights(gen, currentHitIdx)
                }

                if (complete) {
                    if (count == 0) {
                        searchResultText.text = "0"
                        canvasView.setSearchHighlights(gen, -1)
                    } else {
                        updateSearchCounter(true)
                    }
                    break
                }
                delay(70L)
            }
        }
    }

    private fun updateSearchCounter(complete: Boolean) {
        if (totalSearchHits == 0) {
            searchResultText.text = if (complete) "0" else "…"
        } else {
            val suffix = if (complete) "" else "+"
            val displayIdx = if (currentHitIdx >= 0) currentHitIdx + 1 else 1
            searchResultText.text = "$displayIdx/$totalSearchHits$suffix"
        }
    }

    private fun stepSearchHit(delta: Int) {
        if (totalSearchHits <= 0 || activeSearchGen == 0L) return
        currentHitIdx = if (currentHitIdx < 0) 0 else (currentHitIdx + delta + totalSearchHits) % totalSearchHits
        jumpToHitIndex(currentHitIdx)
    }

    private fun jumpToHitIndex(index: Int) {
        if (docId == 0L || activeSearchGen == 0L) return
        val hit = VeloxNative.getTextSearchHit(docId, activeSearchGen, index) ?: return
        val byteOff = hit[0]
        val lineNum = hit[2]
        val colStart = hit[3].toInt()
        val colEnd = hit[4].toInt()

        if (canvasView.isHexMode()) {
            canvasView.jumpToByteOffset(byteOff)
        } else {
            canvasView.jumpToSearchHit(lineNum, colStart, colEnd, activeSearchGen, index)
        }
        val st = VeloxNative.getTextSearchStatus(docId, activeSearchGen)
        updateSearchCounter(st?.getOrNull(1) == 1L)
    }

    private fun loadAndShowMarkdownPreview() {
        val id = docId
        val path = source?.path
        val cs = selectedCharset
        lifecycleScope.launch {
            val rendered = withContext(Dispatchers.IO) {
                val raw = if (path != null) {
                    try { java.io.File(path).readText(cs) } catch (_: Throwable) { null }
                } else if (id != 0L) {
                    VeloxNative.readTextLines(id, 0, 4000, 262_144)?.joinToString("\n")
                } else null
                raw?.let { MarkdownRenderer.render(it) }
            } ?: return@launch
            charsetReaderActive = false
            markdownTextView.typeface = Typeface.DEFAULT
            markdownTextView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            markdownTextView.text = rendered
            markdownPreviewActive = true
            canvasView.visibility = View.GONE
            scrubberView.visibility = View.GONE
            markdownScrollView.visibility = View.VISIBLE
            mdDockBtn?.setLabel("Código")
            mdDockBtn?.setActive(true)
            lastInfo?.let { updateSubtitle(it) }
        }
    }

    private fun loadCharsetReadOnlyView() {
        val path = source?.path ?: return
        val cs = selectedCharset
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                try { java.io.File(path).readText(cs) } catch (_: Throwable) { null }
            }
            if (text == null) {
                Toast.makeText(this@TextViewerActivity, "No se pudo leer con $selectedCharsetLabel", Toast.LENGTH_SHORT).show()
                return@launch
            }
            markdownPreviewActive = false
            charsetReaderActive = true
            markdownTextView.typeface = Typeface.MONOSPACE
            markdownTextView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13.5f)
            markdownTextView.text = text
            canvasView.visibility = View.GONE
            scrubberView.visibility = View.GONE
            markdownScrollView.visibility = View.VISIBLE
            lastInfo?.let { updateSubtitle(it) }
        }
    }

    private fun toggleMarkdownPreview() {
        if (markdownPreviewActive) {
            markdownPreviewActive = false
            if (selectedCharset != Charsets.UTF_8 && source?.path != null) {
                loadCharsetReadOnlyView()
            } else {
                charsetReaderActive = false
                markdownScrollView.visibility = View.GONE
                canvasView.visibility = View.VISIBLE
                scrubberView.visibility = if (chromeVisible) View.VISIBLE else View.GONE
            }
            mdDockBtn?.setLabel("MD")
            mdDockBtn?.setActive(false)
        } else {
            loadAndShowMarkdownPreview()
        }
    }

    private fun enterDirectFullScreenEdit() {
        val path = source?.path ?: return
        val file = java.io.File(path)
        if (!file.exists() || !file.canWrite()) {
            Toast.makeText(this, "Este archivo es de solo lectura", Toast.LENGTH_SHORT).show()
            return
        }
        if (file.length() > 2 * 1024 * 1024L) {
            Toast.makeText(this, "La edición directa está limitada a archivos de hasta 2 MB", Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val content = withContext(Dispatchers.IO) {
                try { file.readText(selectedCharset) } catch (_: Throwable) { null }
            }
            if (content == null) {
                Toast.makeText(this@TextViewerActivity, "No se pudo leer el archivo para editar", Toast.LENGTH_SHORT).show()
                return@launch
            }
            originalEditContent = content
            lastRecordedSnapshot = content
            lastHistoryRecordMs = android.os.SystemClock.elapsedRealtime()
            lastEditorLineCount = 0
            undoStack.clear()
            redoStack.clear()
            undoTotalChars = 0
            isInlineEditing = true
            suppressHistoryRecord = true
            inlineEditor.setText(content)
            suppressHistoryRecord = false
            updateEditorLineNumbers(content)
            updateUndoRedoButtons()
            canvasView.visibility = View.GONE
            markdownScrollView.visibility = View.GONE
            scrubberView.visibility = View.GONE
            searchCapsule.visibility = View.GONE
            floatingDock.visibility = View.GONE
            inlineEditorScroll.visibility = View.VISIBLE
            editorActionBar.visibility = View.VISIBLE
            floatingTopBar.setSubtitle("Editando ($selectedCharsetLabel)…")
            inlineEditor.requestFocus()
        }
    }

    private fun handleBackRequest() {
        if (isInlineEditing) {
            confirmDiscardOrExitEdit()
        } else {
            FloatingMenuKit.finishViewer(this)
        }
    }

    private fun confirmDiscardOrExitEdit() {
        val current = inlineEditor.text?.toString().orEmpty()
        if (current == originalEditContent) {
            exitDirectEdit(save = false)
            return
        }
        FloatingMenuKit.showFloatingConfirm(
            context = this,
            title = "¿Descartar cambios sin guardar?",
            message = "Tienes modificaciones pendientes en ${source?.displayName ?: "este archivo"}.",
            positiveLabel = "Descartar",
            danger = true
        ) {
            exitDirectEdit(save = false)
        }
    }

    private fun updateEditorLineNumbers(text: String) {
        var lines = 1
        for (i in 0 until text.length) {
            if (text[i] == '\n') lines++
        }
        val capped = lines.coerceAtMost(20_000)
        if (capped == lastEditorLineCount) return
        lastEditorLineCount = capped
        val sb = StringBuilder(capped * 4)
        for (i in 1..capped) {
            sb.append(i)
            if (i < capped) sb.append('\n')
        }
        editorLineNumbersTv.text = sb.toString()
    }

    private fun updateUndoRedoButtons() {
        undoEditBtn.alpha = if (undoStack.isNotEmpty()) 1f else 0.35f
        redoEditBtn.alpha = if (redoStack.isNotEmpty()) 1f else 0.35f
    }

    private fun performEditorUndo() {
        if (undoStack.isEmpty()) return
        val cur = inlineEditor.text?.toString().orEmpty()
        if (redoStack.size >= 30) redoStack.removeFirst()
        redoStack.addLast(cur)
        val prev = undoStack.removeLast()
        undoTotalChars = (undoTotalChars - prev.length).coerceAtLeast(0)
        suppressHistoryRecord = true
        inlineEditor.setText(prev)
        inlineEditor.setSelection(prev.length)
        suppressHistoryRecord = false
        lastRecordedSnapshot = prev
        lastHistoryRecordMs = android.os.SystemClock.elapsedRealtime()
        updateEditorLineNumbers(prev)
        updateUndoRedoButtons()
    }

    private fun performEditorRedo() {
        if (redoStack.isEmpty()) return
        val cur = inlineEditor.text?.toString().orEmpty()
        undoStack.addLast(cur)
        undoTotalChars += cur.length
        val next = redoStack.removeLast()
        suppressHistoryRecord = true
        inlineEditor.setText(next)
        inlineEditor.setSelection(next.length)
        suppressHistoryRecord = false
        lastRecordedSnapshot = next
        lastHistoryRecordMs = android.os.SystemClock.elapsedRealtime()
        updateEditorLineNumbers(next)
        updateUndoRedoButtons()
    }

    private fun showCharsetPickerDialog() {
        val path = source?.path ?: return
        val options = listOf(
            "UTF-8" to Charsets.UTF_8,
            "Windows-1252" to java.nio.charset.Charset.forName("windows-1252"),
            "ISO-8859-1 (Latin-1)" to Charsets.ISO_8859_1,
            "UTF-16 LE" to Charsets.UTF_16LE,
            "UTF-16 BE" to Charsets.UTF_16BE
        )
        val curIdx = options.indexOfFirst { it.first.startsWith(selectedCharsetLabel) }.coerceAtLeast(0)
        FloatingMenuKit.showFloatingChoices(
            context = this,
            title = "Codificación de texto",
            subtitle = "Se aplicará al leer y guardar el archivo.",
            items = options.map { it.first },
            selectedIndex = curIdx
        ) { which ->
            val chosenCs = options[which].second
            val chosenLbl = options[which].first.substringBefore(" ")
            val f = java.io.File(path)
            if (chosenCs != Charsets.UTF_8 && f.length() > 2 * 1024 * 1024L) {
                Toast.makeText(
                    this,
                    "El selector manual de codificación está limitado a archivos de hasta 2 MB",
                    Toast.LENGTH_LONG
                ).show()
                return@showFloatingChoices
            }
            selectedCharsetLabel = chosenLbl
            selectedCharset = chosenCs
            Toast.makeText(this, "Codificación: $selectedCharsetLabel", Toast.LENGTH_SHORT).show()
            when {
                isInlineEditing -> enterDirectFullScreenEdit()
                markdownPreviewActive -> loadAndShowMarkdownPreview()
                chosenCs != Charsets.UTF_8 -> loadCharsetReadOnlyView()
                else -> {
                    charsetReaderActive = false
                    markdownScrollView.visibility = View.GONE
                    canvasView.visibility = View.VISIBLE
                    scrubberView.visibility = if (chromeVisible) View.VISIBLE else View.GONE
                    lastInfo?.let { updateSubtitle(it) }
                }
            }
        }
    }

    private fun showFindAndReplaceDialog() {
        if (!isInlineEditing) return
        lateinit var findEd: EditText
        lateinit var replaceEd: EditText
        lateinit var countTv: TextView

        fun updateCount() {
            val q = findEd.text?.toString().orEmpty()
            val text = inlineEditor.text?.toString().orEmpty()
            if (q.isEmpty()) {
                countTv.text = "Introduce texto a buscar"
                return
            }
            var idx = 0
            var hits = 0
            while (true) {
                val found = text.indexOf(q, idx, ignoreCase = false)
                if (found < 0) break
                hits++
                idx = found + q.length
            }
            countTv.text = "$hits coincidencia(s) encontrada(s)"
        }

        FloatingMenuKit.showFloatingCustom(
            context = this,
            title = "Buscar y Reemplazar",
            positiveLabel = "Reemplazar todo",
            negativeLabel = "Cerrar",
            onPositive = { dlg ->
                val q = findEd.text?.toString().orEmpty()
                val rep = replaceEd.text?.toString().orEmpty()
                if (q.isEmpty()) return@showFloatingCustom
                val orig = inlineEditor.text?.toString().orEmpty()
                val replaced = orig.replace(q, rep, ignoreCase = false)
                inlineEditor.setText(replaced)
                dlg.dismiss()
                Toast.makeText(this, "Reemplazo aplicado", Toast.LENGTH_SHORT).show()
            }
        ) { body, dlg ->
            fun makeBox(hint: String): EditText = EditText(this).apply {
                this.hint = hint
                setSingleLine(true)
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                setHintTextColor(FloatingPalette.TEXT_SECONDARY)
                setPadding(12.dpPx(), 9.dpPx(), 12.dpPx(), 9.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@TextViewerActivity, FloatingPalette.CHIP_BG, FloatingPalette.DOCK_BORDER, radiusDp = 12f, strokeDp = 1f
                )
            }
            findEd = makeBox("Buscar…")
            replaceEd = makeBox("Reemplazar por…")
            countTv = TextView(this).apply {
                text = "Introduce texto a buscar"
                setTextColor(FloatingPalette.ACCENT)
                textSize = 12f
                setPadding(2.dpPx(), 4.dpPx(), 2.dpPx(), 8.dpPx())
            }
            val nextBtn = TextView(this).apply {
                text = "Reemplazar siguiente"
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(12.dpPx(), 9.dpPx(), 12.dpPx(), 9.dpPx())
                background = FloatingMenuKit.createInteractivePillDrawable(
                    this@TextViewerActivity, FloatingPalette.CHIP_BG, FloatingPalette.DOCK_BORDER, radiusDp = 12f, strokeDp = 1f
                )
                setOnClickListener {
                    val q = findEd.text?.toString().orEmpty()
                    val rep = replaceEd.text?.toString().orEmpty()
                    if (q.isEmpty()) return@setOnClickListener
                    val cur = inlineEditor.text?.toString().orEmpty()
                    val startAt = inlineEditor.selectionStart.coerceAtLeast(0)
                    var pos = cur.indexOf(q, startAt, ignoreCase = false)
                    if (pos < 0) pos = cur.indexOf(q, 0, ignoreCase = false)
                    if (pos >= 0) {
                        inlineEditor.text?.replace(pos, pos + q.length, rep)
                        inlineEditor.setSelection((pos + rep.length).coerceAtMost(inlineEditor.length()))
                        updateCount()
                    } else {
                        Toast.makeText(this@TextViewerActivity, "Sin más coincidencias", Toast.LENGTH_SHORT).show()
                        dlg.dismiss()
                    }
                }
            }
            findEd.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) { updateCount() }
            })
            body.addView(findEd, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 8.dpPx()
            })
            body.addView(replaceEd, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 6.dpPx()
            })
            body.addView(countTv)
            body.addView(nextBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun exitDirectEdit(save: Boolean) {
        if (!isInlineEditing) return
        if (!save) {
            isInlineEditing = false
            inlineEditorScroll.visibility = View.GONE
            editorActionBar.visibility = View.GONE
            floatingDock.visibility = View.VISIBLE
            if (markdownPreviewActive || charsetReaderActive) {
                markdownScrollView.visibility = View.VISIBLE
            } else {
                canvasView.visibility = View.VISIBLE
                scrubberView.visibility = View.VISIBLE
            }
            lastInfo?.let { updateSubtitle(it) }
            return
        }
        val path = source?.path ?: return
        val updated = inlineEditor.text?.toString() ?: ""
        val charset = selectedCharset
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                var tmp: java.io.File? = null
                try {
                    val target = java.io.File(path)
                    val t = java.io.File(target.parentFile ?: cacheDir, ".${target.name}.velox_tmp_${System.currentTimeMillis()}")
                    tmp = t
                    java.io.FileOutputStream(t).use { fos ->
                        fos.write(updated.toByteArray(charset))
                        fos.flush()
                        fos.fd.sync()
                    }
                    if (!t.renameTo(target)) {
                        t.copyTo(target, overwrite = true)
                    }
                    VeloxNative.indexUpsertPath(path)
                    true
                } catch (_: Throwable) {
                    false
                } finally {
                    runCatching { tmp?.let { if (it.exists()) it.delete() } }
                }
            }
            if (ok) {
                Toast.makeText(this@TextViewerActivity, "Guardado atómicamente ($selectedCharsetLabel)", Toast.LENGTH_SHORT).show()
                isInlineEditing = false
                inlineEditorScroll.visibility = View.GONE
                editorActionBar.visibility = View.GONE
                floatingDock.visibility = View.VISIBLE
                // Re-open Rust mmap handle in-place so selectedCharset & state are preserved without recreate()
                if (docId != 0L) {
                    VeloxNative.closeTextDocument(docId)
                    docId = 0L
                }
                val (newHandle, newInfo) = withContext(Dispatchers.IO) {
                    val h = VeloxNative.openTextDocument(path)
                    val inf = if (h != 0L) VeloxNative.getTextDocumentInfo(h) else null
                    h to inf
                }
                if (newHandle != 0L && newInfo != null) {
                    docId = newHandle
                    lastInfo = newInfo
                    canvasView.bindDocument(docId, newInfo[0], newInfo[1], canvasView.isHexMode())
                }
                when {
                    markdownPreviewActive -> loadAndShowMarkdownPreview()
                    selectedCharset != Charsets.UTF_8 -> loadCharsetReadOnlyView()
                    else -> {
                        charsetReaderActive = false
                        markdownScrollView.visibility = View.GONE
                        canvasView.visibility = View.VISIBLE
                        scrubberView.visibility = if (chromeVisible) View.VISIBLE else View.GONE
                        lastInfo?.let { updateSubtitle(it) }
                    }
                }
            } else {
                Toast.makeText(this@TextViewerActivity, "Error al guardar cambios", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showJumpDialog() {
        val isHex = canvasView.isHexMode()
        FloatingMenuKit.showFloatingInput(
            context = this,
            title = if (isHex) "Ir a posición" else "Ir a línea",
            hint = if (isHex) "Offset en bytes (ej. 0x1000 o 4096)" else "Número de línea (1..)",
            positiveLabel = "Ir"
        ) { rawStr ->
            val raw = rawStr.trim()
            if (isHex) {
                val off = if (raw.startsWith("0x", true)) {
                    raw.substring(2).toLongOrNull(16)
                } else {
                    raw.toLongOrNull()
                }
                if (off != null) canvasView.jumpToByteOffset(off)
            } else {
                val line = raw.toLongOrNull()
                if (line != null) canvasView.jumpToLine((line - 1L).coerceAtLeast(0L))
            }
        }
    }
}
