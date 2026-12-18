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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.velox.files.nativecore.VeloxNative
import com.velox.files.ui.FileVectorIconDrawer
import com.velox.files.ui.FloatingIcon
import com.velox.files.ui.FloatingIconView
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
 * Dedicated full-screen Velox Home Dashboard ("Inicio"):
 * - Live internal storage breakdown bar (Images, Videos, Audio, Docs, Archives, APKs)
 * - Recents (last 7 days) & 6 Category cards with vector icons
 * - Ecosystem Tools (Analizador, Papelera, Wi-Fi PC, Red, Apps, Bóveda)
 * - Storage Volumes, Downloads & Bookmarks with zero cramped modal scrolling
 */
class DashboardActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CURRENT_PATH = "extra_dashboard_current_path"
    }

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    private val primaryExternalPath: String by lazy {
        Environment.getExternalStorageDirectory().absolutePath
    }
    private var currentPath: String = ""
    private var lastAppliedThemeMode: Int = -1

    private lateinit var topBar: FloatingTopBar
    private lateinit var scroll: ScrollView
    private lateinit var contentCol: LinearLayout
    private lateinit var breakdownBar: StorageBreakdownBarView
    private lateinit var storageLabelTv: TextView
    private lateinit var recentMetaTv: TextView
    private lateinit var trashSubTv: TextView
    private val bucketMetaViews = HashMap<Int, TextView>()

    private val childFolderLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val path = res.data?.getStringExtra(VeloxFileOpener.EXTRA_OPEN_PATH)
        if (!path.isNullOrEmpty()) {
            returnFolderToExplorer(path)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        lastAppliedThemeMode = VeloxPrefs.themeMode(this)
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)

        currentPath = intent.getStringExtra(EXTRA_CURRENT_PATH)?.takeIf { it.isNotBlank() }
            ?: primaryExternalPath

        val root = FrameLayout(this).apply {
            setBackgroundColor(FloatingPalette.BG)
        }

        scroll = ScrollView(this).apply {
            clipToPadding = false
            setPadding(14.dpPx(), 78.dpPx(), 14.dpPx(), 36.dpPx())
        }
        contentCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        scroll.addView(contentCol)
        root.addView(
            scroll,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        topBar = FloatingTopBar(
            this,
            title = "Inicio",
            subtitle = "Panel de almacenamiento y herramientas",
            onBack = { finish() }
        ).apply {
            addTrailingIcon(FloatingIcon.MORE) {
                startActivity(Intent(this@DashboardActivity, SettingsActivity::class.java))
            }
        }
        root.addView(topBar, FloatingMenuKit.topFloatingBarLayoutParams(this))

        setContentView(root)

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, _ ->
            (topBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            topBar.requestLayout()
            scroll.setPadding(14.dpPx(), top + 74.dpPx(), 14.dpPx(), bottom + 28.dpPx())
        }

        buildDashboardContent()
        loadLiveStats()
    }

    override fun onResume() {
        super.onResume()
        val newTheme = VeloxPrefs.themeMode(this)
        if (lastAppliedThemeMode != -1 && newTheme != lastAppliedThemeMode) {
            recreate()
        }
    }

    private fun returnFolderToExplorer(path: String) {
        setResult(Activity.RESULT_OK, Intent().putExtra(VeloxFileOpener.EXTRA_OPEN_PATH, path))
        finish()
    }

    private fun buildDashboardContent() {
        contentCol.removeAllViews()
        bucketMetaViews.clear()

        // 1. Storage Overview Card
        val storageCard = createCard()
        val sp = VeloxNative.getStorageSpace(primaryExternalPath)
        val totalBytes = sp?.getOrNull(0) ?: 0L
        val freeBytes = sp?.getOrNull(1) ?: 0L
        val usedBytes = (totalBytes - freeBytes).coerceAtLeast(0L)
        val pct = if (totalBytes > 0L) ((usedBytes * 100L) / totalBytes).toInt() else 0

        val stHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        stHeaderRow.addView(TextView(this).apply {
            text = "Almacenamiento interno"
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        stHeaderRow.addView(TextView(this).apply {
            text = "$pct%"
            setTextColor(FloatingPalette.ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        })
        storageCard.addView(stHeaderRow)

        storageLabelTv = TextView(this).apply {
            text = if (totalBytes > 0L) {
                "${Formatters.formatBytes(usedBytes)} usados de ${Formatters.formatBytes(totalBytes)} • ${Formatters.formatBytes(freeBytes)} libres"
            } else {
                "Almacenamiento principal"
            }
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, 4.dpPx(), 0, 10.dpPx())
        }
        storageCard.addView(storageLabelTv)

        breakdownBar = StorageBreakdownBarView(this, totalBytes)
        storageCard.addView(
            breakdownBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 10.dpPx())
        )
        storageCard.setOnClickListener { returnFolderToExplorer(primaryExternalPath) }
        contentCol.addView(storageCard, cardLp())

        // 2. Recents Card (Last 7 days)
        val recentsCard = createCard().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                childFolderLauncher.launch(Intent(this@DashboardActivity, CategoryFilesActivity::class.java).apply {
                    putExtra(CategoryFilesActivity.EXTRA_ROOT_PATH, primaryExternalPath)
                    putExtra(CategoryFilesActivity.EXTRA_BUCKET, -1)
                    putExtra(CategoryFilesActivity.EXTRA_TITLE, "Recientes (7 días)")
                })
            }
        }
        val recIconBox = makeIconBadge(FloatingIcon.LIST, FloatingPalette.ACCENT)
        recentsCard.addView(recIconBox, LinearLayout.LayoutParams(40.dpPx(), 40.dpPx()).apply {
            marginEnd = 12.dpPx()
        })
        val recTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        recTextCol.addView(TextView(this).apply {
            text = "Recientes (últimos 7 días)"
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        recentMetaTv = TextView(this).apply {
            text = "Escaneando archivos recientes…"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 2.dpPx(), 0, 0)
        }
        recTextCol.addView(recentMetaTv)
        recentsCard.addView(recTextCol)
        recentsCard.addView(FloatingIconView(this, FloatingIcon.NEXT, FloatingPalette.TEXT_SECONDARY, 16))
        contentCol.addView(recentsCard, cardLp())

        // 3. Categories 2-column Grid
        addSectionTitle("Categorías")
        val catRows = VeloxFileOpener.CATEGORY_BUCKETS.take(6).chunked(2)
        for (pair in catRows) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { idx, style ->
                val tile = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(12.dpPx(), 12.dpPx(), 12.dpPx(), 12.dpPx())
                    background = FloatingMenuKit.createInteractivePillDrawable(
                        this@DashboardActivity,
                        FloatingPalette.SURFACE,
                        FloatingPalette.DOCK_BORDER,
                        radiusDp = 16f,
                        strokeDp = 1f
                    )
                    setOnClickListener {
                        childFolderLauncher.launch(
                            Intent(this@DashboardActivity, CategoryFilesActivity::class.java).apply {
                                putExtra(CategoryFilesActivity.EXTRA_ROOT_PATH, primaryExternalPath)
                                putExtra(CategoryFilesActivity.EXTRA_BUCKET, style.bucket)
                                putExtra(CategoryFilesActivity.EXTRA_TITLE, style.title)
                            }
                        )
                    }
                }
                tile.addView(CategoryBadgeView(this, style.iconCategory, style.color), LinearLayout.LayoutParams(36.dpPx(), 36.dpPx()).apply {
                    marginEnd = 10.dpPx()
                })
                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(this).apply {
                    text = style.title
                    setTextColor(FloatingPalette.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                val metaTv = TextView(this).apply {
                    text = "…"
                    setTextColor(FloatingPalette.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                bucketMetaViews[style.bucket] = metaTv
                col.addView(metaTv)
                tile.addView(col)

                row.addView(tile, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx == 0) marginEnd = 8.dpPx()
                })
            }
            contentCol.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8.dpPx() })
        }

        // 4. Ecosystem Tools (3x2 clean grid with vector icons)
        addSectionTitle("Herramientas")
        trashSubTv = TextView(this).apply {
            text = "…"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        fun makeToolTile(
            icon: FloatingIcon,
            tint: Int,
            title: String,
            subView: TextView,
            onClick: () -> Unit
        ): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(12.dpPx(), 12.dpPx(), 12.dpPx(), 12.dpPx())
                background = FloatingMenuKit.createInteractivePillDrawable(
                    this@DashboardActivity,
                    FloatingPalette.SURFACE,
                    FloatingPalette.DOCK_BORDER,
                    radiusDp = 16f,
                    strokeDp = 1f
                )
                setOnClickListener { onClick() }
                addView(makeIconBadge(icon, tint), LinearLayout.LayoutParams(34.dpPx(), 34.dpPx()).apply {
                    bottomMargin = 8.dpPx()
                })
                addView(TextView(context).apply {
                    text = title
                    setTextColor(FloatingPalette.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(subView)
            }
        }
        fun subTv(txt: String) = TextView(this).apply {
            text = txt
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val toolsRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        toolsRow1.addView(
            makeToolTile(FloatingIcon.ANALYZE, 0xFF38BDF8.toInt(), "Analizador", subTv("Duplicados")) {
                childFolderLauncher.launch(Intent(this, StorageAnalyzerActivity::class.java).apply {
                    putExtra(StorageAnalyzerActivity.EXTRA_ROOT_PATH, currentPath)
                })
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 8.dpPx() }
        )
        toolsRow1.addView(
            makeToolTile(FloatingIcon.DELETE, 0xFFF85149.toInt(), "Papelera", trashSubTv) {
                startActivity(Intent(this, TrashActivity::class.java))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 8.dpPx() }
        )
        toolsRow1.addView(
            makeToolTile(FloatingIcon.INFO, 0xFFA855F7.toInt(), "Bóveda", subTv("AES-256")) {
                startActivity(Intent(this, VaultActivity::class.java))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        contentCol.addView(toolsRow1, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = 8.dpPx() })

        val toolsRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        toolsRow2.addView(
            makeToolTile(FloatingIcon.SHARE, 0xFF10B981.toInt(), "Wi-Fi PC", subTv("HTTP + QR")) {
                startActivity(Intent(this, WifiShareActivity::class.java).apply {
                    putExtra(WifiShareActivity.EXTRA_INITIAL_PATH, currentPath)
                })
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 8.dpPx() }
        )
        toolsRow2.addView(
            makeToolTile(FloatingIcon.TABS, 0xFF3B82F6.toInt(), "Red LAN", subTv("SMB / SFTP")) {
                startActivity(Intent(this, NetworkBrowserActivity::class.java))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 8.dpPx() }
        )
        toolsRow2.addView(
            makeToolTile(FloatingIcon.ARCHIVE, 0xFF84CC16.toInt(), "Apps", subTv("Backup APK")) {
                startActivity(Intent(this, AppManagerActivity::class.java))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        contentCol.addView(toolsRow2, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = 10.dpPx() })

        // 5. Storage Volumes & Quick Access
        addSectionTitle("Accesos rápidos y volúmenes")
        val quickCard = createCard()
        val roots = Formatters.discoverStorageRoots(VeloxPrefs.preferRootFastPath(this))
        for (vol in roots) {
            addQuickRow(quickCard, FloatingIcon.HOME, vol.label, vol.path) {
                returnFolderToExplorer(vol.path)
            }
        }
        val dlPath = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
        addQuickRow(quickCard, FloatingIcon.NEW_FOLDER, "Descargas", dlPath) {
            returnFolderToExplorer(dlPath)
        }
        val bookmarks = VeloxPrefs.getBookmarks(this)
        val isBookmarked = bookmarks.contains(currentPath)
        addQuickRow(
            quickCard,
            FloatingIcon.BOOKMARK,
            if (isBookmarked) "Quitar carpeta actual de favoritos" else "Guardar carpeta actual en favoritos",
            currentPath,
            accentTint = isBookmarked
        ) {
            val added = VeloxPrefs.toggleBookmark(this, currentPath)
            Toast.makeText(this, if (added) "Guardada en favoritos" else "Quitada de favoritos", Toast.LENGTH_SHORT).show()
            buildDashboardContent()
            loadLiveStats()
        }
        for (bm in bookmarks) {
            addQuickRow(quickCard, FloatingIcon.BOOKMARK, File(bm).name.ifEmpty { bm }, bm, accentTint = true) {
                returnFolderToExplorer(bm)
            }
        }
        contentCol.addView(quickCard, cardLp())
    }

    private fun loadLiveStats() {
        lifecycleScope.launch {
            val (catRaw, trashPair) = withContext(Dispatchers.IO) {
                val c = VeloxNative.scanStorageCategories(primaryExternalPath)
                val t = TrashManager.summary()
                c to t
            }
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

    private fun addSectionTitle(text: String) {
        contentCol.addView(TextView(this).apply {
            this.text = text.uppercase()
            setTextColor(FloatingPalette.ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(4.dpPx(), 10.dpPx(), 4.dpPx(), 6.dpPx())
        })
    }

    private fun createCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(14.dpPx(), 14.dpPx(), 14.dpPx(), 14.dpPx())
        background = FloatingMenuKit.createCapsuleBackground(
            this@DashboardActivity,
            FloatingPalette.SURFACE,
            FloatingPalette.DOCK_BORDER,
            radiusDp = 18f,
            strokeDp = 1f
        )
    }

    private fun cardLp() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = 10.dpPx() }

    private fun makeIconBadge(icon: FloatingIcon, tint: Int): FrameLayout {
        val bgColor = (tint and 0x00FFFFFF) or 0x22000000
        return FrameLayout(this).apply {
            background = FloatingMenuKit.createCapsuleBackground(
                this@DashboardActivity, bgColor, Color.TRANSPARENT, radiusDp = 10f, strokeDp = 0f
            )
            addView(
                FloatingIconView(this@DashboardActivity, icon, tint, 18),
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
        }
    }

    private fun addQuickRow(
        card: LinearLayout,
        icon: FloatingIcon,
        title: String,
        subtitle: String,
        accentTint: Boolean = false,
        onClick: () -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8.dpPx(), 9.dpPx(), 8.dpPx(), 9.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@DashboardActivity, Color.TRANSPARENT, Color.TRANSPARENT, radiusDp = 12f, strokeDp = 0f
            )
            setOnClickListener { onClick() }
        }
        val tint = if (accentTint) FloatingPalette.ACCENT else FloatingPalette.TEXT_SECONDARY
        row.addView(FloatingIconView(this, icon, tint, 18), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = 12.dpPx() })
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(this).apply {
            text = title
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        col.addView(TextView(this).apply {
            text = subtitle
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
        })
        row.addView(col)
        card.addView(row)
    }

    private class CategoryBadgeView(
        context: android.content.Context,
        private val category: Int,
        private val tintColor: Int
    ) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val drawer = FileVectorIconDrawer(density)
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = (tintColor and 0x00FFFFFF) or 0x24000000
        }
        private val rect = RectF()
        override fun onDraw(canvas: Canvas) {
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            canvas.drawRoundRect(rect, 10f * density, 10f * density, bgPaint)
            drawer.draw(canvas, rect, category = category, isDir = false, iconTint = tintColor)
        }
    }

    private class StorageBreakdownBarView(
        context: android.content.Context,
        private val totalBytes: Long
    ) : View(context) {
        private var segments: List<Pair<Long, Int>> = emptyList()
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FloatingPalette.CHIP_BG }
        private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()

        fun update(segs: List<Pair<Long, Int>>) {
            segments = segs
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = h * 0.5f
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, r, r, trackPaint)
            val denom = if (totalBytes > 0L) totalBytes.toFloat() else segments.sumOf { it.first }.toFloat().coerceAtLeast(1f)
            var x = 0f
            for ((bytes, col) in segments) {
                if (bytes <= 0L) continue
                val sw = ((bytes.toFloat() / denom) * w).coerceAtLeast(3f)
                if (x >= w) break
                segPaint.color = col
                rect.set(x, 0f, (x + sw).coerceAtMost(w), h)
                canvas.drawRoundRect(rect, r, r, segPaint)
                x += sw + 1.5f
            }
        }
    }
}
