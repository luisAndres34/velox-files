package com.velox.files.util

import android.content.Context
import android.os.Environment
import com.velox.files.nativecore.VeloxNative
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class TrashEntry(
    val id: String,
    val trashName: String,
    val originalPath: String,
    val displayName: String,
    val isDir: Boolean,
    val sizeBytes: Long,
    val deletedAtMs: Long
) {
    val trashPath: String
        get() = File(TrashManager.trashDir(), trashName).absolutePath

    val originalParent: String
        get() = File(originalPath).parent ?: Environment.getExternalStorageDirectory().absolutePath
}

/**
 * Real recycle bin manager backed by `.velox_trash/.velox_trash_meta.json`:
 * - Stores exact original paths so items restore right back where they came from
 * - Reconciles legacy untagged `.velox_trash` files seamlessly
 * - Supports automatic 30-day expiration purge
 */
object TrashManager {

    private const val META_FILE = ".velox_trash_meta.json"
    const val RETENTION_MS: Long = 30L * 24L * 60L * 60L * 1000L
    private val lock = Any()

    fun trashDir(): File = File(Environment.getExternalStorageDirectory(), ".velox_trash")

    private fun metaFile(): File = File(trashDir(), META_FILE)

    fun moveToTrash(paths: List<String>): Int = moveToTrashReturningEntries(paths).size

    fun moveToTrashReturningEntries(paths: List<String>): List<TrashEntry> = synchronized(lock) {
        if (paths.isEmpty()) return emptyList()
        val dir = trashDir()
        if (!dir.exists()) {
            VeloxNative.createDirectory(dir.absolutePath)
        }
        val entries = loadMetaLocked().toMutableList()
        val removedFromIndex = ArrayList<String>(paths.size)
        val addedEntries = ArrayList<TrashEntry>(paths.size)
        val now = System.currentTimeMillis()

        for ((idx, srcPath) in paths.withIndex()) {
            val srcFile = File(srcPath)
            if (!srcFile.exists()) continue
            val isDir = srcFile.isDirectory
            val sizeBytes = if (isDir) {
                VeloxNative.measurePathsBytes(arrayOf(srcPath), 0L)?.getOrNull(1) ?: 0L
            } else {
                srcFile.length()
            }
            val safeName = srcFile.name.replace('/', '_')
            val trashName = "${now}_${idx}_$safeName"
            val dstPath = File(dir, trashName).absolutePath

            if (VeloxNative.moveEntry(srcPath, dstPath)) {
                removedFromIndex.add(srcPath)
                val entry = TrashEntry(
                    id = UUID.randomUUID().toString(),
                    trashName = trashName,
                    originalPath = srcPath,
                    displayName = srcFile.name,
                    isDir = isDir,
                    sizeBytes = sizeBytes,
                    deletedAtMs = now
                )
                entries.add(entry)
                addedEntries.add(entry)
            }
        }
        saveMetaLocked(entries)
        if (removedFromIndex.isNotEmpty()) {
            VeloxNative.indexBatchUpdate(removedFromIndex.toTypedArray(), emptyArray())
        }
        addedEntries
    }

    fun listEntries(): List<TrashEntry> = synchronized(lock) {
        val dir = trashDir()
        if (!dir.exists()) return emptyList()

        val diskFiles = dir.listFiles()?.filter { it.name != META_FILE && !it.name.endsWith(".tmp") }
            ?: emptyList()
        val diskByName = diskFiles.associateBy { it.name }

        val stored = loadMetaLocked()
        val valid = ArrayList<TrashEntry>(diskFiles.size)
        val knownNames = HashSet<String>(stored.size)
        var dirty = false

        for (e in stored) {
            if (diskByName.containsKey(e.trashName)) {
                valid.add(e)
                knownNames.add(e.trashName)
            } else {
                dirty = true
            }
        }

        // Reconcile any legacy items moved into .velox_trash before metadata tracking existed
        val fallbackRoot = Environment.getExternalStorageDirectory().absolutePath
        for (f in diskFiles) {
            if (f.name !in knownNames) {
                dirty = true
                val underscore = f.name.indexOf('_')
                val displayName = if (underscore in 10..15 && underscore + 1 < f.name.length) {
                    f.name.substring(underscore + 1)
                } else {
                    f.name
                }
                val sz = if (f.isDirectory) 0L else f.length()
                valid.add(
                    TrashEntry(
                        id = UUID.randomUUID().toString(),
                        trashName = f.name,
                        originalPath = "$fallbackRoot/$displayName",
                        displayName = displayName,
                        isDir = f.isDirectory,
                        sizeBytes = sz,
                        deletedAtMs = f.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                    )
                )
            }
        }

        valid.sortByDescending { it.deletedAtMs }
        if (dirty) {
            saveMetaLocked(valid)
        }
        valid
    }

