package com.velox.files.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.velox.files.nativecore.VeloxNative

/**
 * Zero-allocation Canvas vector icon drawer for folders and every file category.
 * Replaces text badges ("DIR", "PDF", "IMG") with crisp 24x24 normalized vector glyphs.
 */
class FileVectorIconDrawer(private val density: Float) {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }
    private val path = Path()
    private val tmpRect = RectF()

    fun draw(canvas: Canvas, bounds: RectF, category: Int, isDir: Boolean, iconTint: Int = 0xFFFFFFFF.toInt()) {
        val box = minOf(bounds.width(), bounds.height()) * 0.58f
        if (box <= 2f) return
        val s = box / 24f
        val ox = bounds.centerX() - box * 0.5f
        val oy = bounds.centerY() - box * 0.5f

        strokePaint.color = iconTint
        fillPaint.color = iconTint
        strokePaint.strokeWidth = (1.75f * density).coerceIn(1.3f * density, 2.3f * density)

        fun px(x: Float) = ox + x * s
        fun py(y: Float) = oy + y * s

        path.reset()
        if (isDir) {
            // Classic folder silhouette
            path.moveTo(px(3f), py(6.5f))
            path.lineTo(px(9.5f), py(6.5f))
            path.lineTo(px(11.5f), py(9f))
            path.lineTo(px(21f), py(9f))
            path.lineTo(px(21f), py(19f))
            path.lineTo(px(3f), py(19f))
            path.close()
            canvas.drawPath(path, strokePaint)
            return
        }

        when (category) {
            VeloxNative.CAT_IMAGE -> {
                tmpRect.set(px(3.5f), py(4.5f), px(20.5f), py(19.5f))
                canvas.drawRoundRect(tmpRect, 2.5f * s, 2.5f * s, strokePaint)
                canvas.drawCircle(px(8.5f), py(9.2f), 1.6f * s, fillPaint)
                path.moveTo(px(4.5f), py(17.5f))
                path.lineTo(px(10.5f), py(12f))
                path.lineTo(px(14.5f), py(15.5f))
                path.lineTo(px(17f), py(13f))
                path.lineTo(px(20f), py(17.5f))
                canvas.drawPath(path, strokePaint)
            }
            VeloxNative.CAT_VIDEO -> {
                tmpRect.set(px(3.5f), py(5f), px(20.5f), py(19f))
                canvas.drawRoundRect(tmpRect, 3f * s, 3f * s, strokePaint)
                path.moveTo(px(10f), py(9f))
                path.lineTo(px(16f), py(12f))
                path.lineTo(px(10f), py(15f))
                path.close()
                canvas.drawPath(path, fillPaint)
            }
            VeloxNative.CAT_AUDIO -> {
                path.moveTo(px(9.5f), py(17.5f))
                path.lineTo(px(9.5f), py(6.5f))
                path.lineTo(px(18.5f), py(4.5f))
                path.lineTo(px(18.5f), py(15.5f))
                canvas.drawPath(path, strokePaint)
                canvas.drawCircle(px(7.2f), py(17.8f), 2.3f * s, strokePaint)
                canvas.drawCircle(px(16.2f), py(15.8f), 2.3f * s, strokePaint)
            }
            VeloxNative.CAT_PDF -> {
                // Folded page + distinct PDF ribbon bar
                drawDocOutline(canvas, px(5f), py(3.5f), px(19f), py(20.5f), px(14f), py(8.5f))
                canvas.drawLine(px(8f), py(13f), px(16f), py(13f), strokePaint)
                canvas.drawLine(px(8f), py(16.5f), px(13.5f), py(16.5f), strokePaint)
            }
            VeloxNative.CAT_WORD -> {
                drawDocOutline(canvas, px(5f), py(3.5f), px(19f), py(20.5f), px(14f), py(8.5f))
                canvas.drawLine(px(8f), py(11.5f), px(16f), py(11.5f), strokePaint)
                canvas.drawLine(px(8f), py(14.5f), px(16f), py(14.5f), strokePaint)
                canvas.drawLine(px(8f), py(17.5f), px(13f), py(17.5f), strokePaint)
            }
            VeloxNative.CAT_SHEET -> {
                tmpRect.set(px(4f), py(4.5f), px(20f), py(19.5f))
                canvas.drawRoundRect(tmpRect, 2f * s, 2f * s, strokePaint)
                canvas.drawLine(px(4f), py(9.5f), px(20f), py(9.5f), strokePaint)
                canvas.drawLine(px(4f), py(14.5f), px(20f), py(14.5f), strokePaint)
                canvas.drawLine(px(10f), py(4.5f), px(10f), py(19.5f), strokePaint)
            }
            VeloxNative.CAT_SLIDE -> {
                tmpRect.set(px(3.5f), py(4.5f), px(20.5f), py(15.5f))
                canvas.drawRoundRect(tmpRect, 2f * s, 2f * s, strokePaint)
                canvas.drawLine(px(12f), py(15.5f), px(12f), py(19.5f), strokePaint)
                canvas.drawLine(px(8f), py(19.5f), px(16f), py(19.5f), strokePaint)
                canvas.drawLine(px(7.5f), py(9f), px(14f), py(9f), strokePaint)
                canvas.drawLine(px(7.5f), py(12f), px(16.5f), py(12f), strokePaint)
            }
            VeloxNative.CAT_ARCHIVE -> {
                // Zipper box icon
                tmpRect.set(px(4.5f), py(4f), px(19.5f), py(20f))
                canvas.drawRoundRect(tmpRect, 2.5f * s, 2.5f * s, strokePaint)
                canvas.drawLine(px(12f), py(4f), px(12f), py(20f), strokePaint)
                canvas.drawLine(px(9.5f), py(8f), px(14.5f), py(8f), strokePaint)
                canvas.drawLine(px(9.5f), py(12f), px(14.5f), py(12f), strokePaint)
                canvas.drawLine(px(9.5f), py(16f), px(14.5f), py(16f), strokePaint)
            }
            VeloxNative.CAT_APK -> {
                // Package cube
                path.moveTo(px(12f), py(3.5f))
                path.lineTo(px(20f), py(8f))
                path.lineTo(px(20f), py(16f))
                path.lineTo(px(12f), py(20.5f))
                path.lineTo(px(4f), py(16f))
                path.lineTo(px(4f), py(8f))
                path.close()
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(px(12f), py(12f), px(12f), py(20.5f), strokePaint)
                canvas.drawLine(px(4f), py(8f), px(12f), py(12f), strokePaint)
                canvas.drawLine(px(20f), py(8f), px(12f), py(12f), strokePaint)
            }
            VeloxNative.CAT_TEXT -> {
                // Code / text brackets inside page
                drawDocOutline(canvas, px(5f), py(3.5f), px(19f), py(20.5f), px(14f), py(8.5f))
                canvas.drawLine(px(8f), py(12.5f), px(15.5f), py(12.5f), strokePaint)
                canvas.drawLine(px(8f), py(16f), px(14f), py(16f), strokePaint)
            }
            else -> {
                drawDocOutline(canvas, px(5f), py(3.5f), px(19f), py(20.5f), px(14f), py(8.5f))
            }
        }
    }

    private fun drawDocOutline(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        foldX: Float,
        foldY: Float
    ) {
        path.reset()
        path.moveTo(left, top)
        path.lineTo(foldX, top)
        path.lineTo(right, foldY)
        path.lineTo(right, bottom)
        path.lineTo(left, bottom)
        path.close()
        canvas.drawPath(path, strokePaint)
        path.reset()
        path.moveTo(foldX, top)
        path.lineTo(foldX, foldY)
        path.lineTo(right, foldY)
        canvas.drawPath(path, strokePaint)
    }
}
