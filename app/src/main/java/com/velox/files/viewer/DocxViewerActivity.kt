package com.velox.files.viewer

import android.graphics.Bitmap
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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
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
import java.nio.ByteOrder

/**
 * Fase 4: Pure-Rust Word (`.docx`) Viewer powered by `velox-doclayout` (`vello_cpu` + `usvg`).
 *
 * - Reuses `ContinuousPdfView` (continuous 2D scroll + 1:1 HD vector zoom + exact geometric highlights)
 * - Reuses `DocumentScrubberView` (`Página X / N` + quick thumbnail preview)
 * - Includes optional "Lectura móvil" / "Página" reflow toggle preserving reading progress
 * - Live cancelable Unicode/accent-insensitive search with collapsible results drawer
 * - Password prompt for MS-OFFCRYPTO encrypted `.docx` documents
 */
class DocxViewerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "extra_path"
    }

    private lateinit var docView: ContinuousPdfView
    private lateinit var scrubberView: DocumentScrubberView
    private lateinit var floatingTopBar: FloatingTopBar
    private lateinit var floatingDock: FloatingDock
    private lateinit var reflowDockBtn: FloatingDockButton
    private lateinit var searchDockBtn: FloatingDockButton
    private lateinit var searchCapsule: FloatingSearchCapsule
    private lateinit var searchInput: EditText
    private lateinit var searchResultText: TextView
    private lateinit var listToggleChip: TextView
    private lateinit var resultsDrawer: LinearLayout
    private lateinit var resultsRecycler: RecyclerView
    private lateinit var resultsAdapter: OfficeResultsAdapter

    private var chromeVisible: Boolean = true

    private var source: OpenedSource? = null
    private var docId: Long = 0L
    private var activePassword: String = ""
    private var mobileReflow: Boolean = false
    private var pageCount: Int = 0
    private var currentPage: Int = 0

    // Live search state
    private var activeSearchGen: Long = 0L
    private var totalSearchHits: Int = 0
    private var currentHitIdx: Int = -1
    private var optCaseSensitive: Boolean = false
    private var optWholeWord: Boolean = false
    private var searchDebounceJob: Job? = null
    private var searchPollJob: Job? = null
    private var relayoutJob: Job? = null

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)
        FloatingMenuKit.installViewerBackHandler(this)

        activePassword = ""
        buildUi()

        val src = UriOpener.openFromIntent(this, intent, EXTRA_PATH)
        if (src == null) {
            Toast.makeText(this, "No se pudo abrir el documento", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        source = src
        floatingTopBar.setTitle(src.displayName)
        floatingTopBar.setSubtitle("Abriendo documento…")

        openDocxAsync(activePassword, restoreFraction = 0f)
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(FloatingPalette.BG)
        }

        // 1. Edge-to-Edge Continuous Document Viewport + Floating Scrubber
        docView = ContinuousPdfView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onScrollChanged = { primaryPage, count, frac ->
                currentPage = primaryPage
                floatingTopBar.setSubtitle(
                    if (mobileReflow) {
                        "Modo lectura · Página ${primaryPage + 1} / $count"
                    } else {
                        "Página ${primaryPage + 1} / $count"
                    }
                )
                if (!scrubberView.isScrubbing()) {
                    scrubberView.updateFromDocumentScroll(frac)
                }
            }
            onSingleTap = {
                if (searchCapsule.visibility != View.VISIBLE && resultsDrawer.visibility != View.VISIBLE) {
                    toggleChrome()
                }
            }
        }
        root.addView(docView)

        scrubberView = DocumentScrubberView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onScrubMove = { frac ->
                docView.setFastScrubbing(true)
                val p = docView.scrollToFraction(frac, deferRender = true)
                DocumentScrubberView.ScrubFeedback("Página ${p + 1} / $pageCount", p)
            }
            onScrubSettled = { frac, _ ->
                docView.scrollToFraction(frac, deferRender = false)
                docView.setFastScrubbing(false)
            }
        }
        root.addView(scrubberView)

        // 2. Floating Top Capsule Bar
        floatingTopBar = FloatingTopBar(this, onBack = { FloatingMenuKit.finishViewer(this) }).apply {
            addTrailingIcon(FloatingIcon.PRINT) { printCurrentDocx() }
            addTrailingIcon(FloatingIcon.SHARE) {
                source?.let {
                    UriOpener.share(
                        this@DocxViewerActivity,
                        it,
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                    )
                }
            }
        }
        root.addView(floatingTopBar, FloatingMenuKit.topFloatingBarLayoutParams(this))

        // 3. Collapsible Floating Search Capsule
        searchCapsule = FloatingSearchCapsule(
            this,
            hint = "Buscar en el documento…",
            showNavArrows = true,
            onClose = { closeSearchBar() }
        ).apply {
            visibility = View.GONE
            prevBtn.setOnClickListener { jumpSearchHit(-1) }
            nextBtn.setOnClickListener { jumpSearchHit(+1) }
            addChip("Aa", activeInitially = false) { active ->
                optCaseSensitive = active
                scheduleLiveSearch(immediate = true)
            }
            addChip("Palabra", activeInitially = false) { active ->
                optWholeWord = active
                scheduleLiveSearch(immediate = true)
            }
            listToggleChip = addChip("Lista", activeInitially = false) { _ ->
                val show = resultsDrawer.visibility != View.VISIBLE
                resultsDrawer.setFloatingVisible(show, animate = true, fromTop = false)
                styleToggleChip(listToggleChip, "Lista", show)
                if (show) refreshResultsList()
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

        // 4. Floating Results Drawer Card above Bottom Dock
        resultsDrawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            elevation = 12f * dp
            clipToOutline = true
            background = FloatingMenuKit.createCapsuleBackground(
                this@DocxViewerActivity,
                FloatingPalette.DOCK_ELEVATED,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 22f,
                strokeDp = 1f
            )
            visibility = View.GONE
        }
        resultsAdapter = OfficeResultsAdapter { hitIndex ->
            currentHitIdx = hitIndex
            focusSearchHit(hitIndex)
            resultsDrawer.setFloatingVisible(false, animate = true, fromTop = false)
            styleToggleChip(listToggleChip, "Lista", false)
        }
        resultsRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DocxViewerActivity)
            adapter = resultsAdapter
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        resultsDrawer.addView(resultsRecycler)
        root.addView(
            resultsDrawer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                210.dpPx(),
                Gravity.BOTTOM
            ).apply {
                marginStart = 12.dpPx()
                marginEnd = 12.dpPx()
                bottomMargin = 82.dpPx()
            }
        )

        // 5. Floating Bottom Tool Dock
        floatingDock = FloatingDock(this).apply {
            reflowDockBtn = addAction(FloatingIcon.REFLOW, "Móvil") { toggleMobileReflow() }
            searchDockBtn = addAction(FloatingIcon.SEARCH, "Buscar") { toggleSearchBar() }
            addAction(FloatingIcon.THEME, "Tema") {
                val t = docView.cycleReadingTheme()
                val label = when (t) {
                    ContinuousPdfView.ReadingTheme.LIGHT -> "Lectura: Claro"
                    ContinuousPdfView.ReadingTheme.SEPIA -> "Lectura: Sepia"
                    ContinuousPdfView.ReadingTheme.DARK_INVERT -> "Lectura: Nocturno"
                }
                Toast.makeText(this@DocxViewerActivity, label, Toast.LENGTH_SHORT).show()
            }
            addAction(FloatingIcon.JUMP, "Ir a pág.") { if (pageCount > 1) showJumpPageDialog() }
            addAction(FloatingIcon.ZOOM_FIT, "Ajustar") { docView.resetZoom() }
        }
        root.addView(
            floatingDock,
            FloatingMenuKit.bottomFloatingDockLayoutParams(this, bottomMarginDp = 14)
        )

        setContentView(root)

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, imeBottom ->
            (floatingTopBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            floatingTopBar.requestLayout()

            (searchCapsule.layoutParams as FrameLayout.LayoutParams).topMargin = top + 66.dpPx()
            searchCapsule.requestLayout()

            (floatingDock.layoutParams as FrameLayout.LayoutParams).bottomMargin = imeBottom + 14.dpPx()
            floatingDock.requestLayout()

            (resultsDrawer.layoutParams as FrameLayout.LayoutParams).bottomMargin = imeBottom + 80.dpPx()
            resultsDrawer.requestLayout()

            docView.setContentInsets((top + 64.dpPx()).toFloat(), (bottom + 84.dpPx()).toFloat())
            scrubberView.setPadding(0, top + 64.dpPx(), 0, bottom + 82.dpPx())
        }
    }

    override fun onPause() {
        super.onPause()
        val docKey = source?.path ?: source?.displayName ?: ""
        if (docKey.isNotEmpty() && pageCount > 1) {
            val frac = currentPage.toFloat() / (pageCount - 1).toFloat()
            com.velox.files.util.VeloxPrefs.saveReadingFraction(this, docKey, frac)
        }
    }

    private fun toggleChrome() {
        chromeVisible = !chromeVisible
        floatingTopBar.setFloatingVisible(chromeVisible, animate = true, fromTop = true)
        floatingDock.setFloatingVisible(chromeVisible, animate = true, fromTop = false)
        scrubberView.visibility = if (chromeVisible) View.VISIBLE else View.GONE
    }

    private fun showJumpPageDialog() {
        FloatingMenuKit.showFloatingInput(
            context = this,
            title = "Ir a página",
            hint = "Página 1..$pageCount",
            inputType = InputType.TYPE_CLASS_NUMBER,
            positiveLabel = "Ir"
        ) { raw ->
            val p = raw.trim().toIntOrNull()
            if (p != null && p in 1..pageCount) {
                docView.jumpToPage(p - 1)
            }
        }
    }

    private fun openDocxAsync(password: String, restoreFraction: Float) {
        val src = source ?: return
        val widthPt = if (mobileReflow) 412f else 0f
        floatingTopBar.setSubtitle(if (mobileReflow) "Adaptando a modo lectura…" else "Cargando páginas…")

        lifecycleScope.launch {
            val newId = withContext(Dispatchers.IO) {
                when {
                    src.stagedToken > 0L -> VeloxNative.openDocxStaged(src.stagedToken, widthPt)
                    src.path != null -> VeloxNative.openDocx(src.path, password, widthPt)
                    else -> VeloxNative.openDocxFd(src.rawFd, password, widthPt)
                }
            }
            if (isFinishing || isDestroyed) {
                if (newId > 0L) VeloxNative.closeOfficeDoc(newId)
                return@launch
            }
            if (newId == VeloxNative.OFFICE_ERR_PASSWORD_REQUIRED) {
                promptPasswordDialog(isRetry = password.isNotEmpty())
                return@launch
            }
            if (newId <= 0L) {
                Toast.makeText(
                    this@DocxViewerActivity,
                    "No se pudo abrir el documento Word",
                    Toast.LENGTH_LONG
                ).show()
                finish()
                return@launch
            }

            if (password.isNotEmpty() || intent.getBooleanExtra(DocumentRouterActivity.EXTRA_WAS_ENCRYPTED, false)) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            }
            if (docId > 0L) {
                VeloxNative.closeOfficeDoc(docId)
            }
            docId = newId
            activePassword = password

            val geom = withContext(Dispatchers.IO) {
                VeloxNative.getOfficeGeometry(newId) ?: FloatArray(0)
            }
            pageCount = (geom.size / 3).coerceAtLeast(1)
            val renderer = createOfficeRenderer(newId, geom)
            docView.bindDocument(pageCount, geom, renderer)
            scrubberView.setScrubEnabled(pageCount > 1)
            floatingTopBar.setSubtitle(
                if (mobileReflow) {
                    "Modo lectura · Página 1 / $pageCount"
                } else {
                    "Página 1 / $pageCount"
                }
            )
            val docKey = source?.path ?: source?.displayName ?: ""
            val targetFrac = if (restoreFraction > 0.01f) {
                restoreFraction
            } else if (docKey.isNotEmpty() && pageCount > 1) {
                com.velox.files.util.VeloxPrefs.loadReadingFraction(this@DocxViewerActivity, docKey)
            } else 0f
            if (targetFrac > 0.01f) {
                docView.scrollToFraction(targetFrac, deferRender = false)
            }
            if (searchCapsule.visibility == View.VISIBLE && !searchInput.text.isNullOrBlank()) {
                scheduleLiveSearch(immediate = true)
            }
        }
    }

    private fun toggleMobileReflow() {
        val frac = if (pageCount > 1) currentPage.toFloat() / (pageCount - 1).toFloat() else 0f
        mobileReflow = !mobileReflow
        reflowDockBtn.setLabel(if (mobileReflow) "Página" else "Móvil")
        reflowDockBtn.setActive(mobileReflow)

        val oldId = docId
        if (oldId > 0L) {
            val mobileWidthPt = if (mobileReflow) {
                (resources.displayMetrics.widthPixels / resources.displayMetrics.density)
                    .coerceIn(300f, 440f)
            } else {
                0f
            }
            relayoutJob?.cancel()
            searchDebounceJob?.cancel()
            searchPollJob?.cancel()
            relayoutJob = lifecycleScope.launch {
                val baseId = docId
                if (baseId <= 0L) {
                    openDocxAsync(activePassword, restoreFraction = frac)
                    return@launch
                }
                var createdId = 0L
                try {
                    val newId = withContext(Dispatchers.IO) {
                        VeloxNative.relayoutOfficeDoc(baseId, mobileWidthPt).also { createdId = it }
                    }
                    if (isFinishing || isDestroyed) {
                        return@launch
                    }
                    if (newId > 0L) {
                        createdId = 0L
                        val toClose = docId
                        docId = newId
                        if (toClose > 0L) {
                            withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                                VeloxNative.closeOfficeDoc(toClose)
                            }
                        }
                        val geom = withContext(Dispatchers.IO) {
                            VeloxNative.getOfficeGeometry(newId) ?: FloatArray(0)
                        }
                        pageCount = (geom.size / 3).coerceAtLeast(1)
                        docView.bindDocument(pageCount, geom, createOfficeRenderer(newId, geom))
                        scrubberView.setScrubEnabled(pageCount > 1)
                        floatingTopBar.setSubtitle(
                            if (mobileReflow) "Modo lectura · Página 1 / $pageCount"
                            else "Página 1 / $pageCount"
                        )
                        if (frac > 0.01f) {
                            docView.scrollToFraction(frac, deferRender = false)
                        }
                        if (searchCapsule.visibility == View.VISIBLE && !searchInput.text.isNullOrBlank()) {
                            scheduleLiveSearch(immediate = true)
                        }
                        return@launch
                    }
                    openDocxAsync(activePassword, restoreFraction = frac)
                } finally {
                    if (createdId > 0L) {
                        val sid = createdId
                        createdId = 0L
                        withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                            VeloxNative.closeOfficeDoc(sid)
                        }
                    }
                }
            }
        } else {
            openDocxAsync(activePassword, restoreFraction = frac)
        }
    }

    private fun promptPasswordDialog(isRetry: Boolean) {
        FloatingMenuKit.showFloatingInput(
            context = this,
            title = if (isRetry) "Contraseña incorrecta" else "Documento protegido",
            subtitle = "Ingresa la contraseña para abrir ${source?.displayName ?: "el archivo"}",
            hint = "Contraseña del documento",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            positiveLabel = "Abrir",
            cancelable = false,
            onCancel = { finish() }
        ) { pw ->
            openDocxAsync(pw, restoreFraction = 0f)
        }
    }

    private fun createOfficeRenderer(id: Long, geom: FloatArray): ContinuousPdfView.PageRenderer =
        object : ContinuousPdfView.PageRenderer {
            override fun renderBasePage(pageIndex: Int, targetWidthPx: Int): Bitmap? {
                val base = pageIndex * 3
                val pw = geom.getOrElse(base) { 612f }.coerceAtLeast(1f)
                val ph = geom.getOrElse(base + 1) { 792f }.coerceAtLeast(1f)
                val w = targetWidthPx.coerceIn(64, 2560)
                val h = kotlin.math.round(w.toFloat() * (ph / pw)).toInt().coerceIn(64, 3840)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                if (VeloxNative.renderOfficeFullPageIntoBitmap(id, pageIndex, w, h, bmp)) {
                    return bmp
                }
                bmp.recycle()
                return null
            }

            override fun renderPageRegion(
                pageIndex: Int,
                scalePxPerPt: Float,
                viewportX: Float,
                viewportY: Float,
                viewportW: Int,
                viewportH: Int
            ): Bitmap? {
                val w = viewportW.coerceIn(16, 4096)
                val h = viewportH.coerceIn(16, 4096)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                if (VeloxNative.renderOfficeRegionIntoBitmap(
                        id, pageIndex, scalePxPerPt, viewportX, viewportY, w, h, bmp
                    )
                ) {
                    return bmp
                }
                bmp.recycle()
                return null
            }

            override fun getPageHighlights(pageIndex: Int): FloatArray? {
                if (totalSearchHits <= 0 || activeSearchGen <= 0L) return null
                return VeloxNative.getOfficePageHighlights(id, activeSearchGen, pageIndex, currentHitIdx)
            }

            override fun hasActiveSearch(): Boolean = totalSearchHits > 0 && activeSearchGen > 0L
        }

    // ========================================================================
    // Live Cancelable Search
    // ========================================================================

    private fun toggleSearchBar() {
        if (searchCapsule.visibility == View.VISIBLE) closeSearchBar()
        else {
            if (!chromeVisible) toggleChrome()
            searchDockBtn.setActive(true)
            searchCapsule.setFloatingVisible(true, animate = true, fromTop = true)
            searchInput.requestFocus()
        }
    }

    private fun closeSearchBar() {
        searchDockBtn.setActive(false)
        searchCapsule.setFloatingVisible(false, animate = true, fromTop = true)
        resultsDrawer.setFloatingVisible(false, animate = true, fromTop = false)
        styleToggleChip(listToggleChip, "Lista", false)
        searchDebounceJob?.cancel()
        searchPollJob?.cancel()
        if (docId > 0L) VeloxNative.cancelOfficeSearch(docId)
        activeSearchGen = 0L
        totalSearchHits = 0
        currentHitIdx = -1
        searchResultText.text = ""
        docView.invalidateHighlights()
    }

    private fun scheduleLiveSearch(immediate: Boolean = false) {
        searchDebounceJob?.cancel()
        searchPollJob?.cancel()
        val id = docId
        if (id <= 0L) return
        val q = searchInput.text?.toString()?.trim() ?: ""
        if (q.isEmpty()) {
            VeloxNative.cancelOfficeSearch(id)
            activeSearchGen = 0L
            totalSearchHits = 0
            currentHitIdx = -1
            searchResultText.text = ""
            docView.invalidateHighlights()
            return
        }
        searchDebounceJob = lifecycleScope.launch {
            if (!immediate) delay(150L)
            val gen = withContext(Dispatchers.IO) {
                VeloxNative.startOfficeSearch(id, q, optCaseSensitive, optWholeWord)
            }
            activeSearchGen = gen
            totalSearchHits = 0
            currentHitIdx = -1
            pollSearchStatus(id, gen)
        }
    }

    private fun pollSearchStatus(id: Long, gen: Long) {
        searchPollJob = lifecycleScope.launch {
            while (isActive && docId == id && activeSearchGen == gen) {
                val st = withContext(Dispatchers.IO) {
                    VeloxNative.getOfficeSearchStatus(id, gen)
                } ?: break
                val hits = st.getOrElse(0) { 0 }
                val done = st.getOrElse(3) { 0 } == 1
                totalSearchHits = hits
                if (hits > 0 && currentHitIdx < 0) {
                    currentHitIdx = 0
                    focusSearchHit(0)
                }
                searchResultText.text = when {
                    hits == 0 && done -> "Sin coincidencias"
                    hits == 0 -> "Buscando…"
                    done -> "${currentHitIdx + 1} / $hits"
                    else -> "${currentHitIdx + 1} / $hits…"
                }
                if (done) {
                    docView.invalidateHighlights()
                    if (resultsDrawer.visibility == View.VISIBLE) refreshResultsList()
                    break
                }
                delay(70L)
            }
        }
    }

    private fun jumpSearchHit(delta: Int) {
        if (totalSearchHits <= 0) return
        currentHitIdx = ((currentHitIdx + delta) % totalSearchHits + totalSearchHits) % totalSearchHits
        searchResultText.text = "${currentHitIdx + 1} / $totalSearchHits"
        focusSearchHit(currentHitIdx)
    }

    private fun focusSearchHit(hitIndex: Int) {
        val id = docId
        val gen = activeSearchGen
        if (id <= 0L || gen <= 0L) return
        val focus = VeloxNative.getOfficeSearchHitFocus(id, gen, hitIndex) ?: return
        val pageIdx = focus[0].toInt()
        docView.invalidateHighlights()
        docView.scrollToHighlight(pageIdx, focus[1], focus[2], focus[3], focus[4])
    }

    private fun refreshResultsList() {
        val id = docId
        val gen = activeSearchGen
        if (id <= 0L || gen <= 0L || totalSearchHits <= 0) {
            resultsAdapter.submit(emptyList())
            return
        }
        val snips = VeloxNative.getOfficeSearchHitSnippets(id, gen, 0, totalSearchHits.coerceAtMost(300))
            ?: emptyArray()
        resultsAdapter.submit(snips.toList())
    }

    private fun styleToggleChip(tv: TextView, label: String, active: Boolean) {
        tv.text = label
        tv.setTextColor(if (active) FloatingPalette.ACCENT else FloatingPalette.TEXT_SECONDARY)
        tv.background = FloatingMenuKit.createCapsuleBackground(
            this,
            if (active) FloatingPalette.DOCK_ACTIVE_BG else FloatingPalette.CHIP_BG,
            if (active) FloatingPalette.ACCENT else FloatingPalette.DOCK_BORDER,
            radiusDp = 14f,
            strokeDp = 1f
        )
    }

    private fun printCurrentDocx() {
        val id = docId
        val count = pageCount
        if (id <= 0L || count <= 0) {
            Toast.makeText(this, "Documento aún cargando…", Toast.LENGTH_SHORT).show()
            return
        }
        val jobName = source?.displayName ?: "Velox_Documento"
        val pm = getSystemService(android.content.Context.PRINT_SERVICE) as? android.print.PrintManager
        if (pm == null) {
            Toast.makeText(this, "Servicio de impresión no disponible", Toast.LENGTH_SHORT).show()
            return
        }
        val adapter = object : android.print.PrintDocumentAdapter() {
            private var attrs: android.print.PrintAttributes? = null

            override fun onLayout(
                oldAttributes: android.print.PrintAttributes?,
                newAttributes: android.print.PrintAttributes,
                cancellationSignal: android.os.CancellationSignal?,
                callback: LayoutResultCallback,
                extras: Bundle?
            ) {
                if (cancellationSignal?.isCanceled == true) {
                    callback.onLayoutCancelled()
                    return
                }
                attrs = newAttributes
                val info = android.print.PrintDocumentInfo.Builder(jobName)
                    .setContentType(android.print.PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                    .setPageCount(count)
                    .build()
                callback.onLayoutFinished(info, true)
            }

            override fun onWrite(
                pages: Array<out android.print.PageRange>,
                destination: android.os.ParcelFileDescriptor,
                cancellationSignal: android.os.CancellationSignal?,
                callback: WriteResultCallback
            ) {
                val a = attrs ?: return callback.onWriteFailed("Sin atributos de impresión")
                val pdfDoc = android.print.pdf.PrintedPdfDocument(this@DocxViewerActivity, a)
                val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
                try {
                    val sizes = VeloxNative.getOfficeGeometry(id) ?: FloatArray(0)
                    val writtenRanges = ArrayList<android.print.PageRange>()
                    for (p in 0 until count) {
                        if (cancellationSignal?.isCanceled == true) {
                            callback.onWriteCancelled()
                            return
                        }
                        val inRange = pages.any { p in it.start..it.end }
                        if (!inRange) continue
                        val page = pdfDoc.startPage(p)
                        val content = page.info.contentRect
                        val renderW = 1240
                        val pw = sizes.getOrElse(p * 3) { 612f }.coerceAtLeast(1f)
                        val ph = sizes.getOrElse(p * 3 + 1) { 792f }.coerceAtLeast(1f)
                        val aspect = (ph / pw).coerceIn(0.4f, 3.0f)
                        val renderH = (renderW * aspect).toInt().coerceIn(200, 3600)
                        val bmp = Bitmap.createBitmap(renderW, renderH, Bitmap.Config.ARGB_8888)
                        try {
                            val ok = VeloxNative.renderOfficeFullPageIntoBitmap(id, p, renderW, renderH, bmp)
                            if (ok) {
                                val scale = minOf(
                                    content.width().toFloat() / bmp.width,
                                    content.height().toFloat() / bmp.height
                                )
                                val dw = bmp.width * scale
                                val dh = bmp.height * scale
                                val left = content.left + (content.width() - dw) * 0.5f
                                val top = content.top + (content.height() - dh) * 0.5f
                                page.canvas.drawBitmap(bmp, null, android.graphics.RectF(left, top, left + dw, top + dh), paint)
                            }
                        } finally {
                            bmp.recycle()
                        }
                        pdfDoc.finishPage(page)
                        writtenRanges.add(android.print.PageRange(p, p))
                    }
                    java.io.FileOutputStream(destination.fileDescriptor).use { fos ->
                        pdfDoc.writeTo(fos)
                    }
                    callback.onWriteFinished(writtenRanges.toTypedArray())
                } catch (e: Throwable) {
                    callback.onWriteFailed(e.message ?: "Error al imprimir documento")
                } finally {
                    pdfDoc.close()
                }
            }
        }
        pm.print(jobName, adapter, android.print.PrintAttributes.Builder().build())
    }

    override fun onDestroy() {
        super.onDestroy()
        searchDebounceJob?.cancel()
        searchPollJob?.cancel()
        docView.release()
        if (docId > 0L) {
            VeloxNative.closeOfficeDoc(docId)
            docId = 0L
        }
        source?.close(releaseStaged = !isChangingConfigurations)
        source = null
    }
}

