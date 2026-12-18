package com.velox.files.util

import android.content.Context
import android.os.Build
import android.os.Environment
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.velox.files.nativecore.EngineStats
import com.velox.files.nativecore.VeloxNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Background periodic WorkManager worker that keeps the Tantivy full-text global search index
 * fresh even after files are added/downloaded outside Velox Files.
 */
class VeloxIndexWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!hasStoragePermission()) {
            return@withContext Result.success()
        }
        runCatching {
            val thumbDir = File(applicationContext.cacheDir, "velox_redb_thumbs").apply { mkdirs() }
            val indexDir = File(applicationContext.filesDir, "velox_tantivy_idx").apply { mkdirs() }
            VeloxNative.initEngine(thumbDir.absolutePath, indexDir.absolutePath)
            val stats = EngineStats.parse(VeloxNative.getEngineStats())
            val root = if (VeloxPrefs.preferRootFastPath(applicationContext) && stats.dataMediaAccessible) {
                "/data/media/0"
            } else {
                Environment.getExternalStorageDirectory().absolutePath
            }
            VeloxNative.rebuildGlobalIndex(root, 200_000)
        }
        Result.success()
    }

    private fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "velox_periodic_tantivy_index"

        fun schedulePeriodicIndexing(context: Context) {
            runCatching {
                val constraints = Constraints.Builder()
                    .setRequiresBatteryNotLow(true)
                    .build()
                val req = PeriodicWorkRequestBuilder<VeloxIndexWorker>(6, TimeUnit.HOURS)
                    .setConstraints(constraints)
                    .setInitialDelay(15, TimeUnit.MINUTES)
                    .build()
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    req
                )
            }
        }
    }
}
