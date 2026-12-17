package com.velox.files.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import com.velox.files.nativecore.VeloxNative
import com.velox.files.viewer.DocxViewerActivity
import com.velox.files.viewer.ImageViewerActivity
import com.velox.files.viewer.MediaPlayerActivity
import com.velox.files.viewer.PdfViewerActivity
import com.velox.files.viewer.PptxViewerActivity
import com.velox.files.viewer.SheetViewerActivity
import com.velox.files.viewer.TextViewerActivity
import java.io.File

/**
 * Shared file launcher & category color palette used by CategoryFilesActivity,
 * StorageAnalyzerActivity, and Dashboard cards.
 */
object VeloxFileOpener {

    const val EXTRA_OPEN_PATH = "com.velox.files.EXTRA_OPEN_PATH"

    data class BucketStyle(
        val bucket: Int,
        val title: String,
        val color: Int,
        val iconCategory: Int
    )

    val CATEGORY_BUCKETS = listOf(
        BucketStyle(VeloxNative.BUCKET_IMAGES, "Imágenes", 0xFF38BDF8.toInt(), VeloxNative.CAT_IMAGE),
        BucketStyle(VeloxNative.BUCKET_VIDEOS, "Videos", 0xFFA855F7.toInt(), VeloxNative.CAT_VIDEO),
        BucketStyle(VeloxNative.BUCKET_AUDIO, "Audio", 0xFFEC4899.toInt(), VeloxNative.CAT_AUDIO),
        BucketStyle(VeloxNative.BUCKET_DOCS, "Documentos", 0xFFF59E0B.toInt(), VeloxNative.CAT_PDF),
        BucketStyle(VeloxNative.BUCKET_ARCHIVES, "Comprimidos", 0xFF10B981.toInt(), VeloxNative.CAT_ARCHIVE),
        BucketStyle(VeloxNative.BUCKET_APKS, "APKs", 0xFF22C55E.toInt(), VeloxNative.CAT_APK),
        BucketStyle(VeloxNative.BUCKET_OTHER, "Otros", 0xFF64748B.toInt(), VeloxNative.CAT_BINARY)
    )

    fun categoryTint(category: Int): Int = when (category) {
        VeloxNative.CAT_DIR -> 0xFF38BDF8.toInt()
        VeloxNative.CAT_IMAGE -> 0xFF38BDF8.toInt()
        VeloxNative.CAT_VIDEO -> 0xFFA855F7.toInt()
        VeloxNative.CAT_AUDIO -> 0xFFEC4899.toInt()
        VeloxNative.CAT_PDF -> 0xFFEF4444.toInt()
        VeloxNative.CAT_WORD -> 0xFF3B82F6.toInt()
        VeloxNative.CAT_SHEET -> 0xFF22C55E.toInt()
        VeloxNative.CAT_SLIDE -> 0xFFF97316.toInt()
        VeloxNative.CAT_TEXT -> 0xFFF59E0B.toInt()
        VeloxNative.CAT_ARCHIVE -> 0xFF10B981.toInt()
        VeloxNative.CAT_APK -> 0xFF84CC16.toInt()
        else -> 0xFF94A3B8.toInt()
    }

