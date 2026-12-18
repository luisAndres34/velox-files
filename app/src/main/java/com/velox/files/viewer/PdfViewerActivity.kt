package com.velox.files.viewer

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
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
 * Full-featured Continuous-Scroll Vector PDF Viewer:
 * - Zero-Copy `content://` FD `mmap` + Persistent `hayro::RenderCache` + Password decryption (RC4/AES).
 * - True continuous 2D scrolling across variable-size pages (`ContinuousPdfView`) with multi-page LRU
 *   and 1:1 display-pixel HD vector overlays across page boundaries.
 * - Ergonomic `DocumentScrubberView` with live `Página X / N` bubble, quick thumbnail preview, and haptics.
 * - Live cancelable full-document PDF search (including invisible OCR layers, ligatures, hyphenation,
 *   and accent-insensitivity) with exact geometric highlight boxes, focal zoom centering, and a
 *   collapsible match results list with context snippets!
 */
class PdfViewerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "extra_path"
    }

    private lateinit var pdfView: ContinuousPdfView
    private lateinit var scrubberView: DocumentScrubberView
    private lateinit var floatingTopBar: FloatingTopBar
    private lateinit var floatingDock: FloatingDock
    private lateinit var searchDockBtn: FloatingDockButton
    private lateinit var searchCapsule: FloatingSearchCapsule
    private lateinit var searchInput: EditText
    private lateinit var searchResultText: TextView
    private lateinit var listToggleChip: TextView
    private lateinit var resultsDrawer: LinearLayout
    private lateinit var resultsRecycler: RecyclerView
    private lateinit var resultsAdapter: PdfResultsAdapter
    private lateinit var selectionActionPill: LinearLayout

    // Interactive PDF text selection & outlines state
    private var selPageIdx: Int = -1
    private var selStartChar: Int = 0
    private var selEndChar: Int = 0
    private var cachedOutlines: List<Triple<Int, Int, String>>? = null

    private var chromeVisible: Boolean = true
    private var navBottomInsetPx: Int = 0

    private var source: OpenedSource? = null
    private var rustPdfId: Long = 0L
    private var nativeRenderer: PdfRenderer? = null
    private var useRustHayro: Boolean = true
    private var pageCount: Int = 0
    private var currentPage: Int = 0

    // Live PDF search state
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
        source = UriOpener.openFromIntent(this, intent, EXTRA_PATH)
        if (source == null) {
            Toast.makeText(this, "No se pudo abrir el documento PDF", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        buildUi()
        openDocument(password = "")
    }

    private fun printCurrentPdf() {
        val src = source ?: return
        val jobName = src.displayName.ifEmpty { "Velox_PDF" }
        val pm = getSystemService(android.content.Context.PRINT_SERVICE) as? android.print.PrintManager
        if (pm == null) {
            Toast.makeText(this, "Servicio de impresión no disponible", Toast.LENGTH_SHORT).show()
            return
        }
        val adapter = object : android.print.PrintDocumentAdapter() {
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
                val info = android.print.PrintDocumentInfo.Builder(jobName)
                    .setContentType(android.print.PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                    .setPageCount(if (pageCount > 0) pageCount else android.print.PrintDocumentInfo.PAGE_COUNT_UNKNOWN)
                    .build()
                callback.onLayoutFinished(info, true)
            }

            override fun onWrite(
                pages: Array<out android.print.PageRange>,
                destination: android.os.ParcelFileDescriptor,
                cancellationSignal: android.os.CancellationSignal?,
                callback: WriteResultCallback
            ) {
                try {
                    val inpStream = when {
                        src.path != null -> java.io.FileInputStream(src.path)
                        src.uri != null -> contentResolver.openInputStream(src.uri)
                        else -> null
                    }
                    if (inpStream == null) {
                        callback.onWriteFailed("No se pudo leer el archivo PDF")
                        return
                    }
                    inpStream.use { inp ->
                        java.io.FileOutputStream(destination.fileDescriptor).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (cancellationSignal?.isCanceled == true) {
                                    callback.onWriteCancelled()
                                    return
                                }
                                val n = inp.read(buf)
                                if (n < 0) break
                                if (n > 0) out.write(buf, 0, n)
                            }
                            out.flush()
                        }
                    }
                    callback.onWriteFinished(arrayOf(android.print.PageRange.ALL_PAGES))
                } catch (e: Throwable) {
                    callback.onWriteFailed(e.message ?: "Error al imprimir PDF")
                }
            }
        }
        pm.print(jobName, adapter, android.print.PrintAttributes.Builder().build())
    }

    override fun onDestroy() {
        searchDebounceJob?.cancel()
        searchPollJob?.cancel()
        pdfView.release()
        if (rustPdfId != 0L) {
            VeloxNative.closePdfDocument(rustPdfId)
            rustPdfId = 0L
        }
        runCatching { nativeRenderer?.close() }
        source?.close(releaseStaged = !isChangingConfigurations)
        super.onDestroy()
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(FloatingPalette.BG)
        }

        // 1. Edge-to-Edge Continuous 2D PDF Viewport + Scrubber
        pdfView = ContinuousPdfView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onScrollChanged = { page, total, frac ->
                currentPage = page
                if (total > 0) {
                    floatingTopBar.setSubtitle("Página ${page + 1} de $total")
                    scrubberView.updateFromDocumentScroll(frac)
                }
            }
            onSingleTap = {
                if (searchCapsule.visibility != View.VISIBLE && resultsDrawer.visibility != View.VISIBLE) {
                    toggleChrome()
                }
            }
            onLongPressPagePoint = { p, ptX, ptY -> handlePdfLongPress(p, ptX, ptY) }
            onDragSelectionHandle = { p, isEnd, ptX, ptY -> handlePdfDragHandle(p, isEnd, ptX, ptY) }
            onSelectionCleared = { hideSelectionPill() }
        }
        root.addView(pdfView)

        scrubberView = DocumentScrubberView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onScrubMove = { frac ->
                val p = pdfView.scrollToFraction(frac, deferRender = true)
                currentPage = p
                floatingTopBar.setSubtitle("Página ${p + 1} de $pageCount")
                DocumentScrubberView.ScrubFeedback("Página ${p + 1} / $pageCount", p)
            }
            onScrubSettled = { frac, _ ->
                val p = pdfView.scrollToFraction(frac, deferRender = false)
                currentPage = p
            }
        }
        root.addView(scrubberView)

        // 2. Floating Top Capsule Bar
        floatingTopBar = FloatingTopBar(
            this,
            title = source?.displayName ?: "PDF",
            subtitle = "Abriendo documento…",
            onBack = { FloatingMenuKit.finishViewer(this) }
        ).apply {
            setOnClickListener { if (pageCount > 1) showJumpPageDialog() }
            addTrailingIcon(FloatingIcon.PRINT) { printCurrentPdf() }
            addTrailingIcon(FloatingIcon.SHARE) { showExportPagePngMenu() }
            addTrailingIcon(FloatingIcon.LIST) { showOutlinesDialog() }
        }
        root.addView(floatingTopBar, FloatingMenuKit.topFloatingBarLayoutParams(this))

        // 3. Collapsible Floating Search Capsule
        searchCapsule = FloatingSearchCapsule(
            this,
            hint = "Buscar en el PDF…",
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
            listToggleChip = addChip("Lista de resultados", activeInitially = false) { _ ->
                toggleResultsDrawer()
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

        // 4. Floating Search Results Card (stacked above Bottom Dock)
        resultsDrawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            elevation = 12f * dp
            clipToOutline = true
            background = FloatingMenuKit.createCapsuleBackground(
                this@PdfViewerActivity,
                FloatingPalette.DOCK_ELEVATED,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 22f,
                strokeDp = 1f
            )
            visibility = View.GONE
        }
        val drawerHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16.dpPx(), 10.dpPx(), 12.dpPx(), 8.dpPx())
        }
        drawerHeader.addView(TextView(this).apply {
            text = "Coincidencias en el documento"
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        drawerHeader.addView(makeChip("Ocultar") {
            resultsDrawer.setFloatingVisible(false, animate = true, fromTop = false)
            updateOptionChips()
        })
        resultsDrawer.addView(drawerHeader)

        resultsAdapter = PdfResultsAdapter { hitIndex ->
            currentHitIdx = hitIndex
            jumpToHitIndex(hitIndex)
            resultsDrawer.setFloatingVisible(false, animate = true, fromTop = false)
            updateOptionChips()
        }
        resultsRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PdfViewerActivity)
            adapter = resultsAdapter
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        resultsDrawer.addView(resultsRecycler)
        root.addView(
            resultsDrawer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.36f).toInt(),
                Gravity.BOTTOM
            ).apply {
                marginStart = 12.dpPx()
                marginEnd = 12.dpPx()
                bottomMargin = 82.dpPx()
            }
        )

        // 4b. Floating Text Selection Action Pill (Copy / Copy Page / Search / Clear)
        selectionActionPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 12f * dp
            visibility = View.GONE
            background = FloatingMenuKit.createCapsuleBackground(
                this@PdfViewerActivity,
                FloatingPalette.DOCK_ELEVATED,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 22f,
                strokeDp = 1f
            )
            setPadding(10.dpPx(), 7.dpPx(), 10.dpPx(), 7.dpPx())
        }
        fun addSelPillBtn(label: String, accent: Boolean = false, onClick: () -> Unit) {
            selectionActionPill.addView(TextView(this).apply {
                text = label
                setTextColor(if (accent) FloatingPalette.ON_ACCENT else FloatingPalette.TEXT_PRIMARY)
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(12.dpPx(), 6.dpPx(), 12.dpPx(), 6.dpPx())
                background = FloatingMenuKit.createInteractivePillDrawable(
                    this@PdfViewerActivity,
                    if (accent) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
                    android.graphics.Color.TRANSPARENT,
                    radiusDp = 14f,
                    strokeDp = 0f
                )
                setOnClickListener { onClick() }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 6.dpPx() })
        }
        addSelPillBtn("Copiar", accent = true) { copyCurrentSelection() }
        addSelPillBtn("Copiar pág.") { copyCurrentPageText() }
        addSelPillBtn("Buscar") { searchCurrentSelection() }
        addSelPillBtn("✕") { clearPdfSelection() }
        root.addView(
            selectionActionPill,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = 86.dpPx()
            }
        )

        // 5. Floating Bottom Tool Dock
        floatingDock = FloatingDock(this).apply {
            searchDockBtn = addAction(FloatingIcon.SEARCH, "Buscar") { toggleSearchBar() }
            addAction(FloatingIcon.JUMP, "Ir a pág.") { if (pageCount > 1) showJumpPageDialog() }
            addAction(FloatingIcon.THEME, "Tema") {
                val t = pdfView.cycleReadingTheme()
                val label = when (t) {
                    ContinuousPdfView.ReadingTheme.LIGHT -> "Lectura: Claro"
                    ContinuousPdfView.ReadingTheme.SEPIA -> "Lectura: Sepia"
                    ContinuousPdfView.ReadingTheme.DARK_INVERT -> "Lectura: Nocturno"
                }
                Toast.makeText(this@PdfViewerActivity, label, Toast.LENGTH_SHORT).show()
            }
            addAction(FloatingIcon.ZOOM_FIT, "Ajustar") { pdfView.resetZoom() }
            addAction(FloatingIcon.SHARE, "Compartir") {
                source?.let { UriOpener.share(this@PdfViewerActivity, it, "application/pdf") }
            }
        }
        root.addView(
            floatingDock,
            FloatingMenuKit.bottomFloatingDockLayoutParams(this, bottomMarginDp = 14)
        )

        setContentView(root)
        updateOptionChips()

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, imeBottom ->
            navBottomInsetPx = bottom
            (floatingTopBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            floatingTopBar.requestLayout()

            (searchCapsule.layoutParams as FrameLayout.LayoutParams).topMargin = top + 66.dpPx()
            searchCapsule.requestLayout()

            (floatingDock.layoutParams as FrameLayout.LayoutParams).bottomMargin = imeBottom + 14.dpPx()
            floatingDock.requestLayout()

            (resultsDrawer.layoutParams as FrameLayout.LayoutParams).bottomMargin = imeBottom + 80.dpPx()
            resultsDrawer.requestLayout()

            (selectionActionPill.layoutParams as FrameLayout.LayoutParams).bottomMargin = imeBottom + 82.dpPx()
            selectionActionPill.requestLayout()

            pdfView.setContentInsets((top + 64.dpPx()).toFloat(), (bottom + 84.dpPx()).toFloat())
            scrubberView.setPadding(0, top + 64.dpPx(), 0, bottom + 82.dpPx())
        }
    }

    private fun toggleChrome() {
        chromeVisible = !chromeVisible
        floatingTopBar.setFloatingVisible(chromeVisible, animate = true, fromTop = true)
        floatingDock.setFloatingVisible(chromeVisible, animate = true, fromTop = false)
        scrubberView.visibility = if (chromeVisible) View.VISIBLE else View.GONE
    }

    private fun makeChip(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(10.dpPx(), 5.dpPx(), 10.dpPx(), 5.dpPx())
            background = FloatingMenuKit.createCapsuleBackground(
                this@PdfViewerActivity,
                FloatingPalette.CHIP_BG,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 14f,
                strokeDp = 1f
            )
            setOnClickListener { onClick() }
        }
    }

    private fun styleToggle(view: TextView, active: Boolean) {
        view.setTextColor(if (active) FloatingPalette.ACCENT else FloatingPalette.TEXT_SECONDARY)
        view.background = FloatingMenuKit.createCapsuleBackground(
            this,
            if (active) FloatingPalette.DOCK_ACTIVE_BG else FloatingPalette.CHIP_BG,
            if (active) FloatingPalette.ACCENT else FloatingPalette.DOCK_BORDER,
            radiusDp = 14f,
            strokeDp = 1f
        )
    }

    private fun updateOptionChips() {
        styleToggle(listToggleChip, resultsDrawer.visibility == View.VISIBLE)
    }

    private fun openDocument(password: String) {
        val src = source ?: return
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                val id = when {
                    src.stagedToken > 0L -> VeloxNative.openPdfStaged(src.stagedToken, password)
                    src.path != null -> VeloxNative.openPdfDocument(src.path, password)
                    src.rawFd >= 0 -> VeloxNative.openPdfDocumentFd(src.rawFd, password)
                    else -> 0L
                }
                if (id == VeloxNative.PDF_ERR_PASSWORD_REQUIRED) {
                    return@withContext OpenResult.PasswordRequired
                }
                if (id > 0L) {
                    val count = VeloxNative.getPdfPageCount(id)
                    val geom = VeloxNative.getPdfGeometry(id)
                    if (count > 0 && geom != null) {
                        rustPdfId = id
                        useRustHayro = true
                        return@withContext OpenResult.Ready(count, geom)
                    }
                    VeloxNative.closePdfDocument(id)
                }

                // Fallback to Android native PdfRenderer if exotic/unsupported format
                useRustHayro = false
                openNativeRendererWithGeometry(src)
            }

            when (outcome) {
                is OpenResult.PasswordRequired -> promptForPdfPassword(retry = password.isNotEmpty())
                is OpenResult.Failed -> {
                    Toast.makeText(this@PdfViewerActivity, "No se pudo abrir el PDF", Toast.LENGTH_SHORT).show()
                    finish()
                }
                is OpenResult.Ready -> {
                    if (password.isNotEmpty()) {
                        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    }
                    pageCount = outcome.pageCount
                    floatingTopBar.setSubtitle("Página 1 de $pageCount")
                    scrubberView.setScrubEnabled(pageCount > 1)
                    pdfView.bindDocument(pageCount, outcome.flatGeometry, buildPageRenderer(outcome.flatGeometry))
                    val docKey = source?.path ?: source?.displayName ?: ""
                    if (docKey.isNotEmpty() && pageCount > 1) {
                        val saved = com.velox.files.util.VeloxPrefs.loadReadingFraction(this@PdfViewerActivity, docKey)
                        if (saved > 0.01f) {
                            pdfView.post { pdfView.scrollToFraction(saved, deferRender = false) }
                        }
                    }
                }
            }
        }
    }

    private fun promptForPdfPassword(retry: Boolean) {
        FloatingMenuKit.showFloatingInput(
            context = this,
            title = if (retry) "Contraseña incorrecta" else "Documento protegido",
            subtitle = "Ingresa la contraseña para desbloquear este PDF:",
            hint = "Contraseña del PDF",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            positiveLabel = "Abrir",
            cancelable = false,
            onCancel = { finish() }
        ) { pw ->
            openDocument(pw)
        }
    }

    private fun openNativeRendererWithGeometry(src: OpenedSource): OpenResult {
        var rendererPfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        return try {
            rendererPfd = when {
                src.pfd != null -> src.pfd.dup()
                src.stagedToken > 0L -> {
                    val p = VeloxNative.getStagedBackingPath(src.stagedToken) ?: return OpenResult.Failed
                    ParcelFileDescriptor.open(java.io.File(p), ParcelFileDescriptor.MODE_READ_ONLY)
                }
                else -> return OpenResult.Failed
            }
            renderer = PdfRenderer(rendererPfd)
            val count = renderer.pageCount
            if (count <= 0) {
                runCatching { renderer.close() }
                return OpenResult.Failed
            }
            val geom = FloatArray(count * 3)
            var curY = 0f
            for (i in 0 until count) {
                renderer.openPage(i).use { p ->
                    val pw = p.width.toFloat().coerceAtLeast(1f)
                    val ph = p.height.toFloat().coerceAtLeast(1f)
                    geom[i * 3] = pw
                    geom[i * 3 + 1] = ph
                    geom[i * 3 + 2] = curY
                    curY += ph + if (i + 1 < count) 12f else 0f
                }
            }
            nativeRenderer = renderer
            OpenResult.Ready(count, geom)
        } catch (_: Exception) {
            if (renderer != null) {
                runCatching { renderer.close() }
            } else {
                runCatching { rendererPfd?.close() }
            }
            OpenResult.Failed
        }
    }

    private fun buildPageRenderer(flatGeometry: FloatArray): ContinuousPdfView.PageRenderer {
        return object : ContinuousPdfView.PageRenderer {
            override fun renderBasePage(pageIndex: Int, targetWidthPx: Int): Bitmap? =
                renderBasePage(pageIndex, targetWidthPx, highPriority = true, expectedGen = 0L)

            override fun renderBasePage(pageIndex: Int, targetWidthPx: Int, highPriority: Boolean): Bitmap? =
                renderBasePage(pageIndex, targetWidthPx, highPriority, expectedGen = 0L)

            override fun renderBasePage(
                pageIndex: Int,
                targetWidthPx: Int,
                highPriority: Boolean,
                expectedGen: Long
            ): Bitmap? {
                if (useRustHayro && rustPdfId != 0L) {
                    val base = pageIndex * 3
                    val pw = flatGeometry.getOrElse(base) { 612f }.coerceAtLeast(1f)
                    val ph = flatGeometry.getOrElse(base + 1) { 792f }.coerceAtLeast(1f)
                    val w = targetWidthPx.coerceIn(64, 2560)
                    val scale = (w.toFloat() / pw).coerceIn(0.1f, 8.0f)
                    val h = kotlin.math.round(ph * scale).toInt().coerceIn(64, 4096)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    if (VeloxNative.renderPdfFullPageIntoBitmap(rustPdfId, pageIndex, w, highPriority, expectedGen, bmp)) {
                        return bmp
                    }
                    bmp.recycle()
                    return null
                }
                val nr = nativeRenderer ?: return null
                return synchronized(nr) {
                    nr.openPage(pageIndex).use { page ->
                        val w = targetWidthPx.coerceIn(64, 2560)
                        val h = ((page.height.toFloat() / page.width.coerceAtLeast(1)) * w)
                            .toInt().coerceIn(64, 4096)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(0xFFFFFFFF.toInt())
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp
                    }
                }
            }

            override fun renderPageRegion(
                pageIndex: Int,
                scalePxPerPt: Float,
                viewportX: Float,
                viewportY: Float,
                viewportW: Int,
                viewportH: Int
            ): Bitmap? = renderPageRegion(pageIndex, scalePxPerPt, viewportX, viewportY, viewportW, viewportH, 0L)

            override fun renderPageRegion(
                pageIndex: Int,
                scalePxPerPt: Float,
                viewportX: Float,
                viewportY: Float,
                viewportW: Int,
                viewportH: Int,
                expectedGen: Long
            ): Bitmap? {
                if (useRustHayro && rustPdfId != 0L) {
                    val w = viewportW.coerceIn(16, 4096)
                    val h = viewportH.coerceIn(16, 4096)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    if (VeloxNative.renderPdfRegionIntoBitmap(
                            rustPdfId, pageIndex, scalePxPerPt, viewportX, viewportY, w, h, true, expectedGen, bmp
                        )
                    ) {
                        return bmp
                    }
                    bmp.recycle()
                    return null
                }
                val nr = nativeRenderer ?: return null
                return synchronized(nr) {
                    nr.openPage(pageIndex).use { page ->
                        val w = viewportW.coerceIn(16, 4096)
                        val h = viewportH.coerceIn(16, 4096)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(0xFFFFFFFF.toInt())
                        val m = Matrix().apply {
                            setScale(scalePxPerPt, scalePxPerPt)
                            postTranslate(-viewportX, -viewportY)
                        }
                        page.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp
                    }
                }
            }

            override fun getPageHighlights(pageIndex: Int): FloatArray? {
                if (!useRustHayro || rustPdfId == 0L || activeSearchGen == 0L) return null
                return VeloxNative.getPdfPageHighlights(rustPdfId, activeSearchGen, pageIndex, currentHitIdx)
            }

            override fun hasActiveSearch(): Boolean =
                useRustHayro && rustPdfId != 0L && activeSearchGen != 0L

            override fun bumpRenderGen(): Long =
                if (useRustHayro && rustPdfId != 0L) VeloxNative.bumpPdfRenderGen(rustPdfId) else 0L
        }
    }

    private fun toggleSearchBar() {
        if (!useRustHayro || rustPdfId == 0L) {
            Toast.makeText(this, "Búsqueda no disponible para este PDF", Toast.LENGTH_SHORT).show()
            return
        }
        if (searchCapsule.visibility == View.VISIBLE) {
            closeSearch()
        } else {
            if (!chromeVisible) toggleChrome()
            searchDockBtn.setActive(true)
            searchCapsule.setFloatingVisible(true, animate = true, fromTop = true)
            searchInput.requestFocus()
        }
    }

    private fun closeSearch() {
        searchDebounceJob?.cancel()
        searchPollJob?.cancel()
        if (rustPdfId != 0L) VeloxNative.cancelPdfSearch(rustPdfId)
        activeSearchGen = 0L
        totalSearchHits = 0
        currentHitIdx = -1
        searchResultText.text = ""
        searchInput.setText("")
        searchDockBtn.setActive(false)
        searchCapsule.setFloatingVisible(false, animate = true, fromTop = true)
        resultsDrawer.setFloatingVisible(false, animate = true, fromTop = false)
        resultsAdapter.submit(emptyList())
        pdfView.invalidateHighlights()
        updateOptionChips()
    }

    private fun toggleResultsDrawer() {
        if (totalSearchHits <= 0) return
        val show = resultsDrawer.visibility != View.VISIBLE
        resultsDrawer.setFloatingVisible(show, animate = true, fromTop = false)
        if (show) {
            refreshResultsDrawerItems()
        }
        updateOptionChips()
    }

    private fun scheduleLiveSearch(immediate: Boolean = false) {
        searchDebounceJob?.cancel()
        searchPollJob?.cancel()
        val query = searchInput.text?.toString()?.trim().orEmpty()
        if (rustPdfId == 0L || query.isEmpty()) {
            if (rustPdfId != 0L) VeloxNative.cancelPdfSearch(rustPdfId)
            activeSearchGen = 0L
            totalSearchHits = 0
            currentHitIdx = -1
            searchResultText.text = ""
            resultsAdapter.submit(emptyList())
            resultsDrawer.visibility = View.GONE
            pdfView.invalidateHighlights()
            updateOptionChips()
            return
        }

        searchDebounceJob = lifecycleScope.launch {
            if (!immediate) delay(110L)
            val gen = VeloxNative.startPdfSearch(
                rustPdfId,
                query,
                pdfView.getCurrentPage(),
                optCaseSensitive,
                optWholeWord,
                !optCaseSensitive // Accent-insensitive by default unless case-sensitive enabled
            )
            activeSearchGen = gen
            totalSearchHits = 0
            currentHitIdx = -1
            searchResultText.text = "…"
            pollPdfSearchLive(gen)
        }
    }

    private fun pollPdfSearchLive(gen: Long) {
        searchPollJob?.cancel()
        searchPollJob = lifecycleScope.launch {
            var jumpedFirst = false
            var lastCount = -1
            while (isActive && activeSearchGen == gen && rustPdfId != 0L) {
                val st = VeloxNative.getPdfSearchStatus(rustPdfId, gen) ?: break
                val count = st[0].toInt()
                val complete = st[3] == 1L
                totalSearchHits = count

                if (count > 0 && !jumpedFirst) {
                    jumpedFirst = true
                    currentHitIdx = 0
                    jumpToHitIndex(0)
                } else if (count != lastCount) {
                    pdfView.invalidateHighlights()
                }
                lastCount = count
                updateSearchCounter(complete)

                if (resultsDrawer.visibility == View.VISIBLE) {
                    refreshResultsDrawerItems()
                }

                if (complete) {
                    if (count == 0) {
                        searchResultText.text = "0"
                        pdfView.invalidateHighlights()
                    }
                    break
                }
                delay(80L)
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
        if (rustPdfId == 0L || activeSearchGen == 0L) return
        val focus = VeloxNative.getPdfSearchHitFocus(rustPdfId, activeSearchGen, index) ?: return
        if (focus.size < 5) return
        val pageIdx = focus[0].toInt()
        pdfView.scrollToHighlight(pageIdx, focus[1], focus[2], focus[3], focus[4])
        val st = VeloxNative.getPdfSearchStatus(rustPdfId, activeSearchGen)
        updateSearchCounter(st?.getOrNull(3) == 1L)
    }

    private fun refreshResultsDrawerItems() {
        if (rustPdfId == 0L || activeSearchGen == 0L || totalSearchHits <= 0) {
            resultsAdapter.submit(emptyList())
            return
        }
        val raw = VeloxNative.getPdfSearchHitSnippets(rustPdfId, activeSearchGen, 0, totalSearchHits.coerceAtMost(400))
            ?: emptyArray()
        val parsed = raw.mapIndexedNotNull { idx, entry ->
            val sep = entry.indexOf('|')
            if (sep <= 0) return@mapIndexedNotNull null
            val p = entry.substring(0, sep).toIntOrNull() ?: 0
            val snip = entry.substring(sep + 1)
            PdfResultItem(idx, p, snip)
        }
        resultsAdapter.submit(parsed)
    }

    override fun onPause() {
        super.onPause()
        val docKey = source?.path ?: source?.displayName ?: ""
        if (docKey.isNotEmpty() && pageCount > 1) {
            val frac = pdfView.getCurrentPage().toFloat() / (pageCount - 1).toFloat()
            com.velox.files.util.VeloxPrefs.saveReadingFraction(this, docKey, frac)
        }
    }

    private fun handlePdfLongPress(pageIndex: Int, ptX: Float, ptY: Float) {
        if (rustPdfId == 0L) {
            Toast.makeText(this, "Selección de texto disponible con motor Rust", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val pair = withContext(Dispatchers.IO) {
                val range = VeloxNative.hitTestPdfWord(rustPdfId, pageIndex, ptX, ptY) ?: return@withContext null
                if (range.size < 2) return@withContext null
                val rects = VeloxNative.getPdfSelectionRects(rustPdfId, pageIndex, range[0], range[1])
                    ?: return@withContext null
                Triple(range[0], range[1], rects)
            }
            if (pair == null || pair.third.size < 4) {
                Toast.makeText(this@PdfViewerActivity, "No se detectó texto en ese punto", Toast.LENGTH_SHORT).show()
                return@launch
            }
            selPageIdx = pageIndex
            selStartChar = pair.first
            selEndChar = pair.second
            pdfView.setSelection(pageIndex, pair.third)
            selectionActionPill.visibility = View.VISIBLE
        }
    }

    private fun handlePdfDragHandle(pageIndex: Int, isEndHandle: Boolean, ptX: Float, ptY: Float) {
        if (rustPdfId == 0L || pageIndex != selPageIdx) return
        val hit = VeloxNative.hitTestPdfChar(rustPdfId, pageIndex, ptX, ptY)
        if (hit < 0) return
        if (isEndHandle) {
            selEndChar = (hit + 1).coerceAtLeast(selStartChar + 1)
        } else {
            selStartChar = hit.coerceAtMost(selEndChar - 1).coerceAtLeast(0)
        }
        val rects = VeloxNative.getPdfSelectionRects(rustPdfId, pageIndex, selStartChar, selEndChar)
        if (rects != null && rects.size >= 4) {
            pdfView.setSelection(pageIndex, rects)
        }
    }

    private fun hideSelectionPill() {
        selPageIdx = -1
        selectionActionPill.visibility = View.GONE
    }

    private fun clearPdfSelection() {
        pdfView.clearSelection(notify = false)
        hideSelectionPill()
    }

    private fun copyCurrentSelection() {
        if (rustPdfId == 0L || selPageIdx < 0) return
        val text = VeloxNative.getPdfSelectionText(rustPdfId, selPageIdx, selStartChar, selEndChar).orEmpty()
        if (text.isNotEmpty()) {
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("PDF", text))
            Toast.makeText(this, "Texto copiado (${text.length} car.)", Toast.LENGTH_SHORT).show()
        }
        clearPdfSelection()
    }

    private fun copyCurrentPageText() {
        if (rustPdfId == 0L) return
        val page = if (selPageIdx >= 0) selPageIdx else pdfView.getCurrentPage()
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) { VeloxNative.getPdfPageText(rustPdfId, page).orEmpty() }
            if (text.isNotEmpty()) {
                val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("PDF Página ${page + 1}", text))
                Toast.makeText(this@PdfViewerActivity, "Texto de página ${page + 1} copiado", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@PdfViewerActivity, "La página no contiene texto extraíble", Toast.LENGTH_SHORT).show()
            }
            clearPdfSelection()
        }
    }

    private fun searchCurrentSelection() {
        if (rustPdfId == 0L || selPageIdx < 0) return
        val text = VeloxNative.getPdfSelectionText(rustPdfId, selPageIdx, selStartChar, selEndChar)?.trim().orEmpty()
        clearPdfSelection()
        if (text.isNotEmpty()) {
            if (searchCapsule.visibility != View.VISIBLE) toggleSearchBar()
            searchInput.setText(text)
            searchInput.setSelection(text.length)
            scheduleLiveSearch(immediate = true)
        }
    }

    private fun showOutlinesDialog() {
        if (rustPdfId == 0L) {
            showJumpPageDialog()
            return
        }
        lifecycleScope.launch {
            val outlines = cachedOutlines ?: withContext(Dispatchers.IO) {
                val raw = VeloxNative.getPdfOutlines(rustPdfId) ?: emptyArray()
                raw.mapNotNull { line ->
                    val parts = line.split('|', limit = 3)
                    if (parts.size < 3) return@mapNotNull null
                    val lvl = parts[0].toIntOrNull() ?: 0
                    val page = parts[1].toIntOrNull() ?: -1
                    Triple(lvl, page, parts[2])
                }
            }.also { cachedOutlines = it }

            FloatingMenuKit.showFloatingCustom(
                context = this@PdfViewerActivity,
                title = "Índice del documento",
                subtitle = if (outlines.isEmpty()) "Este PDF no incluye marcadores integrados" else "${outlines.size} secciones",
                positiveLabel = "Copiar texto pág. ${currentPage + 1}",
                negativeLabel = "Cerrar",
                onPositive = { dlg ->
                    dlg.dismiss()
                    copyCurrentPageText()
                }
            ) { body, dlg ->
                if (outlines.isEmpty()) {
                    body.addView(TextView(this@PdfViewerActivity).apply {
                        text = "Tip: mantén pulsado sobre cualquier palabra del PDF para seleccionar y copiar texto."
                        setTextColor(FloatingPalette.TEXT_SECONDARY)
                        textSize = 13.5f
                    })
                    return@showFloatingCustom
                }
                for ((lvl, pageIdx, title) in outlines) {
                    val row = LinearLayout(this@PdfViewerActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        val indent = (lvl.coerceAtMost(5) * 14).dpPx()
                        setPadding(12.dpPx() + indent, 10.dpPx(), 12.dpPx(), 10.dpPx())
                        background = FloatingMenuKit.createInteractivePillDrawable(
                            this@PdfViewerActivity,
                            FloatingPalette.CHIP_BG,
                            android.graphics.Color.TRANSPARENT,
                            radiusDp = 12f,
                            strokeDp = 0f
                        )
                        isEnabled = pageIdx in 0 until pageCount
                        alpha = if (isEnabled) 1f else 0.5f
                        setOnClickListener {
                            if (pageIdx in 0 until pageCount) {
                                dlg.dismiss()
                                pdfView.jumpToPage(pageIdx)
                            }
                        }
                    }
                    row.addView(TextView(this@PdfViewerActivity).apply {
                        text = title
                        setTextColor(FloatingPalette.TEXT_PRIMARY)
                        textSize = if (lvl == 0) 14f else 13f
                        typeface = if (lvl == 0) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = 8.dpPx()
                        }
                    })
                    if (pageIdx >= 0) {
                        row.addView(TextView(this@PdfViewerActivity).apply {
                            text = "p. ${pageIdx + 1}"
                            setTextColor(FloatingPalette.ACCENT)
                            textSize = 12f
                            typeface = Typeface.DEFAULT_BOLD
                        })
                    }
                    body.addView(row, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 5.dpPx() })
                }
            }
        }
    }

    private fun showExportPagePngMenu() {
        val pNum = currentPage + 1
        FloatingMenuKit.showFloatingActionMenu(
            context = this,
            title = "Página $pNum como imagen PNG",
            items = listOf(
                FloatingMenuKit.FloatingActionItem("Exportar página $pNum a Imágenes (PNG)", FloatingIcon.PASTE),
                FloatingMenuKit.FloatingActionItem("Compartir página $pNum como PNG", FloatingIcon.SHARE)
            )
        ) { which ->
            exportCurrentPageAsPng(shareAfter = which == 1)
        }
    }

    private fun exportCurrentPageAsPng(shareAfter: Boolean) {
        if (pageCount <= 0) return
        val pageIdx = currentPage.coerceIn(0, pageCount - 1)
        val docName = (source?.displayName ?: "documento").substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]"), "_")
        Toast.makeText(this, "Renderizando página ${pageIdx + 1} en alta resolución…", Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            val outFile = withContext(Dispatchers.IO) {
                runCatching {
                    val targetW = 2000
                    val bmp: Bitmap = if (useRustHayro && rustPdfId != 0L) {
                        val sz = VeloxNative.getPdfPageSize(rustPdfId, pageIdx)
                        val geom = if (sz == null) VeloxNative.getPdfGeometry(rustPdfId) else null
                        val pw = sz?.getOrNull(0)?.takeIf { it > 1f }
                            ?: geom?.getOrNull(pageIdx * 3)?.takeIf { it > 1f }
                            ?: 595f
                        val ph = sz?.getOrNull(1)?.takeIf { it > 1f }
                            ?: geom?.getOrNull(pageIdx * 3 + 1)?.takeIf { it > 1f }
                            ?: 842f
                        val scale = targetW.toFloat() / pw
                        val targetH = (ph * scale).toInt().coerceIn(200, 4200)
                        val b = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                        val ok = VeloxNative.renderPdfFullPageIntoBitmap(rustPdfId, pageIdx, targetW, true, 0L, b)
                        if (!ok) {
                            b.recycle()
                            return@runCatching null
                        }
                        b
                    } else {
                        val renderer = nativeRenderer ?: return@runCatching null
                        synchronized(renderer) {
                            renderer.openPage(pageIdx).use { page ->
                                val scale = targetW.toFloat() / page.width.coerceAtLeast(1)
                                val targetH = (page.height * scale).toInt().coerceIn(200, 4200)
                                val b = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                                b.eraseColor(android.graphics.Color.WHITE)
                                page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                b
                            }
                        }
                    }

                    val destDir = if (shareAfter) {
                        java.io.File(cacheDir, "velox_pdf_png").apply { mkdirs() }
                    } else {
                        java.io.File(
                            android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES),
                            "VeloxPDF"
                        ).apply { mkdirs() }
                    }
                    val file = java.io.File(destDir, "${docName}_p${pageIdx + 1}.png")
                    java.io.FileOutputStream(file).use { fos ->
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                        fos.fd.sync()
                    }
                    bmp.recycle()
                    if (!shareAfter) VeloxNative.indexUpsertPath(file.absolutePath)
                    file
                }.getOrNull()
            }

            if (outFile == null) {
                Toast.makeText(this@PdfViewerActivity, "No se pudo exportar la página como PNG", Toast.LENGTH_LONG).show()
                return@launch
            }
            if (shareAfter) {
                val uri = UriOpener.getShareableUri(this@PdfViewerActivity, outFile)
                if (uri != null) {
                    val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(android.content.Intent.EXTRA_STREAM, uri)
                        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(android.content.Intent.createChooser(share, "Compartir página ${pageIdx + 1}"))
                }
            } else {
                Toast.makeText(this@PdfViewerActivity, "Guardado en Imágenes/VeloxPDF/${outFile.name}", Toast.LENGTH_LONG).show()
            }
        }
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
                pdfView.jumpToPage(p - 1)
            }
        }
    }

    private sealed class OpenResult {
        data class Ready(val pageCount: Int, val flatGeometry: FloatArray) : OpenResult()
        data object PasswordRequired : OpenResult()
        data object Failed : OpenResult()
    }

    private data class PdfResultItem(
        val hitIndex: Int,
        val pageIndex: Int,
        val snippet: String
    )

    private inner class PdfResultsAdapter(
        private val onClickHit: (Int) -> Unit
    ) : RecyclerView.Adapter<PdfResultsAdapter.VH>() {

        private var items: List<PdfResultItem> = emptyList()

        inner class VH(
            val container: LinearLayout,
            val pageTv: TextView,
            val snippetTv: TextView
        ) : RecyclerView.ViewHolder(container)

        fun submit(list: List<PdfResultItem>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val container = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(14.dpPx(), 9.dpPx(), 14.dpPx(), 9.dpPx())
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val pageTv = TextView(parent.context).apply {
                setTextColor(FloatingPalette.ACCENT)
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
            }
            val snippetTv = TextView(parent.context).apply {
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                textSize = 13f
                maxLines = 2
            }
            container.addView(pageTv)
            container.addView(snippetTv)
            return VH(container, pageTv, snippetTv)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.pageTv.text = "Página ${item.pageIndex + 1}"
            holder.snippetTv.text = item.snippet
            holder.container.setBackgroundColor(
                if (item.hitIndex == currentHitIdx) FloatingPalette.SELECTED_BG else 0x00000000
            )
            holder.container.setOnClickListener { onClickHit(item.hitIndex) }
        }
    }
}
