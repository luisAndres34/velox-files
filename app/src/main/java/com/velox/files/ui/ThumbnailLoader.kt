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
        private val offerLock = Any()
        override fun offer(e: Runnable): Boolean = synchronized(offerLock) {
            while (size >= MAX_QUEUED) {
                pollLast()
            }
            offerFirst(e)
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

    fun getCached(fullPath: String, targetPx: Int = THUMB_PX): Bitmap? {
        if (fullPath.isEmpty()) return null
        val key = if (targetPx == THUMB_PX) fullPath else "$fullPath#$targetPx"
        return memCache.get(key)
    }

    fun clearMemoryCache() {
        memCache.evictAll()
    }

    fun requestThumbnail(
        fullPath: String,
        targetPx: Int = THUMB_PX,
        onReady: (String, Bitmap) -> Unit
    ) {
        if (fullPath.isEmpty()) return
        val px = targetPx.coerceIn(96, 320)
        val cacheKey = if (px == THUMB_PX) fullPath else "$fullPath#$px"
        memCache.get(cacheKey)?.let {
            onReady(fullPath, it)
            return
        }
        val expectedGen = scrollGen.get()
        executor.execute {
            if (scrollGen.get() != expectedGen) return@execute
            memCache.get(cacheKey)?.let { cached ->
                mainHandler.post { onReady(fullPath, cached) }
                return@execute
            }

            // Primary fast path: decode directly into Bitmap pixels via AndroidBitmap_lockPixels
            val directBmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
            val status = VeloxNative.decodeThumbIntoBitmap(fullPath, px, true, expectedGen, directBmp)
            if (status == 1) {
                memCache.put(cacheKey, directBmp)
                mainHandler.post { onReady(fullPath, directBmp) }
                return@execute
            }
            if (status == 0) {
                directBmp.recycle()
                return@execute
            }
            directBmp.recycle()

            // Fallback path only when lockPixels is unavailable (status == -1)
            val payload = VeloxNative.decodeImageRgba(fullPath, px, true, expectedGen)
                ?: return@execute
            if (payload.size <= 24) return@execute

            val hdr = ByteBuffer.wrap(payload, 0, 24).order(ByteOrder.LITTLE_ENDIAN)
            val w = hdr.getInt(0)
            val h = hdr.getInt(4)
            if (w <= 0 || h <= 0 || payload.size < 24 + w * h * 4) return@execute

            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(payload, 24, w * h * 4))
            memCache.put(cacheKey, bmp)

            mainHandler.post { onReady(fullPath, bmp) }
        }
    }

    /**
     * Unified smart thumbnail loader for Images, Videos (MediaMetadataRetriever),
     * PDFs (first page via Rust hayro), and APKs (PackageManager icon).
     * Grid mode passes `targetPx = 256` for crisp HD cards; List mode keeps `128px`.
     */
    fun requestSmartThumbnail(
        context: android.content.Context,
        fullPath: String,
        category: Int,
        targetPx: Int = THUMB_PX,
        onReady: (String, Bitmap) -> Unit
    ) {
        if (fullPath.isEmpty()) return
        val px = targetPx.coerceIn(96, 320)
        if (category == VeloxNative.CAT_IMAGE) {
            requestThumbnail(fullPath, px, onReady)
            return
        }
        val cacheKey = if (px == THUMB_PX) fullPath else "$fullPath#$px"
        memCache.get(cacheKey)?.let {
            onReady(fullPath, it)
            return
        }
        val expectedGen = scrollGen.get()
        val appCtx = context.applicationContext
        executor.execute {
            if (scrollGen.get() != expectedGen) return@execute
            memCache.get(cacheKey)?.let { cached ->
                mainHandler.post { onReady(fullPath, cached) }
                return@execute
            }
            val bmp: Bitmap? = try {
                when (category) {
                    VeloxNative.CAT_VIDEO -> loadCachedOrDecode(fullPath, px, expectedGen) {
                        decodeVideoFrame(fullPath, px)
                    }
                    VeloxNative.CAT_PDF -> decodePdfCover(fullPath, px, expectedGen)
                    VeloxNative.CAT_APK -> loadCachedOrDecode(fullPath, px, expectedGen) {
                        decodeApkIcon(appCtx, fullPath, px)
                    }
                    else -> null
                }
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) {
                if (scrollGen.get() == expectedGen) {
                    memCache.put(cacheKey, bmp)
                    mainHandler.post { onReady(fullPath, bmp) }
                } else {
                    bmp.recycle()
                }
            }
        }
    }

    private fun loadCachedOrDecode(
        path: String,
        px: Int,
        expectedGen: Long,
        decodeFn: () -> Bitmap?
    ): Bitmap? {
        val cachedBmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        if (VeloxNative.getCachedThumbIntoBitmap(path, px, expectedGen, cachedBmp)) {
            return cachedBmp
        }
        cachedBmp.recycle()
        if (scrollGen.get() != expectedGen) return null
        val decoded = decodeFn() ?: return null
        val normalized = normalizeThumbBitmap(decoded, px)
        VeloxNative.putCachedThumbFromBitmap(path, px, normalized)
        return normalized
    }

    private fun normalizeThumbBitmap(src: Bitmap, px: Int): Bitmap {
        if (src.config == Bitmap.Config.ARGB_8888 && src.width <= px * 2 && src.height <= px * 2) {
            return src
        }
        val scale = (px.toFloat() / minOf(src.width, src.height).coerceAtLeast(1)).coerceAtMost(1f)
        val tw = (src.width * scale).toInt().coerceIn(1, px * 2)
        val th = (src.height * scale).toInt().coerceIn(1, px * 2)
        val out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        canvas.drawBitmap(src, null, android.graphics.Rect(0, 0, tw, th), null)
        if (out !== src) src.recycle()
        return out
    }

    private fun decodeVideoFrame(path: String, px: Int): Bitmap? {
        val mmr = android.media.MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            val frame = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                mmr.getScaledFrameAtTime(
                    -1L,
                    android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    px * 2,
                    px * 2
                )
            } else {
                mmr.frameAtTime
            }
            frame
        } catch (_: Throwable) {
            null
        } finally {
            try { mmr.release() } catch (_: Throwable) {}
        }
    }

    private fun decodePdfCover(path: String, px: Int, expectedGen: Long): Bitmap? {
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        if (VeloxNative.decodePdfThumbIntoBitmap(path, px, true, expectedGen, bmp)) {
            return bmp
        }
        bmp.recycle()
        return null
    }

    @Suppress("DEPRECATION")
    private fun decodeApkIcon(context: android.content.Context, path: String, px: Int): Bitmap? {
        val pm = context.packageManager
        val info = pm.getPackageArchiveInfo(path, 0) ?: return null
        val appInfo = info.applicationInfo ?: return null
        appInfo.sourceDir = path
        appInfo.publicSourceDir = path
        val drawable = appInfo.loadIcon(pm) ?: return null
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        drawable.setBounds(0, 0, px, px)
        drawable.draw(canvas)
        return bmp
    }
}
