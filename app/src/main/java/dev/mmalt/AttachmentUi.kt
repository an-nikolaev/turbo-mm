package dev.mmalt

import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

internal val LocalAttachments = staticCompositionLocalOf<AttachmentReader?> { null }

private fun UiStrings.fileLabel(en: String, ru: String) = if (this == UiStrings.English) en else ru

private fun UiStrings.issueLabel(issue: TransferIssue) = when (issue) {
    TransferIssue.Denied -> fileLabel("File unavailable", "Файл недоступен")
    TransferIssue.TooLarge -> fileLabel("File too large", "Слишком большой файл")
    TransferIssue.Failed -> fileLabel("Transfer failed", "Ошибка передачи")
    TransferIssue.Metered -> fileLabel("Metered network. Data charges may apply.", "Сеть с лимитом трафика. Возможна доплата.")
}

@Composable
internal fun uploadsPending(target: MessageTarget): Boolean {
    val reader = LocalAttachments.current ?: return false
    val pending by reader.pending.collectAsStateWithLifecycle()
    return pending.any { it.target == target && it.editId == null }
}

@Composable
internal fun AttachmentButton(
    target: MessageTarget, draft: MessageDraft, composer: MessageComposer, preview: (List<Uri>) -> Boolean,
) {
    val reader = LocalAttachments.current ?: return
    key(target) {
        val pending by reader.pending.collectAsStateWithLifecycle()
        val uploading = pending.count { it.target == target && it.editId == null }
        UploadPicker(!draft.locked, MAX_ATTACHMENTS - draft.files.size - uploading, preview) {
            reader.add(target, it, composer)
        }
    }
}

@Composable
internal fun UploadPicker(
    enabled: Boolean, remaining: Int, preview: (List<Uri>) -> Boolean, add: (List<Uri>) -> Boolean,
) {
    val context = LocalContext.current
    val ui = LocalStrings.current
    var pickingPhotos by rememberSaveable { mutableStateOf(false) }
    // A reference to a local function compares equal across recompositions, even when
    // it captured the locked draft. The launchers need the latest preview and slot count.
    val selected: (List<Uri>) -> Unit = { uris ->
        val photos = pickingPhotos
        pickingPhotos = false
        // Check the whole selection before preview, thumbnail reads or automatic upload.
        // The editor may later supply a trusted, private copy directly to the upload queue.
        val accept = if (photos) preview else add
        if (uris.isNotEmpty() && (uris.any { !it.externalDocument() } || !accept(uris))) {
            val message = if (uris.distinct().size > remaining) {
                ui.fileLabel("Up to $MAX_ATTACHMENTS files per message.", "В одном сообщении может быть до $MAX_ATTACHMENTS файлов.")
            } else {
                ui.fileLabel("Could not attach files. Try again.", "Не удалось добавить файлы. Попробуйте ещё раз.")
            }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
    val documents = rememberLauncherForActivityResult(remember { ActivityResultContracts.OpenMultipleDocuments() }, selected)
    val single = rememberLauncherForActivityResult(remember { PickVisualMedia() }) { uri ->
        if (uri != null) selected(listOf(uri))
    }
    val multiple = rememberLauncherForActivityResult(
        remember { ActivityResultContracts.PickMultipleVisualMedia(MAX_ATTACHMENTS) }, selected,
    )
    fun pickFiles(type: String) {
        try {
            documents.launch(arrayOf(type))
        } catch (_: RuntimeException) {
            Toast.makeText(context, ui.fileLabel("File picker unavailable", "Выбор файла недоступен"), Toast.LENGTH_SHORT).show()
        }
    }
    fun pickMedia(type: PickVisualMedia.VisualMediaType) {
        pickingPhotos = type == PickVisualMedia.ImageOnly
        val request = PickVisualMediaRequest.Builder().setMediaType(type)
        try {
            if (remaining == 1) single.launch(request.build())
            else multiple.launch(request.setMaxItems(remaining).setOrderedSelection(true).build())
        } catch (_: RuntimeException) {
            // Some OEM pickers advertise support but reject the launch.
            pickFiles(if (type == PickVisualMedia.ImageOnly) "image/*" else "video/*")
        }
    }
    val available = enabled && remaining > 0
    var menu by remember(available) { mutableStateOf(false) }
    Box {
        IconButton(
            enabled = available,
            colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
            modifier = Modifier.testTag("attach").semantics { contentDescription = ui.fileLabel("Attach files", "Прикрепить файлы") },
            onClick = { menu = true },
        ) { Paperclip() }
        if (menu) DropdownMenu(expanded = true, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(ui.fileLabel("Photo", "Фото")) },
                modifier = Modifier.testTag("attach-photo"),
                onClick = { menu = false; pickMedia(PickVisualMedia.ImageOnly) })
            DropdownMenuItem(text = { Text(ui.fileLabel("Video", "Видео")) },
                modifier = Modifier.testTag("attach-video"),
                onClick = { menu = false; pickMedia(PickVisualMedia.VideoOnly) })
            DropdownMenuItem(text = { Text(ui.fileLabel("File", "Файл")) },
                modifier = Modifier.testTag("attach-file"),
                onClick = { menu = false; pickingPhotos = false; pickFiles("*/*") })
            if (remember { context.clipHasImage() }) DropdownMenuItem(
                text = { Text(ui.mediaLabel("Paste image", "Вставить изображение")) },
                modifier = Modifier.testTag("paste-image"),
                onClick = { menu = false; context.pasteImage(ui, preview) })
        }
    }
}

