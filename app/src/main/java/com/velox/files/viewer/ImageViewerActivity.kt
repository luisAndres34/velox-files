package com.velox.files.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ColorSpace
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.velox.files.nativecore.VeloxNative
import com.velox.files.ui.FloatingDock
import com.velox.files.ui.FloatingIcon
import com.velox.files.ui.FloatingMenuKit
import com.velox.files.ui.FloatingTopBar
import com.velox.files.ui.setFloatingVisible
import com.velox.files.util.Formatters
import com.velox.files.util.OpenedSource
import com.velox.files.util.TrashManager
import com.velox.files.util.UriOpener
import com.velox.files.util.VeloxPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Ultra-Fast Image Viewer with Zero-Copy "Abrir con" (`content://` FD) and Dynamic Native-Resolution Zoom:
 *
 * 1. Opens an instant fast base layer (`maxDim = 2048`) via Zero-Copy GPU `AHardwareBuffer`
 *    (`AImageDecoder` / Rust SIMD `zune-jpeg` / `image-png`) in < 5 ms.
 * 2. When zooming in on high-resolution photos (e.g. 50 MP) or tall blueprints/comics, dynamically
 *    decodes ONLY the visible screen crop from the original image via `BitmapRegionDecoder`
 *    (partial MCU DCT decode — zero full-image OOM, 100% native sharpness!).
 */
class ImageViewerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "extra_path"
        private const val BASE_MAX_DIM = 2048
    }

    private lateinit var zoomView: ZoomImageView
    private lateinit var floatingTopBar: FloatingTopBar
    private lateinit var floatingDock: FloatingDock
    private var chromeVisible: Boolean = true

    private var source: OpenedSource? = null
    private var baseBitmap: Bitmap? = null
    private var regionDecoder: BitmapRegionDecoder? = null
    private var origWidth: Int = 0
    private var origHeight: Int = 0
    private var lastMicros: Long = 0L
    private var detailJob: Job? = null
    private var lastDetailRect: Rect? = null
    private var lastDetailSample: Int = -1
    private var animatedView: android.widget.ImageView? = null
    private var galleryPaths: List<String> = emptyList()
    private var galleryIndex: Int = -1
    @Volatile private var prefetchedPath: String? = null
    @Volatile private var prefetchedOutcome: DecodeOutcome? = null
    private var prefetchJob: Job? = null

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)
        FloatingMenuKit.installViewerBackHandler(this)
        source = UriOpener.openFromIntent(this, intent, EXTRA_PATH)
        if (source == null) {
            Toast.makeText(this, "No se pudo abrir la imagen", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF06080C.toInt())
        }

        zoomView = ZoomImageView(this).apply {
            setMaxZoomMultiplier(20f)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onViewportSettled = { req -> onImageViewportSettled(req) }
            onSingleTap = { toggleChrome() }
            onHorizontalSwipe = { delta -> stepGallery(delta) }
        }
        root.addView(zoomView)

        val animSwipeDetector = android.view.GestureDetector(
            this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: android.view.MotionEvent): Boolean = true
                override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean {
                    toggleChrome()
                    return true
                }
                override fun onFling(
                    e1: android.view.MotionEvent?,
                    e2: android.view.MotionEvent,
                    velocityX: Float,
                    velocityY: Float
                ): Boolean {
                    if (e1 != null && galleryPaths.size > 1) {
                        val dx = e2.x - e1.x
                        val dy = e2.y - e1.y
                        if (kotlin.math.abs(dx) > 48f * dp &&
                            kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.25f &&
                            kotlin.math.abs(velocityX) > 350f * dp
                        ) {
                            stepGallery(if (dx < 0f) +1 else -1)
                            return true
                        }
                    }
                    return false
                }
            }
        )
        animatedView = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnTouchListener { _, ev -> animSwipeDetector.onTouchEvent(ev) }
        }
        root.addView(animatedView)

        floatingTopBar = FloatingTopBar(
            this,
            title = source?.displayName ?: "Imagen",
            subtitle = "Cargando…",
            onBack = { FloatingMenuKit.finishViewer(this) }
        ).apply {
            addTrailingIcon(FloatingIcon.EDIT) { showImageEditorDialog() }
        }
        val topLp = FloatingMenuKit.topFloatingBarLayoutParams(this)
        root.addView(floatingTopBar, topLp)

        floatingDock = FloatingDock(this).apply {
            addAction(FloatingIcon.PREV, "Anterior") { stepGallery(-1) }
            addAction(FloatingIcon.ROTATE, "Rotar") { zoomView.rotate90Clockwise() }
            addAction(FloatingIcon.ZOOM_FIT, "Ajustar") { zoomView.fitToScreen() }
            addAction(FloatingIcon.INFO, "Info") { showImageInfoDialog() }
            addAction(FloatingIcon.SHARE, "Compartir") {
                source?.let { UriOpener.share(this@ImageViewerActivity, it, "image/*") }
            }
            addAction(FloatingIcon.NEXT, "Siguiente") { stepGallery(+1) }
        }
        val dockLp = FloatingMenuKit.bottomFloatingDockLayoutParams(this, bottomMarginDp = 16)
        root.addView(floatingDock, dockLp)

        setContentView(root)

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, _ ->
            (floatingTopBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            floatingTopBar.requestLayout()
            (floatingDock.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + 14.dpPx()
            floatingDock.requestLayout()
        }

        loadGallerySiblingsAsync()
        decodeBaseAndInitRegionDecoder()
    }

    private fun loadGallerySiblingsAsync() {
        val curPath = source?.path ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            val siblings = VeloxNative.listSiblingImages(curPath)?.toList() ?: emptyList()
            val idx = siblings.indexOf(curPath)
            withContext(Dispatchers.Main) {
                galleryPaths = siblings
                galleryIndex = idx
                zoomView.canSwipeGallery = siblings.size > 1
                if (siblings.size > 1 && idx >= 0) {
                    floatingTopBar.setSubtitle("${idx + 1} / ${siblings.size} • ${origWidth}×${origHeight}")
                    scheduleNextPrefetch()
                }
            }
        }
    }

    private fun scheduleNextPrefetch() {
        if (galleryPaths.size <= 1 || galleryIndex < 0) return
        val nextIdx = (galleryIndex + 1) % galleryPaths.size
        val nextPath = galleryPaths[nextIdx]
        if (prefetchedPath == nextPath && prefetchedOutcome != null) return
        prefetchJob?.cancel()
        prefetchJob = lifecycleScope.launch(Dispatchers.IO) {
            val dummySrc = OpenedSource(
                displayName = File(nextPath).name,
                path = nextPath,
                uri = null,
                pfd = null,
                stagedToken = 0L
            )
            val outcome = decodeFastBaseLayer(dummySrc, System.nanoTime())
            if (outcome != null) {
                prefetchedPath = nextPath
                prefetchedOutcome = outcome
            }
        }
    }

    private fun isAnimatedWebp(path: String): Boolean {
        return try {
            val buf = ByteArray(24)
            val n = File(path).inputStream().use { it.read(buf) }
            n >= 21 &&
                buf[0] == 'R'.code.toByte() && buf[1] == 'I'.code.toByte() &&
                buf[2] == 'F'.code.toByte() && buf[3] == 'F'.code.toByte() &&
                buf[8] == 'W'.code.toByte() && buf[9] == 'E'.code.toByte() &&
                buf[10] == 'B'.code.toByte() && buf[11] == 'P'.code.toByte() &&
                buf[12] == 'V'.code.toByte() && buf[13] == 'P'.code.toByte() &&
                buf[14] == '8'.code.toByte() && buf[15] == 'X'.code.toByte() &&
                (buf[20].toInt() and 0x02) != 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun stepGallery(delta: Int) {
        if (galleryPaths.size <= 1 || galleryIndex < 0) return
        val nextIdx = (galleryIndex + delta + galleryPaths.size) % galleryPaths.size
        if (nextIdx == galleryIndex) return
        galleryIndex = nextIdx
        val nextPath = galleryPaths[nextIdx]
        detailJob?.cancel()
        regionDecoder?.recycle()
        regionDecoder = null
        lastDetailRect = null
        lastDetailSample = -1
        source?.close()
        source = OpenedSource(
            displayName = File(nextPath).name,
            path = nextPath,
            uri = null,
            pfd = null,
            stagedToken = 0L
        )
        floatingTopBar.setTitle(File(nextPath).name)
        floatingTopBar.setSubtitle("${galleryIndex + 1} / ${galleryPaths.size}")
        decodeBaseAndInitRegionDecoder()
    }

    private fun showImageEditorDialog() {
        val path = source?.path
        if (path == null || !File(path).isFile) {
            Toast.makeText(this, "La edición solo está disponible para archivos locales", Toast.LENGTH_SHORT).show()
            return
        }
        val rot = zoomView.currentRotationDegrees()
        val items = mutableListOf<FloatingMenuKit.FloatingActionItem>()
        val handlers = mutableListOf<() -> Unit>()

        if (rot != 0) {
            items.add(FloatingMenuKit.FloatingActionItem("Guardar rotación actual (${rot}°)", FloatingIcon.ROTATE))
            handlers.add { applyImageTransform(path, rotateDeg = rot, overwrite = true, suffix = "_rot") }
        }
        items.add(FloatingMenuKit.FloatingActionItem("Rotar 90° y guardar copia", FloatingIcon.ROTATE))
        handlers.add { applyImageTransform(path, rotateDeg = 90, overwrite = false, suffix = "_rot90") }

        items.add(FloatingMenuKit.FloatingActionItem("Recortar (1:1, 16:9, 4:3, 3:4)", FloatingIcon.ZOOM_FIT))
        handlers.add {
            FloatingMenuKit.showFloatingChoices(
                context = this,
                title = "Recortar imagen (centrado)",
                items = listOf("Cuadrado 1:1", "Panorámico 16:9", "Clásico 4:3", "Retrato 3:4")
            ) { which ->
                val ratio = when (which) {
                    0 -> 1f
                    1 -> 16f / 9f
                    2 -> 4f / 3f
                    else -> 3f / 4f
                }
                val tag = when (which) { 0 -> "_1x1"; 1 -> "_16x9"; 2 -> "_4x3"; else -> "_3x4" }
                applyImageTransform(path, cropRatio = ratio, suffix = tag)
            }
        }

        items.add(FloatingMenuKit.FloatingActionItem("Redimensionar (75%, 50%, 1080px)", FloatingIcon.EDIT))
        handlers.add {
            FloatingMenuKit.showFloatingChoices(
                context = this,
                title = "Redimensionar imagen",
                items = listOf("75% del tamaño original", "50% del tamaño original", "Ancho máximo 1080 px", "Ancho máximo 720 px")
            ) { which ->
                when (which) {
                    0 -> applyImageTransform(path, scaleFactor = 0.75f, suffix = "_75pct")
                    1 -> applyImageTransform(path, scaleFactor = 0.50f, suffix = "_50pct")
                    2 -> applyImageTransform(path, maxWidthPx = 1080, suffix = "_1080p")
                    else -> applyImageTransform(path, maxWidthPx = 720, suffix = "_720p")
                }
            }
        }

        items.add(FloatingMenuKit.FloatingActionItem("Convertir formato (JPG / PNG / WebP)", FloatingIcon.SHARE))
        handlers.add {
            FloatingMenuKit.showFloatingChoices(
                context = this,
                title = "Convertir formato",
                items = listOf("JPEG (alta calidad 92%)", "PNG (sin pérdida)", "WebP (compacto 85%)")
            ) { which ->
                val fmt = when (which) {
                    0 -> Bitmap.CompressFormat.JPEG
                    1 -> Bitmap.CompressFormat.PNG
                    else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Bitmap.CompressFormat.WEBP_LOSSY
                    } else {
                        @Suppress("DEPRECATION")
                        Bitmap.CompressFormat.WEBP
                    }
                }
                val ext = when (which) { 0 -> "jpg"; 1 -> "png"; else -> "webp" }
                val q = when (which) { 0 -> 92; 1 -> 100; else -> 85 }
                applyImageTransform(path, outFormat = fmt, outExt = ext, outQuality = q, suffix = "_conv")
            }
        }

        FloatingMenuKit.showFloatingActionMenu(this, "Editar imagen", items) { which -> handlers[which]() }
    }

    private fun applyImageTransform(
        srcPath: String,
        rotateDeg: Int = 0,
        cropRatio: Float? = null,
        scaleFactor: Float? = null,
        maxWidthPx: Int? = null,
        outFormat: Bitmap.CompressFormat? = null,
        outExt: String? = null,
        outQuality: Int = 92,
        overwrite: Boolean = false,
        suffix: String = "_edit"
    ) {
        Toast.makeText(this, "Procesando imagen…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val savedFile = withContext(Dispatchers.IO) {
                runCatching {
                    val srcFile = File(srcPath)
                    val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
                    var bmp = BitmapFactory.decodeFile(srcPath, opts) ?: return@runCatching null

                    if (rotateDeg != 0) {
                        val m = android.graphics.Matrix().apply { postRotate(rotateDeg.toFloat()) }
                        val rotBmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                        if (rotBmp != bmp) bmp.recycle()
                        bmp = rotBmp
                    }
                    if (cropRatio != null && cropRatio > 0f) {
                        val w = bmp.width
                        val h = bmp.height
                        val curRatio = w.toFloat() / h.toFloat()
                        val (cw, ch) = if (curRatio > cropRatio) {
                            ((h * cropRatio).toInt().coerceIn(1, w)) to h
                        } else {
                            w to ((w / cropRatio).toInt().coerceIn(1, h))
                        }
                        val x = ((w - cw) / 2).coerceAtLeast(0)
                        val y = ((h - ch) / 2).coerceAtLeast(0)
                        val cropped = Bitmap.createBitmap(bmp, x, y, cw, ch)
                        if (cropped != bmp) bmp.recycle()
                        bmp = cropped
                    }
                    if (scaleFactor != null && scaleFactor in 0.05f..0.99f) {
                        val nw = (bmp.width * scaleFactor).toInt().coerceAtLeast(1)
                        val nh = (bmp.height * scaleFactor).toInt().coerceAtLeast(1)
                        val scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true)
                        if (scaled != bmp) bmp.recycle()
                        bmp = scaled
                    } else if (maxWidthPx != null && bmp.width > maxWidthPx) {
                        val nw = maxWidthPx
                        val nh = (bmp.height.toLong() * nw / bmp.width).toInt().coerceAtLeast(1)
                        val scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true)
                        if (scaled != bmp) bmp.recycle()
                        bmp = scaled
                    }

                    val srcExt = srcFile.extension.lowercase()
                    val finalExt = outExt ?: srcExt.ifEmpty { "jpg" }
                    val fmt = outFormat ?: when (finalExt) {
                        "png" -> Bitmap.CompressFormat.PNG
                        "webp" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            Bitmap.CompressFormat.WEBP_LOSSY
                        } else {
                            @Suppress("DEPRECATION")
                            Bitmap.CompressFormat.WEBP
                        }
                        else -> Bitmap.CompressFormat.JPEG
                    }

                    val targetFile = if (overwrite) {
                        srcFile
                    } else {
                        val parent = srcFile.parentFile ?: cacheDir
                        val stem = srcFile.nameWithoutExtension
                        var cand = File(parent, "${stem}${suffix}.$finalExt")
                        var idx = 1
                        while (cand.exists()) {
                            cand = File(parent, "${stem}${suffix}_$idx.$finalExt")
                            idx++
                        }
                        cand
                    }
                    val tmpFile = File(targetFile.parentFile ?: cacheDir, ".${targetFile.name}.veloxtmp")
                    java.io.FileOutputStream(tmpFile).use { fos ->
                        bmp.compress(fmt, outQuality, fos)
                        fos.fd.sync()
                    }
                    bmp.recycle()
                    if (overwrite && targetFile.exists()) targetFile.delete()
                    if (!tmpFile.renameTo(targetFile)) {
                        tmpFile.copyTo(targetFile, overwrite = true)
                        tmpFile.delete()
                    }
                    VeloxNative.indexUpsertPath(targetFile.absolutePath)
                    targetFile
                }.getOrNull()
            }

            if (savedFile != null) {
                Toast.makeText(this@ImageViewerActivity, "Guardado: ${savedFile.name}", Toast.LENGTH_LONG).show()
                source?.close()
                source = OpenedSource(savedFile.name, savedFile.absolutePath, null, null, 0L)
                floatingTopBar.setTitle(savedFile.name)
                prefetchedPath = null
                prefetchedOutcome = null
                regionDecoder?.recycle()
                regionDecoder = null
                loadGallerySiblingsAsync()
                decodeBaseAndInitRegionDecoder()
            } else {
                Toast.makeText(this@ImageViewerActivity, "No se pudo guardar la imagen editada", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun toggleChrome() {
        chromeVisible = !chromeVisible
        floatingTopBar.setFloatingVisible(chromeVisible, animate = true, fromTop = true)
        floatingDock.setFloatingVisible(chromeVisible, animate = true, fromTop = false)
    }

    private fun showImageInfoDialog() {
        val src = source ?: return
        val sb = StringBuilder()
        sb.append("Nombre: ").append(src.displayName).append('\n')
        if (origWidth > 0 && origHeight > 0) {
            sb.append("Resolución: ").append(origWidth).append(" × ").append(origHeight).append(" px\n")
        }
        src.path?.let { p ->
            val len = File(p).length()
            if (len > 0L) sb.append("Tamaño: ").append(Formatters.formatBytes(len)).append('\n')
            try {
                val exif = android.media.ExifInterface(p)
                exif.getAttribute(android.media.ExifInterface.TAG_MODEL)?.let { sb.append("Cámara: ").append(it).append('\n') }
                exif.getAttribute(android.media.ExifInterface.TAG_DATETIME_ORIGINAL)?.let { sb.append("Fecha: ").append(it).append('\n') }
                exif.getAttribute(android.media.ExifInterface.TAG_F_NUMBER)?.let { sb.append("Apertura: f/").append(it).append('\n') }
                exif.getAttribute(android.media.ExifInterface.TAG_EXPOSURE_TIME)?.let { sb.append("Exposición: ").append(it).append(" s\n") }
                @Suppress("DEPRECATION")
                exif.getAttribute(android.media.ExifInterface.TAG_ISO_SPEED_RATINGS)?.let { sb.append("ISO: ").append(it).append('\n') }
            } catch (_: Throwable) {}
            sb.append("Ruta: ").append(p)
        }
        if (lastMicros > 0L && VeloxPrefs.showPerfMetrics(this)) {
            sb.append("\nDecodificación base: ").append(Formatters.formatMicros(lastMicros))
        }
        FloatingMenuKit.showFloatingInfo(
            context = this,
            title = "Detalles de imagen",
            message = sb.toString().trim(),
            extraActionLabel = if (src.path != null) {
                if (VeloxPrefs.useTrash(this)) "Papelera" else "Eliminar"
            } else null,
            onExtraAction = if (src.path != null) {
                {
                    val useTrash = VeloxPrefs.useTrash(this)
                    FloatingMenuKit.showFloatingConfirm(
                        context = this,
                        title = if (useTrash) "¿Mover a papelera?" else "¿Eliminar imagen?",
                        message = if (useTrash) {
                            "${src.displayName} se moverá a la papelera y podrás restaurarla luego."
                        } else {
                            "Se eliminará permanentemente ${src.displayName}."
                        },
                        positiveLabel = if (useTrash) "Papelera" else "Eliminar",
                        danger = !useTrash
                    ) {
                        val ok = if (useTrash) {
                            TrashManager.moveToTrash(listOf(src.path)) > 0
                        } else {
                            VeloxNative.deleteEntry(src.path).also {
                                if (it) VeloxNative.indexRemovePath(src.path)
                            }
                        }
                        if (ok) {
                            Toast.makeText(
                                this,
                                if (useTrash) "Imagen movida a la papelera" else "Imagen eliminada",
                                Toast.LENGTH_SHORT
                            ).show()
                            val remaining = galleryPaths.filter { it != src.path }
                            if (remaining.isNotEmpty()) {
                                galleryPaths = remaining
                                zoomView.canSwipeGallery = remaining.size > 1
                                val nextIdx = galleryIndex.coerceIn(0, remaining.lastIndex)
                                galleryIndex = -1
                                stepGalleryTo(nextIdx)
                            } else {
                                FloatingMenuKit.finishViewer(this)
                            }
                        }
                    }
                }
            } else null
        )
    }

    private fun stepGalleryTo(targetIdx: Int) {
        if (galleryPaths.isEmpty()) return
        val nextIdx = targetIdx.coerceIn(0, galleryPaths.lastIndex)
        galleryIndex = nextIdx
        val nextPath = galleryPaths[nextIdx]
        detailJob?.cancel()
        regionDecoder?.recycle()
        regionDecoder = null
        lastDetailRect = null
        lastDetailSample = -1
        source?.close()
        source = OpenedSource(
            displayName = File(nextPath).name,
            path = nextPath,
            uri = null,
            pfd = null,
            stagedToken = 0L
        )
        floatingTopBar.setTitle(File(nextPath).name)
        floatingTopBar.setSubtitle("${galleryIndex + 1} / ${galleryPaths.size}")
        decodeBaseAndInitRegionDecoder()
    }

    private fun decodeBaseAndInitRegionDecoder() {
        val src = source ?: return

        // Native Animated GIF / Animated WebP (VP8X ANIM bit) on Android 9+ (API 28+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val animPath = src.path
            val lower = src.displayName.lowercase()
            if (animPath != null && (lower.endsWith(".gif") || (lower.endsWith(".webp") && isAnimatedWebp(animPath)))) {
                lifecycleScope.launch {
                    val drawable = withContext(Dispatchers.IO) {
                        try {
                            android.graphics.ImageDecoder.decodeDrawable(
                                android.graphics.ImageDecoder.createSource(File(animPath))
                            )
                        } catch (_: Throwable) { null }
                    }
                    if (drawable is android.graphics.drawable.AnimatedImageDrawable) {
                        zoomView.visibility = View.GONE
                        animatedView?.visibility = View.VISIBLE
                        animatedView?.setImageDrawable(drawable)
                        drawable.start()
                        origWidth = drawable.intrinsicWidth.coerceAtLeast(1)
                        origHeight = drawable.intrinsicHeight.coerceAtLeast(1)
                        val idxPrefix = if (galleryPaths.size > 1 && galleryIndex >= 0) "${galleryIndex + 1} / ${galleryPaths.size} • " else ""
                        floatingTopBar.setSubtitle("${idxPrefix}${origWidth}×${origHeight} (Animada)")
                        scheduleNextPrefetch()
                        return@launch
                    }
                    zoomView.visibility = View.VISIBLE
                    animatedView?.visibility = View.GONE
                    decodeStaticBitmap(src)
                }
                return
            }
        }
        zoomView.visibility = View.VISIBLE
        animatedView?.visibility = View.GONE
        decodeStaticBitmap(src)
    }

    private fun decodeStaticBitmap(src: OpenedSource) {
        lifecycleScope.launch {
            val t0 = System.nanoTime()
            val decoded = withContext(Dispatchers.IO) {
                val cached = if (src.path != null && prefetchedPath == src.path) {
                    prefetchedOutcome?.also {
                        prefetchedPath = null
                        prefetchedOutcome = null
                    }
                } else null
                val baseOutcome = cached ?: decodeFastBaseLayer(src, t0) ?: return@withContext null

                // Initialize BitmapRegionDecoder ONLY if original resolution exceeds our fast base layer
                if (baseOutcome.origW > baseOutcome.bitmap.width || baseOutcome.origH > baseOutcome.bitmap.height) {
                    regionDecoder = createRegionDecoder(src)
                }
                baseOutcome
            }

            if (decoded == null) {
                Toast.makeText(this@ImageViewerActivity, "Formato de imagen no soportado", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }

            baseBitmap = decoded.bitmap
            origWidth = decoded.origW
            origHeight = decoded.origH
            lastMicros = decoded.micros
            zoomView.setBitmap(decoded.bitmap)

            val idxPrefix = if (galleryPaths.size > 1 && galleryIndex >= 0) "${galleryIndex + 1} / ${galleryPaths.size} • " else ""
            floatingTopBar.setSubtitle(
                if (VeloxPrefs.showPerfMetrics(this@ImageViewerActivity)) {
                    "${idxPrefix}${decoded.origW} × ${decoded.origH} • ${Formatters.formatMicros(decoded.micros)}"
                } else {
                    "${idxPrefix}${decoded.origW} × ${decoded.origH}"
                }
            )
            scheduleNextPrefetch()
        }
    }

    private fun decodeFastBaseLayer(src: OpenedSource, t0: Long): DecodeOutcome? {
        // 1. Try Zero-Copy GPU AHardwareBuffer path first (API 29+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val meta = IntArray(4)
            val hb = when {
                src.path != null -> VeloxNative.decodeImageHardwareBuffer(src.path, BASE_MAX_DIM, meta)
                src.rawFd >= 0 -> VeloxNative.decodeImageFdHardwareBuffer(src.rawFd, BASE_MAX_DIM, meta)
                else -> null
            }
            if (hb != null) {
                val bmp = Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB))
                hb.close()
                if (bmp != null) {
                    return DecodeOutcome(
                        bitmap = bmp,
                        origW = meta[2].coerceAtLeast(bmp.width),
                        origH = meta[3].coerceAtLeast(bmp.height),
                        micros = (System.nanoTime() - t0) / 1000L
                    )
                }
            }
        }

        // 2. Pure-Rust SIMD fallback (`zune-jpeg` / `image-png` / `image-rs`) & staged handoff token
        val raw = when {
            src.stagedToken > 0L -> VeloxNative.decodeImageStagedRgba(src.stagedToken, BASE_MAX_DIM)
            src.path != null -> VeloxNative.decodeImageRgba(src.path, BASE_MAX_DIM, false, 0L)
            src.rawFd >= 0 -> VeloxNative.decodeImageFdRgba(src.rawFd, BASE_MAX_DIM)
            else -> null
        } ?: return null

        if (raw.size <= 24) return null
        val hdr = ByteBuffer.wrap(raw, 0, 24).order(ByteOrder.LITTLE_ENDIAN)
        val w = hdr.getInt(0)
        val h = hdr.getInt(4)
        val ow = hdr.getInt(8)
        val oh = hdr.getInt(12)
        val rustUs = hdr.getInt(16).toLong()
        if (w <= 0 || h <= 0 || raw.size < 24 + w * h * 4) return null

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(raw, 24, w * h * 4))
        return DecodeOutcome(
            bitmap = bmp,
            origW = ow.coerceAtLeast(w),
            origH = oh.coerceAtLeast(h),
            micros = rustUs
        )
    }

    @Suppress("DEPRECATION")
    private fun createRegionDecoder(src: OpenedSource): BitmapRegionDecoder? {
        return runCatching {
            val stagedPath = if (src.path == null && src.pfd == null && src.stagedToken > 0L) {
                VeloxNative.getStagedBackingPath(src.stagedToken)
            } else null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                when {
                    src.path != null -> BitmapRegionDecoder.newInstance(src.path)
                    src.pfd != null -> BitmapRegionDecoder.newInstance(src.pfd.dup())
                    stagedPath != null -> BitmapRegionDecoder.newInstance(stagedPath)
                    else -> null
                }
            } else {
                when {
                    src.path != null -> BitmapRegionDecoder.newInstance(src.path, false)
                    src.pfd != null -> BitmapRegionDecoder.newInstance(src.pfd.fileDescriptor, false)
                    stagedPath != null -> BitmapRegionDecoder.newInstance(stagedPath, false)
                    else -> null
                }
            }
        }.getOrNull()
    }

    /**
     * Dynamically decodes ONLY the visible high-resolution crop when user zooms past the base layer.
     */
    private fun onImageViewportSettled(req: ZoomImageView.ViewportRequest) {
        val base = baseBitmap ?: return
        val decoder = regionDecoder ?: return
        if (base.isRecycled || decoder.isRecycled) return

        // Base bitmap is already sharp enough for current zoom level
        if (req.screenPixelsPerBasePixel <= 1.12f) {
            detailJob?.cancel()
            lastDetailRect = null
            lastDetailSample = -1
            zoomView.clearDetailOverlay()
            return
        }

        val scaleX = decoder.width.toFloat() / base.width.toFloat()
        val scaleY = decoder.height.toFloat() / base.height.toFloat()

        val visLeft = (req.baseVisibleRect.left * scaleX).toInt().coerceIn(0, decoder.width - 1)
        val visTop = (req.baseVisibleRect.top * scaleY).toInt().coerceIn(0, decoder.height - 1)
        val visRight = kotlin.math.ceil(req.baseVisibleRect.right * scaleX).toInt().coerceIn(visLeft + 1, decoder.width)
        val visBottom = kotlin.math.ceil(req.baseVisibleRect.bottom * scaleY).toInt().coerceIn(visTop + 1, decoder.height)

        // Pick largest power-of-two sample size that still delivers >= 1:1 display pixel sharpness
        var sample = 1
        val targetPixels = maxOf(req.screenRegionWidth, req.screenRegionHeight).coerceAtLeast(256)
        val cropMax = maxOf(visRight - visLeft, visBottom - visTop)
        while ((cropMax / (sample * 2)) >= targetPixels) {
            sample *= 2
        }

        // Skip re-decode if the visible rect is still inside our overscanned detail crop at same sample!
        val prev = lastDetailRect
        if (prev != null && lastDetailSample == sample &&
            visLeft >= prev.left && visTop >= prev.top &&
            visRight <= prev.right && visBottom <= prev.bottom
        ) {
            return
        }

        // Add ~18% overscan margin around the visible crop so micro-pans don't re-decode
        val padX = ((visRight - visLeft) * 0.18f).toInt()
        val padY = ((visBottom - visTop) * 0.18f).toInt()
        val origLeft = (visLeft - padX).coerceIn(0, decoder.width - 1)
        val origTop = (visTop - padY).coerceIn(0, decoder.height - 1)
        val origRight = (visRight + padX).coerceIn(origLeft + 1, decoder.width)
        val origBottom = (visBottom + padY).coerceIn(origTop + 1, decoder.height)

        val srcRect = Rect(origLeft, origTop, origRight, origBottom)
        val alignedBaseRect = RectF(
            origLeft / scaleX,
            origTop / scaleY,
            origRight / scaleX,
            origBottom / scaleY
        )

        detailJob?.cancel()
        detailJob = lifecycleScope.launch {
            val cropBmp = withContext(Dispatchers.IO) {
                runCatching {
                    synchronized(decoder) {
                        if (decoder.isRecycled) return@runCatching null
                        val opts = BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        decoder.decodeRegion(srcRect, opts)
                    }
                }.getOrNull()
            } ?: return@launch

            lastDetailRect = srcRect
            lastDetailSample = sample
            zoomView.setDetailOverlay(cropBmp, alignedBaseRect)
        }
    }

    override fun onDestroy() {
        detailJob?.cancel()
        prefetchJob?.cancel()
        prefetchedOutcome = null
        prefetchedPath = null
        zoomView.clearDetailOverlay()
        baseBitmap = null
        runCatching { regionDecoder?.recycle() }
        regionDecoder = null
        source?.close(releaseStaged = !isChangingConfigurations)
        super.onDestroy()
    }

    private data class DecodeOutcome(
        val bitmap: Bitmap,
        val origW: Int,
        val origH: Int,
        val micros: Long
    )
}
