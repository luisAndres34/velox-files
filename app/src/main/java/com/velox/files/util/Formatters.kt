package com.velox.files.util

import android.os.Environment
import com.velox.files.nativecore.VeloxNative
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class StorageRoot(
    val label: String,
    val path: String,
    val badge: String
)

object Formatters {
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun formatMicros(micros: Long): String {
        return when {
            micros < 1000L -> "${micros} µs"
            micros < 1_000_000L -> String.format(Locale.US, "%.2f ms", micros / 1000.0)
            else -> String.format(Locale.US, "%.2f s", micros / 1_000_000.0)
        }
    }

    @Synchronized
    fun formatEpochSeconds(sec: Long): String {
        if (sec <= 0L) return "—"
        return dateFmt.format(Date(sec * 1000L))
    }

    fun categoryLabel(category: Int): String = when (category) {
        VeloxNative.CAT_DIR -> "DIR"
        VeloxNative.CAT_IMAGE -> "IMG"
        VeloxNative.CAT_TEXT -> "TXT"
        VeloxNative.CAT_PDF -> "PDF"
        VeloxNative.CAT_VIDEO -> "VID"
        VeloxNative.CAT_AUDIO -> "AUD"
        VeloxNative.CAT_ARCHIVE -> "ARC"
        VeloxNative.CAT_APK -> "APK"
        VeloxNative.CAT_SHEET -> "XLS"
        VeloxNative.CAT_WORD -> "DOC"
        VeloxNative.CAT_SLIDE -> "PPT"
        else -> "BIN"
    }

    fun discoverStorageRoots(preferRootFastPath: Boolean): List<StorageRoot> {
        val list = mutableListOf<StorageRoot>()
        val primary = Environment.getExternalStorageDirectory().absolutePath
        if (preferRootFastPath && VeloxNative.isDataMediaAccessible()) {
            list.add(StorageRoot("Internal (FUSE-Bypass)", "/data/media/0", "ROOT"))
        }
        list.add(StorageRoot("Internal Storage", primary, "POSIX"))
        if (!preferRootFastPath && VeloxNative.isDataMediaAccessible()) {
            list.add(StorageRoot("/data/media/0 (Direct)", "/data/media/0", "ROOT"))
        }

        // Discover mounted SD cards / USB OTG volumes under /storage/
        val storageDir = File("/storage")
        storageDir.listFiles()?.forEach { f ->
            val name = f.name
            if (f.isDirectory && name != "emulated" && name != "self" && f.canRead()) {
                list.add(StorageRoot("Volume $name", f.absolutePath, "EXT"))
            }
        }
        list.add(StorageRoot("Filesystem Root", "/", "SYS"))
        return list
    }
}
