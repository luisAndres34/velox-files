package com.velox.files.viewer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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
import com.velox.files.util.OpenedSource
import com.velox.files.util.UriOpener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

/**
 * Fase 2: Ultra-fast Excel (`.xlsx`, `.xlsm`, `.xlsb`, `.xls`), ODS, and CSV/TSV Spreadsheet Viewer.
 *
 * - Powered by `velox-sheet` (sparse blocked grid + Zero-Copy `DirectByteBuffer` + `FastSheetCanvasView`)
 * - Formula / cell inspector bar with instant one-tap Copy
 * - Bottom scrollable Sheet Tabs + right-edge `DocumentScrubberView` (`Fila X / Total`)
 * - "Ir a celda" (`A1`, `G140`, etc.) + live cancelable multi-sheet search (`Hoja`/`Libro`, `Fórmulas`, `Aa`)
 * - Password prompt for MS-OFFCRYPTO encrypted `.xlsx` workbooks
 */
class SheetViewerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "extra_path"
        const val EXTRA_FORCE_CSV = "extra_force_csv"
    }

    private lateinit var sheetView: FastSheetCanvasView
    private lateinit var scrubberView: DocumentScrubberView
    private lateinit var floatingTopBar: FloatingTopBar
    private lateinit var formulaBar: LinearLayout
    private lateinit var cellRefBadge: TextView
    private lateinit var cellDetailText: TextView
    private lateinit var copyCellBtn: TextView
    private lateinit var sheetTabsPill: HorizontalScrollView
    private lateinit var sheetTabRow: LinearLayout
    private lateinit var floatingDock: FloatingDock
    private lateinit var searchDockBtn: FloatingDockButton
    private lateinit var formulaDockBtn: FloatingDockButton
    private lateinit var bottomStack: LinearLayout

    // Live Search capsule
    private lateinit var searchCapsule: FloatingSearchCapsule
    private lateinit var searchInput: EditText
    private lateinit var searchResultText: TextView
    private lateinit var scopeChip: TextView
    private lateinit var formulaChip: TextView
    private lateinit var caseChip: TextView

    private var formulaBarVisible: Boolean = true
    private var navBottomInsetPx: Int = 0

    private var source: OpenedSource? = null
    private var wbId: Long = 0L
    private var forceCsv: Boolean = false
    private var sheetNames: Array<String> = emptyArray()
    private var activeSheetIdx: Int = 0
    private var curMaxRows: Int = 1
    private var curCellCopyText: String = ""

    // Live search state
    private var activeSearchGen: Long = 0L
    private var totalHits: Int = 0
    private var curHitIdx: Int = -1
    private var searchAllSheets: Boolean = true
    private var searchFormulas: Boolean = true
    private var caseSensitive: Boolean = false
    private var searchDebounceJob: Job? = null
    private var searchPollJob: Job? = null
    private var sheetLoadJob: Job? = null

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)
        FloatingMenuKit.installViewerBackHandler(this)

        forceCsv = intent.getBooleanExtra(EXTRA_FORCE_CSV, false)

        buildUi()

        val src = UriOpener.openFromIntent(this, intent, EXTRA_PATH)
        if (src == null) {
            Toast.makeText(this, "No se pudo abrir la hoja de cálculo", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        source = src
        floatingTopBar.setTitle(src.displayName)
        floatingTopBar.setSubtitle("Cargando libro…")

        val lowerName = src.displayName.lowercase()
        if (lowerName.endsWith(".csv") || lowerName.endsWith(".tsv")) {
            forceCsv = true
        }

        openWorkbookAsync("")
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FloatingPalette.BG)
        }

        // 1. Safe Floating Top Container (FloatingTopBar + Compact Floating Formula Pill)
        val topHeaderContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 6.dpPx())
        }

        floatingTopBar = FloatingTopBar(this, onBack = { FloatingMenuKit.finishViewer(this) }).apply {
            addTrailingIcon(FloatingIcon.SHARE) {
                source?.let {
                    UriOpener.share(
                        this@SheetViewerActivity,
                        it,
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                    )
                }
            }
        }
        topHeaderContainer.addView(floatingTopBar)

        formulaBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 6f * dp
            clipToOutline = true
            background = FloatingMenuKit.createCapsuleBackground(
                this@SheetViewerActivity,
                FloatingPalette.DOCK_BG,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 18f,
                strokeDp = 1f
            )
            setPadding(10.dpPx(), 5.dpPx(), 10.dpPx(), 5.dpPx())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 6.dpPx() }
        }
        cellRefBadge = TextView(this).apply {
            text = "A1"
            setTextColor(FloatingPalette.ACCENT)
            textSize = 12f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            background = FloatingMenuKit.createCapsuleBackground(
                this@SheetViewerActivity,
                FloatingPalette.DOCK_ACTIVE_BG,
                0x4438BDF8,
                radiusDp = 10f,
                strokeDp = 1f
            )
            setPadding(8.dpPx(), 3.dpPx(), 8.dpPx(), 3.dpPx())
        }
        cellDetailText = TextView(this).apply {
            text = ""
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            textSize = 12.5f
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 8.dpPx()
                marginEnd = 8.dpPx()
            }
        }
        copyCellBtn = makeChip("Copiar") {
            if (curCellCopyText.isNotEmpty()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Celda", curCellCopyText))
                Toast.makeText(this, "Copiado", Toast.LENGTH_SHORT).show()
            }
        }
        formulaBar.addView(cellRefBadge)
        formulaBar.addView(cellDetailText)
        formulaBar.addView(copyCellBtn)
        topHeaderContainer.addView(formulaBar)
        root.addView(topHeaderContainer)

        // 2. Full-Height Edge-to-Edge Spreadsheet Grid + Floating Search + Hybrid Bottom Floating Stack
        val canvasHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        sheetView = FastSheetCanvasView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onCellSelected = { row, col -> updateCellDetail(row, col) }
            onScrollRowChanged = { firstRow, maxR, frac ->
                if (!scrubberView.isScrubbing()) {
                    scrubberView.updateFromDocumentScroll(frac)
                }
                val sheetTitle = sheetNames.getOrNull(activeSheetIdx) ?: "Hoja"
                floatingTopBar.setSubtitle("$sheetTitle · Fila ${firstRow + 1} / $maxR")
            }
        }
        canvasHost.addView(sheetView)

        scrubberView = DocumentScrubberView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onScrubMove = { frac ->
                sheetView.scrubToFraction(frac)
                val row = ((frac * (curMaxRows - 1).coerceAtLeast(0)).toInt() + 1).coerceIn(1, curMaxRows)
                DocumentScrubberView.ScrubFeedback("Fila $row / $curMaxRows", row / 50)
            }
            onScrubSettled = { frac, _ ->
                sheetView.scrubToFraction(frac)
            }
        }
        canvasHost.addView(scrubberView)

        // Collapsible Floating Search Capsule
        searchCapsule = FloatingSearchCapsule(
            this,
            hint = "Buscar en celdas…",
            showNavArrows = true,
            onClose = { closeSearchBar() }
        ).apply {
            visibility = View.GONE
            prevBtn.setOnClickListener { jumpSearchHit(-1) }
            nextBtn.setOnClickListener { jumpSearchHit(+1) }
            scopeChip = addChip("Libro", activeInitially = true) { active ->
                searchAllSheets = active
                scopeChip.text = if (active) "Libro" else "Hoja"
                scheduleLiveSearch(immediate = true)
            }
            formulaChip = addChip("Fórmulas", activeInitially = true) { active ->
                searchFormulas = active
                scheduleLiveSearch(immediate = true)
            }
            caseChip = addChip("Aa", activeInitially = false) { active ->
                caseSensitive = active
                scheduleLiveSearch(immediate = true)
            }
            setOnQueryChanged { scheduleLiveSearch() }
            input.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    jumpSearchHit(+1)
                    true
                } else false
            }
        }
        searchInput = searchCapsule.input
        searchResultText = searchCapsule.countTv
        canvasHost.addView(
            searchCapsule,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply {
                marginStart = 12.dpPx()
                marginEnd = 12.dpPx()
                topMargin = 4.dpPx()
            }
        )

        // Hybrid Bottom Stack: Floating Sheet Tabs Pill + Floating Tool Dock
        bottomStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        sheetTabsPill = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            elevation = 8f * dp
            clipToOutline = true
            background = FloatingMenuKit.createCapsuleBackground(
                this@SheetViewerActivity,
                FloatingPalette.DOCK_BG,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 22f,
                strokeDp = 1f
            )
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8.dpPx() }
        }
        sheetTabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8.dpPx(), 5.dpPx(), 8.dpPx(), 5.dpPx())
        }
        sheetTabsPill.addView(sheetTabRow)
        bottomStack.addView(sheetTabsPill)

        floatingDock = FloatingDock(this).apply {
            searchDockBtn = addAction(FloatingIcon.SEARCH, "Buscar") { toggleSearchBar() }
            addAction(FloatingIcon.JUMP, "Ir a celda") { showGoToCellDialog() }
            addAction(FloatingIcon.ZOOM_FIT, "Ajustar") { sheetView.resetZoom() }
            formulaDockBtn = addAction(FloatingIcon.FORMULA, "Fórmula") { toggleFormulaBar() }
        }
        formulaDockBtn.setActive(true)
        bottomStack.addView(
            floatingDock,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        canvasHost.addView(
            bottomStack,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                marginStart = 12.dpPx()
                marginEnd = 12.dpPx()
                bottomMargin = 14.dpPx()
            }
        )

        root.addView(canvasHost)
        setContentView(root)

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, imeBottom ->
            navBottomInsetPx = bottom
            topHeaderContainer.setPadding(12.dpPx(), top + 8.dpPx(), 12.dpPx(), 6.dpPx())

            (bottomStack.layoutParams as FrameLayout.LayoutParams).bottomMargin = imeBottom + 14.dpPx()
            bottomStack.requestLayout()

            updateBottomGridClearance()
        }
    }

    private fun updateBottomGridClearance() {
        val tabsH = if (sheetTabsPill.visibility == View.VISIBLE) 52.dpPx() else 0
        val clear = (navBottomInsetPx + 92.dpPx() + tabsH).toFloat()
        sheetView.setBottomContentInset(clear)
        scrubberView.setPadding(0, 6.dpPx(), 0, navBottomInsetPx + 82.dpPx() + tabsH)
    }

    private fun toggleFormulaBar() {
        formulaBarVisible = !formulaBarVisible
        formulaDockBtn.setActive(formulaBarVisible)
        formulaBar.visibility = if (formulaBarVisible) View.VISIBLE else View.GONE
    }

    private fun openWorkbookAsync(password: String) {
        val src = source ?: return
        lifecycleScope.launch {
            val id = withContext(Dispatchers.IO) {
                when {
                    src.stagedToken > 0L -> VeloxNative.openWorkbookStaged(src.stagedToken, forceCsv)
                    src.path != null -> VeloxNative.openWorkbook(src.path, password, forceCsv)
                    else -> VeloxNative.openWorkbookFd(src.rawFd, src.displayName, password, forceCsv)
                }
            }
            if (isFinishing || isDestroyed) {
                if (id > 0L) VeloxNative.closeWorkbook(id)
                return@launch
            }
            if (id == VeloxNative.OFFICE_ERR_PASSWORD_REQUIRED) {
                promptPasswordDialog(isRetry = password.isNotEmpty())
                return@launch
            }
            if (id <= 0L) {
                Toast.makeText(
                    this@SheetViewerActivity,
                    "No se pudo leer la hoja de cálculo",
                    Toast.LENGTH_LONG
                ).show()
                finish()
                return@launch
            }
            wbId = id
            val names = withContext(Dispatchers.IO) {
                VeloxNative.getWorkbookSheetNames(id) ?: arrayOf("Hoja 1")
            }
            sheetNames = if (names.isEmpty()) arrayOf("Hoja 1") else names
            rebuildSheetTabs()
            selectSheet(0)
        }
    }

    private fun promptPasswordDialog(isRetry: Boolean) {
        val input = EditText(this).apply {
            hint = "Contraseña del libro"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18.dpPx(), 8.dpPx(), 18.dpPx(), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(if (isRetry) "Contraseña incorrecta" else "Libro protegido")
            .setMessage("Ingresa la contraseña para abrir ${source?.displayName ?: "el archivo"}")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Cancelar") { _, _ -> finish() }
            .setPositiveButton("Abrir") { _, _ ->
                openWorkbookAsync(input.text?.toString() ?: "")
            }
            .show()
    }

    private fun rebuildSheetTabs() {
        sheetTabRow.removeAllViews()
        sheetTabsPill.visibility = if (sheetNames.isNotEmpty()) View.VISIBLE else View.GONE
        sheetNames.forEachIndexed { idx, name ->
            val active = idx == activeSheetIdx
            val tab = TextView(this).apply {
                text = name
                textSize = 12.5f
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (active) FloatingPalette.ACCENT else FloatingPalette.TEXT_SECONDARY)
                background = FloatingMenuKit.createInteractivePillDrawable(
                    this@SheetViewerActivity,
                    if (active) FloatingPalette.DOCK_ACTIVE_BG else Color.TRANSPARENT,
                    if (active) 0x6638BDF8 else Color.TRANSPARENT,
                    radiusDp = 16f,
                    strokeDp = if (active) 1f else 0f
                )
                setPadding(14.dpPx(), 6.dpPx(), 14.dpPx(), 6.dpPx())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 4.dpPx() }
                setOnClickListener {
                    if (idx != activeSheetIdx) selectSheet(idx)
                }
            }
            sheetTabRow.addView(tab)
        }
        updateBottomGridClearance()
    }

    private fun selectSheet(index: Int, thenCenter: Pair<Int, Int>? = null) {
        val id = wbId
        if (id <= 0L) return
        val targetSheetIdx = index.coerceIn(0, (sheetNames.size - 1).coerceAtLeast(0))
        activeSheetIdx = targetSheetIdx
        rebuildSheetTabs()

        sheetLoadJob?.cancel()
        sheetLoadJob = lifecycleScope.launch {
            val dims = withContext(Dispatchers.IO) {
                VeloxNative.getSheetDimensions(id, targetSheetIdx) ?: intArrayOf(1, 1, 0, 0)
            }
            if (!isActive || wbId != id || activeSheetIdx != targetSheetIdx) return@launch
            val maxR = dims.getOrElse(0) { 1 }.coerceAtLeast(1)
            val maxC = dims.getOrElse(1) { 1 }.coerceAtLeast(1)
            val fr = dims.getOrElse(2) { 0 }
            val fc = dims.getOrElse(3) { 0 }
            curMaxRows = maxR

            val provider = object : FastSheetCanvasView.DataProvider {
                override fun fetchViewportBuffer(
                    firstRow: Int,
                    rowCount: Int,
                    firstCol: Int,
                    colCount: Int
                ): ByteBuffer? = VeloxNative.getSheetViewportBuffer(
                    id, targetSheetIdx, firstRow, rowCount, firstCol, colCount
                )

                override fun fillViewportBuffer(
                    firstRow: Int,
                    rowCount: Int,
                    firstCol: Int,
                    colCount: Int,
                    outBuf: ByteBuffer
                ): Int = VeloxNative.fillSheetViewportBuffer(
                    id, targetSheetIdx, firstRow, rowCount, firstCol, colCount, outBuf
                )

                override fun fetchColWidths(startCol: Int, count: Int): FloatArray? =
                    VeloxNative.getSheetColWidths(id, targetSheetIdx, startCol, count)

                override fun fetchRowHeights(startRow: Int, count: Int): FloatArray? =
                    VeloxNative.getSheetRowHeights(id, targetSheetIdx, startRow, count)
            }

            sheetView.setSheet(provider, maxR, maxC, fr, fc)
            scrubberView.setScrubEnabled(maxR > 35)
            if (thenCenter != null) {
                sheetView.setSearchHit(thenCenter.first, thenCenter.second)
                sheetView.scrollToCell(thenCenter.first, thenCenter.second, select = true)
            } else {
                updateCellDetail(0, 0)
            }
        }
    }

    private fun updateCellDetail(row: Int, col: Int) {
        val id = wbId
        if (id <= 0L) return
        val detail = VeloxNative.getSheetCellDetail(id, activeSheetIdx, row, col)
        val display = detail?.getOrNull(0) ?: ""
        val formula = detail?.getOrNull(1) ?: ""
        val a1 = detail?.getOrNull(2) ?: "${FastSheetCanvasView.colToLetters(col)}${row + 1}"
        cellRefBadge.text = a1
        if (formula.isNotEmpty() && formula != display) {
            cellDetailText.text = "$formula   →   $display"
            curCellCopyText = display.ifEmpty { formula }
        } else {
            cellDetailText.text = display
            curCellCopyText = display
        }
    }

    private fun showGoToCellDialog() {
        val input = EditText(this).apply {
            hint = "Ej. G140, A1, AA250"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18.dpPx(), 8.dpPx(), 18.dpPx(), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Ir a celda")
            .setView(box)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Ir") { _, _ ->
                val ref = parseA1Reference(input.text?.toString()?.trim() ?: "")
                if (ref != null) {
                    sheetView.scrollToCell(ref.first, ref.second, select = true)
                } else {
                    Toast.makeText(this, "Referencia no válida (usa ej. B25)", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun parseA1Reference(raw: String): Pair<Int, Int>? {
        val s = raw.uppercase().replace("$", "")
        var idx = 0
        var col = 0
        while (idx < s.length && s[idx] in 'A'..'Z') {
            col = col * 26 + (s[idx] - 'A' + 1)
            idx++
        }
        if (idx == 0 || idx >= s.length) return null
        val row = s.substring(idx).toIntOrNull() ?: return null
        if (row < 1 || col < 1) return null
        return Pair(row - 1, col - 1)
    }

    // ========================================================================
    // Live Multi-Sheet Cancelable Search
    // ========================================================================

    private fun toggleSearchBar() {
        if (searchCapsule.visibility == View.VISIBLE) {
            closeSearchBar()
        } else {
            searchDockBtn.setActive(true)
            searchCapsule.setFloatingVisible(true, animate = true, fromTop = true)
            searchInput.requestFocus()
        }
    }

    private fun closeSearchBar() {
        searchDockBtn.setActive(false)
        searchCapsule.setFloatingVisible(false, animate = true, fromTop = true)
        searchDebounceJob?.cancel()
        searchPollJob?.cancel()
        if (wbId > 0L) VeloxNative.cancelSheetSearch(wbId)
        sheetView.setSearchHit(-1, -1)
        totalHits = 0
        curHitIdx = -1
        searchResultText.text = ""
    }

    private fun scheduleLiveSearch(immediate: Boolean = false) {
        searchDebounceJob?.cancel()
        searchPollJob?.cancel()
        val id = wbId
        if (id <= 0L) return
        val q = searchInput.text?.toString()?.trim() ?: ""
        if (q.isEmpty()) {
            VeloxNative.cancelSheetSearch(id)
            sheetView.setSearchHit(-1, -1)
            totalHits = 0
            curHitIdx = -1
            searchResultText.text = ""
            return
        }
        searchDebounceJob = lifecycleScope.launch {
            if (!immediate) delay(150L)
            val targetSheet = if (searchAllSheets) -1 else activeSheetIdx
            val gen = withContext(Dispatchers.IO) {
                VeloxNative.startSheetSearch(id, q, targetSheet, caseSensitive, searchFormulas)
            }
            activeSearchGen = gen
            totalHits = 0
            curHitIdx = -1
            pollSearchProgress(id, gen)
        }
    }

    private fun pollSearchProgress(id: Long, gen: Long) {
        searchPollJob = lifecycleScope.launch {
            while (isActive && activeSearchGen == gen) {
                val st = withContext(Dispatchers.IO) {
                    VeloxNative.getSheetSearchStatus(id, gen)
                } ?: break
                val hits = st.getOrElse(0) { 0 }
                val done = st.getOrElse(1) { 0 } == 1
                totalHits = hits
                if (hits > 0 && curHitIdx < 0) {
                    curHitIdx = 0
                    focusHit(id, gen, 0)
                }
                searchResultText.text = when {
                    hits == 0 && done -> "Sin coincidencias"
                    hits == 0 -> "Buscando…"
                    done -> "${curHitIdx + 1} / $hits"
                    else -> "${curHitIdx + 1} / $hits…"
                }
                if (done) break
                delay(70L)
            }
        }
    }

    private fun jumpSearchHit(delta: Int) {
        val id = wbId
        if (id <= 0L || totalHits <= 0) return
        curHitIdx = ((curHitIdx + delta) % totalHits + totalHits) % totalHits
        searchResultText.text = "${curHitIdx + 1} / $totalHits"
        focusHit(id, activeSearchGen, curHitIdx)
    }

    private fun focusHit(id: Long, gen: Long, index: Int) {
        val hit = VeloxNative.getSheetSearchHit(id, gen, index) ?: return
        val targetSheet = hit[0]
        val r = hit[1]
        val c = hit[2]
        if (targetSheet != activeSheetIdx) {
            selectSheet(targetSheet, thenCenter = Pair(r, c))
        } else {
            sheetView.setSearchHit(r, c)
            sheetView.scrollToCell(r, c, select = true)
        }
    }

    // ========================================================================
    // UI Helpers
    // ========================================================================

    private fun makeChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(FloatingPalette.TEXT_PRIMARY)
        textSize = 11.5f
        typeface = Typeface.DEFAULT_BOLD
        background = FloatingMenuKit.createCapsuleBackground(
            this@SheetViewerActivity,
            FloatingPalette.CHIP_BG,
            FloatingPalette.DOCK_BORDER,
            radiusDp = 14f,
            strokeDp = 1f
        )
        setPadding(10.dpPx(), 5.dpPx(), 10.dpPx(), 5.dpPx())
        setOnClickListener { onClick() }
    }

    private fun makeToggleChip(label: String, active: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(9.dpPx(), 5.dpPx(), 9.dpPx(), 5.dpPx())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 6.dpPx() }
            styleToggleChip(this, label, active)
            setOnClickListener { onClick() }
        }

    private fun styleToggleChip(tv: TextView, label: String, active: Boolean) {
        tv.text = label
        tv.setTextColor(if (active) 0xFF0A1929.toInt() else 0xFF8B949E.toInt())
        tv.background = GradientDrawable().apply {
            setColor(if (active) 0xFF38BDF8.toInt() else 0xFF21262D.toInt())
            cornerRadius = 7f * dp
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        sheetLoadJob?.cancel()
        searchDebounceJob?.cancel()
        searchPollJob?.cancel()
        if (wbId > 0L) {
            VeloxNative.closeWorkbook(wbId)
            wbId = 0L
        }
        source?.close(releaseStaged = !isChangingConfigurations)
        source = null
    }
}
