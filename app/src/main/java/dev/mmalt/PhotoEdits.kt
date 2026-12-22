package dev.mmalt

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.createBitmap
import kotlin.math.roundToInt

internal enum class PhotoTool { Brush, Arrow, Frame, Fill, Text, Crop }

// All positions are fractions of the upright source, including after a crop or a zoom.
internal data class PhotoCrop(
    val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f,
) {
    init { require(left >= 0 && top >= 0 && right <= 1 && bottom <= 1 && left < right && top < bottom) }

    val width get() = right - left
    val height get() = bottom - top
}

internal sealed interface PhotoMark {
    val color: Color
    data class Stroke(val points: List<Offset>, override val color: Color) : PhotoMark
    data class Shape(val tool: PhotoTool, val start: Offset, val end: Offset, override val color: Color) : PhotoMark
    data class Label(val position: Offset, val text: String, override val color: Color, val size: Float) : PhotoMark
}

internal data class PhotoEdits(val crop: PhotoCrop = PhotoCrop(), val marks: List<PhotoMark> = emptyList()) {
    val changed get() = crop != PhotoCrop() || marks.isNotEmpty()
}

internal fun renderEditedPhoto(source: Bitmap, edits: PhotoEdits): Bitmap {
    val crop = edits.crop
    val x = (crop.left * source.width).roundToInt().coerceAtMost(source.width - 1)
    val y = (crop.top * source.height).roundToInt().coerceAtMost(source.height - 1)
    val width = ((crop.right * source.width).roundToInt() - x).coerceAtLeast(1)
    val height = ((crop.bottom * source.height).roundToInt() - y).coerceAtLeast(1)
    val result = createBitmap(width, height, Bitmap.Config.ARGB_8888)
    Canvas(result).apply {
        translate(-x.toFloat(), -y.toFloat())
        drawPhoto(source, edits.marks)
    }
    return result
}

// Use identical glyph metrics for placement, hit testing, the editor and export.
private fun labelPaint(size: Float) = Paint(Paint.ANTI_ALIAS_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
    typeface = Typeface.DEFAULT_BOLD
    textSize = size
    textAlign = Paint.Align.CENTER
    strokeJoin = Paint.Join.ROUND
}

internal fun Bitmap.photoLabel(position: Offset, text: String, color: Color, crop: PhotoCrop): PhotoMark.Label {
    val unit = minOf(width, height).toFloat()
    val desired = minOf(width * crop.width, height * crop.height) * .075f
    val measured = labelPaint(desired).measureText(text).coerceAtLeast(1f)
    val size = desired * minOf(1f, width * crop.width * .92f / measured)
    return PhotoMark.Label(position, text, color, size / unit).placed(position, this, crop)
}

internal fun PhotoMark.Label.halfSize(bitmap: Bitmap): Offset {
    val paint = labelPaint(size * minOf(bitmap.width, bitmap.height))
    return Offset((paint.measureText(text) * .5f + paint.textSize * .07f) / bitmap.width,
        (paint.descent() - paint.ascent()) * .55f / bitmap.height)
}

internal fun PhotoMark.Label.placed(at: Offset, bitmap: Bitmap, crop: PhotoCrop): PhotoMark.Label {
    val half = halfSize(bitmap)
    fun limit(value: Float, start: Float, end: Float, margin: Float) =
        if (end - start <= margin * 2) (start + end) / 2 else value.coerceIn(start + margin, end - margin)
    return copy(position = Offset(limit(at.x, crop.left, crop.right, half.x), limit(at.y, crop.top, crop.bottom, half.y)))
}

internal fun Canvas.drawPhoto(source: Bitmap, marks: List<PhotoMark>) {
    val w = source.width.toFloat()
    val h = source.height.toFloat()
    // Explicit bounds avoid implicit density scaling when the canvas belongs to a View.
    drawBitmap(source, null, RectF(0f, 0f, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
    val unit = minOf(w, h)
    val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = unit * .012f
    }
    fun Offset.pixel() = Offset(x * w, y * h)
    for (mark in marks) {
        brush.style = Paint.Style.STROKE
        brush.color = mark.color.toArgb()
        when (mark) {
            is PhotoMark.Stroke -> {
                val first = mark.points.firstOrNull()?.pixel() ?: continue
                if (mark.points.size == 1) drawPoint(first.x, first.y, brush)
                else {
                    val path = Path()
                    path.moveTo(first.x, first.y)
                    for (i in 1 until mark.points.size) {
                        val p = mark.points[i].pixel()
                        path.lineTo(p.x, p.y)
                    }
                    drawPath(path, brush)
                }
            }
            is PhotoMark.Shape -> {
                val a = mark.start.pixel()
                val b = mark.end.pixel()
                if (mark.tool == PhotoTool.Arrow) {
                    val delta = a - b
                    val length = delta.getDistance()
                    if (length == 0f) continue
                    val tail = delta * minOf(.45f, brush.strokeWidth * 5.5f / length)
                    val wing = Offset(-tail.y, tail.x) * .55f
                    drawLine(a.x, a.y, b.x, b.y, brush)
                    for (point in listOf(b + tail + wing, b + tail - wing))
                        drawLine(point.x, point.y, b.x, b.y, brush)
                } else {
                    if (mark.tool == PhotoTool.Fill) brush.style = Paint.Style.FILL
                    drawRect(minOf(a.x, b.x), minOf(a.y, b.y), maxOf(a.x, b.x), maxOf(a.y, b.y), brush)
                }
            }
            is PhotoMark.Label -> {
                val p = mark.position.pixel()
                val paint = labelPaint(mark.size * unit)
                val baseline = p.y - (paint.descent() + paint.ascent()) / 2
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = paint.textSize * .12f
                paint.color = if (mark.color == Color.Black) Color.White.toArgb() else Color.Black.toArgb()
                drawText(mark.text, p.x, baseline, paint)
                paint.style = Paint.Style.FILL
                paint.color = mark.color.toArgb()
                drawText(mark.text, p.x, baseline, paint)
            }
        }
    }
}
