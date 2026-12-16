package com.velox.files.util

import android.os.Environment
import com.velox.files.nativecore.VeloxNative
import java.io.File
import java.util.TimeZone

data class StorageRoot(
    val label: String,
    val path: String,
    val badge: String
)

object Formatters {
    private val localTz: TimeZone get() = TimeZone.getDefault()

    /** Lock-free, zero-`String.format` byte size formatter. */
    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        if (bytes < 1024L * 1024L) {
            val tenths = (bytes * 10L) / 1024L
            return "${tenths / 10L}.${tenths % 10L} KB"
        }
        if (bytes < 1024L * 1024L * 1024L) {
            val hundredths = (bytes * 100L) / (1024L * 1024L)
            val frac = hundredths % 100L
            return if (frac < 10L) "${hundredths / 100L}.0$frac MB" else "${hundredths / 100L}.$frac MB"
        }
        val hundredths = (bytes * 100L) / (1024L * 1024L * 1024L)
        val frac = hundredths % 100L
        return if (frac < 10L) "${hundredths / 100L}.0$frac GB" else "${hundredths / 100L}.$frac GB"
    }

    /** Lock-free, zero-`String.format` microsecond formatter. */
    fun formatMicros(micros: Long): String {
        if (micros < 1000L) return "$micros µs"
        if (micros < 1_000_000L) {
            val hundredths = micros / 10L
            val frac = hundredths % 100L
            return if (frac < 10L) "${hundredths / 100L}.0$frac ms" else "${hundredths / 100L}.$frac ms"
        }
        val hundredths = micros / 10_000L
        val frac = hundredths % 100L
        return if (frac < 10L) "${hundredths / 100L}.0$frac s" else "${hundredths / 100L}.$frac s"
    }

    /**
     * Lock-free O(1) civil date formatter (`yyyy-MM-dd HH:mm`) using Howard Hinnant's
     * `civil_from_days` algorithm — zero `SimpleDateFormat` lock contention and zero `Date` allocs.
     */
    fun formatEpochSeconds(sec: Long): String {
        if (sec <= 0L) return "—"
        val offsetSec = localTz.getOffset(sec * 1000L) / 1000L
        val localSec = sec + offsetSec
        var days = Math.floorDiv(localSec, 86400L)
        val rem = Math.floorMod(localSec, 86400L).toInt()
        val hour = rem / 3600
        val minute = (rem % 3600) / 60

        days += 719468L
        val era = (if (days >= 0L) days else days - 146096L) / 146097L
        val doe = (days - era * 146097L).toInt()
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        var y = yoe + (era * 400L).toInt()
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = doy - (153 * mp + 2) / 5 + 1
        val m = mp + if (mp < 10) 3 else -9
        if (m <= 2) y += 1

        val sb = StringBuilder(16)
        sb.append(y).append('-')
        if (m < 10) sb.append('0')
        sb.append(m).append('-')
        if (d < 10) sb.append('0')
        sb.append(d).append(' ')
        if (hour < 10) sb.append('0')
        sb.append(hour).append(':')
        if (minute < 10) sb.append('0')
        sb.append(minute)
        return sb.toString()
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
