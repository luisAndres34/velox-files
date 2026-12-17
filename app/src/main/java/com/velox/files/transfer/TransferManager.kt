package com.velox.files.transfer

import android.content.Context
import com.velox.files.nativecore.VeloxNative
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
    val retryExtractOp: TransferOp.ExtractArchive? = null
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
        if (id != 0L) {
            activeCancelling.set(true)
            VeloxNative.cancelTask(id)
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
        val taskId = VeloxNative.createTaskHandle()
        activeTaskId.set(taskId)
        activeCancelling.set(false)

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
                is TransferOp.ExtractArchive -> {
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
        } catch (_: Throwable) {
            // Proceed with indeterminate progress if measurement fails
        }

        // Start 250ms live polling job for speed (EMA) + ETA
        val poller: Job = scope.launch {
            var lastBytes = 0L
            var lastTimeNs = System.nanoTime()
            var emaSpeed = 0.0

            while (isActive) {
                val prog = VeloxNative.getTaskProgress(taskId)
                val nowNs = System.nanoTime()
                if (prog != null && prog.size >= 3) {
                    val doneBytes = prog[0].coerceAtLeast(0L)
                    val doneFiles = prog[1].coerceAtLeast(0L)
                    val cancelled = prog[2] != 0L || activeCancelling.get()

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
                }
                delay(250L)
            }
        }

        val completion: TransferCompletion = try {
            when (op) {
                is TransferOp.CopyMove -> runCopyMove(taskId, op, startedNs)
                is TransferOp.ExtractArchive -> runExtract(taskId, op)
                is TransferOp.CompressArchive -> runCompress(taskId, op)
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
            VeloxNative.releaseTaskHandle(taskId)
        }

        _completions.tryEmit(completion)
    }

    private fun runCopyMove(taskId: Long, op: TransferOp.CopyMove, startedNs: Long): TransferCompletion {
        var okCount = 0
        var copiedBytes = 0L
        var cancelled = false
        val removed = ArrayList<String>(op.sources.size)
        val upserted = ArrayList<String>(op.sources.size)

        for (src in op.sources) {
            if (activeCancelling.get()) {
                cancelled = true
                break
            }
            val name = File(src).name
            val dst = if (op.destDir.endsWith('/')) "${op.destDir}$name" else "${op.destDir}/$name"
            if (src == dst) continue

            val success = if (op.isMove && (op.conflictMode == 0 || !File(dst).exists())) {
                VeloxNative.moveEntry(src, dst)
            } else {
                val res = VeloxNative.copyEntryWithTask(taskId, src, dst, op.conflictMode)
                if (res == -2L) {
                    cancelled = true
                    break
                }
                if (res >= 0L) {
                    copiedBytes += res
                    if (op.isMove) VeloxNative.deleteEntry(src) else true
                } else {
                    false
                }
            }
            if (success) {
                okCount++
                if (op.isMove) removed.add(src)
                upserted.add(dst)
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
                affectedDir = op.destDir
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
