package com.velox.files

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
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
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.velox.files.nativecore.VeloxNative
import com.velox.files.ui.FloatingDock
import com.velox.files.ui.FloatingIcon
import com.velox.files.ui.FloatingMenuKit
import com.velox.files.ui.FloatingPalette
import com.velox.files.ui.FloatingSearchCapsule
import com.velox.files.ui.FloatingTopBar
import com.velox.files.ui.setFloatingVisible
import com.velox.files.util.ApkInspector
import com.velox.files.util.Formatters
import com.velox.files.util.VeloxFileOpener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Installed Apps Manager & APK / Split-APKS Backup utility:
 * - Lists User & System apps with real icons, version, total APK+split size, and live search
 * - Extracts single `.apk` or bundles split APKs into `.apks` in `VeloxBackups/APKs/`
 * - Inspects permissions & SHA-256 signing certificate or shares backed-up APKs
 */
class AppManagerActivity : AppCompatActivity() {

    private data class InstalledApp(
        val label: String,
        val packageName: String,
        val versionName: String,
        val sourceDir: String,
        val splitDirs: List<String>,
        val totalBytes: Long,
        val isSystem: Boolean,
        val lastUpdateMs: Long,
        var icon: Drawable? = null
    )

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    private lateinit var topBar: FloatingTopBar
    private lateinit var searchCapsule: FloatingSearchCapsule
    private lateinit var filterRow: LinearLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var loadingBar: ProgressBar
    private lateinit var selectionDock: FloatingDock
    private lateinit var selCountTv: TextView

    private val allApps = mutableListOf<InstalledApp>()
    private val visibleApps = mutableListOf<InstalledApp>()
    private val selectedPkgs = linkedSetOf<String>()