    fun inferCategory(path: String): Int {
        val ext = File(path).name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "ico", "heic", "heif", "avif", "dng", "jxl", "tif", "tiff" ->
                VeloxNative.CAT_IMAGE
            "mp4", "mkv", "webm", "avi", "mov", "m4v", "3gp", "flv", "m2ts" -> VeloxNative.CAT_VIDEO
            "mp3", "flac", "wav", "ogg", "opus", "m4a", "aac", "wma" -> VeloxNative.CAT_AUDIO
            "pdf" -> VeloxNative.CAT_PDF
            "xlsx", "xlsm", "xlsb", "xls", "ods", "csv", "tsv" -> VeloxNative.CAT_SHEET
            "docx" -> VeloxNative.CAT_WORD
            "pptx", "ppsx" -> VeloxNative.CAT_SLIDE
            "zip", "tar", "gz", "tgz", "xz", "txz", "bz2", "tbz2", "7z", "rar", "zst", "tzst", "lz4" -> VeloxNative.CAT_ARCHIVE
            "apk", "apks", "xapk", "aab" -> VeloxNative.CAT_APK
            "txt", "log", "json", "jsonl", "xml", "yaml", "yml", "toml", "ini", "cfg", "conf",
            "md", "rs", "kt", "kts", "java", "c", "h", "cpp", "hpp", "py", "js", "ts", "html",
            "css", "sh", "sql", "go", "swift", "dart", "gradle", "svg" -> VeloxNative.CAT_TEXT
            else -> VeloxNative.CAT_BINARY
        }
    }

    fun openFile(context: Context, fullPath: String, category: Int = inferCategory(fullPath)) {
        when (category) {
            VeloxNative.CAT_IMAGE -> {
                context.startActivity(Intent(context, ImageViewerActivity::class.java).apply {
                    putExtra(ImageViewerActivity.EXTRA_PATH, fullPath)
                })
            }
            VeloxNative.CAT_PDF -> {
                context.startActivity(Intent(context, PdfViewerActivity::class.java).apply {
                    putExtra(PdfViewerActivity.EXTRA_PATH, fullPath)
                })
            }
            VeloxNative.CAT_SHEET -> {
                context.startActivity(Intent(context, SheetViewerActivity::class.java).apply {
                    putExtra(SheetViewerActivity.EXTRA_PATH, fullPath)
                })
            }
            VeloxNative.CAT_WORD -> {
                context.startActivity(Intent(context, DocxViewerActivity::class.java).apply {
                    putExtra(DocxViewerActivity.EXTRA_PATH, fullPath)
                })
            }
            VeloxNative.CAT_SLIDE -> {
                context.startActivity(Intent(context, PptxViewerActivity::class.java).apply {
                    putExtra(PptxViewerActivity.EXTRA_PATH, fullPath)
                })
            }
            VeloxNative.CAT_TEXT -> {
                context.startActivity(Intent(context, TextViewerActivity::class.java).apply {
                    putExtra(TextViewerActivity.EXTRA_PATH, fullPath)
                    putExtra(TextViewerActivity.EXTRA_HEX_MODE, false)
                })
            }
            VeloxNative.CAT_VIDEO, VeloxNative.CAT_AUDIO -> {
                context.startActivity(Intent(context, MediaPlayerActivity::class.java).apply {
                    putExtra(MediaPlayerActivity.EXTRA_PATH, fullPath)
                    putExtra(MediaPlayerActivity.EXTRA_IS_AUDIO, category == VeloxNative.CAT_AUDIO)
                })
            }
            VeloxNative.CAT_APK -> {
                if (fullPath.lowercase().endsWith(".apk")) {
                    ApkInspector.showApkFileInspector(context, fullPath)
                } else {
                    openWithSystemApp(context, fullPath)
                }
            }
            else -> openWithSystemApp(context, fullPath)
        }
    }

    fun openWithSystemApp(context: Context, fullPath: String) {
        try {
            val file = File(fullPath)
            val uri = UriOpener.getShareableUri(context, file) ?: run {
                Toast.makeText(context, "No se pudo preparar el archivo para abrir", Toast.LENGTH_SHORT).show()
                return
            }
            val ext = file.extension.lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Abrir con"))
        } catch (_: Throwable) {
            Toast.makeText(context, "No hay aplicación instalada para abrir este archivo", Toast.LENGTH_SHORT).show()
        }
    }

    fun shareFiles(context: Context, paths: List<String>) {
        val uris = ArrayList<Uri>(paths.size)
        for (p in paths) {
            val f = File(p)
            if (f.isFile) {
                UriOpener.getShareableUri(context, f)?.let { uris.add(it) }
            }
        }
        if (uris.isEmpty()) {
            Toast.makeText(context, "Selecciona archivos válidos para compartir", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = "*/*"
                putExtra(Intent.EXTRA_STREAM, uris[0])
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        context.startActivity(Intent.createChooser(intent, "Compartir"))
    }
}
