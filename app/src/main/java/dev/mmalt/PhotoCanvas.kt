package dev.mmalt

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.withClip
import kotlin.math.abs

private val palette = listOf(Color.Red, Color(0xFFFF922B), Color(0xFFFFDF38), Color(0xFF48D978),
    Color(0xFF3897FF), Color(0xFFB577FF), Color.White, Color.Black)
private val panel = Color(0xFF171B24)
private val highlight = Color(0xFFB7D5FF)
private data class Zoom(val scale: Float = 1f, val pan: Offset = Offset.Zero)
private data class LabelInput(val index: Int, val position: Offset)

private class PhotoSession(val bitmap: Bitmap, initial: PhotoEdits) {
    var edits by mutableStateOf(initial)
    var preview by mutableStateOf<PhotoEdits?>(null, referentialEqualityPolicy())
    var zoom by mutableStateOf(Zoom())
    var tool by mutableStateOf(PhotoTool.Brush)
    var color by mutableStateOf(palette.first())
    var input by mutableStateOf<LabelInput?>(null)
    val undo = mutableStateListOf<PhotoEdits>()
    val redo = mutableStateListOf<PhotoEdits>()

    init {
        if (initial.changed) undo.add(PhotoEdits())
    }

    fun commit(next: PhotoEdits) {
        if (next == edits) return
        if (undo.size == 50) undo.removeAt(0)
        undo.add(edits)
        redo.clear()
        edits = next
    }

    fun step(forward: Boolean) {
        val from = if (forward) redo else undo
        if (from.isEmpty()) return
        (if (forward) undo else redo).add(edits)
        val next = from.removeAt(from.lastIndex)
        if (next.crop != edits.crop) zoom = Zoom()
        edits = next
    }
}

