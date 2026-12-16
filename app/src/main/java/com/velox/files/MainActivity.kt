package com.velox.files

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.velox.files.nativecore.EngineStats
import com.velox.files.nativecore.GlobalSearchItem
import com.velox.files.nativecore.VeloxNative
import com.velox.files.ui.FileListAdapter
import com.velox.files.ui.FloatingDock
import com.velox.files.ui.FloatingDockButton
import com.velox.files.ui.FloatingIcon
import com.velox.files.ui.FloatingMenuKit
import com.velox.files.ui.FloatingPalette
import com.velox.files.ui.FloatingScrollHideController
import com.velox.files.ui.FloatingSearchCapsule
import com.velox.files.ui.ThumbnailLoader
import com.velox.files.ui.setFloatingVisible
import com.velox.files.util.Formatters
import com.velox.files.util.UriOpener
import com.velox.files.util.VeloxPrefs
import com.velox.files.viewer.DocxViewerActivity
import com.velox.files.viewer.ImageViewerActivity
import com.velox.files.viewer.PdfViewerActivity
import com.velox.files.viewer.PptxViewerActivity
import com.velox.files.viewer.SheetViewerActivity
import com.velox.files.viewer.TextViewerActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity(), FileListAdapter.Callbacks {

    private lateinit var recyclerView: RecyclerView
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var adapter: FileListAdapter

    private lateinit var titleText: TextView
    private lateinit var storageSpaceText: TextView
    private lateinit var telemetryRow: LinearLayout
    private lateinit var telemetryText: TextView
    private lateinit var breadcrumbContainer: LinearLayout
    private lateinit var breadcrumbScroll: HorizontalScrollView
    private lateinit var searchCapsule: FloatingSearchCapsule
    private lateinit var searchInput: EditText
    private lateinit var searchScopeChip: TextView
    private lateinit var mainFloatingDock: FloatingDock
    private lateinit var searchDockBtn: FloatingDockButton
    private lateinit var scrollHideController: FloatingScrollHideController
    private lateinit var bottomFloatingStack: LinearLayout
    private lateinit var selectionBar: FloatingDock
    private lateinit var selectionCountText: TextView
    private lateinit var clipboardBar: LinearLayout
    private lateinit var clipboardText: TextView
    private lateinit var permissionOverlay: LinearLayout
    private lateinit var emptyText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var topHeaderCard: LinearLayout

    private val primaryExternalPath: String by lazy {
        Environment.getExternalStorageDirectory().absolutePath
    }
    private var currentPath: String = ""
    private var sessionId: Long = 0L
    private var watchId: Long = 0L
    private var lastWatchEpoch: Long = 0L
    private var watchJob: Job? = null
    private var statJob: Job? = null
    private var searchJob: Job? = null
    private var openDirJob: Job? = null
    private var progressivePollJob: Job? = null
    private var spaceJob: Job? = null
    private var lastKnownFreeBytes: Long = -1L

    // 3-slot LRU cache of recent directory sessions for 0 ms Back/Up navigation
    private data class CachedDirSession(
        val sessionId: Long,
        val watchId: Long,
        val watchEpoch: Long,
        val sortMode: Int,
        val sortDescending: Boolean,
        val foldersFirst: Boolean,
        val showHidden: Boolean
    )
    private val recentSessions = object : LinkedHashMap<String, CachedDirSession>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedDirSession>): Boolean {
            if (size > 3) {
                val old = eldest.value
                if (old.sessionId != 0L && old.sessionId != sessionId) {
                    VeloxNative.closeDirectory(old.sessionId)
                }
                if (old.watchId != 0L && old.watchId != watchId) {
                    VeloxNative.stopWatch(old.watchId)
                }
                return true
            }
            return false
        }
    }

    // Conflated non-overlapping viewport statx state (prevents piling Dispatchers.IO calls at 120 Hz)
    private var lastStatSession: Long = -1L
    private var lastStatFirst: Int = -1
    private var lastStatLast: Int = -1
    private var pendingStatFirst: Int = -1
    private var pendingStatCount: Int = 0

    private var sortMode: Int = VeloxNative.SORT_NAME
    private var sortDescending: Boolean = false
    private var foldersFirst: Boolean = true
    private var showHidden: Boolean = false
    private var globalSearchMode: Boolean = false
    private var preferRootFastPath: Boolean = false

    private var clipboardPaths: List<String> = emptyList()
    private var clipboardIsMove: Boolean = false

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)
        showHidden = VeloxPrefs.showHidden(this)
        preferRootFastPath = VeloxPrefs.preferRootFastPath(this)
        currentPath = if (preferRootFastPath && VeloxNative.isDataMediaAccessible()) {
            "/data/media/0"
        } else {
            primaryExternalPath
        }

        buildUi()
        applyTelemetryVisibility()
        setupBackNavigation()

        if (hasStorageAccess()) {
            permissionOverlay.visibility = View.GONE
            openDirectory(currentPath)
        } else {
            permissionOverlay.visibility = View.VISIBLE
        }
    }

    override fun onResume() {
        super.onResume()
        applyTelemetryVisibility()
        if (hasStorageAccess()) {
            if (permissionOverlay.visibility == View.VISIBLE) {
                permissionOverlay.visibility = View.GONE
                openDirectory(currentPath)
            } else if (sessionId != 0L) {
                startWatchLoop()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        watchJob?.cancel()
    }

    override fun onDestroy() {
        openDirJob?.cancel()
        progressivePollJob?.cancel()
        spaceJob?.cancel()
        watchJob?.cancel()
        statJob?.cancel()
        if (watchId != 0L) {
            VeloxNative.stopWatch(watchId)
            watchId = 0L
        }
        if (sessionId != 0L) {
            VeloxNative.closeDirectory(sessionId)
            sessionId = 0L
        }
        for (cached in recentSessions.values) {
            if (cached.watchId != 0L) VeloxNative.stopWatch(cached.watchId)
            if (cached.sessionId != 0L) VeloxNative.closeDirectory(cached.sessionId)
        }
        recentSessions.clear()
        super.onDestroy()
    }

    private fun applyTelemetryVisibility() {
        telemetryRow.visibility = if (VeloxPrefs.showPerfMetrics(this)) View.VISIBLE else View.GONE
    }

    private fun hasStorageAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ),
                1001
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && hasStorageAccess()) {
            permissionOverlay.visibility = View.GONE
            openDirectory(currentPath)
        }
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(FloatingPalette.BG)
        }

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1. Sleek Top Header & Breadcrumbs
        topHeaderCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(FloatingPalette.SURFACE)
        }

        val headerTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16.dpPx(), 10.dpPx(), 14.dpPx(), 4.dpPx())
        }

        val titleBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showStorageRootsDialog() }
        }

        titleText = TextView(this).apply {
            text = "Almacenamiento interno"
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            textSize = 18f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        storageSpaceText = TextView(this).apply {
            text = ""
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            textSize = 12f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        titleBlock.addView(titleText)
        titleBlock.addView(storageSpaceText)
        headerTop.addView(titleBlock)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            visibility = View.GONE
        }
        headerTop.addView(progressBar)

        val rootsBtn = TextView(this).apply {
            text = "Discos"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(FloatingPalette.ACCENT)
            setPadding(10.dpPx(), 5.dpPx(), 10.dpPx(), 5.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@MainActivity,
                FloatingPalette.DOCK_ACTIVE_BG,
                0x4438BDF8,
                radiusDp = 14f,
                strokeDp = 1f
            )
            setOnClickListener { showStorageRootsDialog() }
        }
        headerTop.addView(
            rootsBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 8.dpPx() }
        )
        topHeaderCard.addView(headerTop)

        // Breadcrumb Path Strip
        breadcrumbScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(12.dpPx(), 4.dpPx(), 12.dpPx(), 8.dpPx())
        }
        breadcrumbContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        breadcrumbScroll.addView(breadcrumbContainer)
        topHeaderCard.addView(breadcrumbScroll)

        // Optional Developer Telemetry Strip (hidden by default; toggled in Settings)
        telemetryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF0B0F14.toInt())
            setPadding(14.dpPx(), 4.dpPx(), 14.dpPx(), 4.dpPx())
            visibility = View.GONE
        }
        telemetryText = TextView(this).apply {
            text = ""
            setTextColor(0xFF58A6FF.toInt())
            textSize = 11f
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        telemetryRow.addView(telemetryText)
        topHeaderCard.addView(telemetryRow)

        mainCol.addView(topHeaderCard)

        // 2. Full-Bleed 120/144 FPS Zero-Copy RecyclerView
        val listHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        layoutManager = LinearLayoutManager(this)
        adapter = FileListAdapter(this)
        recyclerView = RecyclerView(this).apply {
            this.layoutManager = this@MainActivity.layoutManager
            this.adapter = this@MainActivity.adapter
            setHasFixedSize(true)
            itemAnimator = null
            clipToPadding = false
            setPadding(0, 4.dpPx(), 0, 116.dpPx())
            setItemViewCacheSize(24)
            recycledViewPool.setMaxRecycledViews(0, 36)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_SETTLING) {
                        ThumbnailLoader.onFastScroll()
                    }
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        triggerLazyStatForVisible()
                    }
                }

                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy != 0) {
                        triggerLazyStatForVisible()
                    }
                }
            })
        }

        emptyText = TextView(this).apply {
            text = getString(R.string.empty_folder)
            setTextColor(0xFF6E7681.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        listHost.addView(recyclerView)
        listHost.addView(emptyText)
        mainCol.addView(listHost)
        root.addView(mainCol)

        // 3. Collapsible Floating Search Capsule (Carpeta vs Global Tantivy)
        searchCapsule = FloatingSearchCapsule(
            this,
            hint = getString(R.string.search_hint),
            showNavArrows = false,
            onClose = { closeSearchCapsule() }
        ).apply {
            visibility = View.GONE
            searchScopeChip = addChip("Carpeta", activeInitially = false) { active ->
                globalSearchMode = active
                searchScopeChip.text = if (active) "Global" else "Carpeta"
                onSearchQueryChanged(searchInput.text?.toString() ?: "")
            }
            setOnQueryChanged { q -> onSearchQueryChanged(q) }
        }
        searchInput = searchCapsule.input
        root.addView(
            searchCapsule,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply {
                marginStart = 12.dpPx()
                marginEnd = 12.dpPx()
                topMargin = 12.dpPx()
            }
        )

        // 4. Bottom-Centered Floating Dock + Selection & Clipboard Pills
        bottomFloatingStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        clipboardBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 10f * dp
            clipToOutline = true
            background = FloatingMenuKit.createCapsuleBackground(
                this@MainActivity,
                FloatingPalette.DOCK_ELEVATED,
                0x6638BDF8,
                radiusDp = 24f,
                strokeDp = 1f
            )
            setPadding(14.dpPx(), 6.dpPx(), 8.dpPx(), 6.dpPx())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8.dpPx() }
        }
        clipboardText = TextView(this).apply {
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 10.dpPx(), 0)
        }
        val pastePillBtn = TextView(this).apply {
            text = "Pegar"
            setTextColor(0xFF04131D.toInt())
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(12.dpPx(), 6.dpPx(), 12.dpPx(), 6.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@MainActivity,
                FloatingPalette.ACCENT,
                Color.TRANSPARENT,
                radiusDp = 16f,
                strokeDp = 0f
            )
            setOnClickListener { executePaste() }
        }
        val cancelClipBtn = FloatingDockButton(
            this,
            FloatingIcon.CLOSE,
            "",
            FloatingPalette.TEXT_SECONDARY,
            compact = true
        ).apply {
            contentDescription = "Cancelar portapapeles"
            setOnClickListener {
                clipboardPaths = emptyList()
                updateClipboardBar()
            }
        }
        clipboardBar.addView(clipboardText)
        clipboardBar.addView(pastePillBtn)
        clipboardBar.addView(
            cancelClipBtn,
            LinearLayout.LayoutParams(36.dpPx(), 36.dpPx()).apply { marginStart = 4.dpPx() }
        )
        bottomFloatingStack.addView(clipboardBar)

        mainFloatingDock = FloatingDock(this).apply {
            addAction(FloatingIcon.HOME, "Inicio") { navigateHomeOrRoots() }
            searchDockBtn = addAction(FloatingIcon.SEARCH, "Buscar") { toggleSearchCapsule() }
            addAction(FloatingIcon.SORT, "Ordenar") { showSortDialog() }
            addAction(FloatingIcon.NEW_FOLDER, "Nuevo") { showCreateFolderDialog() }
            addAction(FloatingIcon.MORE, "Más") { showSettingsDialog() }
        }
        bottomFloatingStack.addView(
            mainFloatingDock,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        selectionBar = FloatingDock(this, compact = true).apply {
            visibility = View.GONE
            selectionCountText = TextView(this@MainActivity).apply {
                text = "0"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(FloatingPalette.ACCENT)
                gravity = Gravity.CENTER
                setPadding(10.dpPx(), 4.dpPx(), 10.dpPx(), 4.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@MainActivity,
                    FloatingPalette.DOCK_ACTIVE_BG,
                    0x5538BDF8,
                    radiusDp = 14f,
                    strokeDp = 1f
                )
            }
            addView(
                selectionCountText,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = 4.dpPx()
                    marginEnd = 4.dpPx()
                }
            )
            addAction(FloatingIcon.SELECT_ALL, "") { adapter.selectAllVisible() }.contentDescription = "Seleccionar todo"
            addAction(FloatingIcon.COPY, "") { stageClipboard(move = false) }.contentDescription = "Copiar"
            addAction(FloatingIcon.CUT, "") { stageClipboard(move = true) }.contentDescription = "Mover"
            addAction(FloatingIcon.DELETE, "", FloatingPalette.DANGER) { confirmDeleteSelected() }.contentDescription = "Borrar"
            addAction(FloatingIcon.MORE, "") { showSelectionMoreDialog() }.contentDescription = "Más acciones"
            addAction(FloatingIcon.CLOSE, "", FloatingPalette.TEXT_SECONDARY) {
                adapter.clearSelection()
                updateSelectionBar()
            }.contentDescription = "Cancelar selección"
        }
        bottomFloatingStack.addView(
            selectionBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        root.addView(
            bottomFloatingStack,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                marginStart = 12.dpPx()
                marginEnd = 12.dpPx()
                bottomMargin = 14.dpPx()
            }
        )

        scrollHideController = FloatingScrollHideController(mainFloatingDock, this)
        recyclerView.addOnScrollListener(scrollHideController)

        // 5. Permission Gate Overlay
        permissionOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xF20D1117.toInt())
            setPadding(32.dpPx(), 32.dpPx(), 32.dpPx(), 32.dpPx())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE

            addView(TextView(context).apply {
                text = getString(R.string.permission_title)
                setTextColor(0xFFF0F6FC.toInt())
                textSize = 20f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            })
            addView(TextView(context).apply {
                text = getString(R.string.permission_desc)
                setTextColor(0xFF8B949E.toInt())
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(0, 12.dpPx(), 0, 24.dpPx())
            })
            addView(Button(context).apply {
                text = getString(R.string.grant_access)
                setBackgroundColor(0xFF38BDF8.toInt())
                setTextColor(0xFF04131D.toInt())
                setPadding(24.dpPx(), 12.dpPx(), 24.dpPx(), 12.dpPx())
                setOnClickListener { requestStorageAccess() }
            })
        }
        root.addView(permissionOverlay)

        setContentView(root)

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, imeBottom ->
            topHeaderCard.setPadding(0, top, 0, 0)
            (searchCapsule.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            searchCapsule.requestLayout()

            (bottomFloatingStack.layoutParams as FrameLayout.LayoutParams).bottomMargin = imeBottom + 14.dpPx()
            bottomFloatingStack.requestLayout()

            recyclerView.setPadding(0, 4.dpPx(), 0, bottom + 116.dpPx())
        }
    }

    private fun defaultHomePath(): String {
        return if (preferRootFastPath && VeloxNative.isDataMediaAccessible()) {
            "/data/media/0"
        } else {
            primaryExternalPath
        }
    }

    private fun navigateHomeOrRoots() {
        val home = defaultHomePath()
        if (currentPath == home) {
            showStorageRootsDialog()
        } else {
            openDirectory(home)
        }
    }

    private fun toggleSearchCapsule() {
        if (searchCapsule.visibility == View.VISIBLE) {
            closeSearchCapsule()
        } else {
            searchDockBtn.setActive(true)
            searchCapsule.setFloatingVisible(true, animate = true, fromTop = true)
            searchInput.requestFocus()
            syncDockScrollPause()
        }
    }

    private fun closeSearchCapsule() {
        searchDockBtn.setActive(false)
        searchCapsule.setFloatingVisible(false, animate = true, fromTop = true)
        if (!searchInput.text.isNullOrEmpty()) {
            searchInput.setText("")
        } else {
            onSearchQueryChanged("")
        }
        syncDockScrollPause()
    }

    private fun syncDockScrollPause() {
        scrollHideController.isPaused =
            adapter.selectionMode || clipboardPaths.isNotEmpty() || searchCapsule.visibility == View.VISIBLE
    }

    private fun showSelectionMoreDialog() {
        val paths = adapter.getSelectedEntryIds().mapNotNull { id ->
            VeloxNative.getEntryFullPath(sessionId, id)
        }
        if (paths.isEmpty()) return
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        if (paths.size == 1) {
            items.add("Renombrar")
            actions.add { showRenameDialog(paths[0]) }
            items.add("Propiedades")
            actions.add { showPropertiesDialog(paths[0]) }
        }
        items.add("Compartir")
        actions.add { shareSelectedPaths(paths) }

        AlertDialog.Builder(this)
            .setTitle("${paths.size} seleccionados")
            .setItems(items.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    private fun shareSelectedPaths(paths: List<String>) {
        val files = paths.map { File(it) }.filter { it.isFile && it.exists() }
        if (files.isEmpty()) {
            Toast.makeText(this, "Selecciona archivos para compartir", Toast.LENGTH_SHORT).show()
            return
        }
        val uris = ArrayList<Uri>(files.size)
        for (f in files) {
            UriOpener.getShareableUri(this, f)?.let { uris.add(it) }
        }
        if (uris.isEmpty()) {
            Toast.makeText(this, "No se pudieron preparar los archivos", Toast.LENGTH_SHORT).show()
            return
        }
        val shareIntent = if (uris.size == 1) {
            val ext = files[0].extension.lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uris[0])
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        startActivity(Intent.createChooser(shareIntent, "Compartir"))
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (adapter.selectionMode) {
                    adapter.clearSelection()
                    updateSelectionBar()
                    return
                }
                if (searchCapsule.visibility == View.VISIBLE) {
                    closeSearchCapsule()
                    return
                }
                val parent = File(currentPath).parentFile
                if (parent != null && parent.absolutePath != currentPath && parent.canRead()) {
                    openDirectory(parent.absolutePath)
                } else {
                    finish()
                }
            }
        })
    }

    private fun friendlyFolderTitle(path: String): String {
        return when {
            path == primaryExternalPath || path == "/data/media/0" -> "Almacenamiento interno"
            path == "/" -> "Raíz"
            else -> File(path).name.ifEmpty { path }
        }
    }

    fun openDirectory(path: String, preserveScroll: Boolean = false) {
        val prevScrollPos = if (preserveScroll) layoutManager.findFirstVisibleItemPosition() else 0
        openDirJob?.cancel()
        progressivePollJob?.cancel()
        spaceJob?.cancel()
        statJob?.cancel()
        watchJob?.cancel()

        // Park current session into 3-slot LRU cache before switching folders (for 0 ms Back/Up!)
        if (!preserveScroll && sessionId != 0L && currentPath.isNotEmpty() && currentPath != path) {
            val prevCached = recentSessions.put(
                currentPath,
                CachedDirSession(
                    sessionId = sessionId,
                    watchId = watchId,
                    watchEpoch = lastWatchEpoch,
                    sortMode = sortMode,
                    sortDescending = sortDescending,
                    foldersFirst = foldersFirst,
                    showHidden = showHidden
                )
            )
            if (prevCached != null && prevCached.sessionId != sessionId) {
                VeloxNative.closeDirectory(prevCached.sessionId)
                if (prevCached.watchId != 0L) VeloxNative.stopWatch(prevCached.watchId)
            }
            sessionId = 0L
            watchId = 0L
        } else if (preserveScroll) {
            // Explicit refresh invalidates any cached copy of this path
            recentSessions.remove(path)?.let { stale ->
                if (stale.sessionId != sessionId && stale.sessionId != 0L) {
                    VeloxNative.closeDirectory(stale.sessionId)
                }
                if (stale.watchId != watchId && stale.watchId != 0L) {
                    VeloxNative.stopWatch(stale.watchId)
                }
            }
        }

        // Update UI chrome immediately so folder navigation feels instantaneous
        titleText.text = friendlyFolderTitle(path)
        rebuildBreadcrumbs(path)

        // 0 ms LRU hit when returning to a recent folder whose inotify epoch and sort/hidden match!
        val cachedHit = if (!preserveScroll) recentSessions.remove(path) else null
        if (cachedHit != null) {
            val watchUnchanged = cachedHit.watchId != 0L &&
                VeloxNative.getWatchEpoch(cachedHit.watchId) == cachedHit.watchEpoch
            val sameParams = cachedHit.sortMode == sortMode &&
                cachedHit.sortDescending == sortDescending &&
                cachedHit.foldersFirst == foldersFirst &&
                cachedHit.showHidden == showHidden
            val cachedStats = if (watchUnchanged && sameParams) {
                VeloxNative.getDirectoryStats(cachedHit.sessionId)
            } else null

            if (cachedStats != null) {
                currentPath = path
                sessionId = cachedHit.sessionId
                watchId = cachedHit.watchId
                lastWatchEpoch = cachedHit.watchEpoch
                lastStatSession = -1L

                val totalCount = cachedStats[0].toInt()
                val visibleCount = cachedStats[1].toInt()
                val scanMicros = cachedStats[2]
                val sortMicros = cachedStats[3]
                val rev = cachedStats.getOrElse(4) { 1L }
                val isComplete = cachedStats.getOrElse(5) { 1L } == 1L

                val q = searchInput.text?.toString()?.trim().orEmpty()
                val finalVisible = if (!globalSearchMode && q.isNotEmpty()) {
                    VeloxNative.sortAndFilterDirectory(sessionId, sortMode, sortDescending, foldersFirst, q)
                } else visibleCount

                adapter.attachDirectorySession(sessionId, currentPath, finalVisible)
                layoutManager.scrollToPosition(0)
                emptyText.visibility = if (finalVisible == 0 && isComplete) View.VISIBLE else View.GONE
                progressBar.visibility = if (isComplete) View.GONE else View.VISIBLE
                updateHeaderCounts(totalCount, isComplete, scanMicros, sortMicros)
                updateSelectionBar()
                scrollHideController.show()
                triggerLazyStatForVisible()
                startWatchLoop()
                if (!isComplete) startProgressivePoll(sessionId, rev)
                return
            } else {
                VeloxNative.closeDirectory(cachedHit.sessionId)
                if (cachedHit.watchId != 0L) VeloxNative.stopWatch(cachedHit.watchId)
            }
        }

        progressBar.visibility = View.VISIBLE

        openDirJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val newSession = VeloxNative.openDirectory(
                    path,
                    sortMode,
                    sortDescending,
                    foldersFirst,
                    showHidden
                )
                val stats = if (newSession != 0L) VeloxNative.getDirectoryStats(newSession) else null
                newSession to stats
            }

            val (newSession, stats) = result
            if (newSession == 0L || stats == null) {
                progressBar.visibility = View.GONE
                Toast.makeText(this@MainActivity, "No se puede abrir esta carpeta", Toast.LENGTH_SHORT).show()
                return@launch
            }

            if (sessionId != 0L) {
                VeloxNative.closeDirectory(sessionId)
            }
            if (watchId != 0L) {
                VeloxNative.stopWatch(watchId)
                watchId = 0L
            }

            currentPath = path
            sessionId = newSession
            lastKnownFreeBytes = -1L

            val totalCount = stats[0].toInt()
            val visibleCount = stats[1].toInt()
            val scanMicros = stats[2]
            val sortMicros = stats[3]
            val rev = stats.getOrElse(4) { 1L }
            val isComplete = stats.getOrElse(5) { 1L } == 1L

            val q = searchInput.text?.toString()?.trim().orEmpty()
            val finalVisible = if (!globalSearchMode && q.isNotEmpty()) {
                VeloxNative.sortAndFilterDirectory(sessionId, sortMode, sortDescending, foldersFirst, q)
            } else {
                visibleCount
            }

            adapter.attachDirectorySession(sessionId, currentPath, finalVisible)
            if (preserveScroll && prevScrollPos > 0) {
                layoutManager.scrollToPosition(prevScrollPos.coerceAtMost((finalVisible - 1).coerceAtLeast(0)))
            } else {
                layoutManager.scrollToPosition(0)
            }

            emptyText.visibility = if (finalVisible == 0 && isComplete) View.VISIBLE else View.GONE
            progressBar.visibility = if (isComplete) View.GONE else View.VISIBLE
            updateHeaderCounts(totalCount, isComplete, scanMicros, sortMicros)
            updateSelectionBar()
            scrollHideController.show()

            // Trigger lazy lock-free statx for the first visible screen immediately
            triggerLazyStatForVisible()

            // Load storage space and start inotify watcher asynchronously off the critical path
            spaceJob = lifecycleScope.launch {
                val (space, newWatchId) = withContext(Dispatchers.IO) {
                    val sp = VeloxNative.getStorageSpace(path)
                    val wId = VeloxNative.watchDirectory(path)
                    sp to wId
                }
                if (sessionId != newSession) {
                    if (newWatchId != 0L) VeloxNative.stopWatch(newWatchId)
                    return@launch
                }
                watchId = newWatchId
                lastWatchEpoch = if (newWatchId != 0L) VeloxNative.getWatchEpoch(newWatchId) else 0L
                if (space != null && space.size >= 2 && space[0] > 0L) {
                    lastKnownFreeBytes = space[1]
                    val latestStats = VeloxNative.getDirectoryStats(newSession)
                    val curTotal = latestStats?.getOrElse(0) { totalCount.toLong() }?.toInt() ?: totalCount
                    val curDone = latestStats?.getOrElse(5) { if (isComplete) 1L else 0L } == 1L
                    updateHeaderCounts(curTotal, curDone, scanMicros, sortMicros)
                }
                startWatchLoop()
            }

            if (!isComplete) {
                startProgressivePoll(newSession, rev)
            }
        }
    }

    private fun updateHeaderCounts(totalCount: Int, isComplete: Boolean, scanMicros: Long, sortMicros: Long) {
        val suffix = if (isComplete) "" else "+"
        storageSpaceText.text = if (lastKnownFreeBytes >= 0L) {
            "$totalCount$suffix elementos • ${Formatters.formatBytes(lastKnownFreeBytes)} libres"
        } else {
            "$totalCount$suffix elementos"
        }
        telemetryText.text =
            "$totalCount$suffix items • getdents64 ${Formatters.formatMicros(scanMicros)} • sort ${Formatters.formatMicros(sortMicros)}"
    }

    private fun startProgressivePoll(targetSession: Long, initialRev: Long) {
        progressivePollJob?.cancel()
        progressivePollJob = lifecycleScope.launch {
            var lastRev = initialRev
            while (isActive && sessionId == targetSession) {
                delay(55L)
                val st = withContext(Dispatchers.IO) {
                    VeloxNative.getDirectoryStats(targetSession)
                } ?: break
                if (sessionId != targetSession) break
                val total = st[0].toInt()
                val vis = st[1].toInt()
                val scanMicros = st[2]
                val sortMicros = st[3]
                val rev = st.getOrElse(4) { lastRev }
                val complete = st.getOrElse(5) { 1L } == 1L

                if (rev != lastRev || complete) {
                    lastRev = rev
                    if (!adapter.isGlobalMode()) {
                        val anchor = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
                        adapter.updateVisibleCount(vis, anchor)
                        emptyText.visibility = if (vis == 0 && complete) View.VISIBLE else View.GONE
                        triggerLazyStatForVisible()
                    }
                    updateHeaderCounts(total, complete, scanMicros, sortMicros)
                }
                if (complete) {
                    progressBar.visibility = View.GONE
                    break
                }
            }
        }
    }

    private fun startWatchLoop() {
        watchJob?.cancel()
        val wId = watchId
        if (wId == 0L) return
        watchJob = lifecycleScope.launch {
            while (isActive) {
                delay(450L)
                val ep = VeloxNative.getWatchEpoch(wId)
                if (ep != lastWatchEpoch) {
                    lastWatchEpoch = ep
                    if (!adapter.isGlobalMode() && !adapter.selectionMode) {
                        openDirectory(currentPath, preserveScroll = true)
                        break
                    }
                }
            }
        }
    }

    private fun triggerLazyStatForVisible() {
        if (adapter.isGlobalMode() || sessionId == 0L) return
        val first = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
        val last = layoutManager.findLastVisibleItemPosition().coerceAtLeast(first)
        val count = (last - first + 1).coerceAtLeast(16)
        val activeSession = sessionId

        if (activeSession == lastStatSession && first == lastStatFirst && last == lastStatLast) {
            return
        }
        lastStatSession = activeSession
        lastStatFirst = first
        lastStatLast = last
        pendingStatFirst = first
        pendingStatCount = count

        // Conflated non-overlapping worker: never stacks overlapping statVisibleWindow calls on Dispatchers.IO
        if (statJob?.isActive == true) return
        statJob = lifecycleScope.launch {
            while (isActive && sessionId == activeSession && pendingStatFirst >= 0) {
                val reqFirst = pendingStatFirst
                val reqCount = pendingStatCount
                pendingStatFirst = -1
                val newlyStatted = withContext(Dispatchers.IO) {
                    VeloxNative.statVisibleWindow(activeSession, reqFirst, reqCount, 18)
                }
                if (newlyStatted > 0 && activeSession == sessionId && !adapter.isGlobalMode()) {
                    adapter.refreshCurrentWindow(reqFirst, reqCount)
                }
            }
        }
    }

    private fun rebuildBreadcrumbs(path: String) {
        breadcrumbContainer.removeAllViews()
        val parts = path.split('/').filter { it.isNotEmpty() }

        fun addCrumb(label: String, targetPath: String, isLast: Boolean) {
            breadcrumbContainer.addView(TextView(this).apply {
                text = label
                setTextColor(if (isLast) 0xFF38BDF8.toInt() else 0xFFC9D1D9.toInt())
                textSize = 12.5f
                typeface = if (isLast) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(8.dpPx(), 4.dpPx(), 8.dpPx(), 4.dpPx())
                background = GradientDrawable().apply {
                    setColor(if (isLast) 0xFF1A2B3C.toInt() else 0xFF1B222C.toInt())
                    cornerRadius = 7f * dp
                }
                setOnClickListener {
                    if (targetPath != currentPath) openDirectory(targetPath)
                }
            })
            if (!isLast) {
                breadcrumbContainer.addView(TextView(this).apply {
                    text = " › "
                    setTextColor(0xFF484F58.toInt())
                    textSize = 13f
                })
            }
        }

        addCrumb("/", "/", parts.isEmpty())
        var acc = ""
        parts.forEachIndexed { i, seg ->
            acc += "/$seg"
            addCrumb(seg, acc, i == parts.lastIndex)
        }
        breadcrumbScroll.post { breadcrumbScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun onSearchQueryChanged(query: String) {
        searchJob?.cancel()
        val trimmed = query.trim()

        if (!globalSearchMode) {
            if (sessionId == 0L) return
            val vis = VeloxNative.sortAndFilterDirectory(
                sessionId, sortMode, sortDescending, foldersFirst, trimmed
            )
            adapter.updateVisibleCount(vis)
            emptyText.visibility = if (vis == 0) View.VISIBLE else View.GONE
            triggerLazyStatForVisible()
            return
        }

        if (trimmed.length < 2) {
            if (adapter.isGlobalMode() && sessionId != 0L) {
                val stats = VeloxNative.getDirectoryStats(sessionId)
                adapter.attachDirectorySession(sessionId, currentPath, stats?.getOrNull(1)?.toInt() ?: 0)
            }
            return
        }

        searchJob = lifecycleScope.launch {
            delay(80L)
            val t0 = System.nanoTime()
            val hits = withContext(Dispatchers.IO) {
                val stats = EngineStats.parse(VeloxNative.getEngineStats())
                if (stats.indexDocs == 0L && !stats.isIndexing) {
                    val root = if (preferRootFastPath && stats.dataMediaAccessible) {
                        "/data/media/0"
                    } else {
                        primaryExternalPath
                    }
                    VeloxNative.rebuildGlobalIndex(root, 150_000)
                }
                VeloxNative.searchGlobalIndex(trimmed, 200)
                    ?.mapNotNull { GlobalSearchItem.parse(it) }
                    ?: emptyList()
            }
            val elapsedUs = (System.nanoTime() - t0) / 1000L
            adapter.showGlobalSearchResults(hits)
            emptyText.visibility = if (hits.isEmpty()) View.VISIBLE else View.GONE
            telemetryText.text =
                "Tantivy global: ${hits.size} resultados en ${Formatters.formatMicros(elapsedUs)}"
        }
    }

    override fun onEntryClick(
        entryId: Int,
        isDir: Boolean,
        category: Int,
        name: String,
        fullPath: String
    ) {
        if (isDir) {
            if (globalSearchMode) {
                globalSearchMode = false
                searchCapsule.setChipActive(searchScopeChip, false, "Carpeta")
                searchInput.setText("")
                searchDockBtn.setActive(false)
                searchCapsule.setFloatingVisible(false, animate = false, fromTop = true)
                syncDockScrollPause()
            } else if (searchCapsule.visibility == View.VISIBLE) {
                closeSearchCapsule()
            }
            openDirectory(fullPath)
            return
        }

        when (category) {
            VeloxNative.CAT_IMAGE -> {
                startActivity(Intent(this, ImageViewerActivity::class.java).apply {
                    putExtra(ImageViewerActivity.EXTRA_PATH, fullPath)
                })
            }
            VeloxNative.CAT_PDF -> {
                startActivity(Intent(this, PdfViewerActivity::class.java).apply {
                    putExtra(PdfViewerActivity.EXTRA_PATH, fullPath)
                })
            }
            VeloxNative.CAT_SHEET -> {
                startActivity(Intent(this, SheetViewerActivity::class.java).apply {
                    putExtra(SheetViewerActivity.EXTRA_PATH, fullPath)
                })
            }
            VeloxNative.CAT_WORD -> {
                startActivity(Intent(this, DocxViewerActivity::class.java).apply {
                    putExtra(DocxViewerActivity.EXTRA_PATH, fullPath)
                })
            }
            VeloxNative.CAT_SLIDE -> {
                startActivity(Intent(this, PptxViewerActivity::class.java).apply {
                    putExtra(PptxViewerActivity.EXTRA_PATH, fullPath)
                })
            }
            VeloxNative.CAT_TEXT -> {
                startActivity(Intent(this, TextViewerActivity::class.java).apply {
                    putExtra(TextViewerActivity.EXTRA_PATH, fullPath)
                    putExtra(TextViewerActivity.EXTRA_HEX_MODE, false)
                })
            }
            VeloxNative.CAT_VIDEO, VeloxNative.CAT_AUDIO, VeloxNative.CAT_APK -> {
                openWithSystemApp(fullPath)
            }
            else -> {
                showOpenChoiceDialog(name, fullPath)
            }
        }
    }

    override fun onSelectionChanged(selectedCount: Int) {
        updateSelectionBar()
    }

    override fun onEntryLongClick(entryId: Int, fullPath: String) {
        if (adapter.selectionMode) {
            adapter.toggleSelection(entryId)
            updateSelectionBar()
            return
        }
        val name = File(fullPath).name
        val options = arrayOf(
            "Seleccionar varios",
            "Propiedades",
            "Abrir como texto",
            "Abrir en modo binario",
            "Renombrar",
            "Copiar",
            "Mover",
            "Eliminar",
            "Abrir con otra app"
        )
        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        adapter.toggleSelection(entryId)
                        updateSelectionBar()
                    }
                    1 -> showPropertiesDialog(fullPath)
                    2 -> startActivity(Intent(this, TextViewerActivity::class.java).apply {
                        putExtra(TextViewerActivity.EXTRA_PATH, fullPath)
                        putExtra(TextViewerActivity.EXTRA_HEX_MODE, false)
                    })
                    3 -> startActivity(Intent(this, TextViewerActivity::class.java).apply {
                        putExtra(TextViewerActivity.EXTRA_PATH, fullPath)
                        putExtra(TextViewerActivity.EXTRA_HEX_MODE, true)
                    })
                    4 -> showRenameDialog(fullPath)
                    5 -> {
                        clipboardPaths = listOf(fullPath)
                        clipboardIsMove = false
                        updateClipboardBar()
                    }
                    6 -> {
                        clipboardPaths = listOf(fullPath)
                        clipboardIsMove = true
                        updateClipboardBar()
                    }
                    7 -> confirmDeletePaths(listOf(fullPath))
                    8 -> openWithSystemApp(fullPath)
                }
            }
            .show()
    }

    private fun showOpenChoiceDialog(name: String, fullPath: String) {
        val options = arrayOf(
            "Ver como texto",
            "Ver en modo binario",
            "Abrir con otra app",
            "Propiedades"
        )
        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> startActivity(Intent(this, TextViewerActivity::class.java).apply {
                        putExtra(TextViewerActivity.EXTRA_PATH, fullPath)
                        putExtra(TextViewerActivity.EXTRA_HEX_MODE, false)
                    })
                    1 -> startActivity(Intent(this, TextViewerActivity::class.java).apply {
                        putExtra(TextViewerActivity.EXTRA_PATH, fullPath)
                        putExtra(TextViewerActivity.EXTRA_HEX_MODE, true)
                    })
                    2 -> openWithSystemApp(fullPath)
                    3 -> showPropertiesDialog(fullPath)
                }
            }
            .show()
    }

    private fun openWithSystemApp(fullPath: String) {
        try {
            val file = File(fullPath)
            val uri = UriOpener.getShareableUri(this, file) ?: run {
                Toast.makeText(this, "No se pudo preparar el archivo para abrir", Toast.LENGTH_SHORT).show()
                return
            }
            val ext = file.extension.lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Abrir ${file.name}"))
        } catch (e: Exception) {
            Toast.makeText(this, "No hay ninguna app para este archivo", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateSelectionBar() {
        val count = adapter.selectedCount()
        if (count > 0) {
            selectionCountText.text = "$count"
            if (mainFloatingDock.visibility == View.VISIBLE) {
                mainFloatingDock.setFloatingVisible(false, animate = true, fromTop = false)
            }
            if (selectionBar.visibility != View.VISIBLE) {
                selectionBar.setFloatingVisible(true, animate = true, fromTop = false)
            }
        } else {
            if (selectionBar.visibility == View.VISIBLE) {
                selectionBar.setFloatingVisible(false, animate = true, fromTop = false)
            }
            if (mainFloatingDock.visibility != View.VISIBLE) {
                mainFloatingDock.setFloatingVisible(true, animate = true, fromTop = false)
            }
        }
        syncDockScrollPause()
    }

    private fun updateClipboardBar() {
        if (clipboardPaths.isEmpty()) {
            clipboardBar.setFloatingVisible(false, animate = true, fromTop = false)
        } else {
            val verb = if (clipboardIsMove) "Mover" else "Copiar"
            clipboardText.text = "$verb ${clipboardPaths.size}"
            clipboardBar.setFloatingVisible(true, animate = true, fromTop = false)
        }
        syncDockScrollPause()
    }

    private fun stageClipboard(move: Boolean) {
        val paths = adapter.getSelectedEntryIds().mapNotNull { id ->
            VeloxNative.getEntryFullPath(sessionId, id)
        }
        if (paths.isEmpty()) return
        clipboardPaths = paths
        clipboardIsMove = move
        adapter.clearSelection()
        updateSelectionBar()
        updateClipboardBar()
    }

    private fun executePaste() {
        val sources = clipboardPaths
        if (sources.isEmpty()) return
        val isMove = clipboardIsMove
        val destDir = currentPath
        progressBar.visibility = View.VISIBLE

        lifecycleScope.launch {
            val okCount = withContext(Dispatchers.IO) {
                var ok = 0
                for (src in sources) {
                    val name = File(src).name
                    val dst = if (destDir.endsWith('/')) "$destDir$name" else "$destDir/$name"
                    if (src == dst) continue
                    val success = if (isMove) {
                        VeloxNative.moveEntry(src, dst)
                    } else {
                        VeloxNative.copyEntry(src, dst)
                    }
                    if (success) ok++
                }
                ok
            }
            progressBar.visibility = View.GONE
            clipboardPaths = emptyList()
            updateClipboardBar()
            Toast.makeText(
                this@MainActivity,
                "${if (isMove) "Movidos" else "Copiados"} $okCount/${sources.size}",
                Toast.LENGTH_SHORT
            ).show()
            openDirectory(currentPath, preserveScroll = true)
        }
    }

    private fun confirmDeleteSelected() {
        val paths = adapter.getSelectedEntryIds().mapNotNull { id ->
            VeloxNative.getEntryFullPath(sessionId, id)
        }
        if (paths.isNotEmpty()) confirmDeletePaths(paths)
    }

    private fun confirmDeletePaths(paths: List<String>) {
        AlertDialog.Builder(this)
            .setTitle("¿Eliminar ${paths.size} elemento(s)?")
            .setMessage("Esta acción elimina los archivos de forma permanente.")
            .setPositiveButton("Eliminar") { _, _ ->
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        paths.count { VeloxNative.deleteEntry(it) }
                    }
                    adapter.clearSelection()
                    updateSelectionBar()
                    Toast.makeText(this@MainActivity, "Eliminados $ok elemento(s)", Toast.LENGTH_SHORT).show()
                    openDirectory(currentPath, preserveScroll = true)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showCreateFolderDialog() {
        val input = EditText(this).apply {
            hint = "Nombre de la carpeta"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Nueva carpeta")
            .setView(input)
            .setPositiveButton("Crear") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    val dst = if (currentPath.endsWith('/')) "$currentPath$name" else "$currentPath/$name"
                    if (VeloxNative.createDirectory(dst)) {
                        openDirectory(currentPath, preserveScroll = true)
                    } else {
                        Toast.makeText(this, "No se pudo crear la carpeta", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showRenameDialog(fullPath: String) {
        val file = File(fullPath)
        val input = EditText(this).apply {
            setText(file.name)
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Renombrar")
            .setView(input)
            .setPositiveButton("Guardar") { _, _ ->
                val newName = input.text.toString().trim()
                val parent = file.parent ?: return@setPositiveButton
                if (newName.isNotEmpty() && newName != file.name) {
                    val dst = if (parent.endsWith('/')) "$parent$newName" else "$parent/$newName"
                    if (VeloxNative.renameEntry(fullPath, dst)) {
                        openDirectory(currentPath, preserveScroll = true)
                    } else {
                        Toast.makeText(this, "Error al renombrar", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showPropertiesDialog(fullPath: String) {
        lifecycleScope.launch {
            val raw = withContext(Dispatchers.IO) { VeloxNative.inspectFile(fullPath) }
            if (raw == null) {
                Toast.makeText(this@MainActivity, "No se pudieron leer las propiedades", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val p = raw.split('|')
            val size = p.getOrNull(0)?.toLongOrNull() ?: 0L
            val mtime = p.getOrNull(1)?.toLongOrNull() ?: 0L
            val inode = p.getOrNull(2) ?: "0"
            val isDir = p.getOrNull(3) == "1"
            val isSym = p.getOrNull(4) == "1"
            val mode = p.getOrNull(5) ?: "000"
            val isBin = p.getOrNull(6) == "1"
            val hash = p.getOrNull(7) ?: "-"

            val msg = buildString {
                appendLine("Ruta: $fullPath")
                appendLine("Tipo: ${if (isDir) "Carpeta" else if (isBin) "Archivo binario" else "Texto"}${if (isSym) " (Enlace)" else ""}")
                if (!isDir) appendLine("Tamaño: ${Formatters.formatBytes(size)} ($size bytes)")
                appendLine("Modificado: ${Formatters.formatEpochSeconds(mtime)}")
                if (VeloxPrefs.showPerfMetrics(this@MainActivity)) {
                    appendLine("Inode: $inode • Permisos: 0$mode")
                    if (!isDir) appendLine("Huella rápida: 0x$hash")
                }
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Propiedades")
                .setMessage(msg)
                .setPositiveButton("Cerrar", null)
                .show()
        }
    }

    private fun showStorageRootsDialog() {
        val roots = Formatters.discoverStorageRoots(preferRootFastPath)
        val labels = roots.map { "${it.label}\n${it.path}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Almacenamiento")
            .setItems(labels) { _, which ->
                openDirectory(roots[which].path)
            }
            .show()
    }

    private fun showSortDialog() {
        val items = arrayOf(
            "Nombre" + if (sortMode == VeloxNative.SORT_NAME) " ✓" else "",
            "Tamaño" + if (sortMode == VeloxNative.SORT_SIZE) " ✓" else "",
            "Fecha de modificación" + if (sortMode == VeloxNative.SORT_MTIME) " ✓" else "",
            "Tipo de archivo" + if (sortMode == VeloxNative.SORT_TYPE) " ✓" else "",
            "Orden: ${if (sortDescending) "Descendente ↓" else "Ascendente ↑"}",
            "Carpetas primero: ${if (foldersFirst) "Sí" else "No"}"
        )
        AlertDialog.Builder(this)
            .setTitle("Ordenar")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> sortMode = VeloxNative.SORT_NAME
                    1 -> sortMode = VeloxNative.SORT_SIZE
                    2 -> sortMode = VeloxNative.SORT_MTIME
                    3 -> sortMode = VeloxNative.SORT_TYPE
                    4 -> sortDescending = !sortDescending
                    5 -> foldersFirst = !foldersFirst
                }
                if (sessionId != 0L) {
                    lifecycleScope.launch {
                        progressBar.visibility = View.VISIBLE
                        val (vis, stats) = withContext(Dispatchers.IO) {
                            val v = VeloxNative.sortAndFilterDirectory(
                                sessionId,
                                sortMode,
                                sortDescending,
                                foldersFirst,
                                if (globalSearchMode) "" else searchInput.text?.toString().orEmpty()
                            )
                            v to VeloxNative.getDirectoryStats(sessionId)
                        }
                        val isComplete = stats?.getOrElse(5) { 1L } == 1L
                        progressBar.visibility = if (isComplete) View.GONE else View.VISIBLE
                        adapter.updateVisibleCount(vis)
                        if (stats != null) {
                            updateHeaderCounts(stats[0].toInt(), isComplete, stats[2], stats[3])
                            if (!isComplete) {
                                startProgressivePoll(sessionId, stats.getOrElse(4) { 0L })
                            }
                        }
                        triggerLazyStatForVisible()
                    }
                }
            }
            .show()
    }

    private fun showSettingsDialog() {
        val stats = EngineStats.parse(VeloxNative.getEngineStats())
        val perfEnabled = VeloxPrefs.showPerfMetrics(this)

        val entries = mutableListOf(
            "Mostrar archivos ocultos (.dot): ${if (showHidden) "Sí" else "No"}",
            "Actualizar índice de búsqueda (${stats.indexDocs} archivos)",
            "Limpiar caché de miniaturas (${Formatters.formatBytes(stats.cacheBytes)})",
            "Mostrar métricas de rendimiento: ${if (perfEnabled) "Sí" else "No"}"
        )
        if (stats.dataMediaAccessible) {
            entries.add("Acceso directo /data/media/0: ${if (preferRootFastPath) "Activo" else "Inactivo"}")
        }

        AlertDialog.Builder(this)
            .setTitle("Ajustes")
            .setItems(entries.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        showHidden = !showHidden
                        VeloxPrefs.setShowHidden(this, showHidden)
                        openDirectory(currentPath)
                    }
                    1 -> {
                        Toast.makeText(this, "Indexando archivos en segundo plano…", Toast.LENGTH_SHORT).show()
                        lifecycleScope.launch {
                            val root = if (preferRootFastPath && stats.dataMediaAccessible) {
                                "/data/media/0"
                            } else {
                                primaryExternalPath
                            }
                            val count = withContext(Dispatchers.IO) {
                                VeloxNative.rebuildGlobalIndex(root, 200_000)
                            }
                            Toast.makeText(this@MainActivity, "$count archivos indexados", Toast.LENGTH_LONG).show()
                        }
                    }
                    2 -> {
                        ThumbnailLoader.clearMemoryCache()
                        VeloxNative.clearThumbnailCache()
                        Toast.makeText(this, "Caché de miniaturas vaciada", Toast.LENGTH_SHORT).show()
                    }
                    3 -> {
                        VeloxPrefs.setShowPerfMetrics(this, !perfEnabled)
                        applyTelemetryVisibility()
                    }
                    4 -> {
                        preferRootFastPath = !preferRootFastPath
                        VeloxPrefs.setPreferRootFastPath(this, preferRootFastPath)
                        openDirectory(if (preferRootFastPath) "/data/media/0" else primaryExternalPath)
                    }
                }
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }
}