@Composable
private fun Paperclip() {
    val tint = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val u = 1.dp.toPx()
        drawPath(Path().apply {
            moveTo(21*u, 11*u)
            lineTo(12*u, 20*u)
            cubicTo(6*u, 26*u, -2*u, 17*u, 4*u, 11*u)
            lineTo(13*u, 2*u)
            cubicTo(17*u, -2*u, 23*u, 4*u, 19*u, 8*u)
            lineTo(10*u, 17*u)
            cubicTo(8*u, 19*u, 5*u, 16*u, 7*u, 14*u)
            lineTo(15*u, 6*u)
        }, tint, style = Stroke(1.8f*u, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun ProgressBar(value: TransferProgress) {
    val fraction = value.fraction
    if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
}

@Composable
internal fun AttachmentStrip(target: MessageTarget, draft: MessageDraft, composer: MessageComposer) {
    val reader = LocalAttachments.current ?: return
    val pending by reader.pending.collectAsStateWithLifecycle()
    val items = pending.filter { it.target == target && it.editId == null }
    UploadStrip(reader, draft.files, items, draft.locked, { composer.detach(target, it) },
        onReorder = if (draft.pendingId == null) ({ composer.reorderFiles(target, it) }) else null) {
        reader.upload(it, composer)
    }
}

// Measure once at pickup. During the gesture only the layers move, never the draft or the hit targets.
private class UploadDrag(
    val from: Int, widths: IntArray, gap: Int, touch: Float, private val scroll: ScrollState,
) {
    private val starts = widths.runningFold(0) { x, width -> x + width + gap }
    private val centers = widths.indices.map { starts[it] + widths[it] / 2f }
    private val step = (widths[from] + gap).toFloat()
    private val initialScroll = scroll.value
    var distance by mutableFloatStateOf(0f)
    private val shifted get() = distance + scroll.value - initialScroll
    private val initialTouch = starts[from] + touch - initialScroll
    val finger get() = initialTouch + distance
    val to by derivedStateOf { centers.indices.minBy { abs(centers[it] - centers[from] - shifted) } }

    fun offset(index: Int): Float = when {
        index == from -> shifted
        index > from && index <= to -> -step
        index < from && index >= to -> step
        else -> 0f
    }
}

@Composable
private fun ScrollWhileDragging(drag: UploadDrag, scroll: ScrollState) {
    val density = LocalDensity.current
    val edge = minOf(with(density) { 32.dp.toPx() }, scroll.viewportSize / 4f)
    // A pickup near the edge followed by a slight drift inwards must not start scrolling.
    val threshold = with(density) { 4.dp.toPx() }
    val end = when {
        drag.finger < edge && drag.distance < -threshold -> 0
        drag.finger > scroll.viewportSize - edge && drag.distance > threshold -> scroll.maxValue
        else -> return
    }
    LaunchedEffect(end) {
        val duration = (abs(end - scroll.value) * 3f / density.density).toInt()
        if (duration > 0) scroll.animateScrollTo(end, tween(duration, easing = LinearEasing))
    }
}

@Composable
internal fun UploadStrip(
    reader: AttachmentReader, files: List<Attachment>, items: List<PendingUpload>, locked: Boolean,
    detach: (String) -> Unit, onReorder: ((List<Attachment>) -> Unit)? = null, retry: (Long) -> Unit,
) {
    if (files.isEmpty() && items.isEmpty()) return
    val ui = LocalStrings.current
    val scroll = rememberScrollState()
    val haptic = LocalHapticFeedback.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val gap = 6.dp
    val movable = !locked && files.size > 1 && items.isEmpty() && onReorder != null
    val widths = remember(files, movable) { IntArray(files.size) }
    var drag by remember(widths, rtl) { mutableStateOf<UploadDrag?>(null) }
    val reorder by rememberUpdatedState(onReorder)
    fun move(from: Int, to: Int) {
        if (from != to) reorder?.invoke(files.toMutableList().apply { add(to, removeAt(from)) })
    }
    drag?.let { ScrollWhileDragging(it, scroll) }
    val pending = items.groupBy { it.insertionIndex(files) }
    Row(Modifier.padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.horizontalScroll(scroll).testTag("upload-strip"), horizontalArrangement = Arrangement.spacedBy(gap)) {
            for (index in 0..files.size) {
                for (item in pending[index].orEmpty()) key(item.key) {
                    UploadTile(reader, "pending-${item.key}", item.name, locked, item,
                        onRemove = { reader.remove(item.key) }, onRetry = { retry(item.key) })
                }
                val file = files.getOrNull(index) ?: continue
                key(file.id) {
                    val held = drag?.from == index
                    val tile = Modifier.testTag("upload-tile-${file.id}")
                    val modifier = if (!movable) tile else tile.onPlaced { widths[index] = it.size.width }
                        .semantics(mergeDescendants = true) {
                            stateDescription = "${index + 1} ${ui.fileLabel("of", "из")} ${files.size}"
                            customActions = buildList {
                                if (index > 0) add(CustomAccessibilityAction(ui.fileLabel("Move earlier", "Переместить раньше")) {
                                    move(index, index - 1); true
                                })
                                if (index < files.lastIndex) add(CustomAccessibilityAction(ui.fileLabel("Move later", "Переместить позже")) {
                                    move(index, index + 1); true
                                })
                            }
                        }
                        .pointerInput(widths, rtl) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { touch ->
                                    val x = if (rtl) size.width - touch.x else touch.x
                                    drag = UploadDrag(index, widths, gap.roundToPx(), x, scroll)
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                },
                                onDrag = { _, amount -> drag?.let { it.distance += if (rtl) -amount.x else amount.x } },
                                onDragCancel = { drag = null },
                                onDragEnd = { drag?.let { move(it.from, it.to) }; drag = null },
                            )
                        }
                    val moving = if (drag == null) modifier else modifier.zIndex(if (held) 1f else 0f)
                        .graphicsLayer {
                            val offset = drag?.offset(index) ?: 0f
                            translationX = if (rtl) -offset else offset
                            alpha = if (held) .88f else 1f
                        }
                    UploadTile(reader, file.id, file.name, locked || drag != null, null, onRemove = { detach(file.id) },
                        modifier = if (held) moving.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(10.dp)) else moving)
                }
            }
        }
        if (movable) BoxWithConstraints {
            if (maxWidth >= 110.dp) Text(ui.fileLabel("Hold and drag to reorder", "Зажмите и перетащите"),
                Modifier.padding(start = 10.dp).widthIn(max = 140.dp).heightIn(max = 68.dp), maxLines = 3,
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun UploadTile(
    reader: AttachmentReader, id: String, name: String, locked: Boolean, item: PendingUpload?,
    onRemove: () -> Unit, modifier: Modifier = Modifier, onRetry: () -> Unit = {},
) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val preview = reader.thumbnail(id)
    val cached = if (preview == null && item == null) LocalMedia.current?.cached(id, MediaSize.Preview) else null
    val bitmap by produceState<Bitmap?>(cached, preview) { value = preview?.await() ?: cached }
    val photo = bitmap
    val issue = item?.issue
    val active = item != null && name.isNotBlank() && issue == null
    val request = remember { BringIntoViewRequester() }
    // A failed tile expands to fit the retry action. Progress alone must not move the strip.
    LaunchedEffect(active, issue) {
        if (active || issue != null) {
            withFrameNanos { }
            request.bringIntoView()
        }
    }
    val width = when {
        issue != null -> 160.dp
        photo != null || name.isBlank() || SearchFileType.Images.accepts(name) -> 68.dp
        else -> 110.dp
    }
    Box(modifier.size(width, 68.dp).bringIntoViewRequester(request)
        .clip(RoundedCornerShape(10.dp)).background(colors.surfaceContainerHigh)) {
        if (item != null && issue != null) {
            Column(Modifier.fillMaxHeight().padding(start = 8.dp, end = 36.dp).clickable(
                enabled = !locked, role = Role.Button, onClick = onRetry,
            ).testTag("retry-upload-${item.key}"), verticalArrangement = Arrangement.Center) {
                Text(name.ifBlank { ui.attachment }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall)
                Text(ui.issueLabel(issue), color = colors.error, style = MaterialTheme.typography.labelSmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(if (issue == TransferIssue.Metered) ui.fileLabel("Upload", "Отправить") else ui.retry,
                    color = colors.primary, style = MaterialTheme.typography.labelMedium)
            }
        } else if (photo != null) {
            Image(photo.asImageBitmap(), name.ifBlank { ui.imageAttachment },
                Modifier.fillMaxSize().testTag("upload-photo-$id"), contentScale = ContentScale.Crop)
        } else {
            Text(name.ifBlank { if (item == null) ui.attachment else ui.loading }, Modifier.align(Alignment.BottomStart)
                .padding(start = 6.dp, end = 6.dp, bottom = 10.dp), maxLines = 2,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
        }
        if (item != null && issue == null) Box(Modifier.align(Alignment.BottomCenter)
            .padding(horizontal = 5.dp, vertical = 4.dp).testTag("upload-progress-${item.key}")) {
            if (active) ProgressBar(item.progress)
            else LinearProgressIndicator(progress = { 0f }, modifier = Modifier.fillMaxWidth())
        }
        val action = if (item == null) ui.fileLabel("Remove file", "Убрать файл") else ui.cancel
        val tag = if (item == null) "detach-$id" else "cancel-upload-${item.key}"
        Box(Modifier.align(Alignment.TopEnd).size(40.dp).testTag(tag)
            .semantics { contentDescription = "$action $name" }
            .clickable(enabled = !locked, role = Role.Button, onClick = onRemove)
            .padding(4.dp), contentAlignment = Alignment.TopEnd) {
            Box(Modifier.size(22.dp).background(Color.Black.copy(alpha = if (locked) .35f else .68f), CircleShape),
                contentAlignment = Alignment.Center) {
                Text("×", color = Color.White, style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
internal fun AttachmentList(files: List<Attachment>) {
    if (files.isEmpty()) return
    val reader = LocalAttachments.current
    val ui = LocalStrings.current
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var selected by remember(files) { mutableStateOf<Attachment?>(null) }
    for (file in files) {
        Row(Modifier.fillMaxWidth().padding(top = 4.dp).background(colors.surfaceContainerHigh, RoundedCornerShape(12.dp))
            .clickable(enabled = reader != null, role = Role.Button) { selected = file }
            .testTag("file-${file.id}").heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(if (isVideo(file.name)) "▶" else "↓", color = colors.primary, style = MaterialTheme.typography.titleLarge)
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(file.name.ifBlank { ui.attachment }, color = colors.onSurface, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                if (file.size >= 0) Text(Formatter.formatShortFileSize(context, file.size), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    if (reader != null) selected?.let { key(it.id) { AttachmentDialog(reader, it) { selected = null } } }
}

@Composable
internal fun SaveOriginal(id: String, modifier: Modifier = Modifier) {
    val reader = LocalAttachments.current ?: return
    val ui = LocalStrings.current
    var show by remember(id) { mutableStateOf(false) }
    IconButton(onClick = { show = true }, modifier = modifier.testTag("save-original-$id").semantics {
        contentDescription = ui.fileLabel("Save original", "Сохранить оригинал")
    }) {
        val tint = LocalContentColor.current
        Canvas(Modifier.size(24.dp)) {
            val u = 1.dp.toPx()
            drawPath(Path().apply {
                moveTo(12*u, 3*u)
                lineTo(12*u, 15*u)
                moveTo(7*u, 10*u)
                lineTo(12*u, 15*u)
                lineTo(17*u, 10*u)
                moveTo(4*u, 16*u)
                lineTo(4*u, 20*u)
                lineTo(20*u, 20*u)
                lineTo(20*u, 16*u)
            }, tint, style = Stroke(2*u, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
    if (show) AttachmentDialog(reader, Attachment(id, ""), saveOriginal = true) { show = false }
}

// Only verified releases may use Turbo MM as an installation source.
internal fun isApkAttachment(name: String, mime: String) =
    name.endsWith(".apk", ignoreCase = true) ||
        mime.substringBefore(';').trim().equals("application/vnd.android.package-archive", ignoreCase = true)

@Composable
internal fun AttachmentDialog(
    reader: AttachmentReader, attachment: Attachment, saveOriginal: Boolean = false, dismiss: () -> Unit,
) {
    val ui = LocalStrings.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val progress = remember { MutableStateFlow(TransferProgress()) }
    // Observe the first resumable update here even if the dialog is still attaching.
    val value = progress.collectAsStateWithLifecycle().value
    var file by remember { mutableStateOf(attachment) }
    var ready by remember { mutableStateOf<File?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var issue by remember { mutableStateOf<TransferIssue?>(null) }
    var paused by remember { mutableStateOf(false) }
    var allowMetered by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var video by remember { mutableStateOf(false) }
    var play by remember { mutableStateOf(false) }
    var exportFailed by remember { mutableStateOf(false) }
    LaunchedEffect(reader, attempt, paused) {
        if (paused) return@LaunchedEffect
        issue = null
        progress.value = TransferProgress()
        try {
            reader.view(attachment, { progress.value = it }, allowMetered) { info, temp ->
                file = info
                video = !saveOriginal && isVideo(info.name) && withContext(Dispatchers.IO) { localVideo(temp) }
                if (paused) return@view
                ready = temp
                awaitCancellation()
            }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            issue = reader.issue(error)
        }
    }
    val mime = remember(file.name) {
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
    }
    val canOpen = !saveOriginal && !isApkAttachment(file.name, mime)
    suspend fun export(message: String, write: suspend () -> Unit) {
        saving = true
        exportFailed = false
        progress.value = TransferProgress()
        try {
            write()
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            exportFailed = true
            saving = false
            return
        }
        withContext(Dispatchers.Main.immediate) {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            dismiss()
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        val temp = ready
        if (uri != null && temp != null) scope.launch {
            export(ui.fileLabel("File saved", "Файл сохранён")) {
                reader.save(temp, uri) { progress.value = it }
            }
        }
    }
    fun save() {
        try {
            picker.launch(file.name)
        } catch (_: RuntimeException) {
            exportFailed = true
        }
    }
    val temp = ready
    LaunchedEffect(temp) {
        if (!saveOriginal || temp == null) return@LaunchedEffect
        if (Build.VERSION.SDK_INT >= 29 && !isApkAttachment(file.name, mime)) {
            export(ui.fileLabel("Saved to Downloads", "Сохранено в «Загрузки»")) {
                reader.savePhotoToDownloads(temp, file.name, mime) { progress.value = it }
            }
        } else save()
    }
    fun openExternal(local: File) {
        if (!canOpen) return
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.attachments", local, file.name)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                clipData = ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, null))
        } catch (_: RuntimeException) {
            Toast.makeText(context, ui.fileLabel("No viewer available", "Нет приложения для просмотра"),
                Toast.LENGTH_SHORT).show()
        }
    }
    if (play && temp != null) {
        VideoPlayer(temp, openExternal = { openExternal(temp) }) { play = false }
        return
    }
    // Read the outcome in the owner composition, like ready above. A fast 403 can
    // arrive while the dialog's separate composition is attaching its first frame.
    val failure = issue
    AlertDialog(
        onDismissRequest = { if (!saving) dismiss() },
        title = { Text(file.name.ifBlank { ui.attachment }, maxLines = 3, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (failure != null) Text(ui.issueLabel(failure), Modifier.testTag("transfer-error"),
                    color = MaterialTheme.colorScheme.error)
                else if (temp == null || saving) {
                    Text(when {
                        saving -> ui.saving
                        paused -> ui.fileLabel("Paused", "Загрузка приостановлена")
                        else -> ui.loading
                    })
                    ProgressBar(value)
                    if (value.total > 0) {
                        Text(Formatter.formatShortFileSize(context, value.bytes) + " / " +
                            Formatter.formatShortFileSize(context, value.total), style = MaterialTheme.typography.bodySmall)
                    } else if (value.bytes > 0) {
                        Text(Formatter.formatShortFileSize(context, value.bytes), style = MaterialTheme.typography.bodySmall)
                    }
                    if (value.resumable && !saving && !paused && value.bytes < value.total) {
                        TextButton(onClick = { if (ready == null) paused = true }, modifier = Modifier.testTag("pause-download")) {
                            Text(ui.fileLabel("Pause", "Приостановить"))
                        }
                    }
                } else {
                    if (video && canOpen) Button(onClick = { play = true }, modifier = Modifier.fillMaxWidth().testTag("play-video")) {
                        Text(ui.mediaLabel("Play video", "Воспроизвести видео"))
                    }
                    if (exportFailed) Text(ui.fileLabel("Could not save. Check free space and try again.",
                        "Не удалось сохранить. Проверьте свободное место и повторите."), color = MaterialTheme.colorScheme.error)
                    if (canOpen) FilledTonalButton(onClick = { openExternal(temp) },
                        modifier = Modifier.fillMaxWidth().testTag("open-file")) { Text(ui.fileLabel("Open with…", "Открыть с помощью…")) }
                    Button(onClick = { save() }, modifier = Modifier.fillMaxWidth().testTag("save-file")) {
                        Text(if (saveOriginal) ui.fileLabel("Save as…", "Сохранить как…")
                            else ui.fileLabel("Save a copy", "Сохранить копию"))
                    }
                }
            }
        },
        confirmButton = {
            if (failure != null || paused) TextButton(onClick = {
                if (failure == TransferIssue.Metered) allowMetered = true
                paused = false
                attempt++
            }, modifier = Modifier.testTag("resume-download")) {
                Text(when {
                    failure == TransferIssue.Metered -> ui.fileLabel("Download", "Скачать")
                    paused -> ui.fileLabel("Resume", "Продолжить")
                    else -> ui.retry
                })
            } else if (!saving) TextButton(onClick = dismiss) { Text(if (temp == null) ui.cancel else ui.close) }
        },
        dismissButton = { if (failure != null || paused) TextButton(onClick = dismiss) { Text(ui.close) } },
    )
}