    fun restoreEntries(targets: List<TrashEntry>): Int = synchronized(lock) {
        if (targets.isEmpty()) return 0
        val targetIds = targets.map { it.id }.toHashSet()
        val all = loadMetaLocked().toMutableList()
        val restoredPaths = ArrayList<String>(targets.size)
        var restoredCount = 0

        for (entry in targets) {
            val src = File(trashDir(), entry.trashName)
            if (!src.exists()) continue

            val origFile = File(entry.originalPath)
            val parent = origFile.parentFile ?: Environment.getExternalStorageDirectory()
            if (!parent.exists()) {
                VeloxNative.createDirectory(parent.absolutePath)
            }
            val finalDst = resolveUniqueTarget(parent, origFile.name)
            if (VeloxNative.moveEntry(src.absolutePath, finalDst.absolutePath)) {
                restoredCount++
                restoredPaths.add(finalDst.absolutePath)
                all.removeAll { it.id == entry.id || it.trashName == entry.trashName }
            }
        }
        // Clean up any missing entries that were selected
        all.removeAll { it.id in targetIds && !File(trashDir(), it.trashName).exists() }
        saveMetaLocked(all)
        if (restoredPaths.isNotEmpty()) {
            VeloxNative.indexBatchUpdate(emptyArray(), restoredPaths.toTypedArray())
        }
        restoredCount
    }

    fun deletePermanently(targets: List<TrashEntry>): Int = synchronized(lock) {
        if (targets.isEmpty()) return 0
        val all = loadMetaLocked().toMutableList()
        var deleted = 0
        for (entry in targets) {
            val f = File(trashDir(), entry.trashName)
            val ok = if (f.exists()) VeloxNative.deleteEntry(f.absolutePath) else true
            if (ok) {
                deleted++
                all.removeAll { it.id == entry.id || it.trashName == entry.trashName }
            }
        }
        saveMetaLocked(all)
        deleted
    }

    fun emptyTrash(): Int = synchronized(lock) {
        val entries = listEntries()
        var removed = 0
        for (e in entries) {
            val f = File(trashDir(), e.trashName)
            if (!f.exists() || VeloxNative.deleteEntry(f.absolutePath)) {
                removed++
            }
        }
        saveMetaLocked(emptyList())
        removed
    }

    fun purgeExpired30dIfEnabled(context: Context): Int {
        if (!VeloxPrefs.trashAutoClean30d(context)) return 0
        val cutoff = System.currentTimeMillis() - RETENTION_MS
        val expired = listEntries().filter { it.deletedAtMs > 0L && it.deletedAtMs < cutoff }
        if (expired.isEmpty()) return 0
        return deletePermanently(expired)
    }

    fun summary(): Pair<Int, Long> {
        val list = listEntries()
        var bytes = 0L
        for (e in list) bytes += e.sizeBytes
        return list.size to bytes
    }

    private fun resolveUniqueTarget(parent: File, fileName: String): File {
        val direct = File(parent, fileName)
        if (!direct.exists()) return direct
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        for (i in 1..9999) {
            val cand = File(parent, "$stem ($i)$ext")
            if (!cand.exists()) return cand
        }
        return File(parent, "${System.currentTimeMillis()}_$fileName")
    }

    private fun loadMetaLocked(): List<TrashEntry> {
        val f = metaFile()
        if (!f.isFile) return emptyList()
        return try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            val out = ArrayList<TrashEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val trashName = o.optString("trashName", "")
                if (trashName.isEmpty()) continue
                out.add(
                    TrashEntry(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        trashName = trashName,
                        originalPath = o.optString("originalPath", ""),
                        displayName = o.optString("displayName", trashName),
                        isDir = o.optBoolean("isDir", false),
                        sizeBytes = o.optLong("sizeBytes", 0L),
                        deletedAtMs = o.optLong("deletedAtMs", 0L)
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun saveMetaLocked(entries: List<TrashEntry>) {
        val dir = trashDir()
        if (!dir.exists()) return
        try {
            val arr = JSONArray()
            for (e in entries) {
                arr.put(
                    JSONObject().apply {
                        put("id", e.id)
                        put("trashName", e.trashName)
                        put("originalPath", e.originalPath)
                        put("displayName", e.displayName)
                        put("isDir", e.isDir)
                        put("sizeBytes", e.sizeBytes)
                        put("deletedAtMs", e.deletedAtMs)
                    }
                )
            }
            val tmp = File(dir, "$META_FILE.tmp")
            val target = metaFile()
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }
}
