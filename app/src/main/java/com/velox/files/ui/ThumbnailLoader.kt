package com.velox.files.ui

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import com.velox.files.nativecore.VeloxNative
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Asynchronous LIFO thumbnail pipeline backed by Rust (EXIF IFD1 pread / `AImageDecoder` DCT
 * scaling / `zune-jpeg` SIMD / batched `redb` + `lz4_flex`) decoding directly into Android `Bitmap`
 * pixels via `AndroidBitmap_lockPixels` with zero `jbyteArray` copies.
 */
object ThumbnailLoader {

    private const val THUMB_PX = 128
    private const val MAX_QUEUED = 64

    // ~24 MB in-memory hot bitmap cache keyed by full file path
    private val memCache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount / 1024
    }

    /** Bounded LIFO queue so newly visible rows always decode ahead of scrolled-off items. */
    private class LifoBoundedDeque : LinkedBlockingDeque<Runnable>() {
        override fun offer(e: Runnable): Boolean {
            while (size >= MAX_QUEUED) {
                pollLast()
            }
            return offerFirst(e)
        }
    }

    private val executor = ThreadPoolExecutor(
        4,
        4,
        0L,
        TimeUnit.MILLISECONDS,
        LifoBoundedDeque()
    ) { r ->
        Thread(r, "velox-thumb-jni").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scrollGen = AtomicLong(1L)

    fun onFastScroll() {
        scrollGen.set(VeloxNative.bumpScrollGeneration())
    }

    fun getCached(fullPath: String): Bitmap? {
        if (fullPath.isEmpty()) return null
        return memCache.get(fullPath)
    }

    fun clearMemoryCache() {
        memCache.evictAll()
    }

    fun requestThumbnail(
        fullPath: String,
        onReady: (String, Bitmap) -> Unit
    ) {
        if (fullPath.isEmpty()) return
        memCache.get(fullPath)?.let {
            onReady(fullPath, it)
            return
        }
        val expectedGen = scrollGen.get()
        executor.execute {
            if (scrollGen.get() != expectedGen) return@execute
            memCache.get(fullPath)?.let { cached ->
                mainHandler.post { onReady(fullPath, cached) }
                return@execute
            }

            // Primary fast path: decode directly into Bitmap pixels via AndroidBitmap_lockPixels
            val directBmp = Bitmap.createBitmap(THUMB_PX, THUMB_PX, Bitmap.Config.ARGB_8888)
            val ok = VeloxNative.decodeThumbIntoBitmap(fullPath, THUMB_PX, true, expectedGen, directBmp)
            if (ok) {
                memCache.put(fullPath, directBmp)
                mainHandler.post { onReady(fullPath, directBmp) }
                return@execute
            }

            // Fallback path if lockPixels unavailable
            val payload = VeloxNative.decodeImageRgba(fullPath, THUMB_PX, true, expectedGen)
                ?: return@execute
            if (payload.size <= 24) return@execute

            val hdr = ByteBuffer.wrap(payload, 0, 24).order(ByteOrder.LITTLE_ENDIAN)
            val w = hdr.getInt(0)
            val h = hdr.getInt(4)
            if (w <= 0 || h <= 0 || payload.size < 24 + w * h * 4) return@execute

            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(payload, 24, w * h * 4))
            memCache.put(fullPath, bmp)

            mainHandler.post { onReady(fullPath, bmp) }
        }
    }
}
