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
import android.widget.ScrollView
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

/**
 * Fase 5: Pure-Rust PowerPoint (`.pptx`, `.ppsx`) Viewer powered by `velox-doclayout` (`vello_cpu` + `usvg`).
 *
 * - Renders Slides, Masters, Layouts, Themes, Shapes, `a:srcRect`-cropped Pictures, DrawingML Tables,
 *   OOXML Charts (`duke-office-charts` SVG), and SmartArt diagrams at 1:1 display sharpness.
 * - Supports both Continuous Vertical scroll AND Paged Slide-by-Slide navigation (`◀ / ▶`).
 * - Collapsible Speaker Notes panel (`slide.notes`) synced to the active slide.
 * - Floating `DocumentScrubberView` (`Diapositiva X / N`) with instant slide thumbnail preview.
 * - Live parallel search across slides, tables, charts, SmartArt, AND speaker notes.
 */
class PptxViewerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "extra_path"
    }

    private lateinit var slideView: ContinuousPdfView
    private lateinit var scrubberView: DocumentScrubberView
    private lateinit var floatingTopBar: FloatingTopBar
    private lateinit var floatingDock: FloatingDock
    private lateinit var modeDockBtn: FloatingDockButton
    private lateinit var notesDockBtn: FloatingDockButton
    private lateinit var searchDockBtn: FloatingDockButton
    private lateinit var pagedNavBar: LinearLayout
    private lateinit var pagedCounterText: TextView
    private lateinit var notesPanel: LinearLayout
    private lateinit var notesBodyText: TextView
    private lateinit var bottomStack: LinearLayout

    // Live Search bar + drawer
    private lateinit var searchCapsule: FloatingSearchCapsule
    private lateinit var searchInput: EditText
    private lateinit var searchResultText: TextView
    private lateinit var listToggleChip: TextView
    private lateinit var resultsDrawer: LinearLayout
    private lateinit var resultsRecycler: RecyclerView
    private lateinit var resultsAdapter: OfficeResultsAdapter

    private var chromeVisible: Boolean = true
    private var topBarInsetPx: Int = 0
    private var bottomBarInsetPx: Int = 0

    private var source: OpenedSource? = null
    private var docId: Long = 0L
    private var slideCount: Int = 0
    private var currentSlide: Int = 0
    private var pagedMode: Boolean = false
    private var notesVisible: Boolean = false

    private var activeSearchGen: Long = 0L
    private var totalSearchHits: Int = 0
    private var currentHitIdx: Int = -1
    private var optCaseSensitive: Boolean = false
    private var optWholeWord: Boolean = false
    private var searchDebounceJob: Job? = null
    private var searchPollJob: Job? = null

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)
        FloatingMenuKit.installViewerBackHandler(this)

        buildUi()

        val src = UriOpener.openFromIntent(this, intent, EXTRA_PATH)
        if (src == null) {
            Toast.makeText(this, "No se pudo abrir la presentación", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        source = src
        floatingTopBar.setTitle(src.displayName)
        floatingTopBar.setSubtitle("Abriendo presentación…")

        openPptxAsync("")
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF0A0D12.toInt())
        }

        // 1. Edge-to-Edge Main Slide Viewport + Floating Scrubber
        slideView = ContinuousPdfView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onScrollChanged = { primarySlide, count, frac ->
                if (primarySlide != currentSlide) {
                    currentSlide = primarySlide
                    refreshCurrentSlideNotes()
                }
                floatingTopBar.setSubtitle("Diapositiva ${primarySlide + 1} / $count")
                pagedCounterText.text = "Diapositiva ${primarySlide + 1} de $count"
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
        root.addView(slideView)

        scrubberView = DocumentScrubberView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onScrubMove = { frac ->
                slideView.setFastScrubbing(true)
                val s = slideView.scrollToFraction(frac, deferRender = true)
                DocumentScrubberView.ScrubFeedback("Diapositiva ${s + 1} / $slideCount", s)
            }
            onScrubSettled = { frac, _ ->
                val s = slideView.scrollToFraction(frac, deferRender = false)
                currentSlide = s
                refreshCurrentSlideNotes()
                slideView.setFastScrubbing(false)
            }
        }
        root.addView(scrubberView)

        // 2. Floating Top Capsule Bar
        floatingTopBar = FloatingTopBar(this, onBack = { FloatingMenuKit.finishViewer(this) }).apply {
            addTrailingIcon(FloatingIcon.SHARE) {
                source?.let {
                    UriOpener.share(
                        this@PptxViewerActivity,
                        it,
                        "application/vnd.openxmlformats-officedocument.presentationml.presentation"
                    )
                }
            }
        }
        root.addView(floatingTopBar, FloatingMenuKit.topFloatingBarLayoutParams(this))

        // 3. Collapsible Floating Search Capsule
        searchCapsule = FloatingSearchCapsule(
            this,
            hint = "Buscar en diapositivas y notas…",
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

        // 4. Bottom Floating Stack (Results Sheet -> Notes Card -> Paged Nav Pill -> Main Dock)
        bottomStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        resultsDrawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            elevation = 12f * dp
            clipToOutline = true
            background = FloatingMenuKit.createCapsuleBackground(
                this@PptxViewerActivity,
                FloatingPalette.DOCK_ELEVATED,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 22f,
                strokeDp = 1f
            )
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                200.dpPx()
            ).apply { bottomMargin = 8.dpPx() }
        }
        resultsAdapter = OfficeResultsAdapter { hitIndex ->
            currentHitIdx = hitIndex
            focusSearchHit(hitIndex)
            resultsDrawer.setFloatingVisible(false, animate = true, fromTop = false)
            styleToggleChip(listToggleChip, "Lista", false)
        }
        resultsRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PptxViewerActivity)
            adapter = resultsAdapter
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        resultsDrawer.addView(resultsRecycler)
        bottomStack.addView(resultsDrawer)

        notesPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            elevation = 10f * dp
            clipToOutline = true
            background = FloatingMenuKit.createCapsuleBackground(
                this@PptxViewerActivity,
                FloatingPalette.DOCK_ELEVATED,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 20f,
                strokeDp = 1f
            )
            setPadding(16.dpPx(), 10.dpPx(), 16.dpPx(), 10.dpPx())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                140.dpPx()
            ).apply { bottomMargin = 8.dpPx() }
        }
        val notesHeader = TextView(this).apply {
            text = "Notas del orador"
            setTextColor(FloatingPalette.ACCENT)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, 4.dpPx())
        }
        notesBodyText = TextView(this).apply {
            text = "Esta diapositiva no contiene notas."
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            textSize = 13.5f
        }
        val notesScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(notesBodyText)
        }
        notesPanel.addView(notesHeader)
        notesPanel.addView(notesScroll)
        bottomStack.addView(notesPanel)

        pagedNavBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 8f * dp
            clipToOutline = true
            background = FloatingMenuKit.createCapsuleBackground(
                this@PptxViewerActivity,
                FloatingPalette.DOCK_BG,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 22f,
                strokeDp = 1f
            )
            setPadding(10.dpPx(), 4.dpPx(), 10.dpPx(), 4.dpPx())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                44.dpPx()
            ).apply { bottomMargin = 8.dpPx() }
        }
        pagedNavBar.addView(makeChip("◀ Anterior") {
            if (currentSlide > 0) jumpToSlide(currentSlide - 1)
        })
        pagedCounterText = TextView(this).apply {
            text = "Diapositiva 1"
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(12.dpPx(), 0, 12.dpPx(), 0)
        }
        pagedNavBar.addView(pagedCounterText)
        pagedNavBar.addView(makeChip("Siguiente ▶") {
            if (currentSlide + 1 < slideCount) jumpToSlide(currentSlide + 1)
        })
        bottomStack.addView(pagedNavBar)

        floatingDock = FloatingDock(this).apply {
            modeDockBtn = addAction(FloatingIcon.VIEW_MODE, "Páginas") { toggleViewMode() }
            notesDockBtn = addAction(FloatingIcon.NOTES, "Notas") { toggleNotesPanel() }
            addAction(FloatingIcon.THEME, "Tema") {
                val t = slideView.cycleReadingTheme()
                val label = when (t) {
                    ContinuousPdfView.ReadingTheme.LIGHT -> "Tema: Claro"
                    ContinuousPdfView.ReadingTheme.SEPIA -> "Tema: Sepia"
                    ContinuousPdfView.ReadingTheme.DARK_INVERT -> "Tema: Nocturno"
                }
                Toast.makeText(this@PptxViewerActivity, label, Toast.LENGTH_SHORT).show()
            }
            searchDockBtn = addAction(FloatingIcon.SEARCH, "Buscar") { toggleSearchBar() }
            addAction(FloatingIcon.JUMP, "Ir a diap.") { if (slideCount > 1) showJumpSlideDialog() }
        }
        bottomStack.addView(
            floatingDock,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        root.addView(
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

        setContentView(root)

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, imeBottom ->
            topBarInsetPx = top
            bottomBarInsetPx = bottom
            (floatingTopBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            floatingTopBar.requestLayout()

            (searchCapsule.layoutParams as FrameLayout.LayoutParams).topMargin = top + 66.dpPx()
            searchCapsule.requestLayout()

            (bottomStack.layoutParams as FrameLayout.LayoutParams).bottomMargin = imeBottom + 14.dpPx()
            bottomStack.requestLayout()

            updateSlideInsets()
        }
    }

    private fun updateSlideInsets() {
        val extraBottom = (if (pagedMode) 52.dpPx() else 0) + (if (notesVisible) 148.dpPx() else 0)
        slideView.setContentInsets(
            (topBarInsetPx + 64.dpPx()).toFloat(),
            (bottomBarInsetPx + 84.dpPx() + extraBottom).toFloat()
        )
        scrubberView.setPadding(0, topBarInsetPx + 64.dpPx(), 0, bottomBarInsetPx + 82.dpPx() + extraBottom)
    }

    private fun toggleChrome() {
        chromeVisible = !chromeVisible
        floatingTopBar.setFloatingVisible(chromeVisible, animate = true, fromTop = true)
        bottomStack.setFloatingVisible(chromeVisible, animate = true, fromTop = false)
        scrubberView.visibility = if (chromeVisible) View.VISIBLE else View.GONE
    }

    private fun showJumpSlideDialog() {
        FloatingMenuKit.showFloatingInput(
            context = this,
            title = "Ir a diapositiva",
            hint = "Diapositiva 1..$slideCount",
            inputType = InputType.TYPE_CLASS_NUMBER,
            positiveLabel = "Ir"
        ) { raw ->
            val p = raw.trim().toIntOrNull()
            if (p != null && p in 1..slideCount) {
                jumpToSlide(p - 1)
            }
        }
    }

    private fun openPptxAsync(password: String) {
        val src = source ?: return
        lifecycleScope.launch {
            val id = withContext(Dispatchers.IO) {
                when {
                    src.stagedToken > 0L -> VeloxNative.openPptxStaged(src.stagedToken)
                    src.path != null -> VeloxNative.openPptx(src.path, password)
                    else -> VeloxNative.openPptxFd(src.rawFd, password)
                }
            }
            if (isFinishing || isDestroyed) {
                if (id > 0L) VeloxNative.closeOfficeDoc(id)
                return@launch
            }
            if (id == VeloxNative.OFFICE_ERR_PASSWORD_REQUIRED) {
                promptPasswordDialog(isRetry = password.isNotEmpty())
                return@launch
            }
            if (id <= 0L) {
                Toast.makeText(
                    this@PptxViewerActivity,
                    "No se pudo abrir la presentación",
                    Toast.LENGTH_LONG
                ).show()
                finish()
                return@launch
            }
            if (password.isNotEmpty() || intent.getBooleanExtra(DocumentRouterActivity.EXTRA_WAS_ENCRYPTED, false)) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            }
            docId = id
            val geom = withContext(Dispatchers.IO) {
                VeloxNative.getOfficeGeometry(id) ?: FloatArray(0)
            }
            slideCount = (geom.size / 3).coerceAtLeast(1)
            val renderer = object : ContinuousPdfView.PageRenderer {
                override fun renderBasePage(pageIndex: Int, targetWidthPx: Int): Bitmap? {
                    val base = pageIndex * 3
                    val pw = geom.getOrElse(base) { 960f }.coerceAtLeast(1f)
                    val ph = geom.getOrElse(base + 1) { 540f }.coerceAtLeast(1f)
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
            slideView.bindDocument(slideCount, geom, renderer)
            scrubberView.setScrubEnabled(slideCount > 1)
            floatingTopBar.setSubtitle("Diapositiva 1 / $slideCount")
            pagedCounterText.text = "Diapositiva 1 de $slideCount"
            val docKey = source?.path ?: source?.displayName ?: ""
            if (docKey.isNotEmpty() && slideCount > 1) {
                val saved = com.velox.files.util.VeloxPrefs.loadReadingFraction(this@PptxViewerActivity, docKey)
                if (saved > 0.01f) {
                    slideView.post { slideView.scrollToFraction(saved, deferRender = false) }
                }
            }
            refreshCurrentSlideNotes()
        }
    }

    private fun promptPasswordDialog(isRetry: Boolean) {
        FloatingMenuKit.showFloatingInput(
            context = this,
            title = if (isRetry) "Contraseña incorrecta" else "Presentación protegida",
            subtitle = "Ingresa la contraseña para abrir ${source?.displayName ?: "el archivo"}",
            hint = "Contraseña de la presentación",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            positiveLabel = "Abrir",
            cancelable = false,
            onCancel = { finish() }
        ) { pw ->
            openPptxAsync(pw)
        }
    }

    private fun toggleViewMode() {
        pagedMode = !pagedMode
        modeDockBtn.setLabel(if (pagedMode) "Continuo" else "Páginas")
        modeDockBtn.setActive(pagedMode)
        pagedNavBar.setFloatingVisible(pagedMode, animate = true, fromTop = false)
        updateSlideInsets()
        if (pagedMode) {
            jumpToSlide(currentSlide)
        }
    }

    private fun jumpToSlide(index: Int) {
        val clamped = index.coerceIn(0, (slideCount - 1).coerceAtLeast(0))
        currentSlide = clamped
        slideView.jumpToPage(clamped)
        refreshCurrentSlideNotes()
    }

    private fun toggleNotesPanel() {
        notesVisible = !notesVisible
        notesDockBtn.setActive(notesVisible)
        notesPanel.setFloatingVisible(notesVisible, animate = true, fromTop = false)
        updateSlideInsets()
        refreshCurrentSlideNotes()
    }

    private fun refreshCurrentSlideNotes() {
        val id = docId
        if (id <= 0L) return
        val notes = VeloxNative.getOfficeSlideNotes(id, currentSlide)?.trim() ?: ""
        notesDockBtn.setLabel(if (notes.isNotEmpty()) "Notas •" else "Notas")
        notesBodyText.text = notes.ifEmpty { "Esta diapositiva no contiene notas del orador." }
    }

    // ========================================================================
    // Live Cancelable Search (Slides + Tables + Charts + Diagrams + Notes)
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
        slideView.invalidateHighlights()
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
            slideView.invalidateHighlights()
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
                    slideView.invalidateHighlights()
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
        val slideIdx = focus[0].toInt()
        currentSlide = slideIdx
        slideView.invalidateHighlights()
        if (focus[3] > focus[1] && focus[4] > focus[2]) {
            slideView.scrollToHighlight(slideIdx, focus[1], focus[2], focus[3], focus[4])
        } else {
            // Hit is in Speaker Notes: jump to slide and reveal Notes panel automatically!
            slideView.jumpToPage(slideIdx)
            if (!notesVisible) {
                notesVisible = true
                notesDockBtn.setActive(true)
                notesPanel.setFloatingVisible(true, animate = true, fromTop = false)
                updateSlideInsets()
            }
        }
        refreshCurrentSlideNotes()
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

    private fun makeChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(FloatingPalette.TEXT_PRIMARY)
        textSize = 11.5f
        typeface = Typeface.DEFAULT_BOLD
        background = FloatingMenuKit.createCapsuleBackground(
            this@PptxViewerActivity,
            FloatingPalette.CHIP_BG,
            FloatingPalette.DOCK_BORDER,
            radiusDp = 14f,
            strokeDp = 1f
        )
        setPadding(10.dpPx(), 5.dpPx(), 10.dpPx(), 5.dpPx())
        setOnClickListener { onClick() }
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

    override fun onDestroy() {
        super.onDestroy()
        searchDebounceJob?.cancel()
        searchPollJob?.cancel()
        slideView.release()
        if (docId > 0L) {
            VeloxNative.closeOfficeDoc(docId)
            docId = 0L
        }
        source?.close(releaseStaged = !isChangingConfigurations)
        source = null
    }
}
