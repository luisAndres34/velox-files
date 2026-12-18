package com.velox.files.viewer

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.velox.files.nativecore.VeloxNative
import com.velox.files.util.OpenedSource
import com.velox.files.util.UriOpener
import java.util.concurrent.Executors

/**
 * Fase 1 (Hardened): Sole universal router for generic MIME types (`application/octet-stream`, `application/zip`).
 *
 * - Maps or streams the incoming path / `content://` FD ONCE into Rust's private staged registry
 *   (`stageFilePath` / `stageFileFd`) so one-shot non-reopenable pipes never fail.
 * - Decrypts password-protected OOXML packages ONCE in Rust (`stageDecryptToken`) and forwards ONLY
 *   an opaque in-memory `EXTRA_STAGED_TOKEN` — ZERO plaintext passwords in Android `Intent` extras
 *   and ZERO double-decryption.
 */
class DocumentRouterActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "extra_path"
        const val EXTRA_STAGED_TOKEN = "extra_staged_token"
        const val EXTRA_DISPLAY_NAME = "extra_display_name"
        const val EXTRA_WAS_ENCRYPTED = "extra_was_encrypted"
    }

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var opened: OpenedSource? = null
    private var stagedToken: Long = 0L
    private var handedOff: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val src = UriOpener.openFromIntent(this, intent, EXTRA_PATH)
        if (src == null) {
            Toast.makeText(this, "No se pudo abrir el archivo", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        opened = src

        ioExecutor.execute {
            val staged = if (src.path != null) {
                VeloxNative.stageFilePath(src.path)
            } else {
                VeloxNative.stageFileFd(src.rawFd, src.displayName)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    val tok = staged?.getOrNull(1) ?: 0L
                    if (tok > 0L) VeloxNative.releaseStagedToken(tok)
                    return@runOnUiThread
                }
                if (staged == null || staged.size < 2 || staged[1] <= 0L) {
                    Toast.makeText(this, "No se pudo leer el archivo", Toast.LENGTH_SHORT).show()
                    finish()
                    return@runOnUiThread
                }
                val kind = staged[0].toInt()
                stagedToken = staged[1]
                if (kind == VeloxNative.SNIFF_ENCRYPTED_OOXML) {
                    promptEncryptedPassword(src, isRetry = false)
                } else {
                    dispatchKind(kind, src.displayName)
                }
            }
        }
    }

    private fun promptEncryptedPassword(src: OpenedSource, isRetry: Boolean) {
        val density = resources.displayMetrics.density
        val pad = (18 * density).toInt()
        val input = EditText(this).apply {
            hint = "Contraseña del documento"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        com.velox.files.ui.FloatingMenuKit.showFloatingInput(
            context = this,
            title = if (isRetry) "Contraseña incorrecta" else "Documento protegido",
            subtitle = "Ingresa la contraseña para abrir ${src.displayName}",
            hint = "Contraseña del documento",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            positiveLabel = "Abrir",
            cancelable = false,
            onCancel = { finish() }
        ) { pw ->
            val token = stagedToken
            ioExecutor.execute {
                val res = VeloxNative.stageDecryptToken(token, pw)
                val decryptedKind = res?.getOrNull(0)?.toInt() ?: -1
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (decryptedKind == -2) {
                        promptEncryptedPassword(src, isRetry = true)
                    } else if (decryptedKind > 0) {
                        dispatchKind(decryptedKind, src.displayName, wasEncrypted = true)
                    } else {
                        Toast.makeText(
                            this,
                            "Formato protegido no compatible",
                            Toast.LENGTH_LONG
                        ).show()
                        finish()
                    }
                }
            }
        }
    }

    private fun dispatchKind(kind: Int, displayName: String, wasEncrypted: Boolean = false) {
        val targetClass: Class<*> = when (kind) {
            VeloxNative.SNIFF_PDF -> PdfViewerActivity::class.java
            VeloxNative.SNIFF_IMAGE -> ImageViewerActivity::class.java
            VeloxNative.SNIFF_SHEET_XLSX,
            VeloxNative.SNIFF_SHEET_XLSB,
            VeloxNative.SNIFF_SHEET_XLS,
            VeloxNative.SNIFF_SHEET_ODS,
            VeloxNative.SNIFF_SHEET_CSV -> SheetViewerActivity::class.java
            VeloxNative.SNIFF_WORD_DOCX -> DocxViewerActivity::class.java
            VeloxNative.SNIFF_SLIDE_PPTX -> PptxViewerActivity::class.java
            else -> TextViewerActivity::class.java
        }

        val token = stagedToken
        val forward = Intent(this, targetClass).apply {
            action = intent.action ?: Intent.ACTION_VIEW
            if (intent.data != null) {
                setDataAndType(intent.data, intent.type)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            opened?.path?.let { putExtra(EXTRA_PATH, it) }
            putExtra(EXTRA_STAGED_TOKEN, token)
            putExtra(EXTRA_DISPLAY_NAME, displayName)
            if (wasEncrypted) {
                putExtra(EXTRA_WAS_ENCRYPTED, true)
            }
            if (kind == VeloxNative.SNIFF_SHEET_CSV) {
                putExtra(SheetViewerActivity.EXTRA_FORCE_CSV, true)
            }
        }
        handedOff = true
        try {
            startActivity(forward)
        } catch (e: Exception) {
            handedOff = false
            Toast.makeText(this, "No se pudo iniciar el visor", Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!handedOff && !isChangingConfigurations && stagedToken > 0L) {
            VeloxNative.releaseStagedToken(stagedToken)
            stagedToken = 0L
        }
        val toClose = opened
        opened = null
        ioExecutor.shutdownNow()
        if (toClose != null) {
            Thread {
                runCatching {
                    ioExecutor.awaitTermination(500, java.util.concurrent.TimeUnit.MILLISECONDS)
                    toClose.close()
                }
            }.apply { isDaemon = true; start() }
        }
    }
}
