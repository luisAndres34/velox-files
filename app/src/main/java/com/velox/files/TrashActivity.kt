package com.velox.files

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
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
import com.velox.files.ui.FloatingTopBar
import com.velox.files.util.Formatters
import com.velox.files.util.TrashEntry
import com.velox.files.util.TrashManager
import com.velox.files.util.VeloxPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dedicated Recycle Bin screen: view trashed files/folders with original path & expiration countdown,
 * multi-select restore back to original location, permanent delete, and empty trash.
 */
class TrashActivity : AppCompatActivity() {

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    private lateinit var recyclerView: RecyclerView
    private lateinit var topBar: FloatingTopBar
    private lateinit var emptyText: TextView
    private lateinit var loadingBar: ProgressBar
    private lateinit var emptyBtn: TextView
    private lateinit var selectionDock: FloatingDock
    private lateinit var selCountView: TextView

    private val entries = mutableListOf<TrashEntry>()
    private val selectedIds = linkedSetOf<String>()
    private lateinit var adapter: TrashAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this).apply {
            setBackgroundColor(FloatingPalette.BG)
        }

        topBar = FloatingTopBar(
            this,
            title = "Papelera",
            subtitle = "Cargando…",
            onBack = { finish() }
        )
        emptyBtn = TextView(this).apply {
            text = "Vaciar"
            setTextColor(FloatingPalette.DANGER)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(12.dpPx(), 6.dpPx(), 12.dpPx(), 6.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@TrashActivity,
                0x22F85149,
                0x55F85149,
                radiusDp = 14f,
                strokeDp = 1f
            )
            setOnClickListener { confirmEmptyTrash() }
        }
        topBar.addView(emptyBtn)

        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@TrashActivity)
            clipToPadding = false
            setPadding(12.dpPx(), 96.dpPx(), 12.dpPx(), 108.dpPx())
        }
        adapter = TrashAdapter()
        recyclerView.adapter = adapter

        emptyText = TextView(this).apply {
            text = "La papelera está vacía"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }

        loadingBar = ProgressBar(this).apply {
            visibility = View.GONE
        }

        selectionDock = FloatingDock(this, compact = true).apply {
            visibility = View.GONE
            selCountView = TextView(this@TrashActivity).apply {
                text = "0"
                setTextColor(FloatingPalette.ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(10.dpPx(), 4.dpPx(), 10.dpPx(), 4.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@TrashActivity,
                    FloatingPalette.DOCK_ACTIVE_BG,
                    0x5538BDF8,
                    radiusDp = 14f,
                    strokeDp = 1f
                )
            }
            addView(selCountView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = 4.dpPx()
                marginEnd = 4.dpPx()
            })
            addAction(FloatingIcon.SELECT_ALL, "") { toggleSelectAll() }.contentDescription = "Seleccionar todo"
            addAction(FloatingIcon.ROTATE, "Restaurar", FloatingPalette.SUCCESS) { restoreSelected() }
            addAction(FloatingIcon.DELETE, "Eliminar", FloatingPalette.DANGER) { deleteSelectedPermanently() }
            addAction(FloatingIcon.CLOSE, "", FloatingPalette.TEXT_SECONDARY) {
                selectedIds.clear()
                updateSelectionUi()
                adapter.notifyDataSetChanged()
            }.contentDescription = "Cancelar selección"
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
        root.addView(topBar, FloatingMenuKit.topFloatingBarLayoutParams(this))
        root.addView(selectionDock, FloatingMenuKit.bottomFloatingDockLayoutParams(this))

        setContentView(root)
        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, _ ->
            (topBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            topBar.requestLayout()
            (selectionDock.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + 14.dpPx()
            selectionDock.requestLayout()
            recyclerView.setPadding(12.dpPx(), top + 78.dpPx(), 12.dpPx(), bottom + 96.dpPx())
        }
        reloadEntries()
    }

    private fun reloadEntries() {
        loadingBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                TrashManager.purgeExpired30dIfEnabled(this@TrashActivity)
                TrashManager.listEntries()
            }
            loadingBar.visibility = View.GONE
            entries.clear()
            entries.addAll(loaded)
            selectedIds.retainAll(entries.map { it.id }.toSet())
            adapter.notifyDataSetChanged()
            updateHeaderAndEmpty()
            updateSelectionUi()
        }
    }

    private fun updateHeaderAndEmpty() {
        val totalBytes = entries.sumOf { it.sizeBytes }
        val autoLabel = if (VeloxPrefs.trashAutoClean30d(this)) " • Auto-limpieza 30d" else ""
        topBar.setSubtitle(
            if (entries.isEmpty()) {
                "0 elementos$autoLabel"
            } else {
                "${entries.size} elemento(s) • ${Formatters.formatBytes(totalBytes)}$autoLabel"
            }
        )
        emptyText.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        emptyBtn.isEnabled = entries.isNotEmpty()
        emptyBtn.alpha = if (entries.isNotEmpty()) 1f else 0.4f
    }

    private fun updateSelectionUi() {
        selCountView.text = selectedIds.size.toString()
        selectionDock.visibility = if (selectedIds.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun toggleSelectAll() {
        if (selectedIds.size == entries.size) {
            selectedIds.clear()
        } else {
            selectedIds.clear()
            entries.forEach { selectedIds.add(it.id) }
        }
        updateSelectionUi()
        adapter.notifyDataSetChanged()
    }

    private fun restoreSelected() {
        val targets = entries.filter { it.id in selectedIds }
        if (targets.isEmpty()) return
        restoreEntries(targets)
    }

    private fun restoreEntries(targets: List<TrashEntry>) {
        loadingBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) { TrashManager.restoreEntries(targets) }
            loadingBar.visibility = View.GONE
            selectedIds.clear()
            Toast.makeText(
                this@TrashActivity,
                "Restaurado(s) $count elemento(s) a su ruta original",
                Toast.LENGTH_SHORT
            ).show()
            reloadEntries()
        }
    }

    private fun deleteSelectedPermanently(overrideTargets: List<TrashEntry>? = null) {
        val targets = overrideTargets ?: entries.filter { it.id in selectedIds }
        if (targets.isEmpty()) return
        FloatingMenuKit.showFloatingConfirm(
            context = this,
            title = "¿Eliminar permanentemente?",
            message = "Se eliminarán definitivamente ${targets.size} elemento(s) sin posibilidad de recuperación.",
            positiveLabel = "Eliminar",
            danger = true
        ) {
            loadingBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val count = withContext(Dispatchers.IO) { TrashManager.deletePermanently(targets) }
                loadingBar.visibility = View.GONE
                if (overrideTargets == null) {
                    selectedIds.clear()
                } else {
                    targets.forEach { selectedIds.remove(it.id) }
                }
                Toast.makeText(this@TrashActivity, "Eliminados $count elemento(s)", Toast.LENGTH_SHORT).show()
                reloadEntries()
            }
        }
    }

    private fun confirmEmptyTrash() {
        if (entries.isEmpty()) return
        FloatingMenuKit.showFloatingConfirm(
            context = this,
            title = "¿Vaciar papelera?",
            message = "Se eliminarán permanentemente ${entries.size} elemento(s).",
            positiveLabel = "Vaciar",
            danger = true
        ) {
            loadingBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val count = withContext(Dispatchers.IO) { TrashManager.emptyTrash() }
                loadingBar.visibility = View.GONE
                selectedIds.clear()
                Toast.makeText(this@TrashActivity, "Papelera vaciada ($count)", Toast.LENGTH_SHORT).show()
                reloadEntries()
            }
        }
    }

    private fun showEntryMenu(entry: TrashEntry) {
        val actions = listOf(
            FloatingMenuKit.FloatingActionItem("Restaurar a ruta original", FloatingIcon.ROTATE),
            FloatingMenuKit.FloatingActionItem("Eliminar permanentemente", FloatingIcon.DELETE, danger = true)
        )
        FloatingMenuKit.showFloatingActionMenu(
            context = this,
            title = entry.displayName,
            subtitle = "Origen: ${entry.originalParent}",
            items = actions
        ) { which ->
            when (which) {
                0 -> restoreEntries(listOf(entry))
                1 -> {
                    deleteSelectedPermanently(overrideTargets = listOf(entry))
                }
            }
        }
    }

    private inner class TrashIconBadge(context: android.content.Context) : View(context) {
        private val drawer = FileVectorIconDrawer(dp)
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        var isDir = false
        var isSelectedBadge = false
        var category = VeloxNative.CAT_BINARY

        override fun onDraw(canvas: Canvas) {
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            bgPaint.color = if (isSelectedBadge) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG
            val r = 11f * dp
            canvas.drawRoundRect(rect, r, r, bgPaint)
            val tint = if (isSelectedBadge) FloatingPalette.ON_ACCENT else FloatingPalette.ACCENT
            drawer.draw(canvas, rect, category, isDir, tint)
        }
    }

    private inner class TrashVH(val row: LinearLayout) : RecyclerView.ViewHolder(row) {
        val icon: TrashIconBadge = TrashIconBadge(this@TrashActivity)
        val nameText: TextView = TextView(this@TrashActivity)
        val originText: TextView = TextView(this@TrashActivity)
        val metaText: TextView = TextView(this@TrashActivity)

        init {
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
            row.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 6.dpPx() }

            row.addView(icon, LinearLayout.LayoutParams(42.dpPx(), 42.dpPx()).apply {
                marginEnd = 12.dpPx()
            })

            val col = LinearLayout(this@TrashActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            nameText.setTextColor(FloatingPalette.TEXT_PRIMARY)
            nameText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            nameText.typeface = Typeface.DEFAULT_BOLD
            nameText.maxLines = 1
            nameText.ellipsize = TextUtils.TruncateAt.END

            originText.setTextColor(FloatingPalette.TEXT_SECONDARY)
            originText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            originText.maxLines = 1
            originText.ellipsize = TextUtils.TruncateAt.START

            metaText.setTextColor(FloatingPalette.TEXT_SECONDARY)
            metaText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            metaText.maxLines = 1
            metaText.ellipsize = TextUtils.TruncateAt.END

            col.addView(nameText)
            col.addView(originText)
            col.addView(metaText)
            row.addView(col)
        }
    }

    private inner class TrashAdapter : RecyclerView.Adapter<TrashVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TrashVH {
            return TrashVH(LinearLayout(this@TrashActivity))
        }

        override fun getItemCount(): Int = entries.size

        override fun onBindViewHolder(holder: TrashVH, position: Int) {
            val e = entries[position]
            val selected = e.id in selectedIds
            holder.row.background = FloatingMenuKit.createInteractivePillDrawable(
                this@TrashActivity,
                if (selected) FloatingPalette.DOCK_ACTIVE_BG else FloatingPalette.SURFACE,
                if (selected) FloatingPalette.ACCENT else FloatingPalette.DOCK_BORDER,
                radiusDp = 16f,
                strokeDp = 1f
            )
            holder.icon.isDir = e.isDir
            holder.icon.category = inferCategory(e.displayName, e.isDir)
            holder.icon.isSelectedBadge = selected
            holder.icon.invalidate()

            holder.nameText.text = e.displayName
            holder.originText.text = e.originalParent

            val delDate = Formatters.formatEpochSeconds(e.deletedAtMs / 1000L)
            val daysLeft = if (VeloxPrefs.trashAutoClean30d(this@TrashActivity) && e.deletedAtMs > 0L) {
                val remMs = (e.deletedAtMs + TrashManager.RETENTION_MS - System.currentTimeMillis()).coerceAtLeast(0L)
                val d = (remMs / 86_400_000L).toInt()
                " • ${d}d restantes"
            } else ""
            val szLabel = if (e.isDir) "Carpeta (${Formatters.formatBytes(e.sizeBytes)})" else Formatters.formatBytes(e.sizeBytes)
            holder.metaText.text = "$szLabel • $delDate$daysLeft"

            holder.icon.setOnClickListener {
                toggleItem(e.id, position)
            }
            holder.row.setOnClickListener {
                if (selectedIds.isNotEmpty()) {
                    toggleItem(e.id, position)
                } else {
                    showEntryMenu(e)
                }
            }
            holder.row.setOnLongClickListener {
                toggleItem(e.id, position)
                true
            }
        }

        private fun toggleItem(id: String, pos: Int) {
            if (!selectedIds.remove(id)) selectedIds.add(id)
            updateSelectionUi()
            notifyItemChanged(pos)
        }
    }

    private fun inferCategory(name: String, isDir: Boolean): Int {
        if (isDir) return VeloxNative.CAT_DIR
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "avif" -> VeloxNative.CAT_IMAGE
            "mp4", "mkv", "webm", "avi", "mov" -> VeloxNative.CAT_VIDEO
            "mp3", "flac", "wav", "ogg", "opus", "m4a", "aac" -> VeloxNative.CAT_AUDIO
            "pdf" -> VeloxNative.CAT_PDF
            "xlsx", "xls", "ods", "csv" -> VeloxNative.CAT_SHEET
            "docx" -> VeloxNative.CAT_WORD
            "pptx", "ppsx" -> VeloxNative.CAT_SLIDE
            "zip", "7z", "tar", "gz", "tgz", "rar" -> VeloxNative.CAT_ARCHIVE
            "apk", "apks", "xapk" -> VeloxNative.CAT_APK
            "txt", "md", "json", "xml", "log", "kt", "rs", "java", "py", "js" -> VeloxNative.CAT_TEXT
            else -> VeloxNative.CAT_BINARY
        }
    }
}
