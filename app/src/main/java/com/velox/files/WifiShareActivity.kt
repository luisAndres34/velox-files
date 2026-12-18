package com.velox.files

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Environment
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.velox.files.nativecore.VeloxNative
import com.velox.files.network.WifiShareController
import com.velox.files.network.WifiShareState
import com.velox.files.ui.FloatingMenuKit
import com.velox.files.ui.FloatingPalette
import com.velox.files.ui.FloatingTopBar
import com.velox.files.util.Formatters
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/**
 * Local Wi-Fi HTTP File Server screen with crisp ISO-18004 QR code, optional 4-digit PIN,
 * read-only toggle, live transfer counters, and background ForegroundService persistence.
 */
class WifiShareActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_PATH = "extra_initial_path"
    }

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    private lateinit var topBar: FloatingTopBar
    private lateinit var qrCard: LinearLayout
    private lateinit var qrImage: ImageView
    private lateinit var urlText: TextView
    private lateinit var pinBadge: TextView
    private lateinit var statsText: TextView
    private lateinit var folderSubText: TextView
    private lateinit var toggleBtn: TextView
    private lateinit var readOnlySwitch: Switch
    private lateinit var pinSwitch: Switch

    private var selectedRootPath: String = ""
    private var readOnlyOpt: Boolean = false
    private var requirePinOpt: Boolean = false
    private var currentPin: String = ""
    private var lastQrUrl: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)

        val existing = WifiShareController.state.value
        selectedRootPath = existing.rootPath.ifEmpty {
            intent.getStringExtra(EXTRA_INITIAL_PATH)
                ?: Environment.getExternalStorageDirectory().absolutePath
        }
        readOnlyOpt = existing.readOnly
        requirePinOpt = existing.pin.isNotEmpty()
        currentPin = existing.pin

        val root = FrameLayout(this).apply {
            setBackgroundColor(FloatingPalette.BG)
        }

        val scroll = ScrollView(this).apply {
            clipToPadding = false
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        scroll.addView(col)

        // 1. QR & Connection Card
        qrCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = FloatingMenuKit.createCapsuleBackground(
                this@WifiShareActivity,
                FloatingPalette.SURFACE,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 22f,
                strokeDp = 1f
            )
            setPadding(20.dpPx(), 20.dpPx(), 20.dpPx(), 18.dpPx())
        }

        val qrFrame = FrameLayout(this).apply {
            background = FloatingMenuKit.createCapsuleBackground(
                this@WifiShareActivity,
                Color.WHITE,
                Color.TRANSPARENT,
                radiusDp = 16f,
                strokeDp = 0f
            )
            setPadding(12.dpPx(), 12.dpPx(), 12.dpPx(), 12.dpPx())
            visibility = View.GONE
        }
        qrImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        qrFrame.addView(qrImage, FrameLayout.LayoutParams(200.dpPx(), 200.dpPx()))
        qrCard.addView(qrFrame, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = 14.dpPx() })

        urlText = TextView(this).apply {
            text = "Servidor detenido"
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setOnClickListener {
                val u = WifiShareController.state.value.url
                if (u.isNotEmpty()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Velox Wi-Fi URL", u))
                    Toast.makeText(this@WifiShareActivity, "URL copiada al portapapeles", Toast.LENGTH_SHORT).show()
                }
            }
        }
        qrCard.addView(urlText)

        pinBadge = TextView(this).apply {
            visibility = View.GONE
            setTextColor(FloatingPalette.ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(14.dpPx(), 6.dpPx(), 14.dpPx(), 6.dpPx())
            background = FloatingMenuKit.createCapsuleBackground(
                this@WifiShareActivity,
                FloatingPalette.DOCK_ACTIVE_BG,
                0x5538BDF8,
                radiusDp = 12f,
                strokeDp = 1f
            )
        }
        qrCard.addView(pinBadge, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 8.dpPx() })

        statsText = TextView(this).apply {
            text = "Conecta tu PC y teléfono al mismo Wi-Fi y escanea el QR o abre la dirección en tu navegador."
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
        }
        qrCard.addView(statsText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 10.dpPx() })

        col.addView(qrCard, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = 14.dpPx() })

        // 2. Configuration Card
        val cfgCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = FloatingMenuKit.createCapsuleBackground(
                this@WifiShareActivity,
                FloatingPalette.SURFACE,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 20f,
                strokeDp = 1f
            )
            setPadding(14.dpPx(), 10.dpPx(), 14.dpPx(), 10.dpPx())
        }

        val folderRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(6.dpPx(), 8.dpPx(), 6.dpPx(), 10.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@WifiShareActivity,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                radiusDp = 12f,
                strokeDp = 0f
            )
            setOnClickListener { pickSharedFolder() }
        }
        folderRow.addView(TextView(this).apply {
            text = "Carpeta compartida"
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        folderSubText = TextView(this).apply {
            text = selectedRootPath
            setTextColor(FloatingPalette.ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        folderRow.addView(folderSubText)
        cfgCard.addView(folderRow)

        fun addSwitch(title: String, sub: String, checked: Boolean, onToggle: (Boolean) -> Unit): Switch {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(6.dpPx(), 8.dpPx(), 6.dpPx(), 8.dpPx())
            }
            val tc = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = 8.dpPx()
                }
            }
            tc.addView(TextView(this).apply {
                text = title
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            })
            tc.addView(TextView(this).apply {
                text = sub
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            })
            val sw = Switch(this).apply {
                isChecked = checked
                setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
            }
            r.addView(tc)
            r.addView(sw)
            cfgCard.addView(r)
            return sw
        }

        readOnlySwitch = addSwitch(
            "Modo solo lectura",
            "Permite ver y descargar desde el PC, pero bloquea subidas y creación de carpetas",
            readOnlyOpt
        ) { readOnlyOpt = it }

        pinSwitch = addSwitch(
            "Proteger con PIN",
            "Solicita un PIN de 4 dígitos en el navegador del PC antes de acceder",
            requirePinOpt
        ) { requirePinOpt = it }

        col.addView(cfgCard, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = 16.dpPx() })

        // 3. Primary Action Button
        toggleBtn = TextView(this).apply {
            text = "Iniciar servidor Wi-Fi"
            setTextColor(FloatingPalette.ON_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(24.dpPx(), 14.dpPx(), 24.dpPx(), 14.dpPx())
            setOnClickListener { toggleServer() }
        }
        col.addView(toggleBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        topBar = FloatingTopBar(
            this,
            title = "Compartir por Wi-Fi",
            subtitle = "Servidor HTTP local en Rust",
            onBack = { finish() }
        )

        root.addView(scroll, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        root.addView(topBar, FloatingMenuKit.topFloatingBarLayoutParams(this))
        setContentView(root)

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, _ ->
            (topBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            topBar.requestLayout()
            scroll.setPadding(16.dpPx(), top + 76.dpPx(), 16.dpPx(), bottom + 28.dpPx())
        }

        lifecycleScope.launch {
            WifiShareController.state.collect { st ->
                renderState(st, qrFrame)
            }
        }
    }

    private fun pickSharedFolder() {
        val ext = Environment.getExternalStorageDirectory().absolutePath
        val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
        val dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM).absolutePath
        val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).absolutePath
        val initial = intent.getStringExtra(EXTRA_INITIAL_PATH)
        val options = linkedMapOf<String, String>()
        if (!initial.isNullOrEmpty() && File(initial).isDirectory) {
            options["Carpeta actual (${File(initial).name})"] = initial
        }
        options["Almacenamiento interno"] = ext
        if (File(dl).isDirectory) options["Descargas"] = dl
        if (File(dcim).isDirectory) options["Fotos (DCIM)"] = dcim
        if (File(docs).isDirectory) options["Documentos"] = docs

        val labels = options.keys.toList()
        val paths = options.values.toList()
        FloatingMenuKit.showFloatingChoices(
            context = this,
            title = "Carpeta a compartir",
            items = labels
        ) { which ->
            selectedRootPath = paths[which]
            folderSubText.text = selectedRootPath
            if (WifiShareController.state.value.running) {
                startServerNow()
            }
        }
    }

    private fun toggleServer() {
        if (WifiShareController.state.value.running) {
            WifiShareController.stopServer(this)
            Toast.makeText(this, "Servidor Wi-Fi detenido", Toast.LENGTH_SHORT).show()
        } else {
            startServerNow()
        }
    }

    private fun startServerNow() {
        currentPin = if (requirePinOpt) {
            (1000 + Random.nextInt(9000)).toString()
        } else {
            ""
        }
        val ok = WifiShareController.startServer(this, selectedRootPath, readOnlyOpt, currentPin)
        if (!ok) {
            Toast.makeText(this, "No se pudo iniciar el servidor en esa carpeta", Toast.LENGTH_LONG).show()
        }
    }

    private fun renderState(st: WifiShareState, qrFrame: FrameLayout) {
        readOnlySwitch.isEnabled = !st.running
        pinSwitch.isEnabled = !st.running
        if (st.running) {
            topBar.setSubtitle("Activo en ${st.ip}:${st.port}")
            urlText.text = st.url
            qrFrame.visibility = View.VISIBLE
            if (lastQrUrl != st.url) {
                lastQrUrl = st.url
                renderQrBitmap(st.url)?.let { qrImage.setImageBitmap(it) }
            }
            if (st.pin.isNotEmpty()) {
                pinBadge.text = "PIN: ${st.pin}"
                pinBadge.visibility = View.VISIBLE
            } else {
                pinBadge.visibility = View.GONE
            }
            statsText.text = "Toca la URL para copiar • ${st.requests} sol. • ↑ ${Formatters.formatBytes(st.bytesSent)} • ↓ ${Formatters.formatBytes(st.bytesReceived)}"
            toggleBtn.text = "Detener servidor"
            toggleBtn.setTextColor(Color.WHITE)
            toggleBtn.background = FloatingMenuKit.createInteractivePillDrawable(
                this,
                FloatingPalette.DANGER,
                Color.TRANSPARENT,
                radiusDp = 18f,
                strokeDp = 0f
            )
        } else {
            topBar.setSubtitle("Servidor HTTP local en Rust")
            urlText.text = "Servidor detenido"
            qrFrame.visibility = View.GONE
            pinBadge.visibility = View.GONE
            statsText.text = "Conecta tu PC y teléfono al mismo Wi-Fi y escanea el QR o abre la dirección en tu navegador."
            toggleBtn.text = "Iniciar servidor Wi-Fi"
            toggleBtn.setTextColor(FloatingPalette.ON_ACCENT)
            toggleBtn.background = FloatingMenuKit.createInteractivePillDrawable(
                this,
                FloatingPalette.ACCENT,
                Color.TRANSPARENT,
                radiusDp = 18f,
                strokeDp = 0f
            )
        }
    }

    private fun renderQrBitmap(content: String): Bitmap? {
        val raw = VeloxNative.generateQrMatrix(content) ?: return null
        if (raw.size < 5) return null
        val w = ByteBuffer.wrap(raw, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        if (w <= 0 || raw.size < 4 + w * w) return null
        val quiet = 2
        val total = w + quiet * 2
        val scale = (512 / total).coerceAtLeast(4)
        val bmpSize = total * scale
        val pixels = IntArray(bmpSize * bmpSize) { Color.WHITE }
        for (y in 0 until w) {
            for (x in 0 until w) {
                if (raw[4 + y * w + x].toInt() != 0) {
                    val py0 = (y + quiet) * scale
                    val px0 = (x + quiet) * scale
                    for (dy in 0 until scale) {
                        val rowOff = (py0 + dy) * bmpSize + px0
                        for (dx in 0 until scale) {
                            pixels[rowOff + dx] = 0xFF0D1117.toInt()
                        }
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, bmpSize, bmpSize, Bitmap.Config.ARGB_8888)
    }
}