@Composable
internal fun PhotoEditor(bitmap: Bitmap, initial: PhotoEdits, onApply: (PhotoEdits) -> Unit, onCancel: () -> Unit) {
    val session = retain(bitmap, initial) { PhotoSession(bitmap, initial) }
    val ui = LocalStrings.current
    BackHandler { onCancel() }
    Column(Modifier.fillMaxSize().background(panel).testTag("photo-editor")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onCancel, Modifier.testTag("photo-cancel").semantics { contentDescription = ui.cancel }) {
                Canvas(Modifier.size(18.dp)) {
                    val w = 2.dp.toPx()
                    drawLine(Color.White, Offset.Zero, Offset(size.width, size.height), w, StrokeCap.Round)
                    drawLine(Color.White, Offset(0f, size.height), Offset(size.width, 0f), w, StrokeCap.Round)
                }
            }
            Spacer(Modifier.weight(1f))
            HistoryButton(false, session.undo.isNotEmpty()) { session.step(false) }
            HistoryButton(true, session.redo.isNotEmpty()) { session.step(true) }
            Spacer(Modifier.width(8.dp))
            Button({ onApply(session.edits) }, Modifier.testTag("photo-apply"),
                colors = ButtonDefaults.buttonColors(containerColor = highlight, contentColor = Color(0xFF092448))) {
                Text(ui.done, maxLines = 1)
            }
        }
        val crop = session.tool == PhotoTool.Crop
        val label = ui.channelText("Редактирование фото", "Edit photo")
        Box(Modifier.fillMaxWidth().weight(1f).clipToBounds().background(Color.Black).padding(10.dp)) {
            Canvas(Modifier.fillMaxSize().testTag("photo-canvas").semantics { contentDescription = label }
                .pointerInput(session, session.tool) { photoGestures(session) }) {
                if (size.minDimension <= 0f) return@Canvas
                val edits = session.preview ?: session.edits
                val view = PhotoView(session, size)
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.withClip(view.left, view.top, view.right, view.bottom) {
                        translate(view.origin.x, view.origin.y)
                        scale(view.scale, view.scale)
                        drawPhoto(bitmap, edits.marks)
                    }
                }
                if (crop) drawCrop(view, edits.crop)
            }
            if (session.tool == PhotoTool.Text && session.edits.marks.none { it is PhotoMark.Label }) {
                Text(ui.channelText("Коснитесь фото, затем перетащите текст", "Tap the photo, then drag the text"),
                    Modifier.align(Alignment.TopCenter).background(panel.copy(alpha = .84f), RoundedCornerShape(18.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    color = Color.White, style = MaterialTheme.typography.labelMedium)
            }
        }
        if (crop) Row(Modifier.padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(ui.channelText("Потяните за края рамки", "Drag the crop handles"), Modifier.weight(1f),
                color = Color.White, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = {
                session.zoom = Zoom()
                session.commit(session.edits.copy(crop = PhotoCrop()))
            }, modifier = Modifier.testTag("photo-reset-crop")) {
                Text(ui.channelText("Сбросить", "Reset"), color = highlight)
            }
        } else PhotoPalette(session.color) { session.color = it }
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 4.dp).selectableGroup()) {
            for (tool in PhotoTool.entries) {
                val selected = tool == session.tool
                val tint = if (selected) highlight else Color.White
                Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                    .background(if (selected) Color(0xFF293D58) else Color.Transparent)
                    .testTag("photo-tool-$tool").selectable(selected, role = Role.Tab, onClick = {
                        if (crop || tool == PhotoTool.Crop) session.zoom = Zoom()
                        session.tool = tool
                    }).padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Canvas(Modifier.size(24.dp)) { drawTool(tool, tint) }
                    Text(when (tool) {
                        PhotoTool.Brush -> ui.channelText("Кисть", "Brush")
                        PhotoTool.Arrow -> ui.channelText("Стрелка", "Arrow")
                        PhotoTool.Frame -> ui.channelText("Рамка", "Frame")
                        PhotoTool.Fill -> ui.channelText("Заливка", "Fill")
                        PhotoTool.Text -> ui.channelText("Текст", "Text")
                        PhotoTool.Crop -> ui.channelText("Обрезка", "Crop")
                    }, Modifier.padding(top = 3.dp), style = MaterialTheme.typography.labelSmall, color = tint,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
    session.input?.let { LabelDialog(session, it) }
}

@Composable
private fun LabelDialog(session: PhotoSession, input: LabelInput) {
    val ui = LocalStrings.current
    val old = session.edits.marks.getOrNull(input.index) as? PhotoMark.Label
    val original = old?.text.orEmpty()
    var value by retain(input) { mutableStateOf(TextFieldValue(original, TextRange(original.length))) }
    var color by retain(input) { mutableStateOf(old?.color ?: session.color) }
    val focus = remember { FocusRequester() }
    fun finish(label: PhotoMark.Label?) {
        val marks = session.edits.marks.toMutableList()
        if (label == null) marks.removeAt(input.index)
        else if (old == null) marks.add(label)
        else marks[input.index] = label
        session.commit(session.edits.copy(marks = marks))
        session.input = null
    }
    AlertDialog(onDismissRequest = { session.input = null },
        title = { Text(ui.channelText("Текст на фото", "Photo text")) },
        text = {
            Column {
                OutlinedTextField(value, { if (it.text.length <= 120) value = it },
                    Modifier.fillMaxWidth().testTag("photo-label-text").focusRequester(focus), singleLine = true,
                    placeholder = { Text(ui.channelText("Введите текст", "Enter text")) })
                PhotoPalette(color) { color = it }
                if (old != null) TextButton(onClick = { finish(null) }, modifier = Modifier.testTag("photo-label-delete")) {
                    Text(ui.channelText("Удалить", "Delete"), color = MaterialTheme.colorScheme.error)
                }
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = {
            TextButton(onClick = {
                val text = value.text.replace('\n', ' ').replace('\r', ' ').trim()
                finish(session.bitmap.photoLabel(input.position, text, color, session.edits.crop))
            }, enabled = value.text.isNotBlank(), modifier = Modifier.testTag("photo-label-save")) { Text(ui.done) }
        },
        dismissButton = { TextButton({ session.input = null }) { Text(ui.cancel) } })
}

@Composable
private fun PhotoPalette(active: Color, select: (Color) -> Unit) {
    val ui = LocalStrings.current
    val names = listOf(ui.channelText("Красный", "Red"), ui.channelText("Оранжевый", "Orange"),
        ui.channelText("Жёлтый", "Yellow"), ui.channelText("Зелёный", "Green"), ui.channelText("Синий", "Blue"),
        ui.channelText("Фиолетовый", "Purple"), ui.channelText("Белый", "White"), ui.channelText("Чёрный", "Black"))
    Row(Modifier.fillMaxWidth().selectableGroup()) {
        palette.forEachIndexed { index, color ->
            val selected = active == color
            Canvas(Modifier.weight(1f).height(48.dp).testTag("photo-color-$index")
                .semantics { contentDescription = names[index] }.selectable(selected, role = Role.RadioButton) { select(color) }) {
                val radius = minOf(10.dp.toPx(), size.width * .30f)
                drawCircle(color, radius)
                drawCircle(Color.Gray, radius, style = Stroke(1.dp.toPx()))
                if (selected) {
                    drawCircle(Color.Black, radius * 1.36f, style = Stroke(3.dp.toPx()))
                    drawCircle(Color.White, radius * 1.36f, style = Stroke(1.5.dp.toPx()))
                }
            }
        }
    }
}

@Composable
private fun HistoryButton(forward: Boolean, enabled: Boolean, action: () -> Unit) {
    val ui = LocalStrings.current
    val title = if (forward) ui.channelText("Повторить", "Redo") else ui.channelText("Отменить правку", "Undo")
    IconButton(action, Modifier.testTag(if (forward) "photo-redo" else "photo-undo")
        .semantics { contentDescription = title }, enabled = enabled) {
        Canvas(Modifier.size(24.dp)) {
            val color = Color.White.copy(alpha = if (enabled) 1f else .32f)
            val u = size.width / 24f
            fun p(x: Int, y: Int) = Offset((if (forward) 24 - x else x) * u, y * u)
            drawLine(color, p(4, 9), p(9, 4), 2 * u, StrokeCap.Round)
            drawLine(color, p(4, 9), p(9, 14), 2 * u, StrokeCap.Round)
            drawLine(color, p(4, 9), p(15, 9), 2 * u, StrokeCap.Round)
            drawArc(color, -90f, if (forward) -180f else 180f, false,
                Offset((if (forward) 4 else 10) * u, 9 * u), Size(10 * u, 10 * u), style = Stroke(2 * u))
            drawLine(color, p(15, 19), p(9, 19), 2 * u, StrokeCap.Round)
        }
    }
}

private fun DrawScope.drawTool(tool: PhotoTool, tint: Color) {
    val u = size.width / 24f
    fun line(a: Int, b: Int, c: Int, d: Int) =
        drawLine(tint, Offset(a * u, b * u), Offset(c * u, d * u), 2 * u, StrokeCap.Round)
    when (tool) {
        PhotoTool.Brush -> {
            line(5, 15, 17, 3); line(17, 3, 21, 7); line(21, 7, 9, 19)
            line(5, 15, 3, 21); line(3, 21, 9, 19); line(14, 6, 18, 10)
        }
        PhotoTool.Arrow -> { line(4, 20, 20, 4); line(20, 4, 20, 15); line(20, 4, 9, 4) }
        PhotoTool.Frame -> drawRect(tint, Offset(3 * u, 5 * u), Size(18 * u, 14 * u), style = Stroke(2 * u))
        PhotoTool.Fill -> drawRect(tint, Offset(3 * u, 5 * u), Size(18 * u, 14 * u))
        PhotoTool.Text -> { line(4, 4, 20, 4); line(12, 4, 12, 20); line(8, 20, 16, 20) }
        PhotoTool.Crop -> {
            line(6, 2, 6, 18); line(6, 18, 22, 18); line(2, 6, 18, 6); line(18, 6, 18, 22)
        }
    }
}

// A crop changes the visible rectangle, never the coordinate system of existing annotations.
private class PhotoView(session: PhotoSession, val size: Size) {
    val crop = if (session.tool == PhotoTool.Crop) PhotoCrop() else session.edits.crop
    private val image = session.bitmap
    private val zoom = session.zoom
    val scale = zoom.scale * minOf(size.width / (image.width * crop.width), size.height / (image.height * crop.height))
    val width = image.width * scale
    val height = image.height * scale
    private val center = Offset(size.width, size.height) / 2f
    private fun limit(pan: Offset, factor: Float): Offset {
        val x = ((width * crop.width * factor - size.width) / 2f).coerceAtLeast(0f)
        val y = ((height * crop.height * factor - size.height) / 2f).coerceAtLeast(0f)
        return Offset(pan.x.coerceIn(-x, x), pan.y.coerceIn(-y, y))
    }
    private val offset = limit(zoom.pan, 1f)
    val origin = center + offset - Offset(width * (crop.left + crop.right), height * (crop.top + crop.bottom)) / 2f
    val left = origin.x + width * crop.left
    val right = origin.x + width * crop.right
    val top = origin.y + height * crop.top
    val bottom = origin.y + height * crop.bottom
    fun point(p: Offset) = Offset(((p.x - origin.x) / width).coerceIn(crop.left, crop.right),
        ((p.y - origin.y) / height).coerceIn(crop.top, crop.bottom))

    fun transform(at: Offset, factor: Float, pan: Offset): Zoom {
        val next = (zoom.scale * factor).coerceIn(1f, 8f)
        val ratio = next / zoom.scale
        val pivot = at - center
        return Zoom(next, limit(pivot + (offset - pivot) * ratio + pan, ratio))
    }
}

private fun DrawScope.drawCrop(view: PhotoView, crop: PhotoCrop) {
    val x = view.origin.x + crop.left * view.width
    val y = view.origin.y + crop.top * view.height
    val w = crop.width * view.width
    val h = crop.height * view.height
    val mask = Color.Black.copy(alpha = .64f)
    drawRect(mask, Offset(view.left, view.top), Size(view.width, crop.top * view.height))
    drawRect(mask, Offset(view.left, y + h), Size(view.width, (1f - crop.bottom) * view.height))
    drawRect(mask, Offset(view.left, y), Size(crop.left * view.width, h))
    drawRect(mask, Offset(x + w, y), Size((1f - crop.right) * view.width, h))
    drawRect(Color.White, Offset(x, y), Size(w, h), style = Stroke(1.dp.toPx()))
    for (factor in listOf(1f / 3, 2f / 3)) {
        val guide = Color.White.copy(alpha = .5f)
        drawLine(guide, Offset(x + w * factor, y), Offset(x + w * factor, y + h))
        drawLine(guide, Offset(x, y + h * factor), Offset(x + w, y + h * factor))
    }
    val length = minOf(17.dp.toPx(), w / 3, h / 3)
    for (dx in listOf(-1, 1)) for (dy in listOf(-1, 1)) {
        val corner = Offset(if (dx == 1) x else x + w, if (dy == 1) y else y + h)
        drawLine(Color.White, corner, corner + Offset(length * dx, 0f), 4.dp.toPx(), StrokeCap.Square)
        drawLine(Color.White, corner, corner + Offset(0f, length * dy), 4.dp.toPx(), StrokeCap.Square)
    }
}

private class CropHandle(val crop: PhotoCrop, val start: Offset, view: PhotoView, touch: Float) {
    private fun edge(value: Float, a: Float, b: Float, tolerance: Float) = when {
        abs(value - a) <= tolerance && abs(value - a) < abs(value - b) -> -1
        abs(value - b) <= tolerance -> 1
        else -> 0
    }
    private val horizontal = edge(start.x, crop.left, crop.right, touch / view.width)
    private val vertical = edge(start.y, crop.top, crop.bottom, touch / view.height)
    private val move = crop != PhotoCrop() && start.x in crop.left..crop.right && start.y in crop.top..crop.bottom
    private val minW = minOf(touch / view.width, crop.width, .05f)
    private val minH = minOf(touch / view.height, crop.height, .05f)

    fun update(end: Offset): PhotoCrop {
        val delta = end - start
        if (horizontal != 0 || vertical != 0) {
            return PhotoCrop(
                if (horizontal < 0) (crop.left + delta.x).coerceIn(0f, crop.right - minW) else crop.left,
                if (vertical < 0) (crop.top + delta.y).coerceIn(0f, crop.bottom - minH) else crop.top,
                if (horizontal > 0) (crop.right + delta.x).coerceIn(crop.left + minW, 1f) else crop.right,
                if (vertical > 0) (crop.bottom + delta.y).coerceIn(crop.top + minH, 1f) else crop.bottom,
            )
        }
        if (move) {
            val x = delta.x.coerceIn(-crop.left, 1f - crop.right)
            val y = delta.y.coerceIn(-crop.top, 1f - crop.bottom)
            return PhotoCrop(crop.left + x, crop.top + y, crop.right + x, crop.bottom + y)
        }
        if (abs(delta.x) < minW || abs(delta.y) < minH) return crop
        return PhotoCrop(minOf(start.x, end.x), minOf(start.y, end.y), maxOf(start.x, end.x), maxOf(start.y, end.y))
    }
}

private suspend fun PointerInputScope.photoGestures(session: PhotoSession) {
    val touch = 22.dp.toPx()
    try {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val view = PhotoView(session, Size(size.width.toFloat(), size.height.toFloat()))
            val tool = session.tool
            val original = session.edits
            val start = view.point(down.position)
            val border = if (tool == PhotoTool.Crop) touch else 0f
            val inside = down.position.x in view.left - border..view.right + border &&
                down.position.y in view.top - border..view.bottom + border
            val handle = if (tool == PhotoTool.Crop) CropHandle(original.crop, start, view, touch) else null
            val textIndex = if (tool != PhotoTool.Text) -1 else original.marks.indexOfLast { mark ->
                if (mark !is PhotoMark.Label) return@indexOfLast false
                val half = mark.halfSize(session.bitmap)
                val distance = mark.position - start
                abs(distance.x) <= maxOf(half.x, touch / view.width) &&
                    abs(distance.y) <= maxOf(half.y, touch / view.height)
            }
            val label = original.marks.getOrNull(textIndex) as? PhotoMark.Label
            val points = mutableStateListOf(start)
            var pinching = false
            var moved = false
            while (true) {
                val event = awaitPointerEvent()
                if (event.changes.any { it.isConsumed }) break
                if (event.changes.size > 1) {
                    // Roll back any single-finger preview and ignore the remaining finger after a pinch.
                    pinching = true
                    session.preview = null
                    val pivot = event.calculateCentroid(useCurrent = false)
                    if (pivot.isSpecified) {
                        session.zoom = PhotoView(session, view.size).transform(pivot, event.calculateZoom(), event.calculatePan())
                    }
                }
                if (inside && !pinching) {
                    val change = event.changes.first()
                    val end = view.point(change.position)
                    if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
                    when (tool) {
                        PhotoTool.Crop -> if (moved) session.preview = original.copy(crop = checkNotNull(handle).update(end))
                        PhotoTool.Text -> if (moved && label != null) {
                            val next = label.placed(label.position + (end - start), session.bitmap, original.crop)
                            session.preview = original.copy(marks = original.marks.toMutableList().apply { set(textIndex, next) })
                        } else if (!change.pressed && !moved) {
                            session.input = LabelInput(textIndex, label?.position ?: start)
                        }
                        PhotoTool.Brush -> {
                            if (end != points.last()) points.add(end)
                            if (session.preview == null || !change.pressed) {
                                val path = if (change.pressed) points else points.toList()
                                session.preview = original.copy(marks = original.marks + PhotoMark.Stroke(path, session.color))
                            }
                        }
                        else -> if (moved) session.preview = original.copy(
                            marks = original.marks + PhotoMark.Shape(tool, start, end, session.color))
                    }
                    if (!change.pressed) session.preview?.let(session::commit)
                }
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) break
            }
            session.preview = null
        }
    } finally {
        session.preview = null
    }
}
