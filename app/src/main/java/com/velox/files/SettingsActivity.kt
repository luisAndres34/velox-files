package com.velox.files

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Environment
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.velox.files.nativecore.EngineStats
import com.velox.files.nativecore.VeloxNative
import com.velox.files.ui.FloatingMenuKit
import com.velox.files.ui.FloatingPalette
import com.velox.files.ui.FloatingTopBar
import com.velox.files.ui.ThumbnailLoader
import com.velox.files.util.Formatters
import com.velox.files.util.PrivilegedAccessHelper
import com.velox.files.util.TrashManager
import com.velox.files.util.VeloxPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Dedicated full-screen Velox Files Settings screen with grouped floating cards.
 */
class SettingsActivity : AppCompatActivity() {

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    private lateinit var contentCol: LinearLayout
    private lateinit var topBar: FloatingTopBar

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this).apply {
            setBackgroundColor(FloatingPalette.BG)
        }

        val scroll = ScrollView(this).apply {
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
            title = "Configuración",
            subtitle = "Velox Files",
            onBack = { finish() }
        )
        root.addView(topBar, FloatingMenuKit.topFloatingBarLayoutParams(this))

        setContentView(root)

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, _ ->
            (topBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            topBar.requestLayout()
            scroll.setPadding(14.dpPx(), top + 74.dpPx(), 14.dpPx(), bottom + 28.dpPx())
        }

        rebuildSettings()
    }

    override fun onResume() {
        super.onResume()
        if (::contentCol.isInitialized) {
            rebuildSettings()
        }
    }

    private fun rebuildSettings() {
        contentCol.removeAllViews()
        val stats = EngineStats.parse(VeloxNative.getEngineStats())

        // 1. Apariencia
        addSectionTitle("Apariencia")
        val appearCard = addCard()
        val themeLabel = when (VeloxPrefs.themeMode(this)) {
            VeloxPrefs.THEME_AMOLED -> "Negro AMOLED"
            VeloxPrefs.THEME_DYNAMIC -> "Material You (Dinámico)"
            else -> "Oscuro Velox"
        }
        addActionRow(appearCard, "Tema visual", themeLabel) {
            FloatingMenuKit.showFloatingChoices(
                context = this,
                title = "Tema visual",
                items = listOf("Oscuro Velox", "Negro AMOLED", "Material You (Dinámico)"),
                selectedIndex = VeloxPrefs.themeMode(this)
            ) { idx ->
                VeloxPrefs.setThemeMode(this, idx)
                FloatingPalette.applyTheme(this)
                recreate()
            }
        }
        addSwitchRow(
            appearCard,
            "Vista de cuadrícula por defecto",
            "Muestra tarjetas con miniaturas grandes en el explorador",
            VeloxPrefs.isGridMode(this)
        ) { VeloxPrefs.setGridMode(this, it) }

        // 2. Explorador de archivos
        addSectionTitle("Explorador")
        val explorerCard = addCard()
        addSwitchRow(
            explorerCard,
            "Mostrar archivos ocultos (.dot)",
            "Incluye archivos y carpetas que comienzan con punto",
            VeloxPrefs.showHidden(this)
        ) { VeloxPrefs.setShowHidden(this, it) }
        addSwitchRow(
            explorerCard,
            "Usar papelera al eliminar",
            "Mueve archivos borrados a .velox_trash con restauración a su ruta original",
            VeloxPrefs.useTrash(this)
        ) { VeloxPrefs.setUseTrash(this, it) }
        addSwitchRow(
            explorerCard,
            "Auto-limpieza de papelera (30 días)",
            "Elimina automáticamente elementos con más de 30 días en la papelera",
            VeloxPrefs.trashAutoClean30d(this)
        ) { VeloxPrefs.setTrashAutoClean30d(this, it) }
        if (stats.dataMediaAccessible) {
            addSwitchRow(
                explorerCard,
                "Acceso directo /data/media/0",
                "Usa la ruta nativa sin pasar por la capa FUSE",
                VeloxPrefs.preferRootFastPath(this)
            ) { VeloxPrefs.setPreferRootFastPath(this, it) }
        }
        val shizukuInstalled = PrivilegedAccessHelper.isShizukuInstalled(this)
        addSwitchRow(
            explorerCard,
            "Acceso privilegiado Root (Android/data y obb)",
            if (shizukuInstalled) {
                "Ejecuta listado/copia mediante Root (su). Shizuku detectado (informativo)."
            } else {
                "Permite explorar Android/data y obb mediante Root (su) en dispositivos rooteados"
            },
            VeloxPrefs.privilegedAccessEnabled(this)
        ) { enabled ->
            VeloxPrefs.setPrivilegedAccessEnabled(this, enabled)
            if (enabled) {
                lifecycleScope.launch {
                    val status = withContext(Dispatchers.IO) {
                        PrivilegedAccessHelper.detectStatus(this@SettingsActivity)
                    }
                    val msg = when {
                        status.rootAvailable -> "Root (su) detectado y listo para Android/data y obb"
                        status.shizukuInstalled -> "Sin Root (su): Shizuku está instalado pero la exploración directa requiere Root (su)"
                        else -> "No se detectó acceso Root (su) en este dispositivo"
                    }
                    Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
        addActionRow(
            explorerCard,
            "Bóveda cifrada (Velox Vault)",
            "Cifrado local AES-256-CBC + HMAC-SHA256 con desbloqueo biométrico opcional"
        ) {
            startActivity(android.content.Intent(this, VaultActivity::class.java))
        }

        // 3. Visor de Texto, Código y Markdown
        addSectionTitle("Visor de Texto y Markdown")
        val textCard = addCard()
        addSwitchRow(
            textCard,
            "Adaptar texto a la pantalla (Ajuste de línea)",
            "Evita desplazamiento horizontal al leer textos en el celular",
            VeloxPrefs.defaultWordWrap(this)
        ) { VeloxPrefs.setDefaultWordWrap(this, it) }
        addSwitchRow(
            textCard,
            "Renderizar Markdown (.md) por defecto",
            "Muestra encabezados, listas, negritas y bloques de código formateados",
            VeloxPrefs.renderMarkdownByDefault(this)
        ) { VeloxPrefs.setRenderMarkdownByDefault(this, it) }
        addSwitchRow(
            textCard,
            "Mostrar números de línea",
            "Muestra la columna lateral numerada al abrir archivos de texto",
            VeloxPrefs.showLineNumbers(this)
        ) { VeloxPrefs.setShowLineNumbers(this, it) }
        addSwitchRow(
            textCard,
            "Resaltado de sintaxis y logs",
            "Colorea comentarios, JSON, XML, código y niveles ERROR/WARN/INFO",
            VeloxPrefs.syntaxHighlight(this)
        ) { VeloxPrefs.setSyntaxHighlight(this, it) }

        // 4. Almacenamiento, Caché e Índice
        addSectionTitle("Almacenamiento y Rendimiento")
        val storageCard = addCard()
        addActionRow(
            storageCard,
            "Actualizar índice de búsqueda global",
            "${stats.indexDocs} archivos indexados actualmente"
        ) {
            Toast.makeText(this, "Indexando archivos en segundo plano…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val root = if (VeloxPrefs.preferRootFastPath(this@SettingsActivity) && stats.dataMediaAccessible) {
                    "/data/media/0"
                } else {
                    Environment.getExternalStorageDirectory().absolutePath
                }
                val count = withContext(Dispatchers.IO) {
                    VeloxNative.rebuildGlobalIndex(root, 200_000)
                }
                Toast.makeText(this@SettingsActivity, "$count archivos indexados", Toast.LENGTH_LONG).show()
                rebuildSettings()
            }
        }
        addActionRow(
            storageCard,
            "Limpiar caché de miniaturas",
            "Espacio ocupado: ${Formatters.formatBytes(stats.cacheBytes)}"
        ) {
            ThumbnailLoader.clearMemoryCache()
            VeloxNative.clearThumbnailCache()
            Toast.makeText(this, "Caché de miniaturas vaciada", Toast.LENGTH_SHORT).show()
            rebuildSettings()
        }
        val (trashCount, trashBytes) = TrashManager.summary()
        addActionRow(
            storageCard,
            "Abrir papelera (.velox_trash)",
            if (trashCount > 0) {
                "$trashCount elemento(s) • ${Formatters.formatBytes(trashBytes)} — Toca para restaurar o vaciar"
            } else {
                "La papelera está vacía"
            }
        ) {
            startActivity(android.content.Intent(this, TrashActivity::class.java))
        }
        addSwitchRow(
            storageCard,
            "Mostrar métricas de rendimiento",
            "Muestra tiempos de getdents64, sort y decodificación (desarrollador)",
            VeloxPrefs.showPerfMetrics(this)
        ) { VeloxPrefs.setShowPerfMetrics(this, it) }
    }

    private fun addSectionTitle(title: String) {
        contentCol.addView(TextView(this).apply {
            text = title.uppercase()
            setTextColor(FloatingPalette.ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(8.dpPx(), 16.dpPx(), 8.dpPx(), 6.dpPx())
        })
    }

    private fun addCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = FloatingMenuKit.createCapsuleBackground(
                this@SettingsActivity,
                FloatingPalette.SURFACE,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 20f,
                strokeDp = 1f
            )
            setPadding(6.dpPx(), 6.dpPx(), 6.dpPx(), 6.dpPx())
        }
        contentCol.addView(
            card,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        return card
    }

    private fun addSwitchRow(
        card: LinearLayout,
        title: String,
        subtitle: String,
        initial: Boolean,
        onChanged: (Boolean) -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@SettingsActivity,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                radiusDp = 14f,
                strokeDp = 0f
            )
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 10.dpPx()
            }
        }
        textCol.addView(TextView(this).apply {
            text = title
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        })
        textCol.addView(TextView(this).apply {
            text = subtitle
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        val sw = Switch(this).apply {
            isChecked = initial
            setOnCheckedChangeListener { _, checked -> onChanged(checked) }
        }
        row.setOnClickListener { sw.toggle() }
        row.addView(textCol)
        row.addView(sw)
        card.addView(row)
    }

    private fun addActionRow(
        card: LinearLayout,
        title: String,
        subtitle: String,
        onClick: () -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dpPx(), 11.dpPx(), 12.dpPx(), 11.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@SettingsActivity,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                radiusDp = 14f,
                strokeDp = 0f
            )
            setOnClickListener { onClick() }
        }
        row.addView(TextView(this).apply {
            text = title
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        })
        row.addView(TextView(this).apply {
            text = subtitle
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        card.addView(row)
    }
}
