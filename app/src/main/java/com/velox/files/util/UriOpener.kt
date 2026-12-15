package com.velox.files.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.core.content.FileProvider
import com.velox.files.nativecore.VeloxNative
import com.velox.files.viewer.DocumentRouterActivity
import java.io.Closeable
import java.io.File

/**
 * Zero-copy opener for internal POSIX paths, external `ACTION_VIEW` (`content://` / `file://`) URIs,
 * and secure in-memory Rust staged handoff tokens (`EXTRA_STAGED_TOKEN`).
 *
 * Keeps a `ParcelFileDescriptor` or native staged token alive so Rust can operate zero-copy
 * without re-reading one-shot pipes or passing passwords through Android `Intent` extras.
 */
data class OpenedSource(
    val displayName: String,
    val path: String?,
    val uri: Uri?,
    val pfd: ParcelFileDescriptor?,
    val stagedToken: Long = 0L
) : Closeable {
    val rawFd: Int get() = pfd?.fd ?: -1
    private var closed: Boolean = false

    override fun close() = close(releaseStaged = true)

    fun close(releaseStaged: Boolean) {
        if (closed) return
        closed = true
        runCatching { pfd?.close() }
        if (releaseStaged && stagedToken > 0L) {
            VeloxNative.releaseStagedToken(stagedToken)
        }
    }
}

object UriOpener {

    private const val SHARED_CACHE_DIR = "shared"
    private const val MAX_SHARED_CACHE_FILES = 16
    private const val MAX_SHARED_CACHE_AGE_MS = 60L * 60L * 1000L

    fun openFromIntent(context: Context, intent: Intent, extraPathKey: String): OpenedSource? {
        val explicitPath = intent.getStringExtra(extraPathKey)
        val dataUri = intent.data

        // 1. Secure in-memory staged handoff from DocumentRouterActivity (zero password in Intent,
        //    zero double-decryption, safe for one-shot non-reopenable content:// pipes!).
        //    Also opportunistically opens a PFD if seekable so AHardwareBuffer/BitmapRegionDecoder
        //    work zero-copy when available, falling back cleanly to getStagedBackingPath for pipes.
        val stagedToken = intent.getLongExtra(DocumentRouterActivity.EXTRA_STAGED_TOKEN, 0L)
        if (stagedToken > 0L) {
            val name = intent.getStringExtra(DocumentRouterActivity.EXTRA_DISPLAY_NAME)
                ?.takeIf { it.isNotBlank() }
                ?: explicitPath?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: dataUri?.let { resolveDisplayName(context, it) }
                ?: "Archivo"
            val pfd = when {
                !explicitPath.isNullOrBlank() -> runCatching {
                    ParcelFileDescriptor.open(File(explicitPath), ParcelFileDescriptor.MODE_READ_ONLY)
                }.getOrNull()
                dataUri != null && dataUri.scheme.equals("content", ignoreCase = true) -> runCatching {
                    context.contentResolver.openFileDescriptor(dataUri, "r")
                }.getOrNull()
                dataUri != null && dataUri.scheme.equals("file", ignoreCase = true) -> runCatching {
                    dataUri.path?.let { ParcelFileDescriptor.open(File(it), ParcelFileDescriptor.MODE_READ_ONLY) }
                }.getOrNull()
                else -> null
            }
            return OpenedSource(
                displayName = name,
                path = explicitPath,
                uri = dataUri,
                pfd = pfd,
                stagedToken = stagedToken
            )
        }

        if (!explicitPath.isNullOrBlank()) {
            val file = File(explicitPath)
            val pfd = runCatching {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }.getOrNull()
            return OpenedSource(
                displayName = file.name.ifEmpty { explicitPath },
                path = explicitPath,
                uri = null,
                pfd = pfd
            )
        }

        if (dataUri == null) return null
        if (dataUri.scheme.equals("file", ignoreCase = true)) {
            val p = dataUri.path ?: return null
            val file = File(p)
            val pfd = runCatching {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }.getOrNull()
            return OpenedSource(
                displayName = file.name.ifEmpty { p },
                path = p,
                uri = dataUri,
                pfd = pfd
            )
        }

        // content:// URI — open raw FileDescriptor directly with ZERO copy!
        val pfd = runCatching {
            context.contentResolver.openFileDescriptor(dataUri, "r")
        }.getOrNull() ?: return null

        val displayName = resolveDisplayName(context, dataUri)
        return OpenedSource(
            displayName = displayName,
            path = null,
            uri = dataUri,
            pfd = pfd
        )
    }

    fun resolveDisplayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "Archivo" } ?: "Archivo"
    }

    /**
     * Resolves a FileProvider URI safely: uses zero-copy `<external-path>` for internal storage,
     * and stages on demand into `cacheDir/shared/` for SD cards, USB OTG, or `/data/media/0/`.
     */
    fun getShareableUri(context: Context, file: File): Uri? {
        val authority = "${context.packageName}.fileprovider"
        runCatching {
            return FileProvider.getUriForFile(context, authority, file)
        }
        // Fallback for SD / USB OTG / root paths outside primary external storage
        if (!file.isFile || !file.canRead()) return null
        return runCatching {
            val sharedDir = File(context.cacheDir, SHARED_CACHE_DIR).apply { mkdirs() }
            pruneSharedCache(sharedDir)
            val safeName = file.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "archivo" }
            val dst = File(sharedDir, "${System.currentTimeMillis()}_$safeName")
            file.inputStream().use { inp ->
                dst.outputStream().use { out -> inp.copyTo(out, 64 * 1024) }
            }
            FileProvider.getUriForFile(context, authority, dst)
        }.getOrNull()
    }

    private fun pruneSharedCache(sharedDir: File) {
        val files = sharedDir.listFiles() ?: return
        val now = System.currentTimeMillis()
        val sorted = files.sortedByDescending { it.lastModified() }
        sorted.forEachIndexed { idx, f ->
            if (idx >= MAX_SHARED_CACHE_FILES || (now - f.lastModified()) > MAX_SHARED_CACHE_AGE_MS) {
                runCatching { f.delete() }
            }
        }
    }

    fun share(context: Context, source: OpenedSource, mimeType: String) {
        val shareUri: Uri = when {
            source.uri != null && source.uri.scheme == "content" -> source.uri
            source.path != null -> {
                getShareableUri(context, File(source.path)) ?: run {
                    Toast.makeText(
                        context,
                        "No se pudo preparar el archivo para compartir",
                        Toast.LENGTH_SHORT
                    ).show()
                    return
                }
            }
            else -> return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, shareUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Compartir ${source.displayName}"))
    }
}
