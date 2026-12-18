package com.velox.files

import android.app.Application
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.velox.files.nativecore.VeloxNative
import com.velox.files.util.VeloxIndexWorker
import com.velox.files.util.VeloxVaultManager
import java.io.File
import java.util.concurrent.atomic.AtomicLong

class VeloxApplication : Application() {

    val mediaStoreChangeEpoch = AtomicLong(0L)
    private var mediaObserver: ContentObserver? = null

    override fun onCreate() {
        super.onCreate()
        val thumbDir = File(cacheDir, "velox_redb_thumbs").apply { mkdirs() }
        val indexDir = File(filesDir, "velox_tantivy_idx").apply { mkdirs() }
        VeloxNative.initEngine(thumbDir.absolutePath, indexDir.absolutePath)
        // Guarantee no decrypted Vault temporary previews survive a force-close or process kill
        VeloxVaultManager.wipePreviews(this)
        // Schedule periodic background Tantivy auto-indexing (every 6h when battery is not low)
        VeloxIndexWorker.schedulePeriodicIndexing(this)

        // Observe MediaStore external changes alongside rustix::fs::inotify for global index freshness
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                mediaStoreChangeEpoch.incrementAndGet()
            }
        }
        mediaObserver = observer
        runCatching {
            contentResolver.registerContentObserver(
                MediaStore.Files.getContentUri("external"),
                true,
                observer
            )
        }
    }

    override fun onTerminate() {
        mediaObserver?.let { runCatching { contentResolver.unregisterContentObserver(it) } }
        super.onTerminate()
    }
}