    private var filterScope = 0 // 0=User, 1=System, 2=All
    private var sortMode = 0 // 0=Name, 1=Size desc, 2=Recent update
    private var queryText = ""
    private lateinit var adapter: AppAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this).apply {
            setBackgroundColor(FloatingPalette.BG)
        }

        val mainCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12.dpPx(), 0, 12.dpPx(), 8.dpPx())
        }
        mainCol.addView(filterRow)

        val listFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@AppManagerActivity)
            clipToPadding = false
            setPadding(12.dpPx(), 2.dpPx(), 12.dpPx(), 96.dpPx())
        }
        adapter = AppAdapter()
        recyclerView.adapter = adapter
        loadingBar = ProgressBar(this).apply { visibility = View.VISIBLE }
        listFrame.addView(recyclerView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        listFrame.addView(loadingBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
        mainCol.addView(listFrame)

        topBar = FloatingTopBar(
            this,
            title = "Gestor de Apps",
            subtitle = "Cargando aplicaciones…",
            onBack = { finish() }
        )
        topBar.addTrailingIcon(FloatingIcon.SEARCH) { toggleSearch() }
        topBar.addTrailingIcon(FloatingIcon.SORT) { showSortMenu() }

        searchCapsule = FloatingSearchCapsule(
            this,
            hint = "Buscar app o paquete…",
            showNavArrows = false,
            onClose = { toggleSearch(forceClose = true) }
        ).apply {
            visibility = View.GONE
            setOnQueryChanged { q ->
                queryText = q.trim()
                applyFilterAndSort()
            }
        }
        val topStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar)
            addView(searchCapsule, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8.dpPx() })
        }

        selectionDock = FloatingDock(this, compact = true).apply {
            visibility = View.GONE
            selCountTv = TextView(this@AppManagerActivity).apply {
                text = "0"
                setTextColor(FloatingPalette.ACCENT)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(10.dpPx(), 4.dpPx(), 10.dpPx(), 4.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@AppManagerActivity,
                    FloatingPalette.DOCK_ACTIVE_BG,
                    0x5538BDF8,
                    radiusDp = 14f,
                    strokeDp = 1f
                )
            }
            addView(selCountTv, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 4.dpPx(); marginEnd = 6.dpPx() })
            addAction(FloatingIcon.ARCHIVE, "Respaldar", FloatingPalette.ACCENT) {
                backupApps(visibleApps.filter { it.packageName in selectedPkgs })
            }
            addAction(FloatingIcon.CLOSE, "", FloatingPalette.TEXT_SECONDARY) {
                selectedPkgs.clear()
                updateSelectionUi()
                adapter.notifyDataSetChanged()
            }.contentDescription = "Cancelar"
        }

        root.addView(mainCol, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        root.addView(topStack, FloatingMenuKit.topFloatingBarLayoutParams(this))
        root.addView(selectionDock, FloatingMenuKit.bottomFloatingDockLayoutParams(this))

        setContentView(root)
        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, _ ->
            (topStack.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            topStack.requestLayout()
            mainCol.setPadding(0, top + 74.dpPx(), 0, 0)
            (selectionDock.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + 14.dpPx()
            selectionDock.requestLayout()
            recyclerView.setPadding(12.dpPx(), 2.dpPx(), 12.dpPx(), bottom + 96.dpPx())
        }

        rebuildFilterChips()
        loadInstalledApps()
    }

    private fun loadInstalledApps() {
        loadingBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val pm = packageManager
                @Suppress("DEPRECATION")
                val pkgs = pm.getInstalledPackages(0)
                val out = ArrayList<InstalledApp>(pkgs.size)
                for (pkg in pkgs) {
                    val ai = pkg.applicationInfo ?: continue
                    val src = ai.sourceDir ?: continue
                    val splits = ai.splitSourceDirs?.toList() ?: emptyList()
                    var bytes = File(src).length()
                    for (sp in splits) bytes += File(sp).length()
                    val isSys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    val label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(pkg.packageName)
                    out.add(
                        InstalledApp(
                            label = label,
                            packageName = pkg.packageName,
                            versionName = pkg.versionName ?: "1.0",
                            sourceDir = src,
                            splitDirs = splits,
                            totalBytes = bytes,
                            isSystem = isSys,
                            lastUpdateMs = pkg.lastUpdateTime
                        )
                    )
                }
                out
            }
            loadingBar.visibility = View.GONE
            allApps.clear()
            allApps.addAll(loaded)
            rebuildFilterChips()
            applyFilterAndSort()
        }
    }

    private fun rebuildFilterChips() {
        filterRow.removeAllViews()
        val userCnt = allApps.count { !it.isSystem }
        val sysCnt = allApps.count { it.isSystem }
        val chips = listOf(
            0 to "Usuario ($userCnt)",
            1 to "Sistema ($sysCnt)",
            2 to "Todas (${allApps.size})"
        )
        for ((id, label) in chips) {
            val active = id == filterScope
            filterRow.addView(TextView(this).apply {
                text = label
                setTextColor(if (active) FloatingPalette.ON_ACCENT else FloatingPalette.TEXT_PRIMARY)
                textSize = 12.5f
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(13.dpPx(), 7.dpPx(), 13.dpPx(), 7.dpPx())
                background = FloatingMenuKit.createInteractivePillDrawable(
                    this@AppManagerActivity,
                    if (active) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
                    if (active) FloatingPalette.ACCENT else FloatingPalette.DOCK_BORDER,
                    radiusDp = 15f,
                    strokeDp = 1f
                )
                setOnClickListener {
                    if (filterScope != id) {
                        filterScope = id
                        rebuildFilterChips()
                        applyFilterAndSort()
                    }
                }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 8.dpPx() })
        }
    }

    private fun applyFilterAndSort() {
        visibleApps.clear()
        val q = queryText.lowercase()
        for (a in allApps) {
            val matchScope = when (filterScope) {
                0 -> !a.isSystem
                1 -> a.isSystem
                else -> true
            }
            if (!matchScope) continue
            if (q.isEmpty() || a.label.lowercase().contains(q) || a.packageName.lowercase().contains(q)) {
                visibleApps.add(a)
            }
        }
        when (sortMode) {
            1 -> visibleApps.sortByDescending { it.totalBytes }
            2 -> visibleApps.sortByDescending { it.lastUpdateMs }
            else -> visibleApps.sortBy { it.label.lowercase() }
        }
        val totalBytes = visibleApps.sumOf { it.totalBytes }
        topBar.setSubtitle("${visibleApps.size} apps • ${Formatters.formatBytes(totalBytes)}")
        adapter.notifyDataSetChanged()
    }

    private fun toggleSearch(forceClose: Boolean = false) {
        val show = !forceClose && searchCapsule.visibility != View.VISIBLE
        if (!show) {
            searchCapsule.input.setText("")
            queryText = ""
            applyFilterAndSort()
        }
        searchCapsule.setFloatingVisible(show, animate = true, fromTop = true)
    }

    private fun showSortMenu() {
        FloatingMenuKit.showFloatingChoices(
            context = this,
            title = "Ordenar aplicaciones",
            items = listOf("Nombre (A–Z)", "Mayor tamaño primero", "Actualizadas recientemente"),
            selectedIndex = sortMode
        ) { which ->
            sortMode = which
            applyFilterAndSort()
        }
    }

    private fun updateSelectionUi() {
        selCountTv.text = selectedPkgs.size.toString()
        selectionDock.visibility = if (selectedPkgs.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun backupDir(): File {
        val dir = File(Environment.getExternalStorageDirectory(), "VeloxBackups/APKs")
        if (!dir.exists()) VeloxNative.createDirectory(dir.absolutePath)
        return dir
    }

    private fun sanitizeFileName(s: String): String =
        s.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64).ifEmpty { "app" }

    private fun exportSingleAppToFile(app: InstalledApp, dir: File): File? {
        val base = "${sanitizeFileName(app.label)}_v${sanitizeFileName(app.versionName)}"
        return if (app.splitDirs.isEmpty()) {
            val dst = File(dir, "$base.apk")
            val copied = VeloxNative.copyEntrySafe(app.sourceDir, dst.absolutePath, 0)
            if (copied >= 0L) {
                VeloxNative.indexUpsertPath(dst.absolutePath)
                dst
            } else null
        } else {
            val dst = File(dir, "$base.apks")
            val allSrc = (listOf(app.sourceDir) + app.splitDirs).toTypedArray()
            val res = VeloxNative.compressPathsAdvanced(allSrc, dst.absolutePath, 0, 0) // Store ZIP (.apks)
            if (res != null && res.size >= 2) {
                VeloxNative.indexUpsertPath(dst.absolutePath)
                dst
            } else null
        }
    }

    private fun backupApps(targets: List<InstalledApp>) {
        if (targets.isEmpty()) return
        loadingBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val dir = backupDir()
            val okCount = withContext(Dispatchers.IO) {
                targets.count { exportSingleAppToFile(it, dir) != null }
            }
            loadingBar.visibility = View.GONE
            selectedPkgs.clear()
            updateSelectionUi()
            adapter.notifyDataSetChanged()
            Toast.makeText(
                this@AppManagerActivity,
                "Respaldadas $okCount/${targets.size} app(s) en VeloxBackups/APKs",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun shareAppApk(app: InstalledApp) {
        loadingBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val exported = withContext(Dispatchers.IO) {
                val tmpDir = File(cacheDir, "velox_apk_share").apply { mkdirs() }
                exportSingleAppToFile(app, tmpDir)
            }
            loadingBar.visibility = View.GONE
            if (exported != null) {
                VeloxFileOpener.shareFiles(this@AppManagerActivity, listOf(exported.absolutePath))
            } else {
                Toast.makeText(this@AppManagerActivity, "No se pudo extraer el APK", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showAppMenu(app: InstalledApp) {
        val ext = if (app.splitDirs.isEmpty()) ".apk" else ".apks (Split)"
        val items = listOf(
            FloatingMenuKit.FloatingActionItem("Respaldar $ext a VeloxBackups", FloatingIcon.ARCHIVE),
            FloatingMenuKit.FloatingActionItem("Compartir $ext", FloatingIcon.SHARE),
            FloatingMenuKit.FloatingActionItem("Inspeccionar permisos y firma SHA-256", FloatingIcon.INFO),
            FloatingMenuKit.FloatingActionItem("Información en Ajustes Android", FloatingIcon.MORE)
        )
        FloatingMenuKit.showFloatingActionMenu(
            context = this,
            title = app.label,
            subtitle = "${app.packageName} • v${app.versionName} • ${Formatters.formatBytes(app.totalBytes)}",
            items = items
        ) { which ->
            when (which) {
                0 -> backupApps(listOf(app))
                1 -> shareAppApk(app)
                2 -> ApkInspector.showInstalledAppInspector(this, app.packageName, app.totalBytes, app.splitDirs.size)
                3 -> {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:${app.packageName}")
                    })
                }
            }
        }
    }

    private inner class AppVH(val row: LinearLayout) : RecyclerView.ViewHolder(row) {
        val iconView = ImageView(this@AppManagerActivity)
        val nameTv = TextView(this@AppManagerActivity)
        val pkgTv = TextView(this@AppManagerActivity)
        val metaTv = TextView(this@AppManagerActivity)
        var boundPkg = ""

        init {
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
            row.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 6.dpPx() }

            iconView.scaleType = ImageView.ScaleType.FIT_CENTER
            row.addView(iconView, LinearLayout.LayoutParams(42.dpPx(), 42.dpPx()).apply { marginEnd = 12.dpPx() })

            val col = LinearLayout(this@AppManagerActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            nameTv.setTextColor(FloatingPalette.TEXT_PRIMARY)
            nameTv.textSize = 14.5f
            nameTv.typeface = Typeface.DEFAULT_BOLD
            nameTv.maxLines = 1
            nameTv.ellipsize = TextUtils.TruncateAt.END

            pkgTv.setTextColor(FloatingPalette.TEXT_SECONDARY)
            pkgTv.textSize = 11.5f
            pkgTv.maxLines = 1
            pkgTv.ellipsize = TextUtils.TruncateAt.END

            metaTv.setTextColor(FloatingPalette.ACCENT)
            metaTv.textSize = 11.5f

            col.addView(nameTv)
            col.addView(pkgTv)
            col.addView(metaTv)
            row.addView(col)
        }
    }

    private inner class AppAdapter : RecyclerView.Adapter<AppVH>() {
        override fun getItemCount(): Int = visibleApps.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppVH =
            AppVH(LinearLayout(this@AppManagerActivity))

        override fun onBindViewHolder(holder: AppVH, position: Int) {
            val app = visibleApps[position]
            val selected = app.packageName in selectedPkgs
            holder.boundPkg = app.packageName
            holder.row.background = FloatingMenuKit.createInteractivePillDrawable(
                this@AppManagerActivity,
                if (selected) FloatingPalette.DOCK_ACTIVE_BG else FloatingPalette.SURFACE,
                if (selected) FloatingPalette.ACCENT else FloatingPalette.DOCK_BORDER,
                radiusDp = 15f,
                strokeDp = 1f
            )
            holder.nameTv.text = app.label
            holder.pkgTv.text = app.packageName
            val splitTag = if (app.splitDirs.isNotEmpty()) " • Split (${app.splitDirs.size + 1})" else ""
            holder.metaTv.text = "v${app.versionName} • ${Formatters.formatBytes(app.totalBytes)}$splitTag"

            if (app.icon != null) {
                holder.iconView.setImageDrawable(app.icon)
            } else {
                holder.iconView.setImageDrawable(null)
                lifecycleScope.launch {
                    val d = withContext(Dispatchers.IO) {
                        runCatching { packageManager.getApplicationIcon(app.packageName) }.getOrNull()
                    }
                    app.icon = d
                    if (holder.boundPkg == app.packageName) {
                        holder.iconView.setImageDrawable(d)
                    }
                }
            }

            holder.iconView.setOnClickListener {
                if (!selectedPkgs.remove(app.packageName)) selectedPkgs.add(app.packageName)
                updateSelectionUi()
                notifyItemChanged(position)
            }
            holder.row.setOnClickListener {
                if (selectedPkgs.isNotEmpty()) {
                    if (!selectedPkgs.remove(app.packageName)) selectedPkgs.add(app.packageName)
                    updateSelectionUi()
                    notifyItemChanged(position)
                } else {
                    showAppMenu(app)
                }
            }
            holder.row.setOnLongClickListener {
                if (!selectedPkgs.remove(app.packageName)) selectedPkgs.add(app.packageName)
                updateSelectionUi()
                notifyItemChanged(position)
                true
            }
        }
    }
}
