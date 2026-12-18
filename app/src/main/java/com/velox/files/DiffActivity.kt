package com.velox.files

import android.content.Intent
import android.graphics.Color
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
import com.velox.files.ui.FloatingMenuKit
import com.velox.files.ui.FloatingPalette
import com.velox.files.ui.FloatingTopBar
import com.velox.files.util.Formatters
import com.velox.files.util.VeloxFileOpener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Side-by-side / Unified Text File Diff & Folder Diff Comparator powered by Rust:
 * - Text mode: LCS line-by-line diff (`+` green / `-` red / `=` neutral) + "Solo diferencias" toggle.
 * - Folder mode: compares two directories recursively by size or SHA-256, with filter tabs
 *   (`Todos`, `Modificados`, `Solo A`, `Solo B`) and 1-tap drill-down into modified text files.
 */
class DiffActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH_A = "extra_diff_path_a"
        const val EXTRA_PATH_B = "extra_diff_path_b"
        const val EXTRA_IS_DIR = "extra_diff_is_dir"
    }

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    private lateinit var topBar: FloatingTopBar
    private lateinit var filterBar: LinearLayout
    private lateinit var summaryTv: TextView
    private lateinit var recyclerView: RecyclerView
    private lateinit var loadingBar: ProgressBar
    private lateinit var emptyTv: TextView

    private var pathA: String = ""
    private var pathB: String = ""
    private var isDirMode: Boolean = false

    // Text diff state
    private data class TextDiffRow(val op: Char, val lineA: Int, val lineB: Int, val text: String)
    private var allTextRows: List<TextDiffRow> = emptyList()
    private var onlyChanges: Boolean = false

    // Dir diff state
    private data class DirDiffRow(val status: Char, val sizeA: Long, val sizeB: Long, val relPath: String)
    private var allDirRows: List<DirDiffRow> = emptyList()
    private var dirSameCount: Long = 0L
    private var dirFilter: Char = '*' // '*', 'M', 'A', 'B'
    private var useSha256: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)

        pathA = intent.getStringExtra(EXTRA_PATH_A).orEmpty()
        pathB = intent.getStringExtra(EXTRA_PATH_B).orEmpty()
        val hasDirExtra = intent.hasExtra(EXTRA_IS_DIR)
        isDirMode = if (hasDirExtra) intent.getBooleanExtra(EXTRA_IS_DIR, false) else false

        if (pathA.isEmpty() || pathB.isEmpty()) {
            Toast.makeText(this, "Selecciona dos elementos para comparar", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        if (hasDirExtra) {
            buildUi()
            runDiff()
        } else {
            lifecycleScope.launch {
                isDirMode = withContext(Dispatchers.IO) {
                    File(pathA).isDirectory && File(pathB).isDirectory
                }
                buildUi()
                runDiff()
            }
        }
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(FloatingPalette.BG) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val headerSpacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 74.dpPx())
        }
        col.addView(headerSpacer)

        summaryTv = TextView(this).apply {
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(16.dpPx(), 4.dpPx(), 16.dpPx(), 6.dpPx())
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(summaryTv)

        filterBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(14.dpPx(), 2.dpPx(), 14.dpPx(), 8.dpPx())
        }
        col.addView(filterBar)

        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DiffActivity)
            clipToPadding = false
            setPadding(10.dpPx(), 4.dpPx(), 10.dpPx(), 28.dpPx())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        col.addView(recyclerView)
        root.addView(col)

        emptyTv = TextView(this).apply {
            text = "Sin diferencias encontradas"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(emptyTv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))

        loadingBar = ProgressBar(this).apply { visibility = View.GONE }
        root.addView(loadingBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))

        val nameA = File(pathA).name
        val nameB = File(pathB).name
        topBar = FloatingTopBar(
            this,
            title = if (isDirMode) "Comparar carpetas" else "Comparar archivos",
            subtitle = "$nameA  ⇄  $nameB",
            onBack = { finish() }
        )
        root.addView(topBar, FloatingMenuKit.topFloatingBarLayoutParams(this))

        setContentView(root)

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, _ ->
            (topBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            topBar.requestLayout()
            (headerSpacer.layoutParams as LinearLayout.LayoutParams).height = top + 70.dpPx()
            headerSpacer.requestLayout()
            recyclerView.setPadding(10.dpPx(), 4.dpPx(), 10.dpPx(), bottom + 24.dpPx())
        }

        rebuildFilterBar()
    }

    private fun makeChip(label: String, active: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (active) FloatingPalette.ON_ACCENT else FloatingPalette.TEXT_PRIMARY)
            setPadding(11.dpPx(), 6.dpPx(), 11.dpPx(), 6.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@DiffActivity,
                if (active) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
                if (active) Color.TRANSPARENT else FloatingPalette.DOCK_BORDER,
                radiusDp = 14f,
                strokeDp = if (active) 0f else 1f
            )
            setOnClickListener { onClick() }
        }

    private fun rebuildFilterBar() {
        filterBar.removeAllViews()
        if (!isDirMode) {
            filterBar.addView(makeChip(if (onlyChanges) "Solo diferencias ✓" else "Solo diferencias", onlyChanges) {
                onlyChanges = !onlyChanges
                rebuildFilterBar()
                renderTextDiff()
            })
        } else {
            val tabs = listOf('*' to "Todos", 'M' to "Modif.", 'A' to "Solo A", 'B' to "Solo B")
            for ((code, lbl) in tabs) {
                filterBar.addView(makeChip(lbl, dirFilter == code) {
                    dirFilter = code
                    rebuildFilterBar()
                    renderDirDiff()
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = 6.dpPx()
                })
            }
            filterBar.addView(makeChip(if (useSha256) "SHA-256 ✓" else "SHA-256", useSha256) {
                useSha256 = !useSha256
                rebuildFilterBar()
                runDiff()
            })
        }
    }

    private fun runDiff() {
        loadingBar.visibility = View.VISIBLE
        emptyTv.visibility = View.GONE
        lifecycleScope.launch {
            if (!isDirMode) {
                val rows = withContext(Dispatchers.IO) {
                    VeloxNative.diffTextFiles(pathA, pathB, 2500)?.mapNotNull { raw ->
                        val p = raw.split('|', limit = 4)
                        if (p.size < 4) return@mapNotNull null
                        TextDiffRow(
                            op = p[0].firstOrNull() ?: '=',
                            lineA = p[1].toIntOrNull() ?: 0,
                            lineB = p[2].toIntOrNull() ?: 0,
                            text = p[3]
                        )
                    } ?: emptyList()
                }
                loadingBar.visibility = View.GONE
                allTextRows = rows
                renderTextDiff()
            } else {
                var sameCount = 0L
                val rows = withContext(Dispatchers.IO) {
                    VeloxNative.diffDirectories(pathA, pathB, useSha256)?.mapNotNull { raw ->
                        val p = raw.split('|', limit = 4)
                        when (p.firstOrNull()) {
                            "SAME" -> {
                                sameCount = p.getOrNull(1)?.toLongOrNull() ?: 0L
                                null
                            }
                            "MOD" -> {
                                if (p.size < 4) null else DirDiffRow(
                                    status = 'M',
                                    sizeA = p[1].toLongOrNull() ?: 0L,
                                    sizeB = p[2].toLongOrNull() ?: 0L,
                                    relPath = p[3]
                                )
                            }
                            "ONLY_A" -> {
                                if (p.size < 3) null else DirDiffRow(
                                    status = 'A',
                                    sizeA = p[1].toLongOrNull() ?: 0L,
                                    sizeB = 0L,
                                    relPath = p[2]
                                )
                            }
                            "ONLY_B" -> {
                                if (p.size < 3) null else DirDiffRow(
                                    status = 'B',
                                    sizeA = 0L,
                                    sizeB = p[1].toLongOrNull() ?: 0L,
                                    relPath = p[2]
                                )
                            }
                            else -> null
                        }
                    } ?: emptyList()
                }
                loadingBar.visibility = View.GONE
                dirSameCount = sameCount
                allDirRows = rows
                renderDirDiff()
            }
        }
    }

    private fun renderTextDiff() {
        val added = allTextRows.count { it.op == '+' }
        val removed = allTextRows.count { it.op == '-' }
        summaryTv.text = if (added == 0 && removed == 0) {
            "Los archivos son idénticos (${allTextRows.size} líneas)"
        } else {
            "+$added añadidas  •  -$removed eliminadas  •  ${allTextRows.size} líneas"
        }
        val filtered = if (onlyChanges) allTextRows.filter { it.op != '=' } else allTextRows
        emptyTv.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        recyclerView.adapter = TextDiffAdapter(filtered)
    }

    private fun renderDirDiff() {
        val mod = allDirRows.count { it.status == 'M' }
        val onlyA = allDirRows.count { it.status == 'A' }
        val onlyB = allDirRows.count { it.status == 'B' }
        val modeLabel = if (useSha256) "SHA-256" else "tamaño"
        summaryTv.text = if (allDirRows.isEmpty()) {
            "Las carpetas coinciden completamente ($dirSameCount iguales por $modeLabel)"
        } else {
            "$mod modificados • $onlyA solo en A • $onlyB solo en B • $dirSameCount iguales ($modeLabel)"
        }
        val filtered = if (dirFilter == '*') allDirRows else allDirRows.filter { it.status == dirFilter }
        emptyTv.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        recyclerView.adapter = DirDiffAdapter(filtered)
    }

    private inner class TextDiffHolder(
        val row: LinearLayout,
        val numTv: TextView,
        val signTv: TextView,
        val bodyTv: TextView
    ) : RecyclerView.ViewHolder(row)

    private inner class TextDiffAdapter(private val rows: List<TextDiffRow>) :
        RecyclerView.Adapter<TextDiffHolder>() {

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TextDiffHolder {
            val row = LinearLayout(this@DiffActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(6.dpPx(), 2.dpPx(), 8.dpPx(), 2.dpPx())
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val numTv = TextView(this@DiffActivity).apply {
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(68.dpPx(), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = 8.dpPx()
                }
            }
            val signTv = TextView(this@DiffActivity).apply {
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(14.dpPx(), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val bodyTv = TextView(this@DiffActivity).apply {
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(numTv)
            row.addView(signTv)
            row.addView(bodyTv)
            return TextDiffHolder(row, numTv, signTv, bodyTv)
        }

        override fun onBindViewHolder(holder: TextDiffHolder, position: Int) {
            val r = rows[position]
            val aStr = if (r.lineA > 0) r.lineA.toString() else ""
            val bStr = if (r.lineB > 0) r.lineB.toString() else ""
            holder.numTv.text = "$aStr:$bStr"
            holder.signTv.text = if (r.op == '=') " " else r.op.toString()
            holder.bodyTv.text = r.text

            when (r.op) {
                '+' -> {
                    holder.row.setBackgroundColor(0x223FB950)
                    holder.signTv.setTextColor(0xFF3FB950.toInt())
                }
                '-' -> {
                    holder.row.setBackgroundColor(0x26F85149)
                    holder.signTv.setTextColor(0xFFF85149.toInt())
                }
                else -> {
                    holder.row.setBackgroundColor(Color.TRANSPARENT)
                    holder.signTv.setTextColor(FloatingPalette.TEXT_SECONDARY)
                }
            }
        }
    }

    private inner class DirDiffHolder(
        val card: LinearLayout,
        val badgeTv: TextView,
        val pathTv: TextView,
        val metaTv: TextView
    ) : RecyclerView.ViewHolder(card)

    private inner class DirDiffAdapter(private val rows: List<DirDiffRow>) :
        RecyclerView.Adapter<DirDiffHolder>() {

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DirDiffHolder {
            val card = LinearLayout(this@DiffActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
                background = FloatingMenuKit.createInteractivePillDrawable(
                    this@DiffActivity,
                    FloatingPalette.SURFACE,
                    FloatingPalette.DOCK_BORDER,
                    radiusDp = 14f,
                    strokeDp = 1f
                )
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 6.dpPx() }
            }
            val badgeTv = TextView(this@DiffActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(8.dpPx(), 4.dpPx(), 8.dpPx(), 4.dpPx())
            }
            card.addView(badgeTv, LinearLayout.LayoutParams(48.dpPx(), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = 10.dpPx()
            })

            val col = LinearLayout(this@DiffActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val pathTv = TextView(this@DiffActivity).apply {
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val metaTv = TextView(this@DiffActivity).apply {
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            col.addView(pathTv)
            col.addView(metaTv)
            card.addView(col)
            return DirDiffHolder(card, badgeTv, pathTv, metaTv)
        }

        override fun onBindViewHolder(holder: DirDiffHolder, position: Int) {
            val r = rows[position]
            val (badgeText, badgeBg, badgeFg) = when (r.status) {
                'M' -> Triple("MOD", 0x33F59E0B, 0xFFF59E0B.toInt())
                'A' -> Triple("A", 0x3338BDF8, 0xFF38BDF8.toInt())
                else -> Triple("B", 0x333FB950, 0xFF3FB950.toInt())
            }
            holder.badgeTv.text = badgeText
            holder.badgeTv.setTextColor(badgeFg)
            holder.badgeTv.background = FloatingMenuKit.createCapsuleBackground(
                this@DiffActivity, badgeBg, Color.TRANSPARENT, radiusDp = 8f, strokeDp = 0f
            )
            holder.pathTv.text = r.relPath
            holder.metaTv.text = when (r.status) {
                'M' -> "A: ${Formatters.formatBytes(r.sizeA)}  →  B: ${Formatters.formatBytes(r.sizeB)}"
                'A' -> "Solo en A • ${Formatters.formatBytes(r.sizeA)}"
                else -> "Solo en B • ${Formatters.formatBytes(r.sizeB)}"
            }
            holder.card.setOnClickListener {
                val fa = File(pathA, r.relPath)
                val fb = File(pathB, r.relPath)
                when (r.status) {
                    'M' -> {
                        if (fa.isFile && fb.isFile) {
                            startActivity(Intent(this@DiffActivity, DiffActivity::class.java).apply {
                                putExtra(EXTRA_PATH_A, fa.absolutePath)
                                putExtra(EXTRA_PATH_B, fb.absolutePath)
                                putExtra(EXTRA_IS_DIR, false)
                            })
                        }
                    }
                    'A' -> if (fa.isFile) VeloxFileOpener.openFile(this@DiffActivity, fa.absolutePath)
                    'B' -> if (fb.isFile) VeloxFileOpener.openFile(this@DiffActivity, fb.absolutePath)
                }
            }
        }
    }
}
