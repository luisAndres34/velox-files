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
import com.velox.files.ui.FloatingPalette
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
    private var decodeJob: Job? = null
    private var imageGen: Long = 0L
    private var regionExifOrientation: Int = android.media.ExifInterface.ORIENTATION_NORMAL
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

    private lateinit var rootContainer: FrameLayout
    private var cropOverlayContainer: FrameLayout? = null
    private var isCropping: Boolean = false
    private var lastBottomInset: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (isCropping) {
                        closeInteractiveCrop()
                    } else {
                        FloatingMenuKit.finishViewer(this@ImageViewerActivity)
                    }
                }
            }
        )
        source = UriOpener.openFromIntent(this, intent, EXTRA_PATH)
        if (source == null) {
            Toast.makeText(this, "No se pudo abrir la imagen", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF06080C.toInt())
        }
        rootContainer = root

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
            addTrailingIcon(FloatingIcon.PRINT) { printCurrentImage() }
        }
        val topLp = FloatingMenuKit.topFloatingBarLayoutParams(this)
        root.addView(floatingTopBar, topLp)

        floatingDock = FloatingDock(this).apply {
            addAction(FloatingIcon.ROTATE, "Rotar") { zoomView.rotate90Clockwise() }
            addAction(FloatingIcon.EDIT, "Editar") { showImageEditorDialog() }
            addAction(FloatingIcon.ZOOM_FIT, "Ajustar") { zoomView.fitToScreen() }
            addAction(FloatingIcon.SHARE, "Compartir") {
                source?.let { UriOpener.share(this@ImageViewerActivity, it, "image/*") }
            }
            addAction(FloatingIcon.INFO, "Info") { showImageInfoDialog() }
        }
        val dockLp = FloatingMenuKit.bottomFloatingDockLayoutParams(this, bottomMarginDp = 16)
        root.addView(floatingDock, dockLp)

        setContentView(root)

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, _ ->
            lastBottomInset = bottom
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
        decodeJob?.cancel()
        stopAnimatedDrawable()
        releaseRegionDecoderSafely()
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

        items.add(FloatingMenuKit.FloatingActionItem("Recortar (marco interactivo)", FloatingIcon.CROP))
        handlers.add { startInteractiveCrop(path) }

        items.add(FloatingMenuKit.FloatingActionItem("Recortar centrado (1:1, 16:9, 4:3, 3:4)", FloatingIcon.ZOOM_FIT))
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

        items.add(FloatingMenuKit.FloatingActionItem("Imprimir imagen", FloatingIcon.PRINT))
        handlers.add { printCurrentImage() }

        FloatingMenuKit.showFloatingActionMenu(this, "Editar imagen", items) { which -> handlers[which]() }
    }

    private fun startInteractiveCrop(srcPath: String) {
        val bmp = baseBitmap ?: return
        if (isCropping) return
        isCropping = true
        zoomView.fitToScreen()
        floatingTopBar.setFloatingVisible(false, animate = true, fromTop = true)
        floatingDock.setFloatingVisible(false, animate = true, fromTop = false)

        val container = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }
        val rot = zoomView.currentRotationDegrees()
        val dispImgW = if (rot % 180 != 0) bmp.height.toFloat() else bmp.width.toFloat()
        val dispImgH = if (rot % 180 != 0) bmp.width.toFloat() else bmp.height.toFloat()
        val cropView = InteractiveCropOverlayView(this, dispImgW, dispImgH)
        container.addView(
            cropView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val controlsCol = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
            background = FloatingMenuKit.createCapsuleBackground(
                this@ImageViewerActivity,
                FloatingPalette.DOCK_ELEVATED,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 22f,
                strokeDp = 1f
            )
            elevation = 12f * dp
        }

        val ratioRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
        }
        val ratios = listOf("Libre" to 0f, "1:1" to 1f, "16:9" to (16f / 9f), "4:3" to (4f / 3f), "3:4" to (3f / 4f))
        val ratioBtns = ArrayList<android.widget.TextView>()
        var selRatioIdx = 0
        fun refreshRatios() {
            ratioBtns.forEachIndexed { idx, tv ->
                val sel = idx == selRatioIdx
                tv.setTextColor(if (sel) FloatingPalette.ON_ACCENT else FloatingPalette.TEXT_PRIMARY)
                tv.background = FloatingMenuKit.createCapsuleBackground(
                    this@ImageViewerActivity,
                    if (sel) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
                    android.graphics.Color.TRANSPARENT,
                    radiusDp = 12f,
                    strokeDp = 0f
                )
            }
        }
        ratios.forEachIndexed { idx, (label, ratio) ->
            val tv = android.widget.TextView(this).apply {
                text = label
                textSize = 11.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(10.dpPx(), 5.dpPx(), 10.dpPx(), 5.dpPx())
                setOnClickListener {
                    selRatioIdx = idx
                    cropView.setAspectRatio(ratio)
                    refreshRatios()
                }
            }
            ratioBtns.add(tv)
            ratioRow.addView(
                tv,
                android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = 3.dpPx()
                    marginEnd = 3.dpPx()
                }
            )
        }
        refreshRatios()
        controlsCol.addView(ratioRow)

        val actionRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            setPadding(0, 10.dpPx(), 0, 0)
        }
        val cancelBtn = android.widget.TextView(this).apply {
            text = "Cancelar"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(16.dpPx(), 8.dpPx(), 16.dpPx(), 8.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@ImageViewerActivity, FloatingPalette.CHIP_BG, android.graphics.Color.TRANSPARENT, 14f, 0f
            )
            setOnClickListener { closeInteractiveCrop() }
        }
        val applyBtn = android.widget.TextView(this).apply {
            text = "Aplicar recorte"
            setTextColor(FloatingPalette.ON_ACCENT)
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(18.dpPx(), 8.dpPx(), 18.dpPx(), 8.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@ImageViewerActivity, FloatingPalette.ACCENT, android.graphics.Color.TRANSPARENT, 14f, 0f
            )
            setOnClickListener {
                val normRect = cropView.getNormalizedCropRect()
                closeInteractiveCrop()
                applyImageTransform(
                    srcPath = srcPath,
                    rotateDeg = zoomView.currentRotationDegrees(),
                    customCropNorm = normRect,
                    suffix = "_crop"
                )
            }
        }
        actionRow.addView(cancelBtn, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = 10.dpPx()
        })
        actionRow.addView(applyBtn)
        controlsCol.addView(actionRow)

        container.addView(
            controlsCol,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = lastBottomInset + 28.dpPx() }
        )

        cropOverlayContainer = container
        rootContainer.addView(
            container,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    private fun closeInteractiveCrop() {
        cropOverlayContainer?.let { rootContainer.removeView(it) }
        cropOverlayContainer = null
        isCropping = false
        chromeVisible = true
        floatingTopBar.setFloatingVisible(true, animate = true, fromTop = true)
        floatingDock.setFloatingVisible(true, animate = true, fromTop = false)
    }

    private fun printCurrentImage() {
        val bmp = baseBitmap ?: return
        val jobName = source?.displayName ?: "Velox_Imagen"
        val pm = getSystemService(android.content.Context.PRINT_SERVICE) as? android.print.PrintManager
        if (pm == null) {
            Toast.makeText(this, "Servicio de impresión no disponible", Toast.LENGTH_SHORT).show()
            return
        }
        val adapter = object : android.print.PrintDocumentAdapter() {
            private var attrs: android.print.PrintAttributes? = null

            override fun onLayout(
                oldAttributes: android.print.PrintAttributes?,
                newAttributes: android.print.PrintAttributes,
                cancellationSignal: android.os.CancellationSignal?,
                callback: LayoutResultCallback,
                extras: Bundle?
            ) {
                if (cancellationSignal?.isCanceled == true) {
                    callback.onLayoutCancelled()
                    return
                }
                attrs = newAttributes
                val info = android.print.PrintDocumentInfo.Builder(jobName)
                    .setContentType(android.print.PrintDocumentInfo.CONTENT_TYPE_PHOTO)
                    .setPageCount(1)
                    .build()
                callback.onLayoutFinished(info, true)
            }

            override fun onWrite(
                pages: Array<out android.print.PageRange>,
                destination: android.os.ParcelFileDescriptor,
                cancellationSignal: android.os.CancellationSignal?,
                callback: WriteResultCallback
            ) {
                val a = attrs ?: return callback.onWriteFailed("Atributos no inicializados")
                val pdfDoc = android.print.pdf.PrintedPdfDocument(this@ImageViewerActivity, a)
                var swCopy: Bitmap? = null
                try {
                    val drawBmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bmp.config == Bitmap.Config.HARDWARE) {
                        bmp.copy(Bitmap.Config.ARGB_8888, false)?.also { swCopy = it }
                            ?: throw IllegalStateException("No se pudo copiar la imagen para imprimir")
                    } else bmp
                    val page = pdfDoc.startPage(0)
                    val canvas = page.canvas
                    val content = page.info.contentRect
                    val scale = minOf(
                        content.width().toFloat() / drawBmp.width.coerceAtLeast(1),
                        content.height().toFloat() / drawBmp.height.coerceAtLeast(1)
                    )
                    val drawW = drawBmp.width * scale
                    val drawH = drawBmp.height * scale
                    val left = content.left + (content.width() - drawW) * 0.5f
                    val top = content.top + (content.height() - drawH) * 0.5f
                    val dst = android.graphics.RectF(left, top, left + drawW, top + drawH)
                    canvas.drawBitmap(drawBmp, null, dst, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                    pdfDoc.finishPage(page)
                    java.io.FileOutputStream(destination.fileDescriptor).use { fos ->
                        pdfDoc.writeTo(fos)
                    }
                    callback.onWriteFinished(arrayOf(android.print.PageRange.ALL_PAGES))
                } catch (e: Throwable) {
                    callback.onWriteFailed(e.message ?: "Error al imprimir")
                } finally {
                    swCopy?.recycle()
                    pdfDoc.close()
                }
            }
        }
        pm.print(jobName, adapter, android.print.PrintAttributes.Builder().build())
    }

    private fun applyImageTransform(
        srcPath: String,
        rotateDeg: Int = 0,
        cropRatio: Float? = null,
        customCropNorm: android.graphics.RectF? = null,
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

                    // Apply source EXIF orientation first so vertical camera photos never save rotated 90°!
                    val exifMat = android.graphics.Matrix()
                    var hasExifTransform = false
                    runCatching {
                        val exif = android.media.ExifInterface(srcPath)
                        when (exif.getAttributeInt(
                            android.media.ExifInterface.TAG_ORIENTATION,
                            android.media.ExifInterface.ORIENTATION_NORMAL
                        )) {
                            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> { exifMat.postRotate(90f); hasExifTransform = true }
                            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> { exifMat.postRotate(180f); hasExifTransform = true }
                            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> { exifMat.postRotate(270f); hasExifTransform = true }
                            android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> { exifMat.postScale(-1f, 1f); hasExifTransform = true }
                            android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> { exifMat.postScale(1f, -1f); hasExifTransform = true }
                            android.media.ExifInterface.ORIENTATION_TRANSPOSE -> { exifMat.postRotate(90f); exifMat.postScale(-1f, 1f); hasExifTransform = true }
                            android.media.ExifInterface.ORIENTATION_TRANSVERSE -> { exifMat.postRotate(270f); exifMat.postScale(-1f, 1f); hasExifTransform = true }
                        }
                    }
                    if (hasExifTransform) {
                        val fixed = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, exifMat, true)
                        if (fixed != bmp) bmp.recycle()
                        bmp = fixed
                    }

                    if (rotateDeg != 0) {
                        val m = android.graphics.Matrix().apply { postRotate(rotateDeg.toFloat()) }
                        val rotBmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                        if (rotBmp != bmp) bmp.recycle()
                        bmp = rotBmp
                    }
                    if (customCropNorm != null) {
                        val w = bmp.width
                        val h = bmp.height
                        val x = (customCropNorm.left * w).toInt().coerceIn(0, (w - 1).coerceAtLeast(0))
                        val y = (customCropNorm.top * h).toInt().coerceIn(0, (h - 1).coerceAtLeast(0))
                        val cw = ((customCropNorm.right - customCropNorm.left) * w).toInt().coerceIn(1, w - x)
                        val ch = ((customCropNorm.bottom - customCropNorm.top) * h).toInt().coerceIn(1, h - y)
                        val cropped = Bitmap.createBitmap(bmp, x, y, cw, ch)
                        if (cropped != bmp) bmp.recycle()
                        bmp = cropped
                    } else if (cropRatio != null && cropRatio > 0f) {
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
                    // Atomic POSIX rename (do NOT pre-delete targetFile so crash never loses original!)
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
                releaseRegionDecoderSafely()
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
        decodeJob?.cancel()
        stopAnimatedDrawable()
        releaseRegionDecoderSafely()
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

    private fun releaseRegionDecoderSafely() {
        val dec = regionDecoder ?: return
        regionDecoder = null
        Thread {
            runCatching {
                synchronized(dec) {
                    if (!dec.isRecycled) dec.recycle()
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun stopAnimatedDrawable() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            (animatedView?.drawable as? android.graphics.drawable.AnimatedImageDrawable)?.stop()
        }
        animatedView?.setImageDrawable(null)
    }

    private fun readExifOrientation(src: OpenedSource): Int {
        return runCatching {
            val exif = when {
                src.path != null -> android.media.ExifInterface(src.path)
                src.pfd != null -> android.media.ExifInterface(src.pfd.fileDescriptor)
                else -> null
            }
            exif?.getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL
            ) ?: android.media.ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)
    }

    private fun decodeStaticBitmap(src: OpenedSource) {
        decodeJob?.cancel()
        stopAnimatedDrawable()
        val myGen = ++imageGen
        decodeJob = lifecycleScope.launch {
            val t0 = System.nanoTime()
            var newDecoder: BitmapRegionDecoder? = null
            var newExif = android.media.ExifInterface.ORIENTATION_NORMAL
            val decoded = withContext(Dispatchers.IO) {
                val cached = if (src.path != null && prefetchedPath == src.path) {
                    prefetchedOutcome?.also {
                        prefetchedPath = null
                        prefetchedOutcome = null
                    }
                } else null
                val baseOutcome = cached ?: decodeFastBaseLayer(src, t0) ?: return@withContext null

                // Initialize BitmapRegionDecoder ONLY if original resolution exceeds our fast base layer
                // and EXIF orientation is supported (normal or 90/180/270 degree rotation).
                if (baseOutcome.origW > baseOutcome.bitmap.width || baseOutcome.origH > baseOutcome.bitmap.height) {
                    newExif = readExifOrientation(src)
                    if (newExif == android.media.ExifInterface.ORIENTATION_NORMAL ||
                        newExif == android.media.ExifInterface.ORIENTATION_UNDEFINED ||
                        newExif == android.media.ExifInterface.ORIENTATION_ROTATE_90 ||
                        newExif == android.media.ExifInterface.ORIENTATION_ROTATE_180 ||
                        newExif == android.media.ExifInterface.ORIENTATION_ROTATE_270
                    ) {
                        newDecoder = createRegionDecoder(src)
                    }
                }
                baseOutcome
            }

            if (myGen != imageGen) {
                newDecoder?.let { dec ->
                    Thread { runCatching { synchronized(dec) { if (!dec.isRecycled) dec.recycle() } } }.start()
                }
                return@launch
            }
            releaseRegionDecoderSafely()
            regionDecoder = newDecoder
            regionExifOrientation = newExif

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

        val exifRot = regionExifOrientation
        val swappedAxes = exifRot == android.media.ExifInterface.ORIENTATION_ROTATE_90 ||
            exifRot == android.media.ExifInterface.ORIENTATION_ROTATE_270
        val dispW = if (swappedAxes) decoder.height else decoder.width
        val dispH = if (swappedAxes) decoder.width else decoder.height
        val scaleX = dispW.toFloat() / base.width.toFloat()
        val scaleY = dispH.toFloat() / base.height.toFloat()

        val visLeft = (req.baseVisibleRect.left * scaleX).toInt().coerceIn(0, dispW - 1)
        val visTop = (req.baseVisibleRect.top * scaleY).toInt().coerceIn(0, dispH - 1)
        val visRight = kotlin.math.ceil(req.baseVisibleRect.right * scaleX).toInt().coerceIn(visLeft + 1, dispW)
        val visBottom = kotlin.math.ceil(req.baseVisibleRect.bottom * scaleY).toInt().coerceIn(visTop + 1, dispH)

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
        val origLeft = (visLeft - padX).coerceIn(0, dispW - 1)
        val origTop = (visTop - padY).coerceIn(0, dispH - 1)
        val origRight = (visRight + padX).coerceIn(origLeft + 1, dispW)
        val origBottom = (visBottom + padY).coerceIn(origTop + 1, dispH)

        val dispRect = Rect(origLeft, origTop, origRight, origBottom)
        val rawW = decoder.width
        val rawH = decoder.height
        val rawSrcRect = when (exifRot) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> Rect(
                origTop.coerceIn(0, rawW - 1),
                (rawH - origRight).coerceIn(0, rawH - 1),
                origBottom.coerceIn(1, rawW),
                (rawH - origLeft).coerceIn(1, rawH)
            )
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> Rect(
                (rawW - origRight).coerceIn(0, rawW - 1),
                (rawH - origBottom).coerceIn(0, rawH - 1),
                (rawW - origLeft).coerceIn(1, rawW),
                (rawH - origTop).coerceIn(1, rawH)
            )
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> Rect(
                (rawW - origBottom).coerceIn(0, rawW - 1),
                origLeft.coerceIn(0, rawH - 1),
                (rawW - origTop).coerceIn(1, rawW),
                origRight.coerceIn(1, rawH)
            )
            else -> dispRect
        }
        val alignedBaseRect = RectF(
            origLeft / scaleX,
            origTop / scaleY,
            origRight / scaleX,
            origBottom / scaleY
        )

        val rotDeg = when (exifRot) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        val myGen = imageGen
        detailJob?.cancel()
        detailJob = lifecycleScope.launch {
            val cropBmp = withContext(Dispatchers.IO) {
                runCatching {
                    val rawBmp = synchronized(decoder) {
                        if (decoder.isRecycled) return@runCatching null
                        val opts = BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        decoder.decodeRegion(rawSrcRect, opts)
                    } ?: return@runCatching null
                    if (rotDeg != 0f) {
                        val m = android.graphics.Matrix().apply { postRotate(rotDeg) }
                        val rotated = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, m, false)
                        if (rotated !== rawBmp) rawBmp.recycle()
                        rotated
                    } else rawBmp
                }.getOrNull()
            } ?: return@launch

            if (myGen != imageGen) {
                cropBmp.recycle()
                return@launch
            }
            lastDetailRect = dispRect
            lastDetailSample = sample
            zoomView.setDetailOverlay(cropBmp, alignedBaseRect)
        }
    }

    override fun onDestroy() {
        detailJob?.cancel()
        decodeJob?.cancel()
        prefetchJob?.cancel()
        stopAnimatedDrawable()
        prefetchedOutcome = null
        prefetchedPath = null
        zoomView.clearDetailOverlay()
        baseBitmap = null
        releaseRegionDecoderSafely()
        source?.close(releaseStaged = !isChangingConfigurations)
        super.onDestroy()
    }

    private data class DecodeOutcome(
        val bitmap: Bitmap,
        val origW: Int,
        val origH: Int,
        val micros: Long
    )

    /**
     * Interactive draggable visual crop overlay with 4 corner handles, center drag,
     * rule-of-thirds guides, and optional aspect ratio lock.
     */
    private class InteractiveCropOverlayView(
        context: android.content.Context,
        private val imgW: Float,
        private val imgH: Float
    ) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val scrimPaint = android.graphics.Paint().apply { color = 0x99000000.toInt() }
        private val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = FloatingPalette.ACCENT
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 2.2f * density
        }
        private val gridPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x66FFFFFF
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        private val handlePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 4f * density
            strokeCap = android.graphics.Paint.Cap.ROUND
        }

        private val imgBounds = android.graphics.RectF()
        private val cropRect = android.graphics.RectF()
        private var lockedAspect: Float = 0f
        private var initialized = false

        private var dragMode = 0 // 0=none, 1=TL, 2=TR, 3=BL, 4=BR, 5=move
        private var lastX = 0f
        private var lastY = 0f
        private val minSizePx = 48f * density
        private val handleHitPx = 30f * density

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return
            val safeW = w.toFloat()
            val safeH = h.toFloat()
            val scale = minOf(safeW / imgW.coerceAtLeast(1f), safeH / imgH.coerceAtLeast(1f))
            val dispW = imgW * scale
            val dispH = imgH * scale
            val left = (safeW - dispW) * 0.5f
            val top = (safeH - dispH) * 0.5f
            imgBounds.set(left, top, left + dispW, top + dispH)
            if (!initialized) {
                val insetX = dispW * 0.1f
                val insetY = dispH * 0.1f
                cropRect.set(imgBounds.left + insetX, imgBounds.top + insetY, imgBounds.right - insetX, imgBounds.bottom - insetY)
                initialized = true
            }
        }

        fun setAspectRatio(ratio: Float) {
            lockedAspect = ratio
            if (ratio <= 0f || imgBounds.width() <= 0f) {
                invalidate()
                return
            }
            val cx = cropRect.centerX()
            val cy = cropRect.centerY()
            var nw = cropRect.width()
            var nh = nw / ratio
            if (nh > imgBounds.height()) {
                nh = imgBounds.height()
                nw = nh * ratio
            }
            if (nw > imgBounds.width()) {
                nw = imgBounds.width()
                nh = nw / ratio
            }
            var l = cx - nw * 0.5f
            var t = cy - nh * 0.5f
            if (l < imgBounds.left) l = imgBounds.left
            if (t < imgBounds.top) t = imgBounds.top
            if (l + nw > imgBounds.right) l = imgBounds.right - nw
            if (t + nh > imgBounds.bottom) t = imgBounds.bottom - nh
            cropRect.set(l, t, l + nw, t + nh)
            invalidate()
        }

        fun getNormalizedCropRect(): android.graphics.RectF {
            val bw = imgBounds.width().coerceAtLeast(1f)
            val bh = imgBounds.height().coerceAtLeast(1f)
            return android.graphics.RectF(
                ((cropRect.left - imgBounds.left) / bw).coerceIn(0f, 1f),
                ((cropRect.top - imgBounds.top) / bh).coerceIn(0f, 1f),
                ((cropRect.right - imgBounds.left) / bw).coerceIn(0f, 1f),
                ((cropRect.bottom - imgBounds.top) / bh).coerceIn(0f, 1f)
            )
        }

        override fun onTouchEvent(ev: android.view.MotionEvent): Boolean {
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    val x = ev.x
                    val y = ev.y
                    lastX = x
                    lastY = y
                    dragMode = when {
                        kotlin.math.hypot((x - cropRect.left).toDouble(), (y - cropRect.top).toDouble()) < handleHitPx -> 1
                        kotlin.math.hypot((x - cropRect.right).toDouble(), (y - cropRect.top).toDouble()) < handleHitPx -> 2
                        kotlin.math.hypot((x - cropRect.left).toDouble(), (y - cropRect.bottom).toDouble()) < handleHitPx -> 3
                        kotlin.math.hypot((x - cropRect.right).toDouble(), (y - cropRect.bottom).toDouble()) < handleHitPx -> 4
                        cropRect.contains(x, y) -> 5
                        else -> 0
                    }
                    return dragMode != 0
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (dragMode == 0) return false
                    val dx = ev.x - lastX
                    val dy = ev.y - lastY
                    lastX = ev.x
                    lastY = ev.y
                    when (dragMode) {
                        5 -> {
                            val w = cropRect.width()
                            val h = cropRect.height()
                            val nl = (cropRect.left + dx).coerceIn(imgBounds.left, imgBounds.right - w)
                            val nt = (cropRect.top + dy).coerceIn(imgBounds.top, imgBounds.bottom - h)
                            cropRect.set(nl, nt, nl + w, nt + h)
                        }
                        1 -> {
                            cropRect.left = (cropRect.left + dx).coerceIn(imgBounds.left, cropRect.right - minSizePx)
                            cropRect.top = if (lockedAspect > 0f) {
                                (cropRect.bottom - cropRect.width() / lockedAspect).coerceIn(imgBounds.top, cropRect.bottom - minSizePx)
                            } else {
                                (cropRect.top + dy).coerceIn(imgBounds.top, cropRect.bottom - minSizePx)
                            }
                            if (lockedAspect > 0f) cropRect.left = (cropRect.right - cropRect.height() * lockedAspect).coerceIn(imgBounds.left, cropRect.right - minSizePx)
                        }
                        2 -> {
                            cropRect.right = (cropRect.right + dx).coerceIn(cropRect.left + minSizePx, imgBounds.right)
                            cropRect.top = if (lockedAspect > 0f) {
                                (cropRect.bottom - cropRect.width() / lockedAspect).coerceIn(imgBounds.top, cropRect.bottom - minSizePx)
                            } else {
                                (cropRect.top + dy).coerceIn(imgBounds.top, cropRect.bottom - minSizePx)
                            }
                            if (lockedAspect > 0f) cropRect.right = (cropRect.left + cropRect.height() * lockedAspect).coerceIn(cropRect.left + minSizePx, imgBounds.right)
                        }
                        3 -> {
                            cropRect.left = (cropRect.left + dx).coerceIn(imgBounds.left, cropRect.right - minSizePx)
                            cropRect.bottom = if (lockedAspect > 0f) {
                                (cropRect.top + cropRect.width() / lockedAspect).coerceIn(cropRect.top + minSizePx, imgBounds.bottom)
                            } else {
                                (cropRect.bottom + dy).coerceIn(cropRect.top + minSizePx, imgBounds.bottom)
                            }
                            if (lockedAspect > 0f) cropRect.left = (cropRect.right - cropRect.height() * lockedAspect).coerceIn(imgBounds.left, cropRect.right - minSizePx)
                        }
                        4 -> {
                            cropRect.right = (cropRect.right + dx).coerceIn(cropRect.left + minSizePx, imgBounds.right)
                            cropRect.bottom = if (lockedAspect > 0f) {
                                (cropRect.top + cropRect.width() / lockedAspect).coerceIn(cropRect.top + minSizePx, imgBounds.bottom)
                            } else {
                                (cropRect.bottom + dy).coerceIn(cropRect.top + minSizePx, imgBounds.bottom)
                            }
                            if (lockedAspect > 0f) cropRect.right = (cropRect.left + cropRect.height() * lockedAspect).coerceIn(cropRect.left + minSizePx, imgBounds.right)
                        }
                    }
                    invalidate()
                    return true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    dragMode = 0
                }
            }
            return super.onTouchEvent(ev)
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            // 4-rect dimmed scrim around crop window
            canvas.drawRect(0f, 0f, w, cropRect.top, scrimPaint)
            canvas.drawRect(0f, cropRect.bottom, w, h, scrimPaint)
            canvas.drawRect(0f, cropRect.top, cropRect.left, cropRect.bottom, scrimPaint)
            canvas.drawRect(cropRect.right, cropRect.top, w, cropRect.bottom, scrimPaint)

            // Rule of thirds lines
            val thirdW = cropRect.width() / 3f
            val thirdH = cropRect.height() / 3f
            canvas.drawLine(cropRect.left + thirdW, cropRect.top, cropRect.left + thirdW, cropRect.bottom, gridPaint)
            canvas.drawLine(cropRect.left + thirdW * 2f, cropRect.top, cropRect.left + thirdW * 2f, cropRect.bottom, gridPaint)
            canvas.drawLine(cropRect.left, cropRect.top + thirdH, cropRect.right, cropRect.top + thirdH, gridPaint)
            canvas.drawLine(cropRect.left, cropRect.top + thirdH * 2f, cropRect.right, cropRect.top + thirdH * 2f, gridPaint)

            // Crisp border + corner L-handles
            canvas.drawRect(cropRect, borderPaint)
            val arm = 18f * density
            canvas.drawLine(cropRect.left, cropRect.top, cropRect.left + arm, cropRect.top, handlePaint)
            canvas.drawLine(cropRect.left, cropRect.top, cropRect.left, cropRect.top + arm, handlePaint)
            canvas.drawLine(cropRect.right, cropRect.top, cropRect.right - arm, cropRect.top, handlePaint)
            canvas.drawLine(cropRect.right, cropRect.top, cropRect.right, cropRect.top + arm, handlePaint)
            canvas.drawLine(cropRect.left, cropRect.bottom, cropRect.left + arm, cropRect.bottom, handlePaint)
            canvas.drawLine(cropRect.left, cropRect.bottom, cropRect.left, cropRect.bottom - arm, handlePaint)
            canvas.drawLine(cropRect.right, cropRect.bottom, cropRect.right - arm, cropRect.bottom, handlePaint)
            canvas.drawLine(cropRect.right, cropRect.bottom, cropRect.right, cropRect.bottom - arm, handlePaint)
        }
    }
}
