package com.velox.files

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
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
import com.velox.files.ui.FloatingSearchCapsule
import com.velox.files.ui.FloatingTopBar
import com.velox.files.ui.ThumbnailLoader
import com.velox.files.ui.setFloatingVisible
import com.velox.files.util.Formatters
import com.velox.files.util.TrashManager
import com.velox.files.util.VeloxFileOpener
import com.velox.files.util.VeloxPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Displays files for a selected Dashboard category (Images, Videos, Audio, Documents, Archives,
 * APKs) or Recent files (last 7 days), powered by Rust parallel `listCategoryFiles`.
 */
class CategoryFilesActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ROOT_PATH = "extra_root_path"
        const val EXTRA_BUCKET = "extra_bucket"
        const val EXTRA_TITLE = "extra_title"
    }

    private data class CatFile(
        val mtime: Long,
        val size: Long,
        val category: Int,
        val path: String,
        val name: String,
        val parent: String
    )

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    private lateinit var rootPath: String
    private var bucket: Int = VeloxNative.BUCKET_RECENTS
    private var screenTitle: String = "Recientes"

    private lateinit var topBar: FloatingTopBar
    private lateinit var searchCapsule: FloatingSearchCapsule
    private lateinit var recyclerView: RecyclerView
    private lateinit var loadingBar: ProgressBar
    private lateinit var emptyText: TextView
    private lateinit var selectionDock: FloatingDock
    private lateinit var selCountText: TextView

    private val allFiles = mutableListOf<CatFile>()
    private val visibleFiles = mutableListOf<CatFile>()
    private val selectedPaths = linkedSetOf<String>()
    private var filterQuery = ""
    private var sortMode = 0 // 0=Recent, 1=Size desc, 2=Name asc

    private lateinit var adapter: CatAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)

        rootPath = intent.getStringExtra(EXTRA_ROOT_PATH)
            ?: Environment.getExternalStorageDirectory().absolutePath
        bucket = intent.getIntExtra(EXTRA_BUCKET, VeloxNative.BUCKET_RECENTS)
        screenTitle = intent.getStringExtra(EXTRA_TITLE) ?: "Recientes"

        val root = FrameLayout(this).apply {
            setBackgroundColor(FloatingPalette.BG)
        }

        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@CategoryFilesActivity)
            clipToPadding = false
            setPadding(12.dpPx(), 84.dpPx(), 12.dpPx(), 96.dpPx())
        }
        adapter = CatAdapter()
        recyclerView.adapter = adapter

        topBar = FloatingTopBar(
            this,
            title = screenTitle,
            subtitle = "Escaneando…",
            onBack = { finish() }
        )
        topBar.addTrailingIcon(FloatingIcon.SEARCH) { toggleSearch() }
        topBar.addTrailingIcon(FloatingIcon.SORT) { showSortMenu() }

        searchCapsule = FloatingSearchCapsule(
            this,
            hint = "Filtrar $screenTitle…",
            showNavArrows = false,
            onClose = { toggleSearch(forceClose = true) }
        ).apply {
            visibility = View.GONE
            setOnQueryChanged { q ->
                filterQuery = q.trim()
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

        emptyText = TextView(this).apply {
            text = "No se encontraron archivos"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            visibility = View.GONE
        }

        loadingBar = ProgressBar(this).apply { visibility = View.VISIBLE }

        selectionDock = FloatingDock(this, compact = true).apply {
            visibility = View.GONE
            selCountText = TextView(this@CategoryFilesActivity).apply {
                text = "0"
                setTextColor(FloatingPalette.ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(10.dpPx(), 4.dpPx(), 10.dpPx(), 4.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@CategoryFilesActivity,
                    FloatingPalette.DOCK_ACTIVE_BG,
                    0x5538BDF8,
                    radiusDp = 14f,
                    strokeDp = 1f
                )
            }
            addView(selCountText, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 4.dpPx(); marginEnd = 4.dpPx() })
            addAction(FloatingIcon.SELECT_ALL, "") { toggleSelectAll() }.contentDescription = "Todo"
            addAction(FloatingIcon.JUMP, "Carpeta") {
                val first = selectedPaths.firstOrNull() ?: return@addAction
                val parent = File(first).parent ?: return@addAction
                returnFolderToMain(parent)
            }
            addAction(FloatingIcon.SHARE, "") {
                VeloxFileOpener.shareFiles(this@CategoryFilesActivity, selectedPaths.toList())
            }.contentDescription = "Compartir"
            addAction(FloatingIcon.DELETE, "", FloatingPalette.DANGER) {
                confirmDeleteSelected()
            }.contentDescription = "Eliminar"
            addAction(FloatingIcon.CLOSE, "", FloatingPalette.TEXT_SECONDARY) {
                selectedPaths.clear()
                updateSelectionUi()
                adapter.notifyDataSetChanged()
            }.contentDescription = "Cancelar"
        }

        root.addView(recyclerView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        root.addView(emptyText, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
        root.addView(loadingBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
        root.addView(topStack, FloatingMenuKit.topFloatingBarLayoutParams(this))
        root.addView(selectionDock, FloatingMenuKit.bottomFloatingDockLayoutParams(this))

        setContentView(root)
        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, _ ->
            (topStack.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            topStack.requestLayout()
            (selectionDock.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + 14.dpPx()
            selectionDock.requestLayout()
            recyclerView.setPadding(12.dpPx(), top + 78.dpPx(), 12.dpPx(), bottom + 96.dpPx())
        }

        loadFiles()
    }

    private fun loadFiles() {
        loadingBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val rows = withContext(Dispatchers.IO) {
                VeloxNative.listCategoryFiles(rootPath, bucket, 7, 1500)
            }
            loadingBar.visibility = View.GONE
            allFiles.clear()
            if (rows != null) {
                for (r in rows) {
                    val p = r.split('|', limit = 4)
                    if (p.size < 4) continue
                    val mtime = p[0].toLongOrNull() ?: 0L
                    val size = p[1].toLongOrNull() ?: 0L
                    val cat = p[2].toIntOrNull() ?: VeloxNative.CAT_BINARY
                    val path = p[3]
                    val f = File(path)
                    allFiles.add(CatFile(mtime, size, cat, path, f.name, f.parent ?: ""))
                }
            }
            applyFilterAndSort()
        }
    }

    private fun applyFilterAndSort() {
        visibleFiles.clear()
        val q = filterQuery.lowercase()
        for (item in allFiles) {
            if (q.isEmpty() || item.name.lowercase().contains(q) || item.parent.lowercase().contains(q)) {
                visibleFiles.add(item)
            }
        }
        when (sortMode) {
            1 -> visibleFiles.sortByDescending { it.size }
            2 -> visibleFiles.sortBy { it.name.lowercase() }
            else -> visibleFiles.sortByDescending { it.mtime }
        }
        val totalBytes = visibleFiles.sumOf { it.size }
        topBar.setSubtitle("${visibleFiles.size} archivo(s) • ${Formatters.formatBytes(totalBytes)}")
        emptyText.visibility = if (visibleFiles.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun toggleSearch(forceClose: Boolean = false) {
        val show = !forceClose && searchCapsule.visibility != View.VISIBLE
        if (!show) {
            searchCapsule.input.setText("")
            filterQuery = ""
            applyFilterAndSort()
        }
        searchCapsule.setFloatingVisible(show, animate = true, fromTop = true)
    }

    private fun showSortMenu() {
        FloatingMenuKit.showFloatingChoices(
            context = this,
            title = "Ordenar archivos",
            items = listOf("Más recientes primero", "Mayor tamaño primero", "Nombre (A–Z)"),
            selectedIndex = sortMode
        ) { which ->
            sortMode = which
            applyFilterAndSort()
        }
    }

    private fun toggleSelectAll() {
        if (selectedPaths.size == visibleFiles.size) {
            selectedPaths.clear()
        } else {
            selectedPaths.clear()
            visibleFiles.forEach { selectedPaths.add(it.path) }
        }
        updateSelectionUi()
        adapter.notifyDataSetChanged()
    }

    private fun updateSelectionUi() {
        selCountText.text = selectedPaths.size.toString()
        selectionDock.visibility = if (selectedPaths.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun returnFolderToMain(folderPath: String) {
        setResult(Activity.RESULT_OK, Intent().putExtra(VeloxFileOpener.EXTRA_OPEN_PATH, folderPath))
        finish()
    }

    private fun confirmDeleteSelected(overrideTargets: List<String>? = null) {
        val targets = overrideTargets ?: selectedPaths.toList()
        if (targets.isEmpty()) return
        val useTrash = VeloxPrefs.useTrash(this)
        FloatingMenuKit.showFloatingConfirm(
            context = this,
            title = if (useTrash) "¿Mover ${targets.size} archivo(s) a papelera?" else "¿Eliminar ${targets.size} archivo(s)?",
            message = if (useTrash) "Podrás restaurarlos luego desde la papelera." else "Esta acción es permanente.",
            positiveLabel = if (useTrash) "Papelera" else "Eliminar",
            danger = !useTrash
        ) {
            loadingBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val (ok, goneSet) = withContext(Dispatchers.IO) {
                    val count = if (useTrash) {
                        TrashManager.moveToTrash(targets)
                    } else {
                        val removed = targets.filter { VeloxNative.deleteEntry(it) }
                        if (removed.isNotEmpty()) {
                            VeloxNative.indexBatchUpdate(removed.toTypedArray(), emptyArray())
                        }
                        removed.size
                    }
                    count to targets.filter { !File(it).exists() }.toHashSet()
                }
                loadingBar.visibility = View.GONE
                allFiles.removeAll { it.path in goneSet }
                if (overrideTargets == null) {
                    selectedPaths.clear()
                } else {
                    selectedPaths.removeAll(goneSet)
                }
                updateSelectionUi()
                applyFilterAndSort()
                Toast.makeText(
                    this@CategoryFilesActivity,
                    if (useTrash) "Movidos $ok a la papelera" else "Eliminados $ok archivo(s)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun showItemActions(item: CatFile) {
        val actions = listOf(
            FloatingMenuKit.FloatingActionItem("Abrir archivo", FloatingIcon.VIEW_MODE),
            FloatingMenuKit.FloatingActionItem("Ir a carpeta contenedora", FloatingIcon.JUMP),
            FloatingMenuKit.FloatingActionItem("Compartir", FloatingIcon.SHARE),
            FloatingMenuKit.FloatingActionItem(
                if (VeloxPrefs.useTrash(this)) "Mover a papelera" else "Eliminar",
                FloatingIcon.DELETE,
                danger = true
            )
        )
        FloatingMenuKit.showFloatingActionMenu(
            context = this,
            title = item.name,
            subtitle = "${Formatters.formatBytes(item.size)} • ${item.parent}",
            items = actions
        ) { which ->
            when (which) {
                0 -> VeloxFileOpener.openFile(this, item.path, item.category)
                1 -> returnFolderToMain(item.parent)
                2 -> VeloxFileOpener.shareFiles(this, listOf(item.path))
                3 -> {
                    confirmDeleteSelected(overrideTargets = listOf(item.path))
                }
            }
        }
    }

    private inner class ThumbBadgeView(context: android.content.Context) : View(context) {
        private val drawer = FileVectorIconDrawer(dp)
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val rect = RectF()
        private val srcRect = Rect()
        private val clipPath = android.graphics.Path()
        var boundPath: String = ""
        var category: Int = VeloxNative.CAT_BINARY
        var isSelectedBadge: Boolean = false
        var thumb: Bitmap? = null

        override fun onDraw(canvas: Canvas) {
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            val r = 11f * dp
            val bmp = thumb
            if (bmp != null && !bmp.isRecycled && !isSelectedBadge) {
                val save = canvas.save()
                clipPath.reset()
                clipPath.addRoundRect(rect, r, r, android.graphics.Path.Direction.CW)
                canvas.clipPath(clipPath)
                srcRect.set(0, 0, bmp.width, bmp.height)
                canvas.drawBitmap(bmp, srcRect, rect, bmpPaint)
                canvas.restoreToCount(save)
                return
            }
            bgPaint.color = if (isSelectedBadge) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG
            canvas.drawRoundRect(rect, r, r, bgPaint)
            val tint = if (isSelectedBadge) FloatingPalette.ON_ACCENT else VeloxFileOpener.categoryTint(category)
            drawer.draw(canvas, rect, category, isDir = false, iconTint = tint)
        }
    }

    private inner class CatVH(val row: LinearLayout) : RecyclerView.ViewHolder(row) {
        val badge = ThumbBadgeView(this@CategoryFilesActivity)
        val nameTv = TextView(this@CategoryFilesActivity)
        val metaTv = TextView(this@CategoryFilesActivity)

        init {
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(12.dpPx(), 9.dpPx(), 12.dpPx(), 9.dpPx())
            row.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 6.dpPx() }

            row.addView(badge, LinearLayout.LayoutParams(44.dpPx(), 44.dpPx()).apply {
                marginEnd = 12.dpPx()
            })

            val col = LinearLayout(this@CategoryFilesActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            nameTv.setTextColor(FloatingPalette.TEXT_PRIMARY)
            nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            nameTv.typeface = Typeface.DEFAULT_BOLD
            nameTv.maxLines = 1
            nameTv.ellipsize = TextUtils.TruncateAt.END

            metaTv.setTextColor(FloatingPalette.TEXT_SECONDARY)
            metaTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            metaTv.maxLines = 1
            metaTv.ellipsize = TextUtils.TruncateAt.START

            col.addView(nameTv)
            col.addView(metaTv)
            row.addView(col)
        }
    }

    private inner class CatAdapter : RecyclerView.Adapter<CatVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CatVH {
            return CatVH(LinearLayout(this@CategoryFilesActivity))
        }

        override fun getItemCount(): Int = visibleFiles.size

        override fun onBindViewHolder(holder: CatVH, position: Int) {
            val item = visibleFiles[position]
            val selected = item.path in selectedPaths
            holder.row.background = FloatingMenuKit.createInteractivePillDrawable(
                this@CategoryFilesActivity,
                if (selected) FloatingPalette.DOCK_ACTIVE_BG else FloatingPalette.SURFACE,
                if (selected) FloatingPalette.ACCENT else FloatingPalette.DOCK_BORDER,
                radiusDp = 16f,
                strokeDp = 1f
            )
            holder.badge.boundPath = item.path
            holder.badge.category = item.category
            holder.badge.isSelectedBadge = selected
            holder.badge.thumb = ThumbnailLoader.getCached(item.path)
            holder.badge.invalidate()

            if (holder.badge.thumb == null && (item.category == VeloxNative.CAT_IMAGE ||
                    item.category == VeloxNative.CAT_VIDEO ||
                    item.category == VeloxNative.CAT_PDF ||
                    item.category == VeloxNative.CAT_APK)
            ) {
                ThumbnailLoader.requestSmartThumbnail(this@CategoryFilesActivity, item.path, item.category) { p, bmp ->
                    if (holder.badge.boundPath == p) {
                        holder.badge.thumb = bmp
                        holder.badge.invalidate()
                    }
                }
            }

            holder.nameTv.text = item.name
            val parentLabel = File(item.parent).name.ifEmpty { item.parent }
            holder.metaTv.text = "${Formatters.formatBytes(item.size)} • ${Formatters.formatEpochSeconds(item.mtime)} • $parentLabel"

            holder.badge.setOnClickListener { toggleSel(item.path, position) }
            holder.row.setOnClickListener {
                if (selectedPaths.isNotEmpty()) {
                    toggleSel(item.path, position)
                } else {
                    VeloxFileOpener.openFile(this@CategoryFilesActivity, item.path, item.category)
                }
            }
            holder.row.setOnLongClickListener {
                showItemActions(item)
                true
            }
        }

        private fun toggleSel(path: String, pos: Int) {
            if (!selectedPaths.remove(path)) selectedPaths.add(path)
            updateSelectionUi()
            notifyItemChanged(pos)
        }
    }
}
