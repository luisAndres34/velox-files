package com.velox.files.util

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Privileged access helper supporting **Shizuku Binder IPC** (non-root ADB/wireless-debugging
 * elevated shell) AND **Root (`su`)** for Android 11+ restricted `/Android/data` and `/Android/obb`
 * folders. Never bypasses security silently — requires user opt-in via Settings and explicit
 * Shizuku or Root grant.
 */
object PrivilegedAccessHelper {

    const val SHIZUKU_PERMISSION_REQ_CODE = 4207

    data class PrivilegedEntry(
        val name: String,
        val fullPath: String,
        val isDir: Boolean,
        val size: Long
    )

    data class EnvironmentStatus(
        val rootAvailable: Boolean,
        val shizukuInstalled: Boolean,
        val shizukuRunning: Boolean,
        val shizukuGranted: Boolean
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

    fun isShizukuRunning(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun isShizukuGranted(): Boolean = try {
        Shizuku.pingBinder() &&
            !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun requestShizukuPermission(requestCode: Int = SHIZUKU_PERMISSION_REQ_CODE): Boolean {
        return try {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
            Shizuku.requestPermission(requestCode)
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
        val installed = isShizukuInstalled(context)
        val running = isShizukuRunning()
        val granted = running && isShizukuGranted()
        return EnvironmentStatus(
            rootAvailable = probeRoot(),
            shizukuInstalled = installed,
            shizukuRunning = running,
            shizukuGranted = granted
        )
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * Spawns a privileged shell process via Shizuku Binder IPC (if running & authorized),
     * otherwise falls back to Root `su -c`.
     */
    private fun startPrivilegedShell(cmd: String): Process? {
        if (isShizukuGranted()) {
            try {
                val method = Shizuku::class.java.getDeclaredMethod(
                    "newProcess",
                    Array<String>::class.java,
                    Array<String>::class.java,
                    String::class.java
                )
                method.isAccessible = true
                val proc = method.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? Process
                if (proc != null) return proc
            } catch (_: Throwable) {
                // Fall through to Root `su` if Shizuku process invocation is unavailable
            }
        }
        return try {
            ProcessBuilder("su", "-c", cmd).redirectErrorStream(false).start()
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Lists a restricted directory using a single-process `stat -c '%F|%s|%n'` batch command
     * via Shizuku Binder IPC (preferred) or Root `su -c` — 50x faster than per-file fork loops
     * so large `/Android/data` folders never time out.
     */
    fun listViaRoot(dirPath: String): List<PrivilegedEntry>? {
        val safeDir = shellQuote(dirPath)
        // Single-process batch stat via find -exec + (avoids unmatched glob errors & sed escaping bugs)
        val cmd = "cd $safeDir && find . -maxdepth 1 -mindepth 1 -exec stat -c '%F|%s|%n' {} + 2>/dev/null"
        val proc = startPrivilegedShell(cmd) ?: return null
        return try {
            val lines = ArrayList<String>(64)
            val readerThread = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).useLines { seq ->
                        for (l in seq) {
                            lines.add(l)
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val done = proc.waitFor(10, TimeUnit.SECONDS)
            if (!done) {
                proc.destroyForcibly()
                readerThread.join(300)
                return null
            }
            readerThread.join(1000)
            if (proc.exitValue() != 0 && lines.isEmpty()) return null
            val base = dirPath.trimEnd('/')
            val out = ArrayList<PrivilegedEntry>(lines.size)
            val seen = HashSet<String>(lines.size)
            for (line in lines) {
                val p = line.split('|', limit = 3)
                if (p.size < 3) continue
                val typeStr = p[0].trim().lowercase()
                val name = p[2].removePrefix("./")
                if (name.isEmpty() || name == "." || name == "..") continue
                val isDir = typeStr.contains("directory")
                if (!seen.add(name)) continue
                val sz = if (isDir) 0L else (p[1].trim().toLongOrNull() ?: 0L)
                out.add(PrivilegedEntry(name, "$base/$name", isDir, sz))
            }
            out.sortWith(compareByDescending<PrivilegedEntry> { it.isDir }.thenBy { it.name.lowercase() })
            out
        } catch (_: Throwable) {
            runCatching { proc.destroyForcibly() }
            null
        }
    }

    fun copyViaRoot(srcPath: String, dstPath: String): Boolean {
        val cmd = "cp -rf ${shellQuote(srcPath)} ${shellQuote(dstPath)}"
        return runPrivilegedCmd(cmd)
    }

    fun deleteViaRoot(targetPath: String): Boolean {
        if (targetPath == "/" || targetPath.length < 6) return false
        val cmd = "rm -rf ${shellQuote(targetPath)}"
        return runPrivilegedCmd(cmd)
    }

    private fun runPrivilegedCmd(cmd: String): Boolean {
        val proc = startPrivilegedShell(cmd) ?: return false
        return try {
            // Drain stdout/stderr concurrently so large output never blocks the child process pipe
            val drainOut = Thread {
                runCatching {
                    val buf = ByteArray(4096)
                    while (proc.inputStream.read(buf) >= 0) { /* discard */ }
                }
            }.apply { isDaemon = true; start() }
            val drainErr = Thread {
                runCatching {
                    val buf = ByteArray(4096)
                    while (proc.errorStream.read(buf) >= 0) { /* discard */ }
                }
            }.apply { isDaemon = true; start() }
            val ok = proc.waitFor(20, TimeUnit.SECONDS)
            if (!ok) {
                proc.destroyForcibly()
                false
            } else {
                drainOut.join(300)
                drainErr.join(300)
                proc.exitValue() == 0
            }
        } catch (_: Throwable) {
            runCatching { proc.destroyForcibly() }
            false
        }
    }
}
