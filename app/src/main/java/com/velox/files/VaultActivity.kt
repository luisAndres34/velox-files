package com.velox.files

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.velox.files.ui.FileVectorIconDrawer
import com.velox.files.ui.FloatingDock
import com.velox.files.ui.FloatingIcon
import com.velox.files.ui.FloatingMenuKit
import com.velox.files.ui.FloatingPalette
import com.velox.files.ui.FloatingTopBar
import com.velox.files.util.Formatters
import com.velox.files.util.VaultItem
import com.velox.files.util.VeloxFileOpener
import com.velox.files.util.VeloxVaultManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Velox Vault — Local Encrypted Private Vault (AES-256-CBC + HMAC-SHA256 + PBKDF2-HMAC-SHA256)
 * with optional BiometricPrompt unlock.
 *
 * Files are encrypted in streaming O(1) memory by Rust (`vault_ops.rs`) and stored strictly inside
 * app-private storage; previews are decrypted only to app-private cache and wiped when locking.
 */
class VaultActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PENDING_IMPORT_PATH = "extra_vault_import_path"
    }

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    private lateinit var topBar: FloatingTopBar
    private lateinit var lockScroll: android.widget.ScrollView
    private lateinit var lockPanel: LinearLayout
    private lateinit var vaultContentFrame: FrameLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyTv: TextView
    private lateinit var loadingBar: ProgressBar
    private lateinit var bottomDock: FloatingDock

    private var items: List<VaultItem> = emptyList()
    private var pendingImportPath: String? = null
    private var launchingExternalPicker = false

    private val addFilePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        launchingExternalPicker = false
        val u = uri ?: return@registerForActivityResult
        importFromUri(u)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)

        pendingImportPath = intent.getStringExtra(EXTRA_PENDING_IMPORT_PATH)
        buildUi()

        if (VeloxVaultManager.isUnlocked(this)) {
            showUnlockedVault()
            consumePendingImport()
        } else {
            showLockScreen()
            if (VeloxVaultManager.isInitialized(this) && VeloxVaultManager.isBiometricEnabled(this)) {
                launchBiometricUnlock()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (vaultContentFrame.visibility == View.VISIBLE && !VeloxVaultManager.isUnlocked(this)) {
            Toast.makeText(this, "Bóveda bloqueada automáticamente por inactividad", Toast.LENGTH_SHORT).show()
            showLockScreen()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !launchingExternalPicker) {
            VeloxVaultManager.onVaultBackgrounded()
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            VeloxVaultManager.onVaultBackgrounded()
            VeloxVaultManager.wipePreviews(this)
        }
        super.onDestroy()
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(FloatingPalette.BG) }

        // 1. Lock / Setup Panel (inside ScrollView so IME never obscures action buttons)
        lockPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(24.dpPx(), 96.dpPx(), 24.dpPx(), 48.dpPx())
        }
        lockScroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            addView(
                lockPanel,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        root.addView(lockScroll, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 2. Unlocked Vault List
        vaultContentFrame = FrameLayout(this).apply { visibility = View.GONE }
        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@VaultActivity)
            clipToPadding = false
        }
        emptyTv = TextView(this).apply {
            text = "Tu Bóveda cifrada está vacía.\nPulsa «Añadir» para cifrar archivos con AES-256."
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(32.dpPx(), 0, 32.dpPx(), 0)
            visibility = View.GONE
        }
        bottomDock = FloatingDock(this).apply {
            addAction(FloatingIcon.NEW_FOLDER, "Añadir") {
                launchingExternalPicker = true
                addFilePicker.launch(arrayOf("*/*"))
            }
            addAction(FloatingIcon.INFO, "Biometría") { toggleBiometricSetting() }
            addAction(FloatingIcon.CLOSE, "Bloquear", FloatingPalette.DANGER) {
                VeloxVaultManager.lockVault(this@VaultActivity)
                Toast.makeText(this@VaultActivity, "Bóveda bloqueada y temporales borrados", Toast.LENGTH_SHORT).show()
                showLockScreen()
            }
        }
        vaultContentFrame.addView(recyclerView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        vaultContentFrame.addView(emptyTv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
        vaultContentFrame.addView(bottomDock, FloatingMenuKit.bottomFloatingDockLayoutParams(this))
        root.addView(vaultContentFrame, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        loadingBar = ProgressBar(this).apply { visibility = View.GONE }
        root.addView(loadingBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))

        topBar = FloatingTopBar(
            this,
            title = "Bóveda Velox",
            subtitle = "AES-256-CBC + HMAC-SHA256",
            onBack = { finish() }
        )
        root.addView(topBar, FloatingMenuKit.topFloatingBarLayoutParams(this))

        setContentView(root)

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, imeBottom ->
            (topBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            topBar.requestLayout()
            (bottomDock.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + 14.dpPx()
            bottomDock.requestLayout()
            lockPanel.setPadding(24.dpPx(), top + 84.dpPx(), 24.dpPx(), imeBottom + 36.dpPx())
            recyclerView.setPadding(12.dpPx(), top + 76.dpPx(), 12.dpPx(), bottom + 94.dpPx())
        }
    }

    private fun showLockScreen() {
        vaultContentFrame.visibility = View.GONE
        lockScroll.visibility = View.VISIBLE
        lockPanel.removeAllViews()
        topBar.setSubtitle("Bloqueada • AES-256")

        val initialized = VeloxVaultManager.isInitialized(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20.dpPx(), 20.dpPx(), 20.dpPx(), 20.dpPx())
            background = FloatingMenuKit.createCapsuleBackground(
                this@VaultActivity,
                FloatingPalette.SURFACE,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 22f,
                strokeDp = 1f
            )
        }
        card.addView(TextView(this).apply {
            text = if (initialized) "Desbloquear Bóveda" else "Crear Bóveda cifrada"
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(this).apply {
            text = if (initialized) {
                "Introduce tu contraseña maestra o usa biometría para acceder a tus archivos cifrados."
            } else {
                "Elige una contraseña maestra (mínimo 4 caracteres). Tus archivos se cifran localmente con AES-256-CBC + HMAC-SHA256."
            }
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, 6.dpPx(), 0, 14.dpPx())
        })

        val pwInput = EditText(this).apply {
            hint = "Contraseña maestra"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setHintTextColor(FloatingPalette.TEXT_SECONDARY)
            setPadding(12.dpPx(), 11.dpPx(), 12.dpPx(), 11.dpPx())
            background = FloatingMenuKit.createCapsuleBackground(
                this@VaultActivity, FloatingPalette.CHIP_BG, FloatingPalette.DOCK_BORDER, radiusDp = 12f, strokeDp = 1f
            )
        }
        card.addView(pwInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = 10.dpPx()
        })

        var confirmInput: EditText? = null
        if (!initialized) {
            confirmInput = EditText(this).apply {
                hint = "Confirmar contraseña maestra"
                setSingleLine(true)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                setHintTextColor(FloatingPalette.TEXT_SECONDARY)
                setPadding(12.dpPx(), 11.dpPx(), 12.dpPx(), 11.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@VaultActivity, FloatingPalette.CHIP_BG, FloatingPalette.DOCK_BORDER, radiusDp = 12f, strokeDp = 1f
                )
            }
            card.addView(confirmInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 12.dpPx()
            })
        }

        val submitBtn = TextView(this).apply {
            text = if (initialized) "Desbloquear" else "Crear Bóveda"
            setTextColor(FloatingPalette.ON_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(16.dpPx(), 12.dpPx(), 16.dpPx(), 12.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@VaultActivity, FloatingPalette.ACCENT, Color.TRANSPARENT, radiusDp = 14f, strokeDp = 0f
            )
            setOnClickListener {
                val pw = pwInput.text?.toString().orEmpty()
                if (!initialized) {
                    val conf = confirmInput?.text?.toString().orEmpty()
                    if (pw.length < 4) {
                        Toast.makeText(this@VaultActivity, "Usa al menos 4 caracteres", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    if (pw != conf) {
                        Toast.makeText(this@VaultActivity, "Las contraseñas no coinciden", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    loadingBar.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            VeloxVaultManager.setupMasterPassword(this@VaultActivity, pw)
                        }
                        loadingBar.visibility = View.GONE
                        if (ok) {
                            showUnlockedVault()
                            consumePendingImport()
                        } else {
                            Toast.makeText(this@VaultActivity, "No se pudo crear la Bóveda", Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    loadingBar.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            VeloxVaultManager.unlockWithPassword(this@VaultActivity, pw)
                        }
                        loadingBar.visibility = View.GONE
                        if (ok) {
                            showUnlockedVault()
                            consumePendingImport()
                        } else {
                            Toast.makeText(this@VaultActivity, "Contraseña incorrecta", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        card.addView(submitBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        if (initialized && VeloxVaultManager.isBiometricEnabled(this)) {
            val bioBtn = TextView(this).apply {
                text = "Desbloquear con huella / biometría"
                setTextColor(FloatingPalette.ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(14.dpPx(), 11.dpPx(), 14.dpPx(), 11.dpPx())
                background = FloatingMenuKit.createInteractivePillDrawable(
                    this@VaultActivity, FloatingPalette.DOCK_ACTIVE_BG, 0x5538BDF8, radiusDp = 14f, strokeDp = 1f
                )
                setOnClickListener { launchBiometricUnlock() }
            }
            card.addView(bioBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 10.dpPx()
            })
        }

        lockPanel.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun launchBiometricUnlock() {
        val mgr = BiometricManager.from(this)
        if (mgr.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) != BiometricManager.BIOMETRIC_SUCCESS) return
        val decryptCipher = VeloxVaultManager.createBiometricDecryptCipher(this) ?: run {
            Toast.makeText(this, "Vuelve a activar la biometría con tu contraseña maestra", Toast.LENGTH_SHORT).show()
            return
        }
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(this, executor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                val authCipher = result.cryptoObject?.cipher ?: return
                loadingBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        VeloxVaultManager.unlockWithAuthenticatedCipher(this@VaultActivity, authCipher)
                    }
                    loadingBar.visibility = View.GONE
                    if (ok) {
                        showUnlockedVault()
                        consumePendingImport()
                    } else {
                        Toast.makeText(this@VaultActivity, "Usa tu contraseña maestra", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Desbloquear Bóveda Velox")
            .setSubtitle("Desbloqueo criptográfico protegido por hardware")
            .setNegativeButtonText("Usar contraseña")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()
        prompt.authenticate(info, BiometricPrompt.CryptoObject(decryptCipher))
    }

    private fun toggleBiometricSetting() {
        if (VeloxVaultManager.isBiometricEnabled(this)) {
            VeloxVaultManager.disableBiometric(this)
            Toast.makeText(this, "Desbloqueo biométrico desactivado", Toast.LENGTH_SHORT).show()
            return
        }
        val mgr = BiometricManager.from(this)
        if (mgr.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) != BiometricManager.BIOMETRIC_SUCCESS) {
            Toast.makeText(this, "Se requiere biometría fuerte (Clase 3) configurada en el dispositivo", Toast.LENGTH_LONG).show()
            return
        }
        val encCipher = VeloxVaultManager.createBiometricEncryptCipher() ?: run {
            Toast.makeText(this, "No se pudo inicializar la clave en Android Keystore", Toast.LENGTH_LONG).show()
            return
        }
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(this, executor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                val authCipher = result.cryptoObject?.cipher ?: return
                val ok = VeloxVaultManager.finishBiometricEnrollment(this@VaultActivity, authCipher)
                Toast.makeText(
                    this@VaultActivity,
                    if (ok) "Desbloqueo biométrico en hardware activado" else "No se pudo activar la biometría",
                    Toast.LENGTH_SHORT
                ).show()
            }
        })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Activar biometría para Bóveda")
            .setSubtitle("Confirma tu huella para vincular la clave en Android Keystore")
            .setNegativeButtonText("Cancelar")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()
        prompt.authenticate(info, BiometricPrompt.CryptoObject(encCipher))
    }

    private fun showUnlockedVault() {
        lockScroll.visibility = View.GONE
        vaultContentFrame.visibility = View.VISIBLE
        reloadVaultList()
    }

    private fun reloadVaultList() {
        items = VeloxVaultManager.listItems(this)
        val totalBytes = items.sumOf { it.originalSize }
        topBar.setSubtitle("${items.size} archivo(s) • ${Formatters.formatBytes(totalBytes)}")
        emptyTv.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        recyclerView.adapter = VaultAdapter()
    }

    private fun consumePendingImport() {
        val p = pendingImportPath ?: return
        pendingImportPath = null
        val f = File(p)
        if (!f.isFile) return
        FloatingMenuKit.showFloatingChoices(
            context = this,
            title = "Cifrar '${f.name}' en Bóveda",
            subtitle = "Se cifrará localmente con AES-256-CBC + HMAC-SHA256:",
            items = listOf(
                "Mover a Bóveda (eliminar original)",
                "Copiar a Bóveda (mantener original)"
            )
        ) { which ->
            importLocalPath(p, deleteOriginal = which == 0)
        }
    }

    private fun importLocalPath(srcPath: String, deleteOriginal: Boolean) {
        loadingBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val item = withContext(Dispatchers.IO) {
                VeloxVaultManager.encryptIntoVault(this@VaultActivity, srcPath, deleteOriginal)
            }
            loadingBar.visibility = View.GONE
            if (item != null) {
                Toast.makeText(this@VaultActivity, "Cifrado en Bóveda: ${item.originalName}", Toast.LENGTH_SHORT).show()
                reloadVaultList()
            } else {
                Toast.makeText(this@VaultActivity, "No se pudo cifrar el archivo", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun importFromUri(uri: android.net.Uri) {
        loadingBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val item = withContext(Dispatchers.IO) {
                var name = "archivo_${System.currentTimeMillis()}"
                contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
                }
                val tmp = File(VeloxVaultManager.previewDir(this@VaultActivity), name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
                try {
                    contentResolver.openInputStream(uri)?.use { inp ->
                        tmp.outputStream().use { out -> inp.copyTo(out, 64 * 1024) }
                    } ?: return@withContext null
                    VeloxVaultManager.encryptIntoVault(this@VaultActivity, tmp.absolutePath, deleteOriginal = true)
                } finally {
                    runCatching { tmp.delete() }
                }
            }
            loadingBar.visibility = View.GONE
            if (item != null) {
                Toast.makeText(this@VaultActivity, "Añadido a Bóveda: ${item.originalName}", Toast.LENGTH_SHORT).show()
                reloadVaultList()
            } else {
                Toast.makeText(this@VaultActivity, "Error al cifrar archivo", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openVaultItemInViewer(item: VaultItem) {
        loadingBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val tmp = withContext(Dispatchers.IO) {
                VeloxVaultManager.decryptForPreview(this@VaultActivity, item)
            }
            loadingBar.visibility = View.GONE
            if (tmp != null) {
                VeloxFileOpener.openFile(this@VaultActivity, tmp.absolutePath, item.category)
            } else {
                Toast.makeText(this@VaultActivity, "No se pudo descifrar '${item.originalName}'", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showItemActions(item: VaultItem) {
        FloatingMenuKit.showFloatingActionMenu(
            context = this,
            title = item.originalName,
            items = listOf(
                FloatingMenuKit.FloatingActionItem("Abrir (sin copia pública)", FloatingIcon.VIEW_MODE),
                FloatingMenuKit.FloatingActionItem("Descifrar y exportar a Descargas", FloatingIcon.PASTE),
                FloatingMenuKit.FloatingActionItem("Eliminar permanentemente", FloatingIcon.DELETE, danger = true)
            )
        ) { which ->
            when (which) {
                0 -> openVaultItemInViewer(item)
                1 -> {
                    loadingBar.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val out = withContext(Dispatchers.IO) {
                            VeloxVaultManager.exportToDownloads(this@VaultActivity, item)
                        }
                        loadingBar.visibility = View.GONE
                        Toast.makeText(
                            this@VaultActivity,
                            if (out != null) "Exportado a Descargas: ${out.name}" else "Error al exportar",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                2 -> {
                    FloatingMenuKit.showFloatingConfirm(
                        context = this,
                        title = "¿Eliminar de la Bóveda?",
                        message = "Se eliminará '${item.originalName}' de forma permanente.",
                        positiveLabel = "Eliminar",
                        danger = true
                    ) {
                        VeloxVaultManager.deleteItem(this, item)
                        reloadVaultList()
                    }
                }
            }
        }
    }

    private inner class BadgeView(context: android.content.Context) : View(context) {
        private val drawer = FileVectorIconDrawer(dp)
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        var category = 0
        override fun onDraw(canvas: Canvas) {
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            bgPaint.color = FloatingPalette.CHIP_BG
            canvas.drawRoundRect(rect, 11f * dp, 11f * dp, bgPaint)
            drawer.draw(canvas, rect, category, false, VeloxFileOpener.categoryTint(category))
        }
    }

    private inner class VaultViewHolder(
        val row: LinearLayout,
        val badge: BadgeView,
        val titleTv: TextView,
        val subTv: TextView
    ) : RecyclerView.ViewHolder(row)

    private inner class VaultAdapter : RecyclerView.Adapter<VaultViewHolder>() {
        override fun getItemCount(): Int = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VaultViewHolder {
            val row = LinearLayout(this@VaultActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
                background = FloatingMenuKit.createInteractivePillDrawable(
                    this@VaultActivity,
                    FloatingPalette.SURFACE,
                    FloatingPalette.DOCK_BORDER,
                    radiusDp = 15f,
                    strokeDp = 1f
                )
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 6.dpPx() }
            }
            val badge = BadgeView(this@VaultActivity)
            row.addView(badge, LinearLayout.LayoutParams(40.dpPx(), 40.dpPx()).apply { marginEnd = 10.dpPx() })

            val col = LinearLayout(this@VaultActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleTv = TextView(this@VaultActivity).apply {
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val subTv = TextView(this@VaultActivity).apply {
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            col.addView(titleTv)
            col.addView(subTv)
            row.addView(col)
            return VaultViewHolder(row, badge, titleTv, subTv)
        }

        override fun onBindViewHolder(holder: VaultViewHolder, position: Int) {
            val item = items[position]
            holder.badge.category = item.category
            holder.badge.invalidate()
            holder.titleTv.text = item.originalName
            holder.subTv.text = "${Formatters.formatBytes(item.originalSize)} • Cifrado AES-256"
            holder.row.setOnClickListener { openVaultItemInViewer(item) }
            holder.row.setOnLongClickListener { showItemActions(item); true }
        }
    }
}