internal fun decodeOfficeRgbaPacket(raw: ByteArray): Bitmap? {
    if (raw.size <= 16) return null
    val hdr = ByteBuffer.wrap(raw, 0, 16).order(ByteOrder.LITTLE_ENDIAN)
    val w = hdr.int
    val h = hdr.int
    if (w <= 0 || h <= 0 || raw.size < 16 + w * h * 4) return null
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    bmp.copyPixelsFromBuffer(ByteBuffer.wrap(raw, 16, w * h * 4))
    return bmp
}

internal class OfficeResultsAdapter(
    private val onClick: (Int) -> Unit
) : RecyclerView.Adapter<OfficeResultsAdapter.VH>() {

    private var items: List<String> = emptyList()

    fun submit(list: List<String>) {
        items = list
        notifyDataSetChanged()
    }

    class VH(val row: LinearLayout, val badge: TextView, val snippet: TextView) :
        RecyclerView.ViewHolder(row)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val d = parent.resources.displayMetrics.density
        val row = LinearLayout(parent.context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * d).toInt(), (9 * d).toInt(), (12 * d).toInt(), (9 * d).toInt())
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val badge = TextView(parent.context).apply {
            setTextColor(FloatingPalette.ACCENT)
            textSize = 11.5f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(0, 0, (10 * d).toInt(), 0)
        }
        val snippet = TextView(parent.context).apply {
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            textSize = 13f
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(badge)
        row.addView(snippet)
        return VH(row, badge, snippet)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val raw = items[position]
        val sep = raw.indexOf('|')
        val pageLbl = if (sep > 0) "Pág. ${raw.substring(0, sep)}" else "#${position + 1}"
        val text = if (sep > 0) raw.substring(sep + 1) else raw
        holder.badge.text = pageLbl
        holder.snippet.text = text
        holder.row.setOnClickListener { onClick(position) }
    }
}
