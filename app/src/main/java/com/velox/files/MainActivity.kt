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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.velox.files.nativecore.EngineStats
import com.velox.files.nativecore.GlobalSearchItem
import com.velox.files.nativecore.VeloxNative
import com.velox.files.transfer.TransferManager
import com.velox.files.transfer.TransferOp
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
import com.velox.files.util.ApkInspector
import com.velox.files.util.Formatters
import com.velox.files.util.PrivilegedAccessHelper
import com.velox.files.util.TrashEntry
import com.velox.files.util.TrashManager
import com.velox.files.util.UriOpener
import com.velox.files.util.VeloxFileOpener
import com.velox.files.util.VeloxPrefs
import com.velox.files.viewer.DocxViewerActivity
import com.velox.files.viewer.ImageViewerActivity
import com.velox.files.viewer.MediaPlayerActivity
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
    private lateinit var searchGrepChip: TextView
    private lateinit var searchTypeChip: TextView
    private lateinit var searchSizeChip: TextView
    private lateinit var searchDateChip: TextView
    private lateinit var undoPill: LinearLayout
    private lateinit var undoText: TextView
    private lateinit var mainFloatingDock: FloatingDock
    private lateinit var searchDockBtn: FloatingDockButton
    private lateinit var scrollHideController: FloatingScrollHideController
    private lateinit var bottomFloatingStack: LinearLayout
    private lateinit var selectionBar: FloatingDock
    private lateinit var selectionCountText: TextView
    private lateinit var clipboardBar: LinearLayout
    private lateinit var clipboardText: TextView
    private lateinit var transferPill: LinearLayout
    private lateinit var transferTitleText: TextView
    private lateinit var transferSubtitleText: TextView
    private lateinit var transferProgressBar: ProgressBar
    private lateinit var transferCancelBtn: TextView
    private var notificationPermRequested = false
    private lateinit var permissionOverlay: LinearLayout
    private lateinit var emptyText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var topHeaderCard: LinearLayout
    private lateinit var viewModePill: TextView
    private lateinit var dualPanePill: TextView
    private lateinit var tabsPill: TextView

    // Fase C: Dual-Pane Split-Screen state (side-by-side in landscape, top/bottom in portrait)
    private lateinit var splitContainer: LinearLayout
    private lateinit var secondaryPaneContainer: LinearLayout
    private lateinit var secondaryDivider: View
    private lateinit var secondaryTitleTv: TextView
    private lateinit var secondaryRecycler: RecyclerView
    private lateinit var secondaryAdapter: FileListAdapter
    private var dualPaneEnabled: Boolean = false
    private var secondaryPath: String = ""
    private var secondarySessionId: Long = 0L
    private var secondaryOpenJob: Job? = null
    private var secondaryPollJob: Job? = null
    private var secondaryStatJob: Job? = null
    private var lastSecStatSession: Long = -1L
    private var lastSecStatFirst: Int = -1
    private var lastSecStatLast: Int = -1
    private var pendingSecStatFirst: Int = -1
    private var pendingSecStatCount: Int = 0

    // Multi-tab full independent state (path, scroll, sort, virtual archive)
    private data class TabState(
        var path: String,
        var scrollPos: Int = 0,
        var scrollOffset: Int = 0,
        var sortMode: Int = VeloxNative.SORT_NAME,
        var sortDescending: Boolean = false,
        var foldersFirst: Boolean = true,
        var archivePath: String? = null,
        var archiveInnerDir: String = ""
    )
    private val openTabs = mutableListOf<TabState>()
    private var activeTabIdx = 0
    private var isGridMode = false
    private var lastAppliedThemeMode = -1

    // Temporary Undo pill state
    private sealed class UndoAction(val label: String) {
        class MovedToTrash(val entries: List<TrashEntry>) : UndoAction("Movidos ${entries.size} a papelera")
        class RenamedBatch(val pairs: List<Pair<String, String>>) : UndoAction(
            if (pairs.size == 1) "Renombrado a ${File(pairs[0].second).name}" else "Renombrados ${pairs.size} elementos"
        )
        class MovedFiles(val pairs: List<Pair<String, String>>) : UndoAction("Movidos ${pairs.size} elementos")
    }
    private var lastUndoAction: UndoAction? = null
    private var undoHideJob: Job? = null

    // Advanced search filters + content grep state
    private var grepContentMode: Boolean = false
    private var filterTypeIdx: Int = 0 // 0=All, 1=Img, 2=Vid, 3=Aud, 4=Docs, 5=APK
    private var filterSizeIdx: Int = 0 // 0=All, 1=>1MB, 2=>10MB, 3=>50MB
    private var filterDateIdx: Int = 0 // 0=All, 1=Today, 2=7d, 3=30d
    private var privilegedModeDir: String? = null
    private val grepHitLines = HashMap<String, Long>()

    // Virtual archive folder browsing state (ZIP / TAR.GZ / TAR / 7z)
    private data class ArchiveRawEntry(val name: String, val size: Long, val isDir: Boolean, val encrypted: Boolean = false)
    private var currentArchivePath: String? = null
    private var currentArchiveInnerDir: String = ""
    private var currentArchivePassword: String = ""
    private var currentArchiveAllEntries: List<ArchiveRawEntry> = emptyList()
    private var clipboardArchiveSource: String? = null
    private var clipboardArchiveStripPrefix: String = ""
    private var clipboardArchivePassword: String = ""
    private val archivePreviewCacheDir: File by lazy { File(cacheDir, "velox_archive_preview") }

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

    private val openFolderLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val path = res.data?.getStringExtra(VeloxFileOpener.EXTRA_OPEN_PATH)
        if (!path.isNullOrEmpty() && File(path).isDirectory) {
            currentArchivePath = null
            openDirectory(path)
        }
    }

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        lastAppliedThemeMode = VeloxPrefs.themeMode(this)
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)
        showHidden = VeloxPrefs.showHidden(this)
        preferRootFastPath = VeloxPrefs.preferRootFastPath(this)
        isGridMode = VeloxPrefs.isGridMode(this)
        currentPath = if (preferRootFastPath && VeloxNative.isDataMediaAccessible()) {
            "/data/media/0"
        } else {
            primaryExternalPath
        }
        openTabs.clear()
        openTabs.add(
            TabState(
                path = currentPath,
                sortMode = sortMode,
                sortDescending = sortDescending,
                foldersFirst = foldersFirst
            )
        )
        activeTabIdx = 0

        buildUi()
        applyTelemetryVisibility()
        setupBackNavigation()
        observeTransfers()

        if (hasStorageAccess()) {
            permissionOverlay.visibility = View.GONE
            handleShortcutIntent(intent)
            lifecycleScope.launch(Dispatchers.IO) {
                TrashManager.purgeExpired30dIfEnabled(applicationContext)
                if (archivePreviewCacheDir.exists()) {
                    archivePreviewCacheDir.listFiles()?.forEach { it.delete() }
                }
            }
        } else {
            permissionOverlay.visibility = View.VISIBLE
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (hasStorageAccess()) {
            handleShortcutIntent(intent)
        }
    }

    private fun handleShortcutIntent(intent: Intent?) {
        when (intent?.action) {
            "com.velox.files.ACTION_OPEN_PINNED" -> {
                val target = intent.getStringExtra("extra_pinned_path")
                if (!target.isNullOrEmpty()) {
                    val f = File(target)
                    if (f.isDirectory) {
                        openDirectory(target)
                    } else if (f.isFile) {
                        openDirectory(f.parent ?: primaryExternalPath)
                        VeloxFileOpener.openFile(this, target)
                    } else {
                        openDirectory(currentPath)
                    }
                } else {
                    openDirectory(currentPath)
                }
            }
            "com.velox.files.ACTION_SHORTCUT_DOWNLOADS" -> {
                val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
                openDirectory(if (File(dl).exists()) dl else primaryExternalPath)
            }
            "com.velox.files.ACTION_SHORTCUT_SEARCH" -> {
                openDirectory(currentPath)
                if (searchCapsule.visibility != View.VISIBLE) toggleSearchCapsule()
                globalSearchMode = true
                searchCapsule.setChipActive(searchScopeChip, true, "Global")
            }
            "com.velox.files.ACTION_SHORTCUT_ANALYZER" -> {
                openDirectory(currentPath)
                showStorageAnalyzerDialog()
            }
            else -> openDirectory(currentPath)
        }
    }

    override fun onResume() {
        super.onResume()
        val newTheme = VeloxPrefs.themeMode(this)
        if (lastAppliedThemeMode != -1 && newTheme != lastAppliedThemeMode) {
            recreate()
            return
        }
        val newHidden = VeloxPrefs.showHidden(this)
        val hiddenChanged = newHidden != showHidden
        showHidden = newHidden
        val newPreferRoot = VeloxPrefs.preferRootFastPath(this)
        val rootPathChanged = newPreferRoot != preferRootFastPath
        preferRootFastPath = newPreferRoot
        val newGrid = VeloxPrefs.isGridMode(this)
        if (newGrid != isGridMode) {
            toggleGridMode()
        }
        applyTelemetryVisibility()
        if (hasStorageAccess()) {
            if (permissionOverlay.visibility == View.VISIBLE) {
                permissionOverlay.visibility = View.GONE
                openDirectory(currentPath)
            } else if (rootPathChanged && currentArchivePath == null) {
                val target = if (preferRootFastPath && VeloxNative.isDataMediaAccessible()) {
                    "/data/media/0"
                } else {
                    primaryExternalPath
                }
                openDirectory(target)
            } else if (hiddenChanged && currentArchivePath == null) {
                openDirectory(currentPath, preserveScroll = true)
            } else if (sessionId != 0L && currentArchivePath == null) {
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
        secondaryOpenJob?.cancel()
        secondaryPollJob?.cancel()
        secondaryStatJob?.cancel()
        if (secondarySessionId != 0L) {
            VeloxNative.closeDirectory(secondarySessionId)
            secondarySessionId = 0L
        }
        for (cached in recentSessions.values) {
            if (cached.watchId != 0L) VeloxNative.stopWatch(cached.watchId)
            if (cached.sessionId != 0L) VeloxNative.closeDirectory(cached.sessionId)
        }
        recentSessions.clear()
        if (archivePreviewCacheDir.exists()) {
            archivePreviewCacheDir.listFiles()?.forEach { it.delete() }
        }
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

        viewModePill = TextView(this).apply {
            text = if (isGridMode) "Lista" else "Grid"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setPadding(9.dpPx(), 5.dpPx(), 9.dpPx(), 5.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@MainActivity,
                FloatingPalette.CHIP_BG,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 14f,
                strokeDp = 1f
            )
            setOnClickListener { toggleGridMode() }
        }
        headerTop.addView(
            viewModePill,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 6.dpPx() }
        )

        dualPanePill = TextView(this).apply {
            text = "2×"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setPadding(9.dpPx(), 5.dpPx(), 9.dpPx(), 5.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@MainActivity,
                FloatingPalette.CHIP_BG,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 14f,
                strokeDp = 1f
            )
            setOnClickListener { toggleDualPane() }
        }
        headerTop.addView(
            dualPanePill,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 6.dpPx() }
        )

        tabsPill = TextView(this).apply {
            text = "1"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(FloatingPalette.ACCENT)
            setPadding(9.dpPx(), 5.dpPx(), 9.dpPx(), 5.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@MainActivity,
                FloatingPalette.DOCK_ACTIVE_BG,
                0x4438BDF8,
                radiusDp = 14f,
                strokeDp = 1f
            )
            setOnClickListener { showTabsDialog() }
        }
        headerTop.addView(
            tabsPill,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 6.dpPx() }
        )

        val rootsBtn = TextView(this).apply {
            text = "Inicio"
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
            setOnClickListener { showDashboardDialog() }
        }
        headerTop.addView(
            rootsBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 6.dpPx() }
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

        // 2. Full-Bleed 120/144 FPS Zero-Copy RecyclerView (with optional Dual-Pane Split-Screen)
        val isLand = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        splitContainer = LinearLayout(this).apply {
            orientation = if (isLand) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val listHost = FrameLayout(this).apply {
            layoutParams = if (isLand) {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
        }

        val spanCols = ((resources.displayMetrics.widthPixels / dp) / 120f).toInt().coerceIn(2, 4)
        layoutManager = if (isGridMode) {
            androidx.recyclerview.widget.GridLayoutManager(this, spanCols)
        } else {
            LinearLayoutManager(this)
        }
        adapter = FileListAdapter(this).apply { gridMode = isGridMode }
        recyclerView = RecyclerView(this).apply {
            this.layoutManager = this@MainActivity.layoutManager
            this.adapter = this@MainActivity.adapter
            setHasFixedSize(true)
            itemAnimator = null
            clipToPadding = false
            setPadding(0, 4.dpPx(), 0, 116.dpPx())
            setItemViewCacheSize(24)
            recycledViewPool.setMaxRecycledViews(0, 36)
            recycledViewPool.setMaxRecycledViews(1, 40)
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
        splitContainer.addView(listHost)

        secondaryDivider = View(this).apply {
            setBackgroundColor(FloatingPalette.DOCK_BORDER)
            visibility = View.GONE
        }
        splitContainer.addView(
            secondaryDivider,
            if (isLand) {
                LinearLayout.LayoutParams(2.dpPx(), ViewGroup.LayoutParams.MATCH_PARENT)
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 2.dpPx())
            }
        )

        // Secondary Dual-Pane Folder Explorer (Pane B)
        secondaryPaneContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(FloatingPalette.BG)
            layoutParams = if (isLand) {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
        }
        val secHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(FloatingPalette.SURFACE)
            setPadding(12.dpPx(), 7.dpPx(), 10.dpPx(), 7.dpPx())
        }
        secondaryTitleTv = TextView(this).apply {
            text = "Panel B"
            setTextColor(FloatingPalette.ACCENT)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun makeSecMiniBtn(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(8.dpPx(), 4.dpPx(), 8.dpPx(), 4.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@MainActivity,
                FloatingPalette.CHIP_BG,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 10f,
                strokeDp = 1f
            )
            setOnClickListener { onClick() }
        }
        secHeader.addView(secondaryTitleTv)
        secHeader.addView(makeSecMiniBtn("⬆") {
            val parent = File(secondaryPath).parent
            if (!parent.isNullOrEmpty() && File(parent).canRead()) openSecondaryDirectory(parent)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = 6.dpPx() })
        secHeader.addView(makeSecMiniBtn("⇄") { swapDualPanes() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = 6.dpPx() })
        secHeader.addView(makeSecMiniBtn("✕") { toggleDualPane() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = 6.dpPx() })
        secondaryPaneContainer.addView(secHeader)

        secondaryAdapter = FileListAdapter(object : FileListAdapter.Callbacks {
            override fun onEntryClick(entryId: Int, isDir: Boolean, category: Int, name: String, fullPath: String) {
                if (isDir) {
                    openSecondaryDirectory(fullPath)
                } else {
                    VeloxFileOpener.openFile(this@MainActivity, fullPath, category)
                }
            }

            override fun onEntryLongClick(entryId: Int, fullPath: String) {
                val nm = File(fullPath).name
                val targetName = friendlyFolderTitle(currentPath)
                FloatingMenuKit.showFloatingActionMenu(
                    this@MainActivity,
                    nm,
                    listOf(
                        FloatingMenuKit.FloatingActionItem("Copiar a Panel A ($targetName)", FloatingIcon.COPY),
                        FloatingMenuKit.FloatingActionItem("Mover a Panel A ($targetName)", FloatingIcon.CUT),
                        FloatingMenuKit.FloatingActionItem("Abrir", FloatingIcon.VIEW_MODE),
                        FloatingMenuKit.FloatingActionItem("Eliminar", FloatingIcon.DELETE, danger = true)
                    )
                ) { which ->
                    when (which) {
                        0 -> enqueueTransfer(TransferOp.CopyMove(listOf(fullPath), currentPath, isMove = false, conflictMode = 1))
                        1 -> enqueueTransfer(TransferOp.CopyMove(listOf(fullPath), currentPath, isMove = true, conflictMode = 1))
                        2 -> {
                            if (File(fullPath).isDirectory) openSecondaryDirectory(fullPath)
                            else VeloxFileOpener.openFile(this@MainActivity, fullPath)
                        }
                        3 -> confirmDeletePaths(listOf(fullPath))
                    }
                }
            }

            override fun onSelectionChanged(selectedCount: Int) {}
        })
        secondaryRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = secondaryAdapter
            setHasFixedSize(true)
            itemAnimator = null
            clipToPadding = false
            setPadding(0, 4.dpPx(), 0, 116.dpPx())
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) triggerSecondaryLazyStat()
                }
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy != 0) triggerSecondaryLazyStat()
                }
            })
        }
        secondaryPaneContainer.addView(
            secondaryRecycler,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        splitContainer.addView(secondaryPaneContainer)

        mainCol.addView(splitContainer)
        root.addView(mainCol)

        // 3. Collapsible Floating Search Capsule (Carpeta / Global Tantivy / Grep + Filtros avanzados)
        searchCapsule = FloatingSearchCapsule(
            this,
            hint = getString(R.string.search_hint),
            showNavArrows = false,
            onClose = { closeSearchCapsule() }
        ).apply {
            visibility = View.GONE
            searchScopeChip = addChip("Carpeta", activeInitially = false) { active ->
                globalSearchMode = active
                if (active && grepContentMode) {
                    grepContentMode = false
                    setChipActive(searchGrepChip, false, "Contenido")
                }
                searchScopeChip.text = if (active) "Global" else "Carpeta"
                onSearchQueryChanged(searchInput.text?.toString() ?: "")
            }
            searchGrepChip = addChip("Contenido", activeInitially = false) { active ->
                grepContentMode = active
                if (active && globalSearchMode) {
                    globalSearchMode = false
                    setChipActive(searchScopeChip, false, "Carpeta")
                }
                onSearchQueryChanged(searchInput.text?.toString() ?: "")
            }
            searchTypeChip = addChip("Tipo", activeInitially = false) { _ ->
                filterTypeIdx = (filterTypeIdx + 1) % 6
                val lbl = when (filterTypeIdx) {
                    1 -> "Imágenes"
                    2 -> "Videos"
                    3 -> "Audio"
                    4 -> "Docs"
                    5 -> "APKs"
                    else -> "Tipo"
                }
                setChipActive(searchTypeChip, filterTypeIdx != 0, lbl)
                onSearchQueryChanged(searchInput.text?.toString() ?: "")
            }
            searchSizeChip = addChip("Tamaño", activeInitially = false) { _ ->
                filterSizeIdx = (filterSizeIdx + 1) % 4
                val lbl = when (filterSizeIdx) {
                    1 -> ">1 MB"
                    2 -> ">10 MB"
                    3 -> ">50 MB"
                    else -> "Tamaño"
                }
                setChipActive(searchSizeChip, filterSizeIdx != 0, lbl)
                onSearchQueryChanged(searchInput.text?.toString() ?: "")
            }
            searchDateChip = addChip("Fecha", activeInitially = false) { _ ->
                filterDateIdx = (filterDateIdx + 1) % 4
                val lbl = when (filterDateIdx) {
                    1 -> "Hoy"
                    2 -> "7 días"
                    3 -> "30 días"
                    else -> "Fecha"
                }
                setChipActive(searchDateChip, filterDateIdx != 0, lbl)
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
        // Floating Transfer Progress Pill (ForegroundService queue + real MB/s, ETA & Cancel)
        transferPill = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = FloatingMenuKit.createCapsuleBackground(
                this@MainActivity,
                FloatingPalette.DOCK_ELEVATED,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 20f,
                strokeDp = 1f
            )
            elevation = 12f * dp
            setPadding(14.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 8.dpPx()
            }
        }
        val transferHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val transferTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 8.dpPx()
            }
        }
        transferTitleText = TextView(this).apply {
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        transferSubtitleText = TextView(this).apply {
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        transferTextCol.addView(transferTitleText)
        transferTextCol.addView(transferSubtitleText)

        transferCancelBtn = TextView(this).apply {
            text = "Cancelar"
            setTextColor(FloatingPalette.DANGER)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(10.dpPx(), 5.dpPx(), 10.dpPx(), 5.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@MainActivity,
                0x22F85149,
                0x55F85149,
                radiusDp = 12f,
                strokeDp = 1f
            )
            setOnClickListener { TransferManager.cancelActive() }
        }
        transferHeaderRow.addView(transferTextCol)
        transferHeaderRow.addView(transferCancelBtn)

        transferProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
            progressTintList = android.content.res.ColorStateList.valueOf(FloatingPalette.ACCENT)
            indeterminateTintList = android.content.res.ColorStateList.valueOf(FloatingPalette.ACCENT)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(FloatingPalette.CHIP_BG)
        }
        transferPill.addView(transferHeaderRow)
        transferPill.addView(
            transferProgressBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 4.dpPx()).apply {
                topMargin = 7.dpPx()
            }
        )
        // Temporary Floating Undo Pill (8s auto-hide after Trash / Rename / Move)
        undoPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 11f * dp
            visibility = View.GONE
            background = FloatingMenuKit.createCapsuleBackground(
                this@MainActivity,
                FloatingPalette.DOCK_ELEVATED,
                0x6638BDF8,
                radiusDp = 22f,
                strokeDp = 1f
            )
            setPadding(14.dpPx(), 7.dpPx(), 10.dpPx(), 7.dpPx())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8.dpPx() }
        }
        undoText = TextView(this).apply {
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            textSize = 12.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 12.dpPx(), 0)
        }
        val undoActionBtn = TextView(this).apply {
            text = "Deshacer"
            setTextColor(0xFF04131D.toInt())
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(12.dpPx(), 5.dpPx(), 12.dpPx(), 5.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@MainActivity,
                FloatingPalette.ACCENT,
                Color.TRANSPARENT,
                radiusDp = 14f,
                strokeDp = 0f
            )
            setOnClickListener { performUndoAction() }
        }
        undoPill.addView(undoText)
        undoPill.addView(undoActionBtn)
        bottomFloatingStack.addView(undoPill)

        bottomFloatingStack.addView(transferPill)

        bottomFloatingStack.addView(clipboardBar)

        mainFloatingDock = FloatingDock(this).apply {
            addAction(FloatingIcon.HOME, "Inicio") { showDashboardDialog() }
            searchDockBtn = addAction(FloatingIcon.SEARCH, "Buscar") { toggleSearchCapsule() }
            addAction(FloatingIcon.SORT, "Ordenar") { showSortDialog() }
            addAction(FloatingIcon.NEW_FOLDER, "Nuevo") { showCreateMenuDialog() }
            addAction(FloatingIcon.MORE, "Ajustes") {
                startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
            }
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
        grepContentMode = false
        filterTypeIdx = 0
        filterSizeIdx = 0
        filterDateIdx = 0
        searchCapsule.setChipActive(searchGrepChip, false, "Contenido")
        searchCapsule.setChipActive(searchTypeChip, false, "Tipo")
        searchCapsule.setChipActive(searchSizeChip, false, "Tamaño")
        searchCapsule.setChipActive(searchDateChip, false, "Fecha")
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
            items.add("Propiedades y Hashes")
            actions.add { showPropertiesDialog(paths[0]) }
            if (File(paths[0]).isFile) {
                items.add("Mover a Bóveda cifrada")
                actions.add {
                    startActivity(Intent(this, VaultActivity::class.java).apply {
                        putExtra(VaultActivity.EXTRA_PENDING_IMPORT_PATH, paths[0])
                    })
                }
            }
            items.add("Añadir a la pantalla de inicio")
            actions.add { pinShortcutToLauncher(paths[0]) }
        } else {
            if (paths.size == 2) {
                val f0 = File(paths[0])
                val f1 = File(paths[1])
                if ((f0.isFile && f1.isFile) || (f0.isDirectory && f1.isDirectory)) {
                    items.add(if (f0.isDirectory) "Comparar carpetas (Diff)" else "Comparar archivos (Diff)")
                    actions.add {
                        adapter.clearSelection()
                        updateSelectionBar()
                        startActivity(Intent(this, DiffActivity::class.java).apply {
                            putExtra(DiffActivity.EXTRA_PATH_A, paths[0])
                            putExtra(DiffActivity.EXTRA_PATH_B, paths[1])
                            putExtra(DiffActivity.EXTRA_IS_DIR, f0.isDirectory)
                        })
                    }
                }
            }
            items.add("Renombrar por lotes (avanzado)")
            actions.add { showBatchRenameDialog(paths) }
        }
        items.add("Comprimir en ZIP")
        actions.add { showCompressToZipDialog(paths) }
        items.add("Compartir")
        actions.add { shareSelectedPaths(paths) }

        FloatingMenuKit.showFloatingChoices(
            context = this,
            title = "${paths.size} seleccionados",
            items = items
        ) { which -> actions[which]() }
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
                if (currentArchivePath != null) {
                    if (currentArchiveInnerDir.isNotEmpty()) {
                        val trimmed = currentArchiveInnerDir.trimEnd('/')
                        val parentInner = trimmed.substringBeforeLast('/', "")
                        renderArchiveDir(if (parentInner.isEmpty()) "" else "$parentInner/")
                    } else {
                        currentArchivePath = null
                        currentArchiveInnerDir = ""
                        currentArchiveAllEntries = emptyList()
                        openDirectory(currentPath, preserveScroll = true)
                    }
                    return
                }
                if (privilegedModeDir != null) {
                    val cur = privilegedModeDir!!
                    val parent = File(cur).parent
                    if (!parent.isNullOrEmpty() && parent != cur) {
                        if (PrivilegedAccessHelper.isRestrictedAndroidPath(parent)) {
                            tryOpenRestrictedAndroidPath(parent)
                        } else {
                            privilegedModeDir = null
                            openDirectory(parent)
                        }
                        return
                    }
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

    fun openDirectory(
        path: String,
        preserveScroll: Boolean = false,
        initialScrollPos: Int = 0,
        initialScrollOffset: Int = 0
    ) {
        privilegedModeDir = null
        currentArchivePath = null
        currentArchiveInnerDir = ""
        currentArchiveAllEntries = emptyList()
        val prevScrollPos = if (preserveScroll) layoutManager.findFirstVisibleItemPosition() else initialScrollPos
        val prevScrollOffset = if (preserveScroll) (recyclerView.getChildAt(0)?.top ?: 0) else initialScrollOffset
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
                if (openTabs.isNotEmpty()) {
                    val t = openTabs[activeTabIdx.coerceIn(0, openTabs.lastIndex)]
                    t.path = path
                    t.archivePath = null
                    t.archiveInnerDir = ""
                }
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
                if (prevScrollPos > 0) {
                    layoutManager.scrollToPositionWithOffset(
                        prevScrollPos.coerceAtMost((finalVisible - 1).coerceAtLeast(0)),
                        prevScrollOffset
                    )
                } else {
                    layoutManager.scrollToPosition(0)
                }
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
                if (PrivilegedAccessHelper.isRestrictedAndroidPath(path)) {
                    tryOpenRestrictedAndroidPath(path)
                } else {
                    Toast.makeText(this@MainActivity, "No se puede abrir esta carpeta", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            val rawTotal = stats[0].toInt()
            val rawComplete = stats.getOrElse(5) { 1L } == 1L
            if (rawComplete && PrivilegedAccessHelper.isRestrictedAndroidPath(path) &&
                (rawTotal == 0 || (rawTotal <= 1 && VeloxPrefs.privilegedAccessEnabled(this@MainActivity)))
            ) {
                if (tryOpenRestrictedAndroidPath(path)) {
                    progressBar.visibility = View.GONE
                    VeloxNative.closeDirectory(newSession)
                    return@launch
                }
            }

            if (sessionId != 0L) {
                VeloxNative.closeDirectory(sessionId)
            }
            if (watchId != 0L) {
                VeloxNative.stopWatch(watchId)
                watchId = 0L
            }

            currentPath = path
            if (openTabs.isNotEmpty()) {
                val t = openTabs[activeTabIdx.coerceIn(0, openTabs.lastIndex)]
                t.path = path
                t.archivePath = null
                t.archiveInnerDir = ""
            }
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
            if (prevScrollPos > 0) {
                layoutManager.scrollToPositionWithOffset(
                    prevScrollPos.coerceAtMost((finalVisible - 1).coerceAtLeast(0)),
                    prevScrollOffset
                )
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

    private fun hasActiveSearchFilters(): Boolean =
        filterTypeIdx != 0 || filterSizeIdx != 0 || filterDateIdx != 0

    private fun matchesAdvancedFilters(path: String, sizeBytes: Long, mtimeSec: Long, isDir: Boolean): Boolean {
        if (filterTypeIdx != 0) {
            if (isDir) return false
            val cat = VeloxFileOpener.inferCategory(path)
            val ok = when (filterTypeIdx) {
                1 -> cat == VeloxNative.CAT_IMAGE
                2 -> cat == VeloxNative.CAT_VIDEO
                3 -> cat == VeloxNative.CAT_AUDIO
                4 -> cat == VeloxNative.CAT_PDF || cat == VeloxNative.CAT_WORD ||
                    cat == VeloxNative.CAT_SHEET || cat == VeloxNative.CAT_SLIDE || cat == VeloxNative.CAT_TEXT
                5 -> cat == VeloxNative.CAT_APK
                else -> true
            }
            if (!ok) return false
        }
        if (filterSizeIdx != 0) {
            if (isDir) return false
            val minBytes = when (filterSizeIdx) {
                1 -> 1L * 1024L * 1024L
                2 -> 10L * 1024L * 1024L
                3 -> 50L * 1024L * 1024L
                else -> 0L
            }
            if (sizeBytes < minBytes) return false
        }
        if (filterDateIdx != 0) {
            val nowSec = System.currentTimeMillis() / 1000L
            val maxAgeSec = when (filterDateIdx) {
                1 -> 24L * 3600L
                2 -> 7L * 24L * 3600L
                3 -> 30L * 24L * 3600L
                else -> Long.MAX_VALUE
            }
            if (mtimeSec <= 0L || (nowSec - mtimeSec) > maxAgeSec) return false
        }
        return true
    }

    private fun onSearchQueryChanged(query: String) {
        searchJob?.cancel()
        val trimmed = query.trim()

        // 1. Content Grep Mode inside current folder (Rust rayon + memchr)
        if (grepContentMode) {
            if (trimmed.length < 2) {
                if (adapter.isGlobalMode() && sessionId != 0L) {
                    val stats = VeloxNative.getDirectoryStats(sessionId)
                    adapter.attachDirectorySession(sessionId, currentPath, stats?.getOrNull(1)?.toInt() ?: 0)
                }
                return
            }
            searchJob = lifecycleScope.launch {
                delay(140L)
                progressBar.visibility = View.VISIBLE
                val lineMap = HashMap<String, Long>()
                val hits = withContext(Dispatchers.IO) {
                    VeloxNative.grepFolderContent(currentPath, trimmed, false, 300)?.mapNotNull { row ->
                        val p = row.split('|', limit = 3)
                        if (p.size < 3) return@mapNotNull null
                        val lineNoStr = p[0]
                        val lineNoLong = lineNoStr.toLongOrNull() ?: 1L
                        val snippet = p[1]
                        val fullPath = p[2]
                        val f = File(fullPath)
                        if (hasActiveSearchFilters() && !matchesAdvancedFilters(fullPath, f.length(), f.lastModified() / 1000L, false)) {
                            return@mapNotNull null
                        }
                        val displayName = "${f.name} (L$lineNoStr): $snippet"
                        lineMap["$fullPath|$displayName"] = lineNoLong
                        GlobalSearchItem(
                            isDir = false,
                            size = f.length(),
                            mtime = f.lastModified() / 1000L,
                            category = VeloxNative.CAT_TEXT,
                            name = displayName,
                            path = fullPath
                        )
                    } ?: emptyList()
                }
                grepHitLines.clear()
                grepHitLines.putAll(lineMap)
                progressBar.visibility = View.GONE
                adapter.showGlobalSearchResults(hits)
                emptyText.visibility = if (hits.isEmpty()) View.VISIBLE else View.GONE
                storageSpaceText.text = "${hits.size} coincidencia(s) de contenido"
            }
            return
        }

        // 2. Local Folder Search (fast Rust filter when no extra filters; IO filtered list when Type/Size/Date active)
        if (!globalSearchMode) {
            if (sessionId == 0L) return
            if (!hasActiveSearchFilters()) {
                if (adapter.isGlobalMode()) {
                    val stats = VeloxNative.getDirectoryStats(sessionId)
                    adapter.attachDirectorySession(sessionId, currentPath, stats?.getOrNull(1)?.toInt() ?: 0)
                }
                val vis = VeloxNative.sortAndFilterDirectory(
                    sessionId, sortMode, sortDescending, foldersFirst, trimmed
                )
                adapter.updateVisibleCount(vis)
                emptyText.visibility = if (vis == 0) View.VISIBLE else View.GONE
                triggerLazyStatForVisible()
                return
            }
            searchJob = lifecycleScope.launch {
                delay(70L)
                val qLow = trimmed.lowercase()
                val hits = withContext(Dispatchers.IO) {
                    val dir = File(currentPath)
                    dir.listFiles()?.mapNotNull { f ->
                        if (!showHidden && f.name.startsWith(".")) return@mapNotNull null
                        if (qLow.isNotEmpty() && !f.name.lowercase().contains(qLow)) return@mapNotNull null
                        val sz = if (f.isDirectory) 0L else f.length()
                        val mt = f.lastModified() / 1000L
                        if (!matchesAdvancedFilters(f.absolutePath, sz, mt, f.isDirectory)) return@mapNotNull null
                        GlobalSearchItem(
                            isDir = f.isDirectory,
                            size = sz,
                            mtime = mt,
                            category = if (f.isDirectory) VeloxNative.CAT_DIR else VeloxFileOpener.inferCategory(f.name),
                            name = f.name,
                            path = f.absolutePath
                        )
                    }?.sortedWith(compareByDescending<GlobalSearchItem> { it.isDir }.thenBy { it.name.lowercase() })
                        ?: emptyList()
                }
                adapter.showGlobalSearchResults(hits)
                emptyText.visibility = if (hits.isEmpty()) View.VISIBLE else View.GONE
                storageSpaceText.text = "${hits.size} resultado(s) filtrados"
            }
            return
        }

        // 3. Global Tantivy Index Search (with optional Type / Size / Date filters)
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
                val raw = VeloxNative.searchGlobalIndex(trimmed, 300)
                    ?.mapNotNull { GlobalSearchItem.parse(it) }
                    ?: emptyList()
                if (!hasActiveSearchFilters()) raw else raw.filter { item ->
                    matchesAdvancedFilters(item.path, item.size, item.mtime, item.isDir)
                }
            }
            val elapsedUs = (System.nanoTime() - t0) / 1000L
            adapter.showGlobalSearchResults(hits)
            emptyText.visibility = if (hits.isEmpty()) View.VISIBLE else View.GONE
            telemetryText.text =
                "Tantivy global: ${hits.size} resultados en ${Formatters.formatMicros(elapsedUs)}"
        }
    }

    private fun isBrowsableArchivePath(path: String): Boolean {
        val low = path.lowercase()
        return low.endsWith(".zip") || low.endsWith(".7z") ||
            low.endsWith(".tar.gz") || low.endsWith(".tgz") || low.endsWith(".tar") ||
            low.endsWith(".tar.xz") || low.endsWith(".txz") ||
            low.endsWith(".tar.bz2") || low.endsWith(".tbz2") ||
            low.endsWith(".tar.zst") || low.endsWith(".tzst")
    }

    override fun onEntryClick(
        entryId: Int,
        isDir: Boolean,
        category: Int,
        name: String,
        fullPath: String
    ) {
        if (privilegedModeDir != null) {
            if (isDir) {
                tryOpenRestrictedAndroidPath(fullPath)
            } else {
                openPrivilegedFilePreview(name, fullPath, category)
            }
            return
        }
        if (currentArchivePath != null) {
            if (isDir) {
                renderArchiveDir(fullPath)
            } else {
                openArchiveEntryDirectly(name, fullPath, category)
            }
            return
        }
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
                val targetLine = if (grepContentMode) grepHitLines["$fullPath|$name"] ?: 0L else 0L
                startActivity(Intent(this, TextViewerActivity::class.java).apply {
                    putExtra(TextViewerActivity.EXTRA_PATH, fullPath)
                    putExtra(TextViewerActivity.EXTRA_HEX_MODE, false)
                    if (targetLine > 0L) putExtra(TextViewerActivity.EXTRA_INITIAL_LINE, targetLine)
                })
            }
            VeloxNative.CAT_ARCHIVE -> {
                if (isBrowsableArchivePath(fullPath)) {
                    openArchiveAsFolder(fullPath)
                } else {
                    showOpenChoiceDialog(name, fullPath)
                }
            }
            VeloxNative.CAT_VIDEO, VeloxNative.CAT_AUDIO -> {
                startActivity(Intent(this, MediaPlayerActivity::class.java).apply {
                    putExtra(MediaPlayerActivity.EXTRA_PATH, fullPath)
                    putExtra(MediaPlayerActivity.EXTRA_IS_AUDIO, category == VeloxNative.CAT_AUDIO)
                })
            }
            VeloxNative.CAT_APK -> {
                if (fullPath.lowercase().endsWith(".apk")) {
                    ApkInspector.showApkFileInspector(this, fullPath)
                } else {
                    openWithSystemApp(fullPath)
                }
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
        if (privilegedModeDir != null) {
            showPrivilegedEntryActions(File(fullPath).name, fullPath)
            return
        }
        if (currentArchivePath != null) {
            showArchiveFileActionMenu(File(fullPath.trimEnd('/')).name, fullPath)
            return
        }
        val name = File(fullPath).name
        val isArchive = isBrowsableArchivePath(fullPath)

        val actionItems = mutableListOf<FloatingMenuKit.FloatingActionItem>()
        val actionHandlers = mutableListOf<() -> Unit>()

        fun addAct(label: String, icon: FloatingIcon, danger: Boolean = false, fn: () -> Unit) {
            actionItems.add(FloatingMenuKit.FloatingActionItem(label, icon, danger))
            actionHandlers.add(fn)
        }

        if (!adapter.isGlobalMode()) {
            addAct("Seleccionar varios", FloatingIcon.SELECT_ALL) {
                adapter.toggleSelection(entryId)
                updateSelectionBar()
            }
        }
        if (dualPaneEnabled && secondaryPath.isNotEmpty() && secondaryPath != currentPath) {
            val secName = friendlyFolderTitle(secondaryPath)
            addAct("Copiar a Panel B ($secName)", FloatingIcon.COPY) {
                enqueueTransfer(TransferOp.CopyMove(listOf(fullPath), secondaryPath, isMove = false, conflictMode = 1))
            }
            addAct("Mover a Panel B ($secName)", FloatingIcon.CUT) {
                enqueueTransfer(TransferOp.CopyMove(listOf(fullPath), secondaryPath, isMove = true, conflictMode = 1))
            }
        }
        if (isArchive) {
            addAct("Explorar archivo", FloatingIcon.ARCHIVE) { openArchiveAsFolder(fullPath) }
            addAct("Extraer todo aquí", FloatingIcon.PASTE) { extractFullArchiveHere(fullPath) }
        }
        addAct("Propiedades y Hashes", FloatingIcon.INFO) { showPropertiesDialog(fullPath) }
        addAct("Abrir como texto", FloatingIcon.EDIT) {
            startActivity(Intent(this, TextViewerActivity::class.java).apply {
                putExtra(TextViewerActivity.EXTRA_PATH, fullPath)
                putExtra(TextViewerActivity.EXTRA_HEX_MODE, false)
            })
        }
        addAct("Abrir en modo binario", FloatingIcon.HEX) {
            startActivity(Intent(this, TextViewerActivity::class.java).apply {
                putExtra(TextViewerActivity.EXTRA_PATH, fullPath)
                putExtra(TextViewerActivity.EXTRA_HEX_MODE, true)
            })
        }
        addAct("Renombrar", FloatingIcon.RENAME) { showRenameDialog(fullPath) }
        addAct("Copiar", FloatingIcon.COPY) {
            clipboardArchiveSource = null
            clipboardArchiveStripPrefix = ""
            clipboardPaths = listOf(fullPath)
            clipboardIsMove = false
            updateClipboardBar()
        }
        addAct("Mover / Cortar", FloatingIcon.CUT) {
            clipboardArchiveSource = null
            clipboardArchiveStripPrefix = ""
            clipboardPaths = listOf(fullPath)
            clipboardIsMove = true
            updateClipboardBar()
        }
        addAct("Comprimir (ZIP / 7z / TAR.GZ)", FloatingIcon.ARCHIVE) {
            showCompressToZipDialog(listOf(fullPath))
        }
        if (File(fullPath).isFile) {
            addAct("Mover a Bóveda cifrada", FloatingIcon.ARCHIVE) {
                startActivity(Intent(this, VaultActivity::class.java).apply {
                    putExtra(VaultActivity.EXTRA_PENDING_IMPORT_PATH, fullPath)
                })
            }
        }
        addAct("Añadir a la pantalla de inicio", FloatingIcon.HOME) {
            pinShortcutToLauncher(fullPath)
        }
        addAct("Abrir con otra app", FloatingIcon.SHARE) { openWithSystemApp(fullPath) }
        addAct("Eliminar", FloatingIcon.DELETE, danger = true) { confirmDeletePaths(listOf(fullPath)) }

        FloatingMenuKit.showFloatingActionMenu(
            context = this,
            title = name,
            items = actionItems
        ) { which -> actionHandlers[which]() }
    }

    private fun showOpenChoiceDialog(name: String, fullPath: String) {
        val options = listOf(
            "Ver como texto",
            "Ver en modo binario",
            "Abrir con otra app",
            "Propiedades y Hashes"
        )
        FloatingMenuKit.showFloatingChoices(
            context = this,
            title = name,
            items = options
        ) { which ->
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
        if (currentArchivePath != null) {
            val innerPaths = adapter.getSelectedArchivePaths()
            if (innerPaths.isEmpty()) return
            if (move && !currentArchivePath!!.lowercase().endsWith(".zip")) {
                Toast.makeText(this, "Cortar desde archivos solo está disponible para .zip (se copiará)", Toast.LENGTH_SHORT).show()
            }
            clipboardArchiveSource = currentArchivePath
            clipboardArchiveStripPrefix = currentArchiveInnerDir
            clipboardPaths = innerPaths
            clipboardIsMove = move && currentArchivePath!!.lowercase().endsWith(".zip")
            adapter.clearSelection()
            updateSelectionBar()
            updateClipboardBar()
            return
        }
        val paths = adapter.getSelectedEntryIds().mapNotNull { id ->
            VeloxNative.getEntryFullPath(sessionId, id)
        }
        if (paths.isEmpty()) return
        clipboardArchiveSource = null
        clipboardArchiveStripPrefix = ""
        clipboardPaths = paths
        clipboardIsMove = move
        adapter.clearSelection()
        updateSelectionBar()
        updateClipboardBar()
    }

    private fun executePaste(conflictModeOverride: Int? = null) {
        val sources = clipboardPaths
        if (sources.isEmpty()) return
        val openArchive = currentArchivePath
        if (openArchive != null) {
            if (clipboardArchiveSource == null && openArchive.lowercase().endsWith(".zip")) {
                val isMove = clipboardIsMove
                val innerPrefix = currentArchiveInnerDir
                clipboardPaths = emptyList()
                updateClipboardBar()
                enqueueTransfer(
                    TransferOp.AddToZip(
                        zipPath = openArchive,
                        srcPaths = sources,
                        innerPrefix = innerPrefix,
                        level = 2,
                        deleteSourcesAfter = isMove
                    )
                )
                return
            }
            Toast.makeText(this, "Navega a una carpeta real (o a un archivo .zip) para pegar", Toast.LENGTH_SHORT).show()
            return
        }
        val archiveSrc = clipboardArchiveSource
        if (archiveSrc != null) {
            val isMove = clipboardIsMove
            val strip = clipboardArchiveStripPrefix
            val pw = clipboardArchivePassword
            val destDir = currentPath
            clipboardPaths = emptyList()
            clipboardArchiveSource = null
            clipboardArchiveStripPrefix = ""
            clipboardArchivePassword = ""
            updateClipboardBar()
            enqueueTransfer(
                TransferOp.ExtractArchive(
                    archivePath = archiveSrc,
                    innerPrefixes = sources,
                    stripPrefix = strip,
                    destDir = destDir,
                    deleteFromZipAfter = isMove,
                    openDestAfter = false,
                    password = pw
                )
            )
            return
        }
        val isMove = clipboardIsMove
        val destDir = currentPath

        // Detect file collision before starting transfer and ask user how to resolve
        if (conflictModeOverride == null) {
            val hasConflict = sources.any { src ->
                val name = File(src).name
                val dst = if (destDir.endsWith('/')) "$destDir$name" else "$destDir/$name"
                src != dst && File(dst).exists()
            }
            if (hasConflict) {
                FloatingMenuKit.showFloatingChoices(
                    context = this,
                    title = "Archivo existente en destino",
                    subtitle = "Elige cómo resolver los conflictos:",
                    items = listOf(
                        "Renombrar automáticamente (recomendado)",
                        "Sobrescribir existentes",
                        "Omitir existentes"
                    )
                ) { which ->
                    val mode = when (which) {
                        0 -> 1
                        1 -> 0
                        else -> 2
                    }
                    executePaste(conflictModeOverride = mode)
                }
                return
            }
        }

        val conflictMode = conflictModeOverride ?: 1
        clipboardPaths = emptyList()
        updateClipboardBar()
        enqueueTransfer(
            TransferOp.CopyMove(
                sources = sources,
                destDir = destDir,
                isMove = isMove,
                conflictMode = conflictMode
            )
        )
    }

    private fun enqueueTransfer(op: TransferOp) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationPermRequested) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermRequested = true
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    1002
                )
            }
        }
        TransferManager.enqueue(this, op)
    }

    private fun observeTransfers() {
        lifecycleScope.launch {
            TransferManager.state.collect { snap ->
                if (snap == null) {
                    transferPill.visibility = View.GONE
                } else {
                    transferPill.visibility = View.VISIBLE
                    transferTitleText.text = if (snap.percent >= 0) {
                        "${snap.title}  •  ${snap.percent}%"
                    } else {
                        snap.title
                    }
                    transferSubtitleText.text = snap.subtitle
                    if (snap.percent < 0) {
                        if (!transferProgressBar.isIndeterminate) {
                            transferProgressBar.isIndeterminate = true
                        }
                    } else {
                        if (transferProgressBar.isIndeterminate) {
                            transferProgressBar.isIndeterminate = false
                        }
                        transferProgressBar.progress = snap.percent
                    }
                    transferCancelBtn.isEnabled = !snap.isCancelling
                    transferCancelBtn.alpha = if (snap.isCancelling) 0.45f else 1f
                }
            }
        }
        lifecycleScope.launch {
            TransferManager.completions.collect { done ->
                if (done.passwordRequired && done.retryExtractOp != null) {
                    val op = done.retryExtractOp
                    promptArchivePassword(
                        archiveName = File(op.archivePath).name,
                        wrongAttempt = op.password.isNotEmpty()
                    ) { enteredPw ->
                        if (op.archivePath == currentArchivePath) {
                            currentArchivePassword = enteredPw
                        }
                        enqueueTransfer(op.copy(password = enteredPw))
                    }
                    return@collect
                }
                if (done.success && done.movedPairs.isNotEmpty()) {
                    showUndoPill(UndoAction.MovedFiles(done.movedPairs))
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        done.message,
                        if (done.success) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
                    ).show()
                }
                if (done.success && done.modifiedArchivePath != null && done.modifiedArchivePath == currentArchivePath) {
                    openArchiveAsFolder(done.modifiedArchivePath, currentArchivePassword)
                } else if (done.success && done.openDirAfter && done.affectedDir.isNotEmpty() && File(done.affectedDir).isDirectory) {
                    openDirectory(done.affectedDir)
                } else {
                    if (currentArchivePath == null &&
                        (done.affectedDir == currentPath || done.affectedDir.startsWith(currentPath))
                    ) {
                        openDirectory(currentPath, preserveScroll = true)
                    }
                    if (dualPaneEnabled && secondaryPath.isNotEmpty() &&
                        (done.affectedDir == secondaryPath || done.affectedDir.startsWith(secondaryPath))
                    ) {
                        openSecondaryDirectory(secondaryPath)
                    }
                }
            }
        }
    }

    private fun confirmDeleteSelected() {
        val paths = adapter.getSelectedEntryIds().mapNotNull { id ->
            VeloxNative.getEntryFullPath(sessionId, id)
        }
        if (paths.isNotEmpty()) confirmDeletePaths(paths)
    }

    private fun confirmDeletePaths(paths: List<String>) {
        val useTrash = VeloxPrefs.useTrash(this)
        FloatingMenuKit.showFloatingConfirm(
            context = this,
            title = if (useTrash) "¿Mover ${paths.size} elemento(s) a la papelera?" else "¿Eliminar ${paths.size} elemento(s)?",
            message = if (useTrash) {
                "Los archivos se moverán a la papelera y podrás restaurarlos a su ruta original."
            } else {
                "Esta acción elimina los archivos de forma permanente."
            },
            positiveLabel = if (useTrash) "Mover a papelera" else "Eliminar",
            danger = !useTrash
        ) {
            lifecycleScope.launch {
                var trashedEntries: List<TrashEntry> = emptyList()
                val ok = withContext(Dispatchers.IO) {
                    if (useTrash) {
                        trashedEntries = TrashManager.moveToTrashReturningEntries(paths)
                        trashedEntries.size
                    } else {
                        val removed = ArrayList<String>(paths.size)
                        val done = paths.count { p ->
                            val del = VeloxNative.deleteEntry(p)
                            if (del) removed.add(p)
                            del
                        }
                        VeloxNative.indexBatchUpdate(removed.toTypedArray(), emptyArray())
                        done
                    }
                }
                adapter.clearSelection()
                updateSelectionBar()
                if (useTrash && trashedEntries.isNotEmpty()) {
                    showUndoPill(UndoAction.MovedToTrash(trashedEntries))
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        if (useTrash) "Movidos $ok a la papelera" else "Eliminados $ok elemento(s)",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                openDirectory(currentPath, preserveScroll = true)
            }
        }
    }

    private fun showCreateMenuDialog() {
        if (currentArchivePath != null) {
            Toast.makeText(this, "Sal del archivo comprimido para crear elementos", Toast.LENGTH_SHORT).show()
            return
        }
        FloatingMenuKit.showFloatingActionMenu(
            context = this,
            title = "Crear en ${friendlyFolderTitle(currentPath)}",
            items = listOf(
                FloatingMenuKit.FloatingActionItem("Nueva carpeta", FloatingIcon.NEW_FOLDER),
                FloatingMenuKit.FloatingActionItem("Nuevo archivo (.txt, .md, .json…)", FloatingIcon.EDIT)
            )
        ) { which ->
            when (which) {
                0 -> showCreateFolderDialog()
                1 -> showCreateFileDialog()
            }
        }
    }

    private fun showCreateFileDialog() {
        lateinit var nameEdit: EditText
        var selectedExt = ".txt"
        val exts = listOf(".txt", ".md", ".json", ".kt", ".py", ".html")

        FloatingMenuKit.showFloatingCustom(
            context = this,
            title = "Nuevo archivo",
            subtitle = "Se abrirá directamente en el editor de texto.",
            positiveLabel = "Crear y editar",
            negativeLabel = "Cancelar",
            onPositive = { dlg ->
                var name = nameEdit.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) name = "nota$selectedExt"
                if (!name.contains('.')) name += selectedExt
                dlg.dismiss()
                val dst = if (currentPath.endsWith('/')) "$currentPath$name" else "$currentPath/$name"
                lifecycleScope.launch {
                    val created = withContext(Dispatchers.IO) {
                        try {
                            val f = File(dst)
                            if (f.exists()) false else {
                                f.createNewFile()
                                VeloxNative.indexUpsertPath(dst)
                                true
                            }
                        } catch (_: Throwable) {
                            false
                        }
                    }
                    if (created) {
                        openDirectory(currentPath, preserveScroll = true)
                        startActivity(Intent(this@MainActivity, TextViewerActivity::class.java).apply {
                            putExtra(TextViewerActivity.EXTRA_PATH, dst)
                            putExtra(TextViewerActivity.EXTRA_HEX_MODE, false)
                            putExtra(TextViewerActivity.EXTRA_START_IN_EDIT, true)
                        })
                    } else {
                        Toast.makeText(this@MainActivity, "No se pudo crear (¿ya existe?)", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        ) { body, _ ->
            nameEdit = EditText(this).apply {
                hint = "Nombre del archivo (ej. notas.md)"
                setText("notas.txt")
                setSingleLine(true)
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                setHintTextColor(FloatingPalette.TEXT_SECONDARY)
                setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@MainActivity, FloatingPalette.CHIP_BG, FloatingPalette.DOCK_BORDER, radiusDp = 12f, strokeDp = 1f
                )
            }
            body.addView(nameEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            val chipScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
            val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val chipViews = ArrayList<TextView>()
            fun refreshChips() {
                chipViews.forEachIndexed { i, tv ->
                    val sel = exts[i] == selectedExt
                    tv.setTextColor(if (sel) 0xFF04131D.toInt() else FloatingPalette.TEXT_PRIMARY)
                    tv.background = FloatingMenuKit.createCapsuleBackground(
                        this@MainActivity,
                        if (sel) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
                        Color.TRANSPARENT, radiusDp = 12f, strokeDp = 0f
                    )
                }
            }
            exts.forEach { ext ->
                val tv = TextView(this).apply {
                    text = ext
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(10.dpPx(), 6.dpPx(), 10.dpPx(), 6.dpPx())
                    setOnClickListener {
                        selectedExt = ext
                        val cur = nameEdit.text?.toString().orEmpty()
                        val stem = cur.substringBeforeLast('.', cur).ifEmpty { "notas" }
                        nameEdit.setText("$stem$ext")
                        nameEdit.setSelection(stem.length)
                        refreshChips()
                    }
                }
                chipViews.add(tv)
                chipRow.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = 6.dpPx()
                })
            }
            refreshChips()
            chipScroll.addView(chipRow)
            body.addView(chipScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 10.dpPx()
            })
        }
    }

    private fun showCreateFolderDialog() {
        FloatingMenuKit.showFloatingInput(
            context = this,
            title = "Nueva carpeta",
            hint = "Nombre de la carpeta",
            positiveLabel = "Crear"
        ) { raw ->
            val name = raw.trim()
            if (name.isNotEmpty()) {
                val dst = if (currentPath.endsWith('/')) "$currentPath$name" else "$currentPath/$name"
                if (VeloxNative.createDirectory(dst)) {
                    lifecycleScope.launch(Dispatchers.IO) { VeloxNative.indexUpsertPath(dst) }
                    openDirectory(currentPath, preserveScroll = true)
                } else {
                    Toast.makeText(this, "No se pudo crear la carpeta", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showRenameDialog(fullPath: String) {
        val file = File(fullPath)
        FloatingMenuKit.showFloatingInput(
            context = this,
            title = "Renombrar",
            hint = "Nuevo nombre",
            initialText = file.name,
            positiveLabel = "Guardar"
        ) { raw ->
            val newName = raw.trim()
            val parent = file.parent ?: return@showFloatingInput
            if (newName.isNotEmpty() && newName != file.name) {
                val dst = if (parent.endsWith('/')) "$parent$newName" else "$parent/$newName"
                if (VeloxNative.renameEntry(fullPath, dst)) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        VeloxNative.indexBatchUpdate(arrayOf(fullPath), arrayOf(dst))
                    }
                    showUndoPill(UndoAction.RenamedBatch(listOf(fullPath to dst)))
                    openDirectory(currentPath, preserveScroll = true)
                } else {
                    Toast.makeText(this, "Error al renombrar", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showBatchRenameDialog(paths: List<String>) {
        // Modes: 0=Buscar y reemplazar, 1=Prefijo/Sufijo, 2=Numeración, 3=Extensión, 4=Mayús./Minús.
        var mode = 0
        var caseVariant = 0 // 0=minúsculas, 1=MAYÚSCULAS, 2=Título
        lateinit var fieldA: EditText
        lateinit var fieldB: EditText
        lateinit var previewTv: TextView

        fun computeNewName(oldPath: String, index: Int): String {
            val f = File(oldPath)
            val isDir = f.isDirectory
            val origName = f.name
            val ext = if (!isDir && origName.contains('.')) origName.substringAfterLast('.') else ""
            val stem = if (ext.isNotEmpty()) origName.removeSuffix(".$ext") else origName
            val a = fieldA.text?.toString().orEmpty()
            val b = fieldB.text?.toString().orEmpty()
            val withExt: (String) -> String = { s -> if (ext.isNotEmpty()) "$s.$ext" else s }

            return when (mode) {
                0 -> { // Buscar y reemplazar
                    if (a.isEmpty()) origName else origName.replace(a, b, ignoreCase = false)
                }
                1 -> { // Prefijo / Sufijo
                    withExt("$a$stem$b")
                }
                2 -> { // Numeración personalizada
                    val startNum = b.trim().toIntOrNull() ?: 1
                    val num = (startNum + index).toString().padStart(3, '0')
                    val pref = a.ifEmpty { "Archivo_" }
                    withExt("$pref$num")
                }
                3 -> { // Cambiar extensión
                    val newExt = a.trim().trimStart('.')
                    if (isDir) origName else if (newExt.isEmpty()) stem else "$stem.$newExt"
                }
                else -> { // Mayúsculas / Minúsculas
                    val transformed = when (caseVariant) {
                        0 -> stem.lowercase()
                        1 -> stem.uppercase()
                        else -> stem.split(' ', '_', '-').joinToString(" ") { w ->
                            w.lowercase().replaceFirstChar { it.uppercase() }
                        }
                    }
                    if (ext.isNotEmpty()) "$transformed.${ext.lowercase()}" else transformed
                }
            }
        }

        fun refreshPreview() {
            val sb = StringBuilder()
            val sample = paths.take(5)
            sample.forEachIndexed { idx, p ->
                val oldN = File(p).name
                val newN = computeNewName(p, idx)
                sb.append(oldN).append("  →  ").append(newN)
                if (idx < sample.lastIndex) sb.append('\n')
            }
            if (paths.size > 5) sb.append("\n… y ${paths.size - 5} más")
            previewTv.text = sb.toString()
        }

        FloatingMenuKit.showFloatingCustom(
            context = this,
            title = "Renombrado avanzado (${paths.size})",
            positiveLabel = "Aplicar",
            negativeLabel = "Cancelar",
            onPositive = { dlg ->
                val plan = paths.mapIndexedNotNull { idx, oldPath ->
                    val f = File(oldPath)
                    val parent = f.parent ?: return@mapIndexedNotNull null
                    val newName = computeNewName(oldPath, idx).trim()
                    if (newName.isEmpty() || newName == f.name || newName.contains('/')) return@mapIndexedNotNull null
                    val dst = if (parent.endsWith('/')) "$parent$newName" else "$parent/$newName"
                    oldPath to dst
                }
                dlg.dismiss()
                if (plan.isEmpty()) {
                    Toast.makeText(this, "No hay cambios que aplicar", Toast.LENGTH_SHORT).show()
                    return@showFloatingCustom
                }
                lifecycleScope.launch {
                    val applied = withContext(Dispatchers.IO) {
                        val donePairs = ArrayList<Pair<String, String>>(plan.size)
                        val removed = ArrayList<String>(plan.size)
                        val upserted = ArrayList<String>(plan.size)
                        for ((oldP, newP) in plan) {
                            if (!File(newP).exists() && VeloxNative.renameEntry(oldP, newP)) {
                                donePairs.add(oldP to newP)
                                removed.add(oldP)
                                upserted.add(newP)
                            }
                        }
                        if (removed.isNotEmpty()) {
                            VeloxNative.indexBatchUpdate(removed.toTypedArray(), upserted.toTypedArray())
                        }
                        donePairs
                    }
                    adapter.clearSelection()
                    updateSelectionBar()
                    if (applied.isNotEmpty()) {
                        showUndoPill(UndoAction.RenamedBatch(applied))
                    } else {
                        Toast.makeText(this@MainActivity, "No se pudo renombrar (¿colisiones?)", Toast.LENGTH_SHORT).show()
                    }
                    openDirectory(currentPath, preserveScroll = true)
                }
            }
        ) { body, _ ->
            fun makeInput(hint: String): EditText = EditText(this).apply {
                this.hint = hint
                setSingleLine(true)
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                setHintTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setPadding(12.dpPx(), 9.dpPx(), 12.dpPx(), 9.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@MainActivity, FloatingPalette.CHIP_BG, FloatingPalette.DOCK_BORDER, radiusDp = 12f, strokeDp = 1f
                )
            }

            val modeLabels = listOf("Reemplazar", "Pref./Suf.", "Numerar", "Extensión", "Mayús./Min.")
            val modeScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
            val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val modeBtns = ArrayList<TextView>()
            val caseRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                visibility = View.GONE
            }
            val caseLabels = listOf("minúsculas", "MAYÚSCULAS", "Título")
            val caseBtns = ArrayList<TextView>()

            fieldA = makeInput("Buscar texto…")
            fieldB = makeInput("Reemplazar por…")

            fun refreshCaseChips() {
                caseBtns.forEachIndexed { idx, tv ->
                    val sel = idx == caseVariant
                    tv.setTextColor(if (sel) 0xFF04131D.toInt() else FloatingPalette.TEXT_PRIMARY)
                    tv.background = FloatingMenuKit.createCapsuleBackground(
                        this@MainActivity,
                        if (sel) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
                        Color.TRANSPARENT, radiusDp = 12f, strokeDp = 0f
                    )
                }
            }

            fun refreshModeUi() {
                modeBtns.forEachIndexed { idx, tv ->
                    val sel = idx == mode
                    tv.setTextColor(if (sel) 0xFF04131D.toInt() else FloatingPalette.TEXT_PRIMARY)
                    tv.background = FloatingMenuKit.createCapsuleBackground(
                        this@MainActivity,
                        if (sel) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
                        Color.TRANSPARENT, radiusDp = 12f, strokeDp = 0f
                    )
                }
                when (mode) {
                    0 -> {
                        fieldA.visibility = View.VISIBLE; fieldA.hint = "Texto a buscar"
                        fieldB.visibility = View.VISIBLE; fieldB.hint = "Reemplazar por (vacío para borrar)"
                        caseRow.visibility = View.GONE
                    }
                    1 -> {
                        fieldA.visibility = View.VISIBLE; fieldA.hint = "Prefijo (al inicio)"
                        fieldB.visibility = View.VISIBLE; fieldB.hint = "Sufijo (antes de la extensión)"
                        caseRow.visibility = View.GONE
                    }
                    2 -> {
                        fieldA.visibility = View.VISIBLE; fieldA.hint = "Prefijo (ej. Foto_)"
                        fieldB.visibility = View.VISIBLE; fieldB.hint = "Número inicial (ej. 1)"
                        caseRow.visibility = View.GONE
                    }
                    3 -> {
                        fieldA.visibility = View.VISIBLE; fieldA.hint = "Nueva extensión (ej. jpg)"
                        fieldB.visibility = View.GONE
                        caseRow.visibility = View.GONE
                    }
                    else -> {
                        fieldA.visibility = View.GONE
                        fieldB.visibility = View.GONE
                        caseRow.visibility = View.VISIBLE
                        refreshCaseChips()
                    }
                }
                refreshPreview()
            }

            modeLabels.forEachIndexed { idx, lbl ->
                val tv = TextView(this).apply {
                    text = lbl
                    textSize = 11.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(10.dpPx(), 6.dpPx(), 10.dpPx(), 6.dpPx())
                    setOnClickListener {
                        mode = idx
                        fieldA.setText("")
                        fieldB.setText("")
                        refreshModeUi()
                    }
                }
                modeBtns.add(tv)
                modeRow.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = 6.dpPx()
                })
            }
            modeScroll.addView(modeRow)
            body.addView(modeScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 10.dpPx()
            })

            caseLabels.forEachIndexed { idx, lbl ->
                val tv = TextView(this).apply {
                    text = lbl
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(10.dpPx(), 6.dpPx(), 10.dpPx(), 6.dpPx())
                    setOnClickListener {
                        caseVariant = idx
                        refreshCaseChips()
                        refreshPreview()
                    }
                }
                caseBtns.add(tv)
                caseRow.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = 6.dpPx()
                })
            }

            body.addView(fieldA, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 8.dpPx()
            })
            body.addView(fieldB, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 8.dpPx()
            })
            body.addView(caseRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 8.dpPx()
            })

            body.addView(TextView(this).apply {
                text = "VISTA PREVIA EN VIVO"
                setTextColor(FloatingPalette.ACCENT)
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(2.dpPx(), 4.dpPx(), 2.dpPx(), 4.dpPx())
            })
            previewTv = TextView(this).apply {
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setPadding(10.dpPx(), 8.dpPx(), 10.dpPx(), 8.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@MainActivity, FloatingPalette.BG, FloatingPalette.DOCK_BORDER, radiusDp = 10f, strokeDp = 1f
                )
            }
            body.addView(previewTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            val watcher = object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { refreshPreview() }
            }
            fieldA.addTextChangedListener(watcher)
            fieldB.addTextChangedListener(watcher)
            refreshModeUi()
        }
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
            FloatingMenuKit.showFloatingInfo(
                context = this@MainActivity,
                title = "Propiedades",
                message = msg,
                extraActionLabel = if (!isDir) "Calcular SHA-256" else null,
                onExtraAction = if (!isDir) {
                    { showHashesDialog(fullPath) }
                } else null
            )
        }
    }

    private fun showHashesDialog(fullPath: String) {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val hashes = withContext(Dispatchers.IO) { VeloxNative.computeFileHashes(fullPath) }
            progressBar.visibility = View.GONE
            if (hashes == null || hashes.size < 2) {
                Toast.makeText(this@MainActivity, "No se pudieron calcular los hashes", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val sha1 = hashes[0]
            val sha256 = hashes[1]
            FloatingMenuKit.showFloatingInfo(
                context = this@MainActivity,
                title = "Verificador de Hashes",
                message = "Archivo: ${File(fullPath).name}\n\nSHA-1:\n$sha1\n\nSHA-256:\n$sha256",
                extraActionLabel = "Copiar SHA-256"
            ) {
                val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("SHA-256", sha256))
                Toast.makeText(this@MainActivity, "SHA-256 copiado", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun promptArchivePassword(
        archiveName: String,
        wrongAttempt: Boolean = false,
        onPassword: (String) -> Unit
    ) {
        FloatingMenuKit.showFloatingInput(
            context = this,
            title = "Archivo protegido",
            subtitle = if (wrongAttempt) "Contraseña incorrecta. Intenta de nuevo para $archiveName:" else "Introduce la contraseña de $archiveName:",
            hint = "Contraseña",
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
            positiveLabel = "Desbloquear"
        ) { pw ->
            if (pw.isNotEmpty()) onPassword(pw)
        }
    }

    private fun openArchiveAsFolder(archivePath: String, password: String = "") {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val raw = withContext(Dispatchers.IO) {
                VeloxNative.listArchiveEntriesWithPassword(archivePath, password)
            }
            progressBar.visibility = View.GONE
            if (raw == null) {
                Toast.makeText(this@MainActivity, "No se pudo abrir el archivo comprimido", Toast.LENGTH_LONG).show()
                return@launch
            }
            if (raw.size == 1 && raw[0] == VeloxNative.ARCHIVE_SENTINEL_PASSWORD_REQUIRED) {
                promptArchivePassword(File(archivePath).name, wrongAttempt = password.isNotEmpty()) { entered ->
                    openArchiveAsFolder(archivePath, entered)
                }
                return@launch
            }
            val parsed = raw.mapNotNull { row ->
                val parts = row.split('|', limit = 5)
                if (parts.size < 5) return@mapNotNull null
                val isD = parts[0] == "1"
                val sz = parts[1].toLongOrNull() ?: 0L
                val enc = parts[3] == "1"
                val nm = parts[4]
                ArchiveRawEntry(nm, sz, isD, enc)
            }
            currentArchivePath = archivePath
            currentArchivePassword = password
            currentArchiveAllEntries = parsed
            renderArchiveDir("")
        }
    }

    /**
     * Extracts ONLY the tapped entry from ZIP/7z/TAR into a private temporary file and opens it
     * directly in the corresponding Velox viewer without forcing a full archive extraction.
     */
    private fun openArchiveEntryDirectly(
        name: String,
        innerPath: String,
        category: Int,
        passwordOverride: String? = null
    ) {
        val archivePath = currentArchivePath ?: return
        val entryInfo = currentArchiveAllEntries.firstOrNull { it.name == innerPath }
        val pw = passwordOverride ?: currentArchivePassword
        if (entryInfo?.encrypted == true && pw.isEmpty()) {
            promptArchivePassword(File(archivePath).name, wrongAttempt = false) { entered ->
                currentArchivePassword = entered
                openArchiveEntryDirectly(name, innerPath, category, entered)
            }
            return
        }

        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val destFile = File(archivePreviewCacheDir, "${innerPath.hashCode().toUInt()}_$safeName")
            val res = withContext(Dispatchers.IO) {
                if (!archivePreviewCacheDir.exists()) archivePreviewCacheDir.mkdirs()
                VeloxNative.extractSingleArchiveEntry(archivePath, innerPath, destFile.absolutePath, pw)
            }
            progressBar.visibility = View.GONE
            when {
                res == VeloxNative.ARCHIVE_ERR_PASSWORD_REQUIRED -> {
                    currentArchivePassword = ""
                    promptArchivePassword(File(archivePath).name, wrongAttempt = pw.isNotEmpty()) { entered ->
                        currentArchivePassword = entered
                        openArchiveEntryDirectly(name, innerPath, category, entered)
                    }
                }
                res >= 0L && destFile.isFile -> {
                    VeloxFileOpener.openFile(this@MainActivity, destFile.absolutePath, category)
                }
                else -> {
                    Toast.makeText(this@MainActivity, "No se pudo previsualizar '$name'", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun renderArchiveDir(innerDir: String) {
        val archivePath = currentArchivePath ?: return
        currentArchiveInnerDir = innerDir
        val archiveName = File(archivePath).name
        titleText.text = if (innerDir.isEmpty()) archiveName else File(innerDir.trimEnd('/')).name

        // Build direct children (virtual subdirectories + files) of `innerDir`
        val dirsMap = LinkedHashMap<String, FileListAdapter.VirtualArchiveEntry>()
        val filesList = ArrayList<FileListAdapter.VirtualArchiveEntry>()
        var nextId = 1

        for (e in currentArchiveAllEntries) {
            if (!e.name.startsWith(innerDir)) continue
            val rel = e.name.removePrefix(innerDir)
            if (rel.isEmpty()) continue
            val slash = rel.indexOf('/')
            if (slash >= 0) {
                val dirName = rel.substring(0, slash)
                val dirKey = "$innerDir$dirName/"
                if (dirName.isNotEmpty() && !dirsMap.containsKey(dirKey)) {
                    dirsMap[dirKey] = FileListAdapter.VirtualArchiveEntry(
                        id = nextId++,
                        name = dirName,
                        innerPath = dirKey,
                        isDir = true,
                        size = 0L,
                        category = VeloxNative.CAT_BINARY
                    )
                }
            } else if (!e.isDir) {
                filesList.add(
                    FileListAdapter.VirtualArchiveEntry(
                        id = nextId++,
                        name = rel,
                        innerPath = e.name,
                        isDir = false,
                        size = e.size,
                        category = classifyExtensionForArchive(rel)
                    )
                )
            }
        }
        val combined = ArrayList<FileListAdapter.VirtualArchiveEntry>(dirsMap.size + filesList.size)
        combined.addAll(dirsMap.values.sortedBy { it.name.lowercase() })
        combined.addAll(filesList.sortedBy { it.name.lowercase() })

        adapter.showArchiveEntries(combined)
        emptyText.visibility = if (combined.isEmpty()) View.VISIBLE else View.GONE
        storageSpaceText.text = "${combined.size} elementos en $archiveName"
        rebuildArchiveBreadcrumbs(archiveName, innerDir)
    }

    private fun classifyExtensionForArchive(name: String): Int {
        return when (File(name).extension.lowercase()) {
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "avif" -> VeloxNative.CAT_IMAGE
            "pdf" -> VeloxNative.CAT_PDF
            "doc", "docx" -> VeloxNative.CAT_WORD
            "xls", "xlsx", "xlsm", "xlsb", "ods", "csv", "tsv" -> VeloxNative.CAT_SHEET
            "ppt", "pptx", "ppsx" -> VeloxNative.CAT_SLIDE
            "mp4", "mkv", "webm", "mov", "avi" -> VeloxNative.CAT_VIDEO
            "mp3", "wav", "flac", "ogg", "m4a", "aac" -> VeloxNative.CAT_AUDIO
            "zip", "7z", "tar", "gz", "tgz", "rar" -> VeloxNative.CAT_ARCHIVE
            "apk" -> VeloxNative.CAT_APK
            "txt", "md", "json", "xml", "kt", "rs", "java", "py", "js", "ts", "html", "css", "log", "yaml", "yml", "toml", "sh", "sql", "c", "cpp", "h" -> VeloxNative.CAT_TEXT
            else -> VeloxNative.CAT_BINARY
        }
    }

    private fun rebuildArchiveBreadcrumbs(archiveName: String, innerDir: String) {
        breadcrumbContainer.removeAllViews()
        fun addCrumb(label: String, isLast: Boolean, onClick: () -> Unit) {
            breadcrumbContainer.addView(TextView(this).apply {
                text = label
                setTextColor(if (isLast) FloatingPalette.ACCENT else 0xFFC9D1D9.toInt())
                textSize = 12.5f
                typeface = if (isLast) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(8.dpPx(), 4.dpPx(), 8.dpPx(), 4.dpPx())
                background = GradientDrawable().apply {
                    setColor(if (isLast) 0xFF1A2B3C.toInt() else 0xFF1B222C.toInt())
                    cornerRadius = 7f * dp
                }
                setOnClickListener { onClick() }
            })
            if (!isLast) {
                breadcrumbContainer.addView(TextView(this).apply {
                    text = " › "
                    setTextColor(0xFF484F58.toInt())
                    textSize = 13f
                })
            }
        }
        addCrumb("Salir", false) {
            currentArchivePath = null
            currentArchiveInnerDir = ""
            currentArchivePassword = ""
            currentArchiveAllEntries = emptyList()
            openDirectory(currentPath, preserveScroll = true)
        }
        val parts = innerDir.split('/').filter { it.isNotEmpty() }
        addCrumb(archiveName, parts.isEmpty()) { renderArchiveDir("") }
        var acc = ""
        parts.forEachIndexed { i, seg ->
            acc += "$seg/"
            val target = acc
            addCrumb(seg, i == parts.lastIndex) { renderArchiveDir(target) }
        }
        breadcrumbScroll.post { breadcrumbScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun showArchiveFileActionMenu(name: String, innerPath: String) {
        val archivePath = currentArchivePath ?: return
        val isZip = archivePath.lowercase().endsWith(".zip")
        val isDirEntry = innerPath.endsWith("/")
        val items = mutableListOf<FloatingMenuKit.FloatingActionItem>()
        val handlers = mutableListOf<() -> Unit>()

        if (!isDirEntry) {
            items.add(FloatingMenuKit.FloatingActionItem("Abrir directamente", FloatingIcon.VIEW_MODE))
            handlers.add {
                openArchiveEntryDirectly(name, innerPath, classifyExtensionForArchive(name))
            }
        }
        items.add(FloatingMenuKit.FloatingActionItem("Copiar fuera del archivo", FloatingIcon.COPY))
        handlers.add {
            clipboardArchiveSource = archivePath
            clipboardArchiveStripPrefix = currentArchiveInnerDir
            clipboardArchivePassword = currentArchivePassword
            clipboardPaths = listOf(innerPath)
            clipboardIsMove = false
            updateClipboardBar()
            Toast.makeText(this, "Copiado. Navega a una carpeta real y pulsa Pegar.", Toast.LENGTH_SHORT).show()
        }
        if (isZip) {
            items.add(FloatingMenuKit.FloatingActionItem("Cortar y mover fuera del ZIP", FloatingIcon.CUT))
            handlers.add {
                clipboardArchiveSource = archivePath
                clipboardArchiveStripPrefix = currentArchiveInnerDir
                clipboardArchivePassword = currentArchivePassword
                clipboardPaths = listOf(innerPath)
                clipboardIsMove = true
                updateClipboardBar()
                Toast.makeText(this, "Cortado del ZIP. Navega a una carpeta real y pulsa Pegar.", Toast.LENGTH_SHORT).show()
            }
        }
        items.add(FloatingMenuKit.FloatingActionItem("Extraer todo el archivo", FloatingIcon.PASTE))
        handlers.add { extractFullArchiveHere(archivePath) }
        if (isZip) {
            items.add(FloatingMenuKit.FloatingActionItem("Renombrar dentro del ZIP", FloatingIcon.RENAME))
            handlers.add {
                FloatingMenuKit.showFloatingInput(
                    context = this,
                    title = "Renombrar en ZIP",
                    hint = "Nuevo nombre",
                    initialText = name,
                    positiveLabel = "Renombrar"
                ) { raw ->
                    val newName = raw.trim().replace('/', '_')
                    if (newName.isEmpty() || newName == name) return@showFloatingInput
                    val newInner = "$currentArchiveInnerDir$newName" + if (isDirEntry) "/" else ""
                    progressBar.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val cnt = withContext(Dispatchers.IO) {
                            VeloxNative.renameZipEntry(archivePath, innerPath, newInner)
                        }
                        progressBar.visibility = View.GONE
                        if (cnt > 0L) {
                            Toast.makeText(this@MainActivity, "Renombrado en ZIP", Toast.LENGTH_SHORT).show()
                            openArchiveAsFolder(archivePath, currentArchivePassword)
                        } else {
                            Toast.makeText(this@MainActivity, "No se pudo renombrar en ZIP", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            items.add(FloatingMenuKit.FloatingActionItem("Eliminar del ZIP", FloatingIcon.DELETE, danger = true))
            handlers.add {
                FloatingMenuKit.showFloatingConfirm(
                    context = this,
                    title = "¿Eliminar del ZIP?",
                    message = "Se eliminará '$name' dentro de ${File(archivePath).name}.",
                    positiveLabel = "Eliminar",
                    danger = true
                ) {
                    progressBar.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val rem = withContext(Dispatchers.IO) {
                            VeloxNative.deleteZipEntries(archivePath, arrayOf(innerPath))
                        }
                        progressBar.visibility = View.GONE
                        if (rem > 0L) {
                            Toast.makeText(this@MainActivity, "Eliminado del ZIP", Toast.LENGTH_SHORT).show()
                            openArchiveAsFolder(archivePath, currentArchivePassword)
                        } else {
                            Toast.makeText(this@MainActivity, "No se pudo eliminar del ZIP", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        FloatingMenuKit.showFloatingActionMenu(this, name, items) { which -> handlers[which]() }
    }

    private fun extractFullArchiveHere(archivePath: String) {
        val parent = File(archivePath).parent ?: currentPath
        val baseName = File(archivePath).nameWithoutExtension.removeSuffix(".tar").ifEmpty { "extraido" }
        val dest = if (parent.endsWith('/')) "$parent$baseName" else "$parent/$baseName"
        val pw = if (archivePath == currentArchivePath) currentArchivePassword else ""
        enqueueTransfer(
            TransferOp.ExtractArchive(
                archivePath = archivePath,
                innerPrefixes = emptyList(),
                stripPrefix = "",
                destDir = dest,
                deleteFromZipAfter = false,
                openDestAfter = true,
                password = pw
            )
        )
    }

    private fun showCompressToZipDialog(paths: List<String>) {
        var selectedFormat = 0 // 0=ZIP, 1=TAR.GZ, 2=7z
        var selectedLevel = 2  // 0=Store, 1=Fast, 2=Normal, 3=Max
        val base = if (paths.size == 1) File(paths[0]).nameWithoutExtension.ifEmpty { "archivo" } else "archivo"

        lateinit var nameEdit: EditText
        var passwordEdit: EditText? = null
        var passwordSection: LinearLayout? = null
        fun extFor(fmt: Int) = when (fmt) {
            1 -> ".tar.gz"
            2 -> ".7z"
            else -> ".zip"
        }

        FloatingMenuKit.showFloatingCustom(
            context = this,
            title = "Comprimir ${paths.size} elemento(s)",
            positiveLabel = "Comprimir",
            negativeLabel = "Cancelar",
            onPositive = { dlg ->
                var name = nameEdit.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) name = base
                val expectedExt = extFor(selectedFormat)
                if (!name.lowercase().endsWith(expectedExt)) name += expectedExt
                val pw = if (selectedFormat != 1) passwordEdit?.text?.toString().orEmpty() else ""
                dlg.dismiss()
                val dest = if (currentPath.endsWith('/')) "$currentPath$name" else "$currentPath/$name"
                adapter.clearSelection()
                updateSelectionBar()
                enqueueTransfer(
                    TransferOp.CompressArchive(
                        srcPaths = paths,
                        destPath = dest,
                        format = selectedFormat,
                        level = selectedLevel,
                        password = pw
                    )
                )
            }
        ) { body, _ ->
            nameEdit = EditText(this).apply {
                setText("$base.zip")
                setSingleLine(true)
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                setHintTextColor(FloatingPalette.TEXT_SECONDARY)
                setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@MainActivity,
                    FloatingPalette.CHIP_BG,
                    FloatingPalette.DOCK_BORDER,
                    radiusDp = 12f,
                    strokeDp = 1f
                )
            }
            body.addView(nameEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            body.addView(TextView(this).apply {
                text = "Formato"
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, 12.dpPx(), 0, 6.dpPx())
            })
            val fmtRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val fmtLabels = listOf("ZIP", "TAR.GZ", "7-Zip (.7z)")
            val fmtBtns = ArrayList<TextView>()
            fun refreshFmtChips() {
                fmtBtns.forEachIndexed { idx, tv ->
                    val sel = idx == selectedFormat
                    tv.setTextColor(if (sel) 0xFF04131D.toInt() else FloatingPalette.TEXT_PRIMARY)
                    tv.background = FloatingMenuKit.createCapsuleBackground(
                        this@MainActivity,
                        if (sel) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
                        Color.TRANSPARENT,
                        radiusDp = 14f,
                        strokeDp = 0f
                    )
                }
                passwordSection?.visibility = if (selectedFormat == 1) View.GONE else View.VISIBLE
            }
            fmtLabels.forEachIndexed { idx, lbl ->
                val tv = TextView(this).apply {
                    text = lbl
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(12.dpPx(), 7.dpPx(), 12.dpPx(), 7.dpPx())
                    setOnClickListener {
                        selectedFormat = idx
                        val cur = nameEdit.text?.toString().orEmpty()
                            .removeSuffix(".zip").removeSuffix(".tar.gz").removeSuffix(".7z")
                        nameEdit.setText("$cur${extFor(idx)}")
                        refreshFmtChips()
                    }
                }
                fmtBtns.add(tv)
                fmtRow.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = 8.dpPx()
                })
            }
            body.addView(fmtRow)

            body.addView(TextView(this).apply {
                text = "Nivel de compresión"
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, 12.dpPx(), 0, 6.dpPx())
            })
            val lvlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val lvlLabels = listOf("Sin comp.", "Rápida", "Normal", "Máxima")
            val lvlBtns = ArrayList<TextView>()
            fun refreshLvlChips() {
                lvlBtns.forEachIndexed { idx, tv ->
                    val sel = idx == selectedLevel
                    tv.setTextColor(if (sel) 0xFF04131D.toInt() else FloatingPalette.TEXT_PRIMARY)
                    tv.background = FloatingMenuKit.createCapsuleBackground(
                        this@MainActivity,
                        if (sel) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
                        Color.TRANSPARENT,
                        radiusDp = 14f,
                        strokeDp = 0f
                    )
                }
            }
            lvlLabels.forEachIndexed { idx, lbl ->
                val tv = TextView(this).apply {
                    text = lbl
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(10.dpPx(), 7.dpPx(), 10.dpPx(), 7.dpPx())
                    setOnClickListener {
                        selectedLevel = idx
                        refreshLvlChips()
                    }
                }
                lvlBtns.add(tv)
                lvlRow.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = 6.dpPx()
                })
            }
            refreshLvlChips()
            body.addView(lvlRow)

            // Optional AES-256 Password (ZIP / 7z)
            passwordSection = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 12.dpPx(), 0, 0)
            }
            passwordSection.addView(TextView(this).apply {
                text = "Cifrado AES-256 (opcional)"
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, 0, 0, 6.dpPx())
            })
            passwordEdit = EditText(this).apply {
                hint = "Dejar vacío para sin contraseña"
                setSingleLine(true)
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                setHintTextColor(FloatingPalette.TEXT_SECONDARY)
                setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@MainActivity,
                    FloatingPalette.CHIP_BG,
                    FloatingPalette.DOCK_BORDER,
                    radiusDp = 12f,
                    strokeDp = 1f
                )
            }
            passwordSection.addView(passwordEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            body.addView(passwordSection)
            refreshFmtChips()
        }
    }

    private fun toggleGridMode() {
        isGridMode = !isGridMode
        VeloxPrefs.setGridMode(this, isGridMode)
        viewModePill.text = if (isGridMode) "Lista" else "Grid"
        val firstPos = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
        val spanCols = ((resources.displayMetrics.widthPixels / dp) / 120f).toInt().coerceIn(2, 4)
        layoutManager = if (isGridMode) {
            androidx.recyclerview.widget.GridLayoutManager(this, spanCols)
        } else {
            LinearLayoutManager(this)
        }
        adapter.gridMode = isGridMode
        recyclerView.layoutManager = layoutManager
        layoutManager.scrollToPosition(firstPos)
    }

    private fun saveActiveTabState() {
        if (openTabs.isEmpty()) {
            openTabs.add(TabState(currentPath))
            activeTabIdx = 0
        }
        val tab = openTabs[activeTabIdx.coerceIn(0, openTabs.lastIndex)]
        tab.path = currentPath
        tab.scrollPos = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
        tab.scrollOffset = recyclerView.getChildAt(0)?.top ?: 0
        tab.sortMode = sortMode
        tab.sortDescending = sortDescending
        tab.foldersFirst = foldersFirst
        tab.archivePath = currentArchivePath
        tab.archiveInnerDir = currentArchiveInnerDir
    }

    private fun restoreTabState(tab: TabState) {
        sortMode = tab.sortMode
        sortDescending = tab.sortDescending
        foldersFirst = tab.foldersFirst
        if (tab.archivePath != null && File(tab.archivePath!!).isFile) {
            currentPath = tab.path
            val targetInner = tab.archiveInnerDir
            openArchiveAsFolder(tab.archivePath!!, "")
            if (targetInner.isNotEmpty()) {
                recyclerView.postDelayed({
                    if (currentArchivePath == tab.archivePath) renderArchiveDir(targetInner)
                }, 180L)
            }
        } else {
            openDirectory(
                path = tab.path,
                preserveScroll = false,
                initialScrollPos = tab.scrollPos,
                initialScrollOffset = tab.scrollOffset
            )
        }
    }

    private fun showTabsDialog() {
        saveActiveTabState()

        FloatingMenuKit.showFloatingCustom(
            context = this,
            title = "Pestañas (${openTabs.size})",
            positiveLabel = "+ Nueva pestaña",
            negativeLabel = "Cerrar",
            onPositive = { dlg ->
                dlg.dismiss()
                saveActiveTabState()
                val newTab = TabState(
                    path = primaryExternalPath,
                    sortMode = VeloxNative.SORT_NAME,
                    sortDescending = false,
                    foldersFirst = true
                )
                openTabs.add(newTab)
                activeTabIdx = openTabs.lastIndex
                tabsPill.text = openTabs.size.toString()
                restoreTabState(newTab)
            }
        ) { body, dlg ->
            openTabs.forEachIndexed { i, tab ->
                val isSel = i == activeTabIdx
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(12.dpPx(), 10.dpPx(), 8.dpPx(), 10.dpPx())
                    background = FloatingMenuKit.createInteractivePillDrawable(
                        this@MainActivity,
                        if (isSel) FloatingPalette.DOCK_ACTIVE_BG else FloatingPalette.CHIP_BG,
                        if (isSel) FloatingPalette.ACCENT else Color.TRANSPARENT,
                        radiusDp = 14f,
                        strokeDp = if (isSel) 1f else 0f
                    )
                    setOnClickListener {
                        dlg.dismiss()
                        if (i != activeTabIdx) {
                            saveActiveTabState()
                            activeTabIdx = i
                            restoreTabState(openTabs[i])
                        }
                    }
                }
                val textCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tabTitle = if (tab.archivePath != null) {
                    "📦 ${File(tab.archivePath!!).name}"
                } else {
                    friendlyFolderTitle(tab.path)
                }
                val sortTag = when (tab.sortMode) {
                    VeloxNative.SORT_SIZE -> "Tamaño"
                    VeloxNative.SORT_MTIME -> "Fecha"
                    VeloxNative.SORT_TYPE -> "Tipo"
                    else -> "Nombre"
                }
                textCol.addView(TextView(this).apply {
                    text = tabTitle
                    setTextColor(if (isSel) FloatingPalette.ACCENT else FloatingPalette.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = if (isSel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                })
                textCol.addView(TextView(this).apply {
                    text = "${tab.path} • $sortTag"
                    setTextColor(FloatingPalette.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.START
                })
                row.addView(textCol)

                // Individual close (×) button on EVERY tab
                val closeBtn = TextView(this).apply {
                    text = "✕"
                    setTextColor(FloatingPalette.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    gravity = Gravity.CENTER
                    setPadding(10.dpPx(), 6.dpPx(), 10.dpPx(), 6.dpPx())
                    background = FloatingMenuKit.createInteractivePillDrawable(
                        this@MainActivity,
                        Color.TRANSPARENT,
                        Color.TRANSPARENT,
                        radiusDp = 14f,
                        strokeDp = 0f
                    )
                    setOnClickListener {
                        dlg.dismiss()
                        if (openTabs.size > 1) {
                            openTabs.removeAt(i)
                            if (activeTabIdx >= openTabs.size) activeTabIdx = openTabs.lastIndex
                            else if (i < activeTabIdx) activeTabIdx--
                            tabsPill.text = openTabs.size.toString()
                            restoreTabState(openTabs[activeTabIdx])
                        } else {
                            openTabs[0] = TabState(primaryExternalPath)
                            restoreTabState(openTabs[0])
                        }
                    }
                }
                row.addView(closeBtn)

                body.addView(
                    row,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 6.dpPx() }
                )
            }
        }
    }

    private fun showDashboardDialog() {
        val bookmarks = VeloxPrefs.getBookmarks(this)
        val isBookmarked = bookmarks.contains(currentPath)

        // Custom proportional storage breakdown bar by category
        class CategoryBreakdownBar : View(this@MainActivity) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            private val rect = android.graphics.RectF()
            private val clipPath = android.graphics.Path()
            private var segments: List<Pair<Long, Int>> = emptyList()

            fun update(segs: List<Pair<Long, Int>>) {
                segments = segs.filter { it.first > 0L }
                invalidate()
            }

            override fun onDraw(canvas: android.graphics.Canvas) {
                val w = width.toFloat()
                val h = height.toFloat()
                val r = h * 0.5f
                rect.set(0f, 0f, w, h)
                paint.color = FloatingPalette.CHIP_BG
                canvas.drawRoundRect(rect, r, r, paint)
                val total = segments.sumOf { it.first }
                if (total <= 0L) return
                val save = canvas.save()
                clipPath.reset()
                clipPath.addRoundRect(rect, r, r, android.graphics.Path.Direction.CW)
                canvas.clipPath(clipPath)
                var x = 0f
                val gap = 2f * dp
                segments.forEachIndexed { idx, (sz, col) ->
                    val segW = (sz.toFloat() / total.toFloat()) * w
                    paint.color = col
                    val right = if (idx == segments.lastIndex) w else (x + segW - gap).coerceAtLeast(x + 2f)
                    canvas.drawRect(x, 0f, right, h, paint)
                    x += segW
                }
                canvas.restoreToCount(save)
            }
        }

        val breakdownBar = CategoryBreakdownBar()
        val recentMetaTv = TextView(this).apply {
            text = "Escaneando últimos 7 días…"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        val bucketMetaViews = HashMap<Int, TextView>()
        val trashSubTv = TextView(this).apply {
            text = "Papelera"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }

        val dialog = FloatingMenuKit.showFloatingCustom(
            context = this,
            title = "Inicio",
            subtitle = storageSpaceText.text?.toString(),
            negativeLabel = "Cerrar"
        ) { body, dlg ->
            // 1. Proportional category bar
            body.addView(breakdownBar, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                10.dpPx()
            ).apply { bottomMargin = 12.dpPx() })

            // 2. Recents (7 days) highlight card
            val recentCard = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(14.dpPx(), 11.dpPx(), 14.dpPx(), 11.dpPx())
                background = FloatingMenuKit.createInteractivePillDrawable(
                    this@MainActivity,
                    FloatingPalette.DOCK_ACTIVE_BG,
                    0x5538BDF8,
                    radiusDp = 15f,
                    strokeDp = 1f
                )
                setOnClickListener {
                    dlg.dismiss()
                    openFolderLauncher.launch(Intent(this@MainActivity, CategoryFilesActivity::class.java).apply {
                        putExtra(CategoryFilesActivity.EXTRA_ROOT_PATH, primaryExternalPath)
                        putExtra(CategoryFilesActivity.EXTRA_BUCKET, VeloxNative.BUCKET_RECENTS)
                        putExtra(CategoryFilesActivity.EXTRA_TITLE, "Recientes (7 días)")
                    })
                }
            }
            val recCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            recCol.addView(TextView(this).apply {
                text = "Recientes (últimos 7 días)"
                setTextColor(FloatingPalette.ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
            })
            recCol.addView(recentMetaTv)
            recentCard.addView(recCol)
            body.addView(recentCard, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10.dpPx() })

            // 3. 2-column Category Grid (Images, Videos, Audio, Documents, Archives, APKs)
            val mainBuckets = VeloxFileOpener.CATEGORY_BUCKETS.take(6)
            for (rowIdx in mainBuckets.indices step 2) {
                val rowLayout = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                for (colIdx in 0..1) {
                    val idx = rowIdx + colIdx
                    if (idx >= mainBuckets.size) break
                    val style = mainBuckets[idx]
                    val metaTv = TextView(this).apply {
                        text = "…"
                        setTextColor(FloatingPalette.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    bucketMetaViews[style.bucket] = metaTv
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
                        background = FloatingMenuKit.createInteractivePillDrawable(
                            this@MainActivity,
                            FloatingPalette.CHIP_BG,
                            FloatingPalette.DOCK_BORDER,
                            radiusDp = 14f,
                            strokeDp = 1f
                        )
                        setOnClickListener {
                            dlg.dismiss()
                            openFolderLauncher.launch(Intent(this@MainActivity, CategoryFilesActivity::class.java).apply {
                                putExtra(CategoryFilesActivity.EXTRA_ROOT_PATH, primaryExternalPath)
                                putExtra(CategoryFilesActivity.EXTRA_BUCKET, style.bucket)
                                putExtra(CategoryFilesActivity.EXTRA_TITLE, style.title)
                            })
                        }
                    }
                    val hdr = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val dot = View(this).apply {
                        background = FloatingMenuKit.createCapsuleBackground(
                            this@MainActivity,
                            style.color,
                            Color.TRANSPARENT,
                            radiusDp = 4f,
                            strokeDp = 0f
                        )
                    }
                    hdr.addView(dot, LinearLayout.LayoutParams(8.dpPx(), 8.dpPx()).apply { marginEnd = 7.dpPx() })
                    hdr.addView(TextView(this).apply {
                        text = style.title
                        setTextColor(FloatingPalette.TEXT_PRIMARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                    })
                    card.addView(hdr)
                    card.addView(metaTv, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = 3.dpPx() })

                    rowLayout.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (colIdx == 0) marginEnd = 6.dpPx()
                    })
                }
                body.addView(rowLayout, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 6.dpPx() })
            }

            // 4. Tools Row: Interactive Storage Analyzer + Real Trash
            val toolsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            fun makeToolTile(title: String, subView: TextView, onClick: () -> Unit): LinearLayout {
                return LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
                    background = FloatingMenuKit.createInteractivePillDrawable(
                        this@MainActivity,
                        FloatingPalette.SURFACE,
                        FloatingPalette.DOCK_BORDER,
                        radiusDp = 14f,
                        strokeDp = 1f
                    )
                    addView(TextView(this@MainActivity).apply {
                        text = title
                        setTextColor(FloatingPalette.TEXT_PRIMARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        typeface = Typeface.DEFAULT_BOLD
                    })
                    addView(subView)
                    setOnClickListener {
                        dlg.dismiss()
                        onClick()
                    }
                }
            }
            val analyzerSub = TextView(this).apply {
                text = "Duplicados y vacías"
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            }
            toolsRow.addView(
                makeToolTile("Analizador", analyzerSub) { showStorageAnalyzerDialog() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 6.dpPx() }
            )
            toolsRow.addView(
                makeToolTile("Papelera", trashSubTv) {
                    startActivity(Intent(this@MainActivity, TrashActivity::class.java))
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            body.addView(toolsRow, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 4.dpPx()
                bottomMargin = 6.dpPx()
            })

            // 4b. Fase C Ecosystem Row: Wi-Fi Share, Network Clients (SMB/SFTP/FTP/WebDAV), App Manager
            val ecoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val wifiSub = TextView(this).apply {
                text = "HTTP + QR"
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            }
            val netSub = TextView(this).apply {
                text = "SMB / SFTP"
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            }
            val appsSub = TextView(this).apply {
                text = "Backup APK"
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            }
            val vaultSub = TextView(this).apply {
                text = "AES-256"
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            }
            ecoRow.addView(
                makeToolTile("Wi-Fi PC", wifiSub) {
                    startActivity(Intent(this@MainActivity, WifiShareActivity::class.java).apply {
                        putExtra(WifiShareActivity.EXTRA_INITIAL_PATH, currentPath)
                    })
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 6.dpPx() }
            )
            ecoRow.addView(
                makeToolTile("Red", netSub) {
                    startActivity(Intent(this@MainActivity, NetworkBrowserActivity::class.java))
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 6.dpPx() }
            )
            ecoRow.addView(
                makeToolTile("Apps", appsSub) {
                    startActivity(Intent(this@MainActivity, AppManagerActivity::class.java))
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 6.dpPx() }
            )
            ecoRow.addView(
                makeToolTile("Bóveda", vaultSub) {
                    startActivity(Intent(this@MainActivity, VaultActivity::class.java))
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            body.addView(ecoRow, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10.dpPx() })

            // 5. Quick Access & Bookmarks
            fun addQuickRow(label: String, onClick: () -> Unit) {
                val tv = TextView(this).apply {
                    text = label
                    setTextColor(FloatingPalette.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setPadding(12.dpPx(), 9.dpPx(), 12.dpPx(), 9.dpPx())
                    background = FloatingMenuKit.createInteractivePillDrawable(
                        this@MainActivity,
                        FloatingPalette.CHIP_BG,
                        Color.TRANSPARENT,
                        radiusDp = 12f,
                        strokeDp = 0f
                    )
                    setOnClickListener {
                        dlg.dismiss()
                        onClick()
                    }
                }
                body.addView(tv, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 5.dpPx() })
            }

            addQuickRow("Discos y volúmenes") { showStorageRootsDialog() }
            addQuickRow("Descargas") {
                openDirectory(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath)
            }
            addQuickRow(if (isBookmarked) "★ Quitar carpeta actual de favoritos" else "☆ Guardar carpeta actual en favoritos") {
                val added = VeloxPrefs.toggleBookmark(this, currentPath)
                Toast.makeText(this, if (added) "Guardada en favoritos" else "Quitada de favoritos", Toast.LENGTH_SHORT).show()
            }
            for (bm in bookmarks) {
                addQuickRow("★ ${friendlyFolderTitle(bm)}") { openDirectory(bm) }
            }
        }

        // Populate live Rust category stats + Trash summary asynchronously while dialog is open
        lifecycleScope.launch {
            val (catRaw, trashPair) = withContext(Dispatchers.IO) {
                val c = VeloxNative.scanStorageCategories(primaryExternalPath)
                val t = TrashManager.summary()
                c to t
            }
            if (!dialog.isShowing) return@launch
            trashSubTv.text = if (trashPair.first > 0) {
                "${trashPair.first} • ${Formatters.formatBytes(trashPair.second)}"
            } else {
                "Vacía"
            }
            if (catRaw != null && catRaw.size >= 16) {
                val recCount = catRaw[14]
                val recBytes = catRaw[15]
                recentMetaTv.text = "$recCount archivo(s) • ${Formatters.formatBytes(recBytes)}"
                val segs = ArrayList<Pair<Long, Int>>(7)
                for (style in VeloxFileOpener.CATEGORY_BUCKETS) {
                    val idx = style.bucket
                    val cnt = catRaw[idx * 2]
                    val b = catRaw[idx * 2 + 1]
                    bucketMetaViews[idx]?.text = "$cnt • ${Formatters.formatBytes(b)}"
                    if (b > 0L) segs.add(b to style.color)
                }
                breakdownBar.update(segs)
            } else {
                recentMetaTv.text = "Toca para explorar"
            }
        }
    }

    private fun showStorageAnalyzerDialog() {
        openFolderLauncher.launch(Intent(this, StorageAnalyzerActivity::class.java).apply {
            putExtra(StorageAnalyzerActivity.EXTRA_ROOT_PATH, currentPath)
        })
    }

    private fun showStorageRootsDialog() {
        val roots = Formatters.discoverStorageRoots(preferRootFastPath)
        val labels = roots.map { "${it.label} (${it.path})" }.toMutableList()
        labels.add("Servidores de red (SMB / SFTP / FTP / WebDAV)")
        labels.add("Compartir por Wi-Fi (HTTP + QR)")
        FloatingMenuKit.showFloatingChoices(
            context = this,
            title = "Discos y volúmenes",
            items = labels
        ) { which ->
            when {
                which < roots.size -> openDirectory(roots[which].path)
                which == roots.size -> startActivity(Intent(this, NetworkBrowserActivity::class.java))
                else -> startActivity(Intent(this, WifiShareActivity::class.java).apply {
                    putExtra(WifiShareActivity.EXTRA_INITIAL_PATH, currentPath)
                })
            }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        applySplitOrientation(newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
    }

    private fun applySplitOrientation(isLand: Boolean) {
        if (!::splitContainer.isInitialized) return
        splitContainer.orientation = if (isLand) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        val primaryHost = splitContainer.getChildAt(0)
        primaryHost.layoutParams = if (isLand) {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        } else {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        secondaryDivider.layoutParams = if (isLand) {
            LinearLayout.LayoutParams(2.dpPx(), ViewGroup.LayoutParams.MATCH_PARENT)
        } else {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 2.dpPx())
        }
        secondaryPaneContainer.layoutParams = if (isLand) {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        } else {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        splitContainer.requestLayout()
    }

    private fun toggleDualPane() {
        dualPaneEnabled = !dualPaneEnabled
        dualPanePill.setTextColor(if (dualPaneEnabled) 0xFF04131D.toInt() else FloatingPalette.TEXT_PRIMARY)
        dualPanePill.background = FloatingMenuKit.createInteractivePillDrawable(
            this,
            if (dualPaneEnabled) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
            if (dualPaneEnabled) FloatingPalette.ACCENT else FloatingPalette.DOCK_BORDER,
            radiusDp = 14f,
            strokeDp = 1f
        )
        secondaryDivider.visibility = if (dualPaneEnabled) View.VISIBLE else View.GONE
        secondaryPaneContainer.visibility = if (dualPaneEnabled) View.VISIBLE else View.GONE
        applySplitOrientation(resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)

        if (dualPaneEnabled) {
            val target = secondaryPath.ifEmpty {
                openTabs.firstOrNull { it.path != currentPath }?.path
                    ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
                        .takeIf { File(it).isDirectory }
                    ?: primaryExternalPath
            }
            openSecondaryDirectory(target)
        } else {
            secondaryOpenJob?.cancel()
            secondaryPollJob?.cancel()
            secondaryStatJob?.cancel()
            if (secondarySessionId != 0L) {
                VeloxNative.closeDirectory(secondarySessionId)
                secondarySessionId = 0L
            }
        }
    }

    private fun swapDualPanes() {
        if (!dualPaneEnabled || secondaryPath.isEmpty()) return
        val oldPrimary = currentPath
        val oldSecondary = secondaryPath
        openDirectory(oldSecondary)
        openSecondaryDirectory(oldPrimary)
    }

    private fun openSecondaryDirectory(path: String) {
        secondaryOpenJob?.cancel()
        secondaryPollJob?.cancel()
        secondaryStatJob?.cancel()
        lastSecStatSession = -1L
        secondaryPath = path
        secondaryTitleTv.text = "Panel B • ${friendlyFolderTitle(path)}"
        secondaryOpenJob = lifecycleScope.launch {
            val oldId = secondarySessionId
            val (newId, stats) = withContext(Dispatchers.IO) {
                if (oldId != 0L) VeloxNative.closeDirectory(oldId)
                val id = VeloxNative.openDirectory(path, sortMode, sortDescending, foldersFirst, showHidden)
                val st = if (id != 0L) VeloxNative.getDirectoryStats(id) else null
                id to st
            }
            secondarySessionId = newId
            if (newId != 0L && stats != null) {
                val visCount = stats.getOrNull(1)?.toInt() ?: 0
                val rev = stats.getOrElse(4) { 1L }
                val isComplete = stats.getOrElse(5) { 1L } == 1L
                secondaryAdapter.attachDirectorySession(newId, path, visCount)
                triggerSecondaryLazyStat()
                if (!isComplete) {
                    startSecondaryProgressivePoll(newId, rev)
                }
            }
        }
    }

    private fun startSecondaryProgressivePoll(targetSession: Long, initialRev: Long) {
        secondaryPollJob?.cancel()
        secondaryPollJob = lifecycleScope.launch {
            var lastRev = initialRev
            while (isActive && dualPaneEnabled && secondarySessionId == targetSession) {
                delay(65L)
                val st = withContext(Dispatchers.IO) {
                    VeloxNative.getDirectoryStats(targetSession)
                } ?: break
                if (secondarySessionId != targetSession) break
                val vis = st[1].toInt()
                val rev = st.getOrElse(4) { lastRev }
                val complete = st.getOrElse(5) { 1L } == 1L
                if (rev != lastRev || complete) {
                    lastRev = rev
                    val lm = secondaryRecycler.layoutManager as? LinearLayoutManager
                    val anchor = lm?.findFirstVisibleItemPosition()?.coerceAtLeast(0) ?: 0
                    secondaryAdapter.updateVisibleCount(vis, anchor)
                    triggerSecondaryLazyStat()
                }
                if (complete) break
            }
        }
    }

    private fun triggerSecondaryLazyStat() {
        val sid = secondarySessionId
        if (!dualPaneEnabled || sid == 0L) return
        val lm = secondaryRecycler.layoutManager as? LinearLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition().coerceAtLeast(0)
        val last = lm.findLastVisibleItemPosition().coerceAtLeast(first)
        val count = (last - first + 1).coerceAtLeast(16)
        if (sid == lastSecStatSession && first == lastSecStatFirst && last == lastSecStatLast) return
        lastSecStatSession = sid
        lastSecStatFirst = first
        lastSecStatLast = last
        pendingSecStatFirst = first
        pendingSecStatCount = count
        if (secondaryStatJob?.isActive == true) return
        secondaryStatJob = lifecycleScope.launch {
            while (isActive && dualPaneEnabled && secondarySessionId == sid && pendingSecStatFirst >= 0) {
                val reqFirst = pendingSecStatFirst
                val reqCount = pendingSecStatCount
                pendingSecStatFirst = -1
                val updated = withContext(Dispatchers.IO) {
                    VeloxNative.statVisibleWindow(sid, reqFirst, reqCount, 14)
                }
                if (updated > 0 && secondarySessionId == sid) {
                    secondaryAdapter.refreshCurrentWindow(reqFirst, reqCount)
                }
            }
        }
    }

    private fun showSortDialog() {
        val items = listOf(
            "Nombre" + if (sortMode == VeloxNative.SORT_NAME) " ✓" else "",
            "Tamaño" + if (sortMode == VeloxNative.SORT_SIZE) " ✓" else "",
            "Fecha de modificación" + if (sortMode == VeloxNative.SORT_MTIME) " ✓" else "",
            "Tipo de archivo" + if (sortMode == VeloxNative.SORT_TYPE) " ✓" else "",
            "Orden: ${if (sortDescending) "Descendente ↓" else "Ascendente ↑"}",
            "Carpetas primero: ${if (foldersFirst) "Sí" else "No"}"
        )
        FloatingMenuKit.showFloatingChoices(
            context = this,
            title = "Ordenar",
            items = items
        ) { which ->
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
    }

    private fun showPrivilegedEntryActions(name: String, fullPath: String) {
        FloatingMenuKit.showFloatingActionMenu(
            context = this,
            title = "$name (Root)",
            items = listOf(
                FloatingMenuKit.FloatingActionItem("Abrir / Explorar (su)", FloatingIcon.VIEW_MODE),
                FloatingMenuKit.FloatingActionItem("Copiar a Descargas (su)", FloatingIcon.COPY),
                FloatingMenuKit.FloatingActionItem("Eliminar (su)", FloatingIcon.DELETE, danger = true)
            )
        ) { which ->
            when (which) {
                0 -> openPrivilegedFilePreview(name, fullPath, VeloxFileOpener.inferCategory(name))
                1 -> {
                    progressBar.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        val dst = File(dl, name).absolutePath
                        val ok = withContext(Dispatchers.IO) {
                            dl.mkdirs()
                            PrivilegedAccessHelper.copyViaRoot(fullPath, dst)
                        }
                        progressBar.visibility = View.GONE
                        if (ok) {
                            lifecycleScope.launch(Dispatchers.IO) { VeloxNative.indexUpsertPath(dst) }
                            Toast.makeText(this@MainActivity, "Copiado a Descargas: $name", Toast.LENGTH_LONG).show()
                        } else {
                            Toast.makeText(this@MainActivity, "Error al copiar con Root (su)", Toast.LENGTH_LONG).show()
                        }
                    }
                }
                2 -> {
                    FloatingMenuKit.showFloatingConfirm(
                        context = this,
                        title = "¿Eliminar con Root (su)?",
                        message = "Se eliminará permanentemente '$fullPath'.",
                        positiveLabel = "Eliminar",
                        danger = true
                    ) {
                        progressBar.visibility = View.VISIBLE
                        lifecycleScope.launch {
                            val ok = withContext(Dispatchers.IO) { PrivilegedAccessHelper.deleteViaRoot(fullPath) }
                            progressBar.visibility = View.GONE
                            Toast.makeText(
                                this@MainActivity,
                                if (ok) "Eliminado (su)" else "No se pudo eliminar con Root",
                                Toast.LENGTH_SHORT
                            ).show()
                            privilegedModeDir?.let { tryOpenRestrictedAndroidPath(it) }
                        }
                    }
                }
            }
        }
    }

    private fun showUndoPill(action: UndoAction) {
        lastUndoAction = action
        undoText.text = action.label
        undoPill.setFloatingVisible(true, animate = true, fromTop = false)
        undoHideJob?.cancel()
        undoHideJob = lifecycleScope.launch {
            delay(8_000L)
            lastUndoAction = null
            undoPill.setFloatingVisible(false, animate = true, fromTop = false)
        }
    }

    private fun performUndoAction() {
        val action = lastUndoAction ?: return
        lastUndoAction = null
        undoHideJob?.cancel()
        undoPill.setFloatingVisible(false, animate = true, fromTop = false)
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                when (action) {
                    is UndoAction.MovedToTrash -> {
                        val n = TrashManager.restoreEntries(action.entries)
                        "Restaurados $n elemento(s)"
                    }
                    is UndoAction.RenamedBatch -> {
                        var n = 0
                        val rem = ArrayList<String>()
                        val ups = ArrayList<String>()
                        for ((oldP, newP) in action.pairs.reversed()) {
                            if (File(newP).exists() && !File(oldP).exists() && VeloxNative.renameEntry(newP, oldP)) {
                                rem.add(newP); ups.add(oldP); n++
                            }
                        }
                        if (rem.isNotEmpty()) VeloxNative.indexBatchUpdate(rem.toTypedArray(), ups.toTypedArray())
                        "Renombrado deshecho ($n)"
                    }
                    is UndoAction.MovedFiles -> {
                        var n = 0
                        val rem = ArrayList<String>()
                        val ups = ArrayList<String>()
                        for ((src, dst) in action.pairs.reversed()) {
                            if (File(dst).exists() && !File(src).exists() && VeloxNative.moveEntry(dst, src)) {
                                rem.add(dst); ups.add(src); n++
                            }
                        }
                        if (rem.isNotEmpty()) VeloxNative.indexBatchUpdate(rem.toTypedArray(), ups.toTypedArray())
                        "Movimiento deshecho ($n)"
                    }
                }
            }
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            openDirectory(currentPath, preserveScroll = true)
        }
    }

    private fun pinShortcutToLauncher(fullPath: String) {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(this)) {
            Toast.makeText(this, "El launcher actual no soporta fijar accesos directos", Toast.LENGTH_LONG).show()
            return
        }
        val f = File(fullPath)
        val label = friendlyFolderTitle(fullPath).ifEmpty { f.name }
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            action = "com.velox.files.ACTION_OPEN_PINNED"
            putExtra("extra_pinned_path", fullPath)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val shortcut = ShortcutInfoCompat.Builder(this, "velox_pin_${fullPath.hashCode().toUInt()}")
            .setShortLabel(label.take(24))
            .setLongLabel(label)
            .setIcon(IconCompat.createWithResource(this, R.mipmap.ic_launcher))
            .setIntent(launchIntent)
            .build()
        val ok = ShortcutManagerCompat.requestPinShortcut(this, shortcut, null)
        Toast.makeText(
            this,
            if (ok) "Acceso directo '$label' enviado a la pantalla de inicio" else "No se pudo fijar el acceso directo",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun tryOpenRestrictedAndroidPath(path: String): Boolean {
        if (!VeloxPrefs.privilegedAccessEnabled(this)) {
            val shizuku = PrivilegedAccessHelper.isShizukuInstalled(this)
            FloatingMenuKit.showFloatingConfirm(
                context = this,
                title = "Carpeta restringida de Android",
                message = "Android 11+ bloquea el acceso directo a $path.\n\n" +
                    (if (shizuku) "Shizuku está instalado. " else "") +
                    "¿Quieres activar el modo Privilegiado (Root su / Shizuku) para intentar explorar esta carpeta?",
                positiveLabel = "Activar y reintentar"
            ) {
                VeloxPrefs.setPrivilegedAccessEnabled(this, true)
                tryOpenRestrictedAndroidPath(path)
            }
            return false
        }
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { PrivilegedAccessHelper.listViaRoot(path) }
            progressBar.visibility = View.GONE
            if (list == null) {
                val shizuku = PrivilegedAccessHelper.isShizukuInstalled(this@MainActivity)
                Toast.makeText(
                    this@MainActivity,
                    if (shizuku) {
                        "Root (su) no disponible; inicia Shizuku o usa ADB para Android/data"
                    } else {
                        "Se requiere Root (su) o Shizuku activo para explorar Android/data y obb"
                    },
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            privilegedModeDir = path
            currentPath = path
            titleText.text = "${friendlyFolderTitle(path)} (Root)"
            rebuildBreadcrumbs(path)
            val entries = list.mapIndexed { idx, e ->
                FileListAdapter.VirtualArchiveEntry(
                    id = idx + 1,
                    name = e.name,
                    innerPath = e.fullPath,
                    isDir = e.isDir,
                    size = e.size,
                    category = if (e.isDir) VeloxNative.CAT_DIR else VeloxFileOpener.inferCategory(e.name)
                )
            }
            adapter.showArchiveEntries(entries)
            emptyText.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
            storageSpaceText.text = "${entries.size} elementos • Modo privilegiado (su)"
        }
        return true
    }

    private fun openPrivilegedFilePreview(name: String, fullPath: String, category: Int) {
        progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val tmpFile = withContext(Dispatchers.IO) {
                if (!archivePreviewCacheDir.exists()) archivePreviewCacheDir.mkdirs()
                val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val dst = File(archivePreviewCacheDir, "root_${fullPath.hashCode().toUInt()}_$safe")
                if (PrivilegedAccessHelper.copyViaRoot(fullPath, dst.absolutePath) && dst.isFile) dst else null
            }
            progressBar.visibility = View.GONE
            if (tmpFile != null) {
                VeloxFileOpener.openFile(this@MainActivity, tmpFile.absolutePath, category)
            } else {
                Toast.makeText(this@MainActivity, "No se pudo copiar desde carpeta privilegiada", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
