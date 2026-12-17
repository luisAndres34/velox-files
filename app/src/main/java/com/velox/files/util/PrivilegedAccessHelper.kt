package com.velox.files.util

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Optional privileged access helper (Root `su` / Shizuku detection) for Android 11+ restricted
 * `/Android/data` and `/Android/obb` folders. Never bypasses security silently — requires user
 * opt-in via Settings and explicit Root/Shizuku grant.
 */
object PrivilegedAccessHelper {

    data class PrivilegedEntry(
        val name: String,
        val fullPath: String,
        val isDir: Boolean,
        val size: Long
    )

    data class EnvironmentStatus(
        val rootAvailable: Boolean,
        val shizukuInstalled: Boolean
    )

    fun isRestrictedAndroidPath(path: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val norm = path.replace('\\', '/').trimEnd('/')
        return norm.endsWith("/Android/data") ||
            norm.contains("/Android/data/") ||
            norm.endsWith("/Android/obb") ||
            norm.contains("/Android/obb/")
    }

    fun isShizukuInstalled(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    "moe.shizuku.privileged.api",
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun probeRoot(): Boolean {
        return try {
            val proc = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val finished = proc.waitFor(4, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return false
            }
            val out = BufferedReader(InputStreamReader(proc.inputStream)).readText()
            proc.exitValue() == 0 && out.contains("uid=0")
        } catch (_: Throwable) {
            false
        }
    }

    fun detectStatus(context: Context): EnvironmentStatus {
        return EnvironmentStatus(
            rootAvailable = probeRoot(),
            shizukuInstalled = isShizukuInstalled(context)
        )
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * Lists a restricted directory using `su -c` when the user has enabled Privileged Access.
     * Uses `stat` / `ls -1pA` for clean parsing with zero shell injection (strictly single-quoted).
     */
    fun listViaRoot(dirPath: String): List<PrivilegedEntry>? {
        val safeDir = shellQuote(dirPath)
        val cmd = "cd $safeDir && for f in .* *; do " +
            "[ \"\$f\" = \".\" ] || [ \"\$f\" = \"..\" ] || [ ! -e \"\$f\" ] && continue; " +
            "if [ -d \"\$f\" ]; then printf 'D|0|%s\\n' \"\$f\"; " +
            "else sz=\$(stat -c '%s' \"\$f\" 2>/dev/null || wc -c < \"\$f\" 2>/dev/null || echo 0); " +
            "printf 'F|%s|%s\\n' \"\$sz\" \"\$f\"; fi; done"
        return try {
            val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(false).start()
            val lines = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).readLines()
            val done = proc.waitFor(8, TimeUnit.SECONDS)
            if (!done) {
                proc.destroyForcibly()
                return null
            }
            if (proc.exitValue() != 0 && lines.isEmpty()) return null
            val base = dirPath.trimEnd('/')
            val out = ArrayList<PrivilegedEntry>(lines.size)
            for (line in lines) {
                val p = line.split('|', limit = 3)
                if (p.size < 3) continue
                val isDir = p[0] == "D"
                val sz = p[1].trim().toLongOrNull() ?: 0L
                val name = p[2]
                if (name.isEmpty()) continue
                out.add(PrivilegedEntry(name, "$base/$name", isDir, sz))
            }
            out.sortWith(compareByDescending<PrivilegedEntry> { it.isDir }.thenBy { it.name.lowercase() })
            out
        } catch (_: Throwable) {
            null
        }
    }

    fun copyViaRoot(srcPath: String, dstPath: String): Boolean {
        val cmd = "cp -rf ${shellQuote(srcPath)} ${shellQuote(dstPath)}"
        return runRootCmd(cmd)
    }

    fun deleteViaRoot(targetPath: String): Boolean {
        if (targetPath == "/" || targetPath.length < 6) return false
        val cmd = "rm -rf ${shellQuote(targetPath)}"
        return runRootCmd(cmd)
    }

    private fun runRootCmd(cmd: String): Boolean {
        return try {
            val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val ok = proc.waitFor(15, TimeUnit.SECONDS)
            if (!ok) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        } catch (_: Throwable) {
            false
        }
    }
}
