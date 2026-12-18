package com.velox.files.transfer

import android.content.Context
import com.velox.files.nativecore.VeloxNative
import com.velox.files.network.NetworkServerProfile
import com.velox.files.network.NetworkSessionVault
import com.velox.files.network.RemoteClient
import com.velox.files.util.Formatters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed class TransferOp {
    abstract val label: String
    abstract val destDir: String

    data class CopyMove(
        val sources: List<String>,
        override val destDir: String,
        val isMove: Boolean,
        val conflictMode: Int
    ) : TransferOp() {
        override val label: String
            get() = if (isMove) "Moviendo ${sources.size} elemento(s)" else "Copiando ${sources.size} elemento(s)"
    }

    data class ExtractArchive(
        val archivePath: String,
        val innerPrefixes: List<String>,
        val stripPrefix: String,
        override val destDir: String,
        val deleteFromZipAfter: Boolean = false,
        val openDestAfter: Boolean = false,
        val password: String = ""
    ) : TransferOp() {
        override val label: String
            get() = if (deleteFromZipAfter) {
                "Moviendo desde ${File(archivePath).name}"
            } else {
                "Extrayendo ${File(archivePath).name}"
            }
    }

    data class CompressArchive(
        val srcPaths: List<String>,
        val destPath: String,
        val format: Int,
        val level: Int,
        val password: String = ""
    ) : TransferOp() {
        override val destDir: String get() = File(destPath).parent ?: ""
        override val label: String get() = "Comprimiendo ${File(destPath).name}"
    }

    data class AddToZip(
        val zipPath: String,
        val srcPaths: List<String>,
        val innerPrefix: String,
        val level: Int = 2,
        val deleteSourcesAfter: Boolean = false
    ) : TransferOp() {
        override val destDir: String get() = File(zipPath).parent ?: ""
        override val label: String get() = "Añadiendo ${srcPaths.size} elemento(s) a ${File(zipPath).name}"
    }

    data class NetworkDownload(
        val profile: NetworkServerProfile,
        val remotePath: String,
        val fileName: String,
        val totalBytes: Long,
        override val destDir: String
    ) : TransferOp() {
        override val label: String get() = "Descargando $fileName (${profile.protocol.name})"
    }

    data class NetworkUpload(
        val profile: NetworkServerProfile,
        val localFilePath: String,
        val remoteName: String,
        val remoteDir: String,
        val deleteLocalAfter: Boolean = false
    ) : TransferOp() {
        override val destDir: String get() = remoteDir
        override val label: String get() = "Subiendo $remoteName (${profile.protocol.name})"
    }
}

data class TransferSnapshot(
    val taskId: Long,
    val title: String,
    val subtitle: String,
    val bytesDone: Long,
    val totalBytes: Long,
    val filesDone: Long,
    val totalFiles: Long,
    val percent: Int, // 0..100 or -1 for indeterminate
    val speedBytesPerSec: Long,
    val etaSeconds: Long, // -1 if unknown
    val queuedCount: Int,
    val isCancelling: Boolean
)

data class TransferCompletion(
    val title: String,
    val message: String,
    val success: Boolean,
    val cancelled: Boolean,
    val affectedDir: String,
    val openDirAfter: Boolean = false,
    val passwordRequired: Boolean = false,
    val retryExtractOp: TransferOp.ExtractArchive? = null,
    val movedPairs: List<Pair<String, String>> = emptyList(),
    val modifiedArchivePath: String? = null
)

/**
 * Process-wide sequential background transfer manager backed by Rust atomic progress & cancel handles
 * and kept alive via [VeloxTransferService] (`dataSync` foreground service).
 */
object TransferManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = ConcurrentLinkedQueue<TransferOp>()
    private val workerRunning = AtomicBoolean(false)
    private val activeTaskId = AtomicLong(0L)
    private val activeCancelling = AtomicBoolean(false)
    private val activeNetMode = AtomicBoolean(false)
    private val activeNetBytes = AtomicLong(0L)
    private val activeNetCancel = AtomicBoolean(false)

    private val _state = MutableStateFlow<TransferSnapshot?>(null)
    val state: StateFlow<TransferSnapshot?> = _state.asStateFlow()

    private val _completions = MutableSharedFlow<TransferCompletion>(extraBufferCapacity = 16)
    val completions: SharedFlow<TransferCompletion> = _completions.asSharedFlow()

    fun enqueue(context: Context, op: TransferOp) {
        val appCtx = context.applicationContext
        queue.add(op)
        // Update queued count immediately if an operation is already running
        _state.value?.let { cur ->
            _state.value = cur.copy(queuedCount = queue.size)
        }
        VeloxTransferService.start(appCtx)
        if (workerRunning.compareAndSet(false, true)) {
            scope.launch {
                runWorkerLoop(appCtx)
            }
        }
    }

    fun cancelActive() {
        val id = activeTaskId.get()
        if (id != 0L || activeNetMode.get()) {
            activeCancelling.set(true)
            activeNetCancel.set(true)
            if (id != 0L) VeloxNative.cancelTask(id)
            _state.value?.let { cur ->
                _state.value = cur.copy(isCancelling = true, subtitle = "Cancelando…")
            }
        }
    }

    fun cancelAll() {
        queue.clear()
        cancelActive()
    }

    private suspend fun runWorkerLoop(appCtx: Context) {
        try {
            while (true) {
                val op = queue.poll() ?: break
                executeSingleOp(op)
            }
        } finally {
            activeTaskId.set(0L)
            activeCancelling.set(false)
            _state.value = null
            workerRunning.set(false)
            // Guard against a race where a new item arrived just before resetting workerRunning
            if (queue.isNotEmpty() && workerRunning.compareAndSet(false, true)) {
                scope.launch { runWorkerLoop(appCtx) }
            } else {
                VeloxTransferService.stop(appCtx)
            }
        }
    }

    private suspend fun executeSingleOp(op: TransferOp) {
        val isNetOp = op is TransferOp.NetworkDownload || op is TransferOp.NetworkUpload
        val taskId = if (isNetOp) 0L else VeloxNative.createTaskHandle()
        activeTaskId.set(taskId)
        activeCancelling.set(false)
        activeNetMode.set(isNetOp)
        activeNetBytes.set(0L)
        activeNetCancel.set(false)

        var totalFiles = 0L
        var totalBytes = 0L
        val startedNs = System.nanoTime()

        _state.value = TransferSnapshot(
            taskId = taskId,
            title = op.label,
            subtitle = "Calculando tamaño…",
            bytesDone = 0L,
            totalBytes = 0L,
            filesDone = 0L,
            totalFiles = 0L,
            percent = -1,
            speedBytesPerSec = 0L,
            etaSeconds = -1L,
            queuedCount = queue.size,
            isCancelling = false
        )

        // Pre-measure total size so progress %, MB/s, and ETA are accurate
        try {
            when (op) {
                is TransferOp.CopyMove -> {
                    val m = VeloxNative.measurePathsBytes(op.sources.toTypedArray(), taskId)
                    if (m != null && m.size >= 2) {
                        totalFiles = m[0]
                        totalBytes = m[1]
                    }
                }
                is TransferOp.CompressArchive -> {
                    val m = VeloxNative.measurePathsBytes(op.srcPaths.toTypedArray(), taskId)
                    if (m != null && m.size >= 2) {
                        totalFiles = m[0]
                        totalBytes = m[1]
                    }
                }
                is TransferOp.AddToZip -> {
                    val m = VeloxNative.measurePathsBytes(op.srcPaths.toTypedArray(), taskId)
                    if (m != null && m.size >= 2) {
                        totalFiles = m[0]
                        totalBytes = m[1]
                    }
                }
                is TransferOp.NetworkDownload -> {
                    totalFiles = 1L
                    totalBytes = op.totalBytes.coerceAtLeast(0L)
                }
                is TransferOp.NetworkUpload -> {
                    totalFiles = 1L
                    totalBytes = File(op.localFilePath).length().coerceAtLeast(0L)
                }
                is TransferOp.ExtractArchive -> {
                    // Skip central-dir pre-measurement on compressed tarballs so they are NEVER decompressed twice!
                    val low = op.archivePath.lowercase()
                    val isSequentialTar = low.endsWith(".tar") || low.endsWith(".tar.gz") || low.endsWith(".tgz") ||
                        low.endsWith(".tar.xz") || low.endsWith(".txz") ||
                        low.endsWith(".tar.bz2") || low.endsWith(".tbz2") ||
                        low.endsWith(".tar.zst") || low.endsWith(".tzst")
                    if (!isSequentialTar) {
                        val entries = VeloxNative.listArchiveEntriesWithPassword(op.archivePath, op.password)
                        if (entries != null && !(entries.size == 1 && entries[0] == VeloxNative.ARCHIVE_SENTINEL_PASSWORD_REQUIRED)) {
                            val normPrefixes = op.innerPrefixes.map { it.trimEnd('/') }
                            for (raw in entries) {
                                val parts = raw.split('|', limit = 5)
                                if (parts.size < 5) continue
                                if (parts[0] == "1") continue
                                val name = parts[4].trimEnd('/')
                                val matches = normPrefixes.isEmpty() || normPrefixes.any { p ->
                                    p.isEmpty() || name == p || name.startsWith("$p/")
                                }
                                if (matches) {
                                    totalFiles++
                                    totalBytes += parts[1].toLongOrNull() ?: 0L
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Proceed with indeterminate progress if measurement fails
        }

        // Start 250ms live polling job for speed (EMA) + ETA
        val poller: Job = scope.launch {
            var lastBytes = 0L
            var lastTimeNs = System.nanoTime()
            var emaSpeed = 0.0

            while (isActive) {
                val nowNs = System.nanoTime()
                val (doneBytes, doneFiles, cancelled) = if (isNetOp) {
                    Triple(activeNetBytes.get().coerceAtLeast(0L), 0L, activeNetCancel.get() || activeCancelling.get())
                } else {
                    val prog = VeloxNative.getTaskProgress(taskId)
                    if (prog != null && prog.size >= 3) {
                        Triple(
                            prog[0].coerceAtLeast(0L),
                            prog[1].coerceAtLeast(0L),
                            prog[2] != 0L || activeCancelling.get()
                        )
                    } else null
                } ?: run {
                    delay(250L)
                    continue
                }

                val dtSec = ((nowNs - lastTimeNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                val deltaBytes = (doneBytes - lastBytes).coerceAtLeast(0L)
                val instSpeed = deltaBytes / dtSec
                emaSpeed = if (emaSpeed <= 1.0) instSpeed else (emaSpeed * 0.65 + instSpeed * 0.35)
                lastBytes = doneBytes
                lastTimeNs = nowNs

                val speed = emaSpeed.toLong().coerceAtLeast(0L)
                val pct = when {
                    totalBytes > 0L -> ((doneBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                    totalFiles > 0L -> ((doneFiles * 100L) / totalFiles).toInt().coerceIn(0, 100)
                    else -> -1
                }
                val eta = if (totalBytes > doneBytes && speed > 1024L) {
                    ((totalBytes - doneBytes) / speed).coerceAtLeast(1L)
                } else {
                    -1L
                }

                val sub = if (cancelled) {
                    "Cancelando…"
                } else {
                    buildSubtitle(doneBytes, totalBytes, speed, eta, queue.size)
                }

                _state.value = TransferSnapshot(
                    taskId = taskId,
                    title = op.label,
                    subtitle = sub,
                    bytesDone = doneBytes,
                    totalBytes = totalBytes,
                    filesDone = doneFiles,
                    totalFiles = totalFiles,
                    percent = pct,
                    speedBytesPerSec = speed,
                    etaSeconds = eta,
                    queuedCount = queue.size,
                    isCancelling = cancelled
                )
                delay(250L)
            }
        }

        val completion: TransferCompletion = try {
            when (op) {
                is TransferOp.CopyMove -> runCopyMove(taskId, op, startedNs)
                is TransferOp.ExtractArchive -> runExtract(taskId, op)
                is TransferOp.CompressArchive -> runCompress(taskId, op)
                is TransferOp.AddToZip -> runAddToZip(taskId, op)
                is TransferOp.NetworkDownload -> runNetworkDownload(op, startedNs)
                is TransferOp.NetworkUpload -> runNetworkUpload(op, startedNs)
            }
        } catch (t: Throwable) {
            TransferCompletion(
                title = op.label,
                message = "Error: ${t.message ?: "fallo inesperado"}",
                success = false,
                cancelled = activeCancelling.get(),
                affectedDir = op.destDir
            )
        } finally {
            poller.cancel()
            activeNetMode.set(false)
            if (taskId != 0L) VeloxNative.releaseTaskHandle(taskId)
        }

        _completions.tryEmit(completion)
    }

    private fun runCopyMove(taskId: Long, op: TransferOp.CopyMove, startedNs: Long): TransferCompletion {
        var okCount = 0
        var copiedBytes = 0L
        var cancelled = false
        val removed = ArrayList<String>(op.sources.size)
        val upserted = ArrayList<String>(op.sources.size)
        val movedPairs = ArrayList<Pair<String, String>>(op.sources.size)

        for (src in op.sources) {
            if (activeCancelling.get()) {
                cancelled = true
                break
            }
            val name = File(src).name
            val dst = if (op.destDir.endsWith('/')) "${op.destDir}$name" else "${op.destDir}/$name"
            if (src == dst) continue
            // Prevent copying or moving a directory into itself / a descendant
            val isSelfOrDescendant = runCatching {
                val cSrc = File(src).canonicalPath.trimEnd('/')
                val cDst = File(op.destDir).canonicalPath.trimEnd('/')
                cDst == cSrc || cDst.startsWith("$cSrc/")
            }.getOrDefault(false)
            if (isSelfOrDescendant) continue
            val existedBefore = File(dst).exists()

            var skippedByConflict = false
            val success = if (op.isMove && (op.conflictMode == 0 || !existedBefore)) {
                VeloxNative.moveEntry(src, dst)
            } else {
                val res = VeloxNative.copyEntryWithTask(taskId, src, dst, op.conflictMode)
                if (res == -2L) {
                    cancelled = true
                    break
                }
                if (res == -3L) {
                    // Conflict mode "Skip": destination exists, DO NOT delete source!
                    skippedByConflict = true
                    false
                } else if (res >= 0L) {
                    copiedBytes += res
                    if (op.isMove) VeloxNative.deleteEntry(src) else true
                } else {
                    false
                }
            }
            if (success && !skippedByConflict) {
                okCount++
                if (op.isMove) {
                    removed.add(src)
                    if (!existedBefore && File(dst).exists()) movedPairs.add(src to dst)
                }
                if (op.conflictMode != 1 || !existedBefore) {
                    upserted.add(dst)
                }
            }
        }

        if (removed.isNotEmpty() || upserted.isNotEmpty()) {
            VeloxNative.indexBatchUpdate(removed.toTypedArray(), upserted.toTypedArray())
        }

        val elapsedSec = ((System.nanoTime() - startedNs) / 1_000_000_000.0).coerceAtLeast(0.001)
        val speedStr = if (copiedBytes > 1024 * 1024) {
            " (${Formatters.formatBytes((copiedBytes / elapsedSec).toLong())}/s)"
        } else ""

        val verb = if (op.isMove) "Movidos" else "Copiados"
        return if (cancelled) {
            TransferCompletion(
                title = op.label,
                message = "Transferencia cancelada ($okCount/${op.sources.size} completados)",
                success = false,
                cancelled = true,
                affectedDir = op.destDir
            )
        } else {
            TransferCompletion(
                title = op.label,
                message = "$verb $okCount/${op.sources.size}$speedStr",
                success = okCount > 0,
                cancelled = false,
                affectedDir = op.destDir,
                movedPairs = movedPairs
            )
        }
    }

    private fun runExtract(taskId: Long, op: TransferOp.ExtractArchive): TransferCompletion {
        val res = VeloxNative.extractArchiveWithTaskPassword(
            taskId,
            op.archivePath,
            op.innerPrefixes.toTypedArray(),
            op.stripPrefix,
            op.destDir,
            op.password
        )
        val wasCancelled = activeCancelling.get()
        if (wasCancelled) {
            return TransferCompletion(
                title = op.label,
                message = "Extracción cancelada",
                success = false,
                cancelled = true,
                affectedDir = op.destDir
            )
        }
        if (res != null && res.size >= 2 && res[0] == VeloxNative.ARCHIVE_ERR_PASSWORD_REQUIRED) {
            return TransferCompletion(
                title = op.label,
                message = if (op.password.isEmpty()) {
                    "Este archivo requiere contraseña"
                } else {
                    "Contraseña incorrecta para ${File(op.archivePath).name}"
                },
                success = false,
                cancelled = false,
                affectedDir = op.destDir,
                passwordRequired = true,
                retryExtractOp = op
            )
        }
        if (res != null && res.size >= 2) {
            if (op.deleteFromZipAfter && op.archivePath.lowercase().endsWith(".zip")) {
                VeloxNative.deleteZipEntries(op.archivePath, op.innerPrefixes.toTypedArray())
            }
            val verb = if (op.deleteFromZipAfter) "Movidos" else "Extraídos"
            return TransferCompletion(
                title = op.label,
                message = "$verb ${res[0]} archivo(s) (${Formatters.formatBytes(res[1])})",
                success = true,
                cancelled = false,
                affectedDir = op.destDir,
                openDirAfter = op.openDestAfter
            )
        }
        return TransferCompletion(
            title = op.label,
            message = "Error al extraer el archivo comprimido",
            success = false,
            cancelled = false,
            affectedDir = op.destDir
        )
    }

    private fun runCompress(taskId: Long, op: TransferOp.CompressArchive): TransferCompletion {
        val res = VeloxNative.compressPathsWithTaskPassword(
            taskId,
            op.srcPaths.toTypedArray(),
            op.destPath,
            op.format,
            op.level,
            op.password
        )
        val wasCancelled = activeCancelling.get()
        if (wasCancelled) {
            return TransferCompletion(
                title = op.label,
                message = "Compresión cancelada",
                success = false,
                cancelled = true,
                affectedDir = op.destDir
            )
        }
        if (res != null && res.size >= 2) {
            VeloxNative.indexUpsertPath(op.destPath)
            return TransferCompletion(
                title = op.label,
                message = "Archivo creado: ${res[0]} ficheros (${Formatters.formatBytes(res[1])})",
                success = true,
                cancelled = false,
                affectedDir = op.destDir
            )
        }
        return TransferCompletion(
            title = op.label,
            message = "Error al comprimir",
            success = false,
            cancelled = false,
            affectedDir = op.destDir
        )
    }

    private fun runAddToZip(taskId: Long, op: TransferOp.AddToZip): TransferCompletion {
        val res = VeloxNative.addPathsToZipWithTask(
            taskId,
            op.zipPath,
            op.srcPaths.toTypedArray(),
            op.innerPrefix,
            op.level
        )
        val wasCancelled = activeCancelling.get()
        if (wasCancelled) {
            return TransferCompletion(
                title = op.label,
                message = "Operación en ZIP cancelada",
                success = false,
                cancelled = true,
                affectedDir = op.destDir
            )
        }
        if (res != null && res.size >= 2) {
            if (op.deleteSourcesAfter) {
                val canonZip = runCatching { File(op.zipPath).canonicalPath }.getOrDefault(op.zipPath)
                val removed = ArrayList<String>(op.srcPaths.size)
                for (p in op.srcPaths) {
                    val canonP = runCatching { File(p).canonicalPath }.getOrDefault(p)
                    if (canonP == canonZip || canonZip.startsWith("$canonP/")) continue
                    if (VeloxNative.deleteEntry(p)) removed.add(p)
                }
                if (removed.isNotEmpty()) {
                    VeloxNative.indexBatchUpdate(removed.toTypedArray(), emptyArray())
                }
            }
            return TransferCompletion(
                title = op.label,
                message = "Añadidos ${res[0]} archivo(s) al ZIP (${Formatters.formatBytes(res[1])})",
                success = true,
                cancelled = false,
                affectedDir = op.destDir,
                modifiedArchivePath = op.zipPath
            )
        }
        return TransferCompletion(
            title = op.label,
            message = "No se pudieron añadir archivos al ZIP",
            success = false,
            cancelled = false,
            affectedDir = op.destDir
        )
    }

    private fun resolveUniqueDestFile(dir: File, name: String): File {
        val direct = File(dir, name)
        if (!direct.exists()) return direct
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        for (i in 1..9999) {
            val cand = File(dir, "$stem ($i)$ext")
            if (!cand.exists()) return cand
        }
        return File(dir, "${System.currentTimeMillis()}_$name")
    }

    private fun runNetworkDownload(op: TransferOp.NetworkDownload, startedNs: Long): TransferCompletion {
        val dlDir = File(op.destDir).apply { mkdirs() }
        val dst = resolveUniqueDestFile(dlDir, op.fileName)
        val pw = NetworkSessionVault.getPassword(op.profile.id).orEmpty()
        return try {
            RemoteClient.connect(op.profile, pw).use { client ->
                client.downloadWithProgress(op.remotePath, dst, activeNetCancel, activeNetBytes)
            }
            VeloxNative.indexUpsertPath(dst.absolutePath)
            val elapsedSec = ((System.nanoTime() - startedNs) / 1_000_000_000.0).coerceAtLeast(0.05)
            val bytes = activeNetBytes.get().coerceAtLeast(dst.length())
            val speedStr = if (bytes > 512 * 1024) " (${Formatters.formatBytes((bytes / elapsedSec).toLong())}/s)" else ""
            TransferCompletion(
                title = op.label,
                message = "Descargado: ${dst.name}$speedStr",
                success = true,
                cancelled = false,
                affectedDir = op.destDir
            )
        } catch (t: Throwable) {
            runCatching { dst.delete() }
            val wasCancel = activeNetCancel.get() || activeCancelling.get()
            TransferCompletion(
                title = op.label,
                message = if (wasCancel) "Descarga cancelada" else "Error al descargar: ${t.message ?: t.javaClass.simpleName}",
                success = false,
                cancelled = wasCancel,
                affectedDir = op.destDir
            )
        }
    }

    private fun runNetworkUpload(op: TransferOp.NetworkUpload, startedNs: Long): TransferCompletion {
        val localFile = File(op.localFilePath)
        val pw = NetworkSessionVault.getPassword(op.profile.id).orEmpty()
        return try {
            RemoteClient.connect(op.profile, pw).use { client ->
                client.uploadWithProgress(localFile, op.remoteDir, op.remoteName, activeNetCancel, activeNetBytes)
            }
            val elapsedSec = ((System.nanoTime() - startedNs) / 1_000_000_000.0).coerceAtLeast(0.05)
            val bytes = activeNetBytes.get().coerceAtLeast(localFile.length())
            val speedStr = if (bytes > 512 * 1024) " (${Formatters.formatBytes((bytes / elapsedSec).toLong())}/s)" else ""
            TransferCompletion(
                title = op.label,
                message = "Subido: ${op.remoteName}$speedStr",
                success = true,
                cancelled = false,
                affectedDir = op.remoteDir
            )
        } catch (t: Throwable) {
            val wasCancel = activeNetCancel.get() || activeCancelling.get()
            TransferCompletion(
                title = op.label,
                message = if (wasCancel) "Subida cancelada" else "Error al subir: ${t.message ?: t.javaClass.simpleName}",
                success = false,
                cancelled = wasCancel,
                affectedDir = op.remoteDir
            )
        } finally {
            if (op.deleteLocalAfter) runCatching { localFile.delete() }
        }
    }

    fun formatEta(etaSeconds: Long): String {
        if (etaSeconds < 0L) return ""
        return when {
            etaSeconds < 60L -> "${etaSeconds}s"
            etaSeconds < 3600L -> "${etaSeconds / 60}m ${etaSeconds % 60}s"
            else -> "${etaSeconds / 3600}h ${(etaSeconds % 3600) / 60}m"
        }
    }

    private fun buildSubtitle(
        doneBytes: Long,
        totalBytes: Long,
        speed: Long,
        eta: Long,
        queued: Int
    ): String {
        val sb = StringBuilder(64)
        if (totalBytes > 0L) {
            sb.append(Formatters.formatBytes(doneBytes))
                .append(" / ")
                .append(Formatters.formatBytes(totalBytes))
        } else if (doneBytes > 0L) {
            sb.append(Formatters.formatBytes(doneBytes))
        } else {
            sb.append("Procesando…")
        }
        if (speed > 1024L) {
            sb.append(" • ").append(Formatters.formatBytes(speed)).append("/s")
        }
        if (eta > 0L) {
            sb.append(" • ETA ").append(formatEta(eta))
        }
        if (queued > 0) {
            sb.append(" • +$queued en cola")
        }
        return sb.toString()
    }
}
