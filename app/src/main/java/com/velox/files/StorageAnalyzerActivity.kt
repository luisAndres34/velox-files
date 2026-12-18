package com.velox.files

import android.app.Activity
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.Environment
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.velox.files.nativecore.VeloxNative
import com.velox.files.ui.FileVectorIconDrawer
import com.velox.files.ui.FloatingDock
import com.velox.files.ui.FloatingIcon
import com.velox.files.ui.FloatingMenuKit
import com.velox.files.ui.FloatingPalette
import com.velox.files.ui.FloatingTopBar
import com.velox.files.util.Formatters
import com.velox.files.util.TrashManager
import com.velox.files.util.VeloxFileOpener
import com.velox.files.util.VeloxPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Interactive Storage Analyzer powered by Rust `analyze_storage` (parallel `statat` + SHA-256):
 * - Proportional visual bar chart of heaviest folders (tap to navigate directly in MainActivity)
 * - Largest files with multi-select cleanup
 * - Exact SHA-256 duplicates with one-tap "Conservar 1 y seleccionar copias"
 * - Empty folders with one-tap "Limpiar todas"
 * - Orphan APK installers with selective or bulk cleanup
 */
class StorageAnalyzerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ROOT_PATH = "extra_root_path"
        private const val TAB_FOLDERS = 0
        private const val TAB_LARGE = 1
        private const val TAB_DUPLICATES = 2
        private const val TAB_EMPTY = 3
        private const val TAB_APKS = 4
    }

    private data class FolderItem(val size: Long, val path: String, val color: Int)
    private data class FileItem(val size: Long, val path: String)
    private data class DupGroup(val fileSize: Long, val paths: MutableList<String>)

    private sealed class ListRow {
        data class BannerAction(val title: String, val subtitle: String, val buttonLabel: String, val danger: Boolean, val onClick: () -> Unit) : ListRow()
        data class FolderRow(val item: FolderItem, val share: Float) : ListRow()
        data class FileRow(val path: String, val size: Long, val isDir: Boolean = false, val badgeTag: String? = null) : ListRow()
        data class DupHeader(val fileSize: Long, val count: Int) : ListRow()
    }

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    private val chartColors = intArrayOf(
        0xFF38BDF8.toInt(),
        0xFFA855F7.toInt(),
        0xFF10B981.toInt(),
        0xFFF59E0B.toInt(),
        0xFFEC4899.toInt(),
        0xFFEF4444.toInt(),
        0xFF6366F1.toInt(),
        0xFF64748B.toInt()
    )

    private lateinit var rootPath: String
    private lateinit var topBar: FloatingTopBar
    private lateinit var summaryCard: LinearLayout
    private lateinit var summaryHeadline: TextView
    private lateinit var summarySubline: TextView
    private lateinit var barChartView: ProportionalBarView
    private lateinit var tabsRow: LinearLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var loadingBar: ProgressBar
    private lateinit var emptyText: TextView
    private lateinit var selectionDock: FloatingDock
    private lateinit var selSummaryText: TextView

    private var totalFiles = 0L
    private var totalDirs = 0L
    private var totalBytes = 0L
    private val topFolders = mutableListOf<FolderItem>()
    private val largestFiles = mutableListOf<FileItem>()
    private val dupGroups = mutableListOf<DupGroup>()
    private val emptyDirs = mutableListOf<String>()
    private val apkFiles = mutableListOf<FileItem>()

    private var activeTab = TAB_FOLDERS
    private val visibleRows = mutableListOf<ListRow>()
    private val selectedPaths = linkedMapOf<String, Long>() // path -> bytes
    private lateinit var adapter: AnalyzerAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)

        rootPath = intent.getStringExtra(EXTRA_ROOT_PATH)
            ?: Environment.getExternalStorageDirectory().absolutePath

        val root = FrameLayout(this).apply {
            setBackgroundColor(FloatingPalette.BG)
        }

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Summary + Proportional Bar Card
        summaryCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = FloatingMenuKit.createCapsuleBackground(
                this@StorageAnalyzerActivity,
                FloatingPalette.SURFACE,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 20f,
                strokeDp = 1f
            )
            setPadding(16.dpPx(), 14.dpPx(), 16.dpPx(), 14.dpPx())
        }
        summaryHeadline = TextView(this).apply {
            text = "Analizando almacenamiento…"
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        summarySubline = TextView(this).apply {
            text = rootPath
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        barChartView = ProportionalBarView(this)
        summaryCard.addView(summaryHeadline)
        summaryCard.addView(summarySubline, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 2.dpPx() })
        summaryCard.addView(barChartView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            12.dpPx()
        ).apply { topMargin = 10.dpPx() })

        mainCol.addView(summaryCard, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = 12.dpPx()
            marginEnd = 12.dpPx()
            bottomMargin = 10.dpPx()
        })

        // Filter Chips Row
        val tabScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(12.dpPx(), 0, 12.dpPx(), 8.dpPx())
        }
        tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabScroll.addView(tabsRow)
        mainCol.addView(tabScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        // List container
        val listFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@StorageAnalyzerActivity)
            clipToPadding = false
            setPadding(12.dpPx(), 2.dpPx(), 12.dpPx(), 96.dpPx())
        }
        adapter = AnalyzerAdapter()
        recyclerView.adapter = adapter
        emptyText = TextView(this).apply {
            text = "Sin elementos en esta categoría"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            visibility = View.GONE
        }
        loadingBar = ProgressBar(this).apply { visibility = View.VISIBLE }
        listFrame.addView(recyclerView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        listFrame.addView(emptyText, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
        listFrame.addView(loadingBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
        mainCol.addView(listFrame)

        topBar = FloatingTopBar(
            this,
            title = "Analizador de espacio",
            subtitle = File(rootPath).name.ifEmpty { rootPath },
            onBack = { finish() }
        )
        topBar.addTrailingIcon(FloatingIcon.ROTATE) { runAnalysis() }

        selectionDock = FloatingDock(this, compact = true).apply {
            visibility = View.GONE
            selSummaryText = TextView(this@StorageAnalyzerActivity).apply {
                text = "0"
                setTextColor(FloatingPalette.ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(10.dpPx(), 4.dpPx(), 10.dpPx(), 4.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@StorageAnalyzerActivity,
                    FloatingPalette.DOCK_ACTIVE_BG,
                    0x5538BDF8,
                    radiusDp = 14f,
                    strokeDp = 1f
                )
            }
            addView(selSummaryText, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 4.dpPx(); marginEnd = 6.dpPx() })
            addAction(
                FloatingIcon.DELETE,
                if (VeloxPrefs.useTrash(this@StorageAnalyzerActivity)) "Papelera" else "Eliminar",
                FloatingPalette.DANGER
            ) { confirmDeleteSelected() }
            addAction(FloatingIcon.CLOSE, "", FloatingPalette.TEXT_SECONDARY) {
                selectedPaths.clear()
                updateSelectionUi()
                adapter.notifyDataSetChanged()
            }.contentDescription = "Cancelar"
        }

        root.addView(mainCol, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        root.addView(topBar, FloatingMenuKit.topFloatingBarLayoutParams(this))
        root.addView(selectionDock, FloatingMenuKit.bottomFloatingDockLayoutParams(this))

        setContentView(root)
        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, _ ->
            (topBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            topBar.requestLayout()
            mainCol.setPadding(0, top + 74.dpPx(), 0, 0)
            (selectionDock.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + 14.dpPx()
            selectionDock.requestLayout()
            recyclerView.setPadding(12.dpPx(), 2.dpPx(), 12.dpPx(), bottom + 96.dpPx())
        }

        rebuildTabs()
        runAnalysis()
    }

    private var analysisJob: kotlinx.coroutines.Job? = null

    private fun runAnalysis() {
        analysisJob?.cancel()
        loadingBar.visibility = View.VISIBLE
        emptyText.visibility = View.GONE
        selectedPaths.clear()
        updateSelectionUi()
        summaryHeadline.text = "Escaneando con Rust (SHA-256)…"

        analysisJob = lifecycleScope.launch {
            val rows = withContext(Dispatchers.IO) {
                VeloxNative.analyzeStorage(rootPath, 30)
            }
            loadingBar.visibility = View.GONE
            totalFiles = 0L
            totalDirs = 0L
            totalBytes = 0L
            topFolders.clear()
            largestFiles.clear()
            dupGroups.clear()
            emptyDirs.clear()
            apkFiles.clear()

            if (rows != null) {
                var colorIdx = 0
                for (raw in rows) {
                    val parts = raw.split('|')
                    when (parts.getOrNull(0)) {
                        "SUMMARY" -> {
                            totalFiles = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                            totalDirs = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                            totalBytes = parts.getOrNull(3)?.toLongOrNull() ?: 0L
                        }
                        "DIR" -> {
                            val sz = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                            val p = parts.drop(2).joinToString("|")
                            if (p.isNotEmpty()) {
                                topFolders.add(FolderItem(sz, p, chartColors[colorIdx % chartColors.size]))
                                colorIdx++
                            }
                        }
                        "FILE" -> {
                            val sz = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                            val p = parts.drop(2).joinToString("|")
                            if (p.isNotEmpty()) largestFiles.add(FileItem(sz, p))
                        }
                        "DUP" -> {
                            val sz = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                            val paths = parts.drop(2).filter { it.isNotEmpty() }.toMutableList()
                            if (paths.size >= 2) dupGroups.add(DupGroup(sz, paths))
                        }
                        "EMPTY" -> {
                            val p = parts.drop(1).joinToString("|")
                            if (p.isNotEmpty()) emptyDirs.add(p)
                        }
                        "APK" -> {
                            val sz = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                            val p = parts.drop(2).joinToString("|")
                            if (p.isNotEmpty()) apkFiles.add(FileItem(sz, p))
                        }
                    }
                }
            }
            refreshSummaryAndChart()
            rebuildTabs()
            rebuildVisibleRows()
        }
    }

    private fun refreshSummaryAndChart() {
        val dupWasted = dupGroups.sumOf { it.fileSize * (it.paths.size - 1).coerceAtLeast(0) }
        summaryHeadline.text = "${Formatters.formatBytes(totalBytes)} analizados"
        val dupNote = if (dupWasted > 0L) " • ${Formatters.formatBytes(dupWasted)} duplicados" else ""
        summarySubline.text = "$totalFiles archivos • $totalDirs carpetas$dupNote"
        topBar.setSubtitle(File(rootPath).name.ifEmpty { rootPath })

        val segments = topFolders.take(7).map { it.size to it.color }.toMutableList()
        val shownSum = segments.sumOf { it.first }
        if (totalBytes > shownSum) {
            segments.add((totalBytes - shownSum) to 0xFF334155.toInt())
        }
        barChartView.setSegments(segments)
    }

    private fun rebuildTabs() {
        tabsRow.removeAllViews()
        val tabs = listOf(
            TAB_FOLDERS to "Carpetas (${topFolders.size})",
            TAB_LARGE to "Grandes (${largestFiles.size})",
            TAB_DUPLICATES to "Duplicados (${dupGroups.size})",
            TAB_EMPTY to "Vacías (${emptyDirs.size})",
            TAB_APKS to "APKs (${apkFiles.size})"
        )
        for ((id, label) in tabs) {
            val active = id == activeTab
            val chip = TextView(this).apply {
                text = label
                setTextColor(if (active) FloatingPalette.ON_ACCENT else FloatingPalette.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(14.dpPx(), 7.dpPx(), 14.dpPx(), 7.dpPx())
                background = FloatingMenuKit.createInteractivePillDrawable(
                    this@StorageAnalyzerActivity,
                    if (active) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
                    if (active) FloatingPalette.ACCENT else FloatingPalette.DOCK_BORDER,
                    radiusDp = 16f,
                    strokeDp = 1f
                )
                setOnClickListener {
                    if (activeTab != id) {
                        activeTab = id
                        selectedPaths.clear()
                        updateSelectionUi()
                        rebuildTabs()
                        rebuildVisibleRows()
                    }
                }
            }
            tabsRow.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 8.dpPx() })
        }
    }

    private fun rebuildVisibleRows() {
        visibleRows.clear()
        when (activeTab) {
            TAB_FOLDERS -> {
                val denom = totalBytes.coerceAtLeast(1L).toFloat()
                for (f in topFolders) {
                    visibleRows.add(ListRow.FolderRow(f, (f.size.toFloat() / denom).coerceIn(0f, 1f)))
                }
            }
            TAB_LARGE -> {
                for (f in largestFiles) {
                    visibleRows.add(ListRow.FileRow(f.path, f.size))
                }
            }
            TAB_DUPLICATES -> {
                if (dupGroups.isNotEmpty()) {
                    val wasted = dupGroups.sumOf { it.fileSize * (it.paths.size - 1) }
                    val copyCount = dupGroups.sumOf { (it.paths.size - 1).coerceAtLeast(0) }
                    visibleRows.add(
                        ListRow.BannerAction(
                            title = "$copyCount copia(s) duplicadas (${Formatters.formatBytes(wasted)})",
                            subtitle = "Verificados byte a byte con SHA-256",
                            buttonLabel = "Conservar 1 y seleccionar copias",
                            danger = false
                        ) {
                            selectedPaths.clear()
                            for (g in dupGroups) {
                                // Keep index 0 (original), select copies 1..n-1
                                for (i in 1 until g.paths.size) {
                                    selectedPaths[g.paths[i]] = g.fileSize
                                }
                            }
                            updateSelectionUi()
                            adapter.notifyDataSetChanged()
                        }
                    )
                }
                for (g in dupGroups) {
                    visibleRows.add(ListRow.DupHeader(g.fileSize, g.paths.size))
                    g.paths.forEachIndexed { idx, p ->
                        visibleRows.add(
                            ListRow.FileRow(
                                path = p,
                                size = g.fileSize,
                                badgeTag = if (idx == 0) "Original" else "Copia"
                            )
                        )
                    }
                }
            }
            TAB_EMPTY -> {
                if (emptyDirs.isNotEmpty()) {
                    visibleRows.add(
                        ListRow.BannerAction(
                            title = "${emptyDirs.size} carpeta(s) vacía(s)",
                            subtitle = "No contienen archivos ni subcarpetas",
                            buttonLabel = "Limpiar todas",
                            danger = true
                        ) {
                            confirmDeleteSelected(overrideTargets = emptyDirs.associateWith { 0L })
                        }
                    )
                }
                for (dir in emptyDirs) {
                    visibleRows.add(ListRow.FileRow(dir, 0L, isDir = true))
                }
            }
            TAB_APKS -> {
                if (apkFiles.isNotEmpty()) {
                    val apkBytes = apkFiles.sumOf { it.size }
                    visibleRows.add(
                        ListRow.BannerAction(
                            title = "${apkFiles.size} instalador(es) APK (${Formatters.formatBytes(apkBytes)})",
                            subtitle = "Archivos instaladores que puedes eliminar si ya instalaste la app",
                            buttonLabel = "Seleccionar todos",
                            danger = false
                        ) {
                            selectedPaths.clear()
                            apkFiles.forEach { selectedPaths[it.path] = it.size }
                            updateSelectionUi()
                            adapter.notifyDataSetChanged()
                        }
                    )
                }
                for (apk in apkFiles) {
                    visibleRows.add(ListRow.FileRow(apk.path, apk.size))
                }
            }
        }
        emptyText.visibility = if (visibleRows.isEmpty() && loadingBar.visibility != View.VISIBLE) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun updateSelectionUi() {
        val count = selectedPaths.size
        val bytes = selectedPaths.values.sum()
        selSummaryText.text = if (bytes > 0L) "$count • ${Formatters.formatBytes(bytes)}" else "$count"
        selectionDock.visibility = if (count > 0) View.VISIBLE else View.GONE
    }

    private fun confirmDeleteSelected(overrideTargets: Map<String, Long>? = null) {
        val targetMap = overrideTargets ?: selectedPaths
        val paths = targetMap.keys.toList()
        if (paths.isEmpty()) return
        val bytes = targetMap.values.sum()
        val useTrash = VeloxPrefs.useTrash(this) && activeTab != TAB_EMPTY
        val sizeSuffix = if (bytes > 0L) " (${Formatters.formatBytes(bytes)})" else ""

        FloatingMenuKit.showFloatingConfirm(
            context = this,
            title = if (useTrash) "¿Mover ${paths.size} elemento(s) a papelera?" else "¿Eliminar ${paths.size} elemento(s)$sizeSuffix?",
            message = if (useTrash) {
                "Se moverán a la papelera donde podrás restaurarlos si cambias de opinión."
            } else {
                "Se eliminarán permanentemente del dispositivo."
            },
            positiveLabel = if (useTrash) "Papelera" else "Eliminar",
            danger = !useTrash
        ) {
            loadingBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (deletedCount, removedSet) = withContext(Dispatchers.IO) {
                    val count = if (useTrash) {
                        TrashManager.moveToTrash(paths)
                    } else {
                        val removed = paths.filter { VeloxNative.deleteEntry(it) }
                        if (removed.isNotEmpty()) {
                            VeloxNative.indexBatchUpdate(removed.toTypedArray(), emptyArray())
                        }
                        removed.size
                    }
                    count to paths.filter { !File(it).exists() }.toHashSet()
                }
                loadingBar.visibility = View.GONE
                largestFiles.removeAll { it.path in removedSet }
                apkFiles.removeAll { it.path in removedSet }
                emptyDirs.removeAll { it in removedSet }
                val iter = dupGroups.iterator()
                while (iter.hasNext()) {
                    val g = iter.next()
                    g.paths.removeAll { it in removedSet }
                    if (g.paths.size < 2) iter.remove()
                }
                if (overrideTargets == null) {
                    selectedPaths.clear()
                } else {
                    selectedPaths.keys.removeAll(removedSet)
                }
                updateSelectionUi()
                refreshSummaryAndChart()
                rebuildTabs()
                rebuildVisibleRows()
                Toast.makeText(
                    this@StorageAnalyzerActivity,
                    if (useTrash) "Movidos $deletedCount a la papelera" else "Eliminados $deletedCount elemento(s)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun openFolderInMain(path: String) {
        setResult(Activity.RESULT_OK, Intent().putExtra(VeloxFileOpener.EXTRA_OPEN_PATH, path))
        finish()
    }

    private inner class ProportionalBarView(context: android.content.Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private val clipPath = android.graphics.Path()
        private var segments: List<Pair<Long, Int>> = emptyList()

        fun setSegments(segs: List<Pair<Long, Int>>) {
            segments = segs.filter { it.first > 0L }
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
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

    private inner class SimpleBadge(context: android.content.Context) : View(context) {
        private val drawer = FileVectorIconDrawer(dp)
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        var isDir = false
        var category = VeloxNative.CAT_BINARY
        var accentColor = FloatingPalette.ACCENT
        var isSelectedBadge = false

        override fun onDraw(canvas: Canvas) {
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            bgPaint.color = if (isSelectedBadge) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG
            canvas.drawRoundRect(rect, 11f * dp, 11f * dp, bgPaint)
            val tint = if (isSelectedBadge) FloatingPalette.ON_ACCENT else accentColor
            drawer.draw(canvas, rect, category, isDir, tint)
        }
    }

    private inner class BannerVH(
        val root: LinearLayout,
        val titleTv: TextView,
        val subTv: TextView,
        val btn: TextView
    ) : RecyclerView.ViewHolder(root)

    private inner class FolderVH(
        val root: LinearLayout,
        val dot: View,
        val nameTv: TextView,
        val sizeTv: TextView,
        val bar: View,
        val spacer: View
    ) : RecyclerView.ViewHolder(root)

    private inner class DupHeaderVH(
        val root: LinearLayout,
        val textTv: TextView
    ) : RecyclerView.ViewHolder(root)

    private inner class FileRowVH(
        val root: LinearLayout,
        val badge: SimpleBadge,
        val nameTv: TextView,
        val tagTv: TextView,
        val subTv: TextView
    ) : RecyclerView.ViewHolder(root)

    private inner class AnalyzerAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemViewType(position: Int): Int = when (visibleRows[position]) {
            is ListRow.BannerAction -> 0
            is ListRow.FolderRow -> 1
            is ListRow.DupHeader -> 2
            is ListRow.FileRow -> 3
        }

        override fun getItemCount(): Int = visibleRows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return when (viewType) {
                0 -> {
                    val root = LinearLayout(this@StorageAnalyzerActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(14.dpPx(), 12.dpPx(), 14.dpPx(), 12.dpPx())
                        background = FloatingMenuKit.createCapsuleBackground(
                            this@StorageAnalyzerActivity,
                            FloatingPalette.DOCK_ELEVATED,
                            FloatingPalette.DOCK_BORDER,
                            radiusDp = 16f,
                            strokeDp = 1f
                        )
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = 10.dpPx() }
                    }
                    val titleTv = TextView(this@StorageAnalyzerActivity).apply {
                        setTextColor(FloatingPalette.TEXT_PRIMARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        typeface = Typeface.DEFAULT_BOLD
                    }
                    val subTv = TextView(this@StorageAnalyzerActivity).apply {
                        setTextColor(FloatingPalette.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    }
                    val btn = TextView(this@StorageAnalyzerActivity).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                        setPadding(14.dpPx(), 8.dpPx(), 14.dpPx(), 8.dpPx())
                    }
                    root.addView(titleTv)
                    root.addView(subTv)
                    root.addView(btn, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = 8.dpPx() })
                    BannerVH(root, titleTv, subTv, btn)
                }
                1 -> {
                    val root = LinearLayout(this@StorageAnalyzerActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(14.dpPx(), 11.dpPx(), 14.dpPx(), 11.dpPx())
                        background = FloatingMenuKit.createInteractivePillDrawable(
                            this@StorageAnalyzerActivity,
                            FloatingPalette.SURFACE,
                            FloatingPalette.DOCK_BORDER,
                            radiusDp = 16f,
                            strokeDp = 1f
                        )
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = 6.dpPx() }
                    }
                    val topLine = LinearLayout(this@StorageAnalyzerActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val dot = View(this@StorageAnalyzerActivity)
                    topLine.addView(dot, LinearLayout.LayoutParams(10.dpPx(), 10.dpPx()).apply { marginEnd = 10.dpPx() })
                    val nameTv = TextView(this@StorageAnalyzerActivity).apply {
                        setTextColor(FloatingPalette.TEXT_PRIMARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val sizeTv = TextView(this@StorageAnalyzerActivity).apply {
                        setTextColor(FloatingPalette.ACCENT)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = Typeface.DEFAULT_BOLD
                    }
                    topLine.addView(nameTv)
                    topLine.addView(sizeTv)
                    root.addView(topLine)

                    val track = FrameLayout(this@StorageAnalyzerActivity).apply {
                        background = FloatingMenuKit.createCapsuleBackground(
                            this@StorageAnalyzerActivity,
                            FloatingPalette.CHIP_BG,
                            Color.TRANSPARENT,
                            radiusDp = 4f,
                            strokeDp = 0f
                        )
                    }
                    val fillRow = LinearLayout(this@StorageAnalyzerActivity).apply { orientation = LinearLayout.HORIZONTAL }
                    val bar = View(this@StorageAnalyzerActivity)
                    val spacer = View(this@StorageAnalyzerActivity)
                    fillRow.addView(bar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.5f))
                    fillRow.addView(spacer, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.5f))
                    track.addView(fillRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    root.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 6.dpPx()).apply {
                        topMargin = 8.dpPx()
                    })
                    FolderVH(root, dot, nameTv, sizeTv, bar, spacer)
                }
                2 -> {
                    val root = LinearLayout(this@StorageAnalyzerActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(6.dpPx(), 10.dpPx(), 6.dpPx(), 4.dpPx())
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = 2.dpPx() }
                    }
                    val textTv = TextView(this@StorageAnalyzerActivity).apply {
                        setTextColor(FloatingPalette.ACCENT)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = Typeface.DEFAULT_BOLD
                    }
                    root.addView(textTv)
                    DupHeaderVH(root, textTv)
                }
                else -> {
                    val root = LinearLayout(this@StorageAnalyzerActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(12.dpPx(), 9.dpPx(), 12.dpPx(), 9.dpPx())
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = 6.dpPx() }
                    }
                    val badge = SimpleBadge(this@StorageAnalyzerActivity)
                    root.addView(badge, LinearLayout.LayoutParams(40.dpPx(), 40.dpPx()).apply { marginEnd = 10.dpPx() })

                    val col = LinearLayout(this@StorageAnalyzerActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val titleRow = LinearLayout(this@StorageAnalyzerActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val nameTv = TextView(this@StorageAnalyzerActivity).apply {
                        setTextColor(FloatingPalette.TEXT_PRIMARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val tagTv = TextView(this@StorageAnalyzerActivity).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(7.dpPx(), 2.dpPx(), 7.dpPx(), 2.dpPx())
                    }
                    titleRow.addView(nameTv)
                    titleRow.addView(tagTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = 6.dpPx()
                    })
                    val subTv = TextView(this@StorageAnalyzerActivity).apply {
                        setTextColor(FloatingPalette.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.START
                    }
                    col.addView(titleRow)
                    col.addView(subTv)
                    root.addView(col)
                    FileRowVH(root, badge, nameTv, tagTv, subTv)
                }
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = visibleRows[position]) {
                is ListRow.BannerAction -> {
                    val h = holder as BannerVH
                    h.titleTv.text = row.title
                    h.subTv.text = row.subtitle
                    h.btn.text = row.buttonLabel
                    val fill = if (row.danger) FloatingPalette.DANGER else FloatingPalette.ACCENT
                    h.btn.setTextColor(if (row.danger) Color.WHITE else FloatingPalette.ON_ACCENT)
                    h.btn.background = FloatingMenuKit.createInteractivePillDrawable(
                        this@StorageAnalyzerActivity, fill, Color.TRANSPARENT, radiusDp = 14f, strokeDp = 0f
                    )
                    h.btn.setOnClickListener { row.onClick() }
                }
                is ListRow.FolderRow -> {
                    val h = holder as FolderVH
                    h.dot.background = FloatingMenuKit.createCapsuleBackground(
                        this@StorageAnalyzerActivity, row.item.color, Color.TRANSPARENT, radiusDp = 5f, strokeDp = 0f
                    )
                    h.nameTv.text = File(row.item.path).name.ifEmpty { row.item.path }
                    val pct = (row.share * 100f).toInt()
                    h.sizeTv.text = "${Formatters.formatBytes(row.item.size)} ($pct%)"
                    h.bar.background = FloatingMenuKit.createCapsuleBackground(
                        this@StorageAnalyzerActivity, row.item.color, Color.TRANSPARENT, radiusDp = 4f, strokeDp = 0f
                    )
                    (h.bar.layoutParams as LinearLayout.LayoutParams).weight = row.share.coerceAtLeast(0.02f)
                    (h.spacer.layoutParams as LinearLayout.LayoutParams).weight = (1f - row.share).coerceAtLeast(0f)
                    h.bar.requestLayout()
                    h.root.setOnClickListener { openFolderInMain(row.item.path) }
                }
                is ListRow.DupHeader -> {
                    val h = holder as DupHeaderVH
                    val wasted = row.fileSize * (row.count - 1).coerceAtLeast(0)
                    h.textTv.text = "${row.count}× ${Formatters.formatBytes(row.fileSize)}  •  ${Formatters.formatBytes(wasted)} recuperables"
                }
                is ListRow.FileRow -> {
                    val h = holder as FileRowVH
                    val isSel = selectedPaths.containsKey(row.path)
                    h.root.background = FloatingMenuKit.createInteractivePillDrawable(
                        this@StorageAnalyzerActivity,
                        if (isSel) FloatingPalette.DOCK_ACTIVE_BG else FloatingPalette.SURFACE,
                        if (isSel) FloatingPalette.ACCENT else FloatingPalette.DOCK_BORDER,
                        radiusDp = 15f,
                        strokeDp = 1f
                    )
                    val cat = if (row.isDir) VeloxNative.CAT_DIR else VeloxFileOpener.inferCategory(row.path)
                    h.badge.isDir = row.isDir
                    h.badge.category = cat
                    h.badge.accentColor = VeloxFileOpener.categoryTint(cat)
                    h.badge.isSelectedBadge = isSel
                    h.badge.invalidate()

                    val f = File(row.path)
                    h.nameTv.text = f.name.ifEmpty { row.path }
                    if (row.badgeTag != null) {
                        h.tagTv.visibility = View.VISIBLE
                        h.tagTv.text = row.badgeTag
                        val isCopy = row.badgeTag == "Copia"
                        h.tagTv.setTextColor(if (isCopy) FloatingPalette.DANGER else FloatingPalette.SUCCESS)
                        h.tagTv.background = FloatingMenuKit.createCapsuleBackground(
                            this@StorageAnalyzerActivity,
                            if (isCopy) 0x22F85149 else 0x223FB950,
                            Color.TRANSPARENT, radiusDp = 8f, strokeDp = 0f
                        )
                    } else {
                        h.tagTv.visibility = View.GONE
                    }
                    val szPrefix = if (row.isDir) "Carpeta vacía • " else "${Formatters.formatBytes(row.size)} • "
                    h.subTv.text = "$szPrefix${f.parent ?: ""}"

                    fun toggle() {
                        if (selectedPaths.remove(row.path) == null) {
                            selectedPaths[row.path] = row.size
                        }
                        updateSelectionUi()
                        notifyItemChanged(position)
                    }
                    h.badge.setOnClickListener { toggle() }
                    h.root.setOnClickListener {
                        if (selectedPaths.isNotEmpty() || row.isDir || activeTab == TAB_DUPLICATES) {
                            toggle()
                        } else {
                            VeloxFileOpener.openFile(this@StorageAnalyzerActivity, row.path, cat)
                        }
                    }
                    h.root.setOnLongClickListener {
                        if (row.isDir) {
                            openFolderInMain(f.parent ?: rootPath)
                        } else {
                            toggle()
                        }
                        true
                    }
                }
            }
        }
    }
}
