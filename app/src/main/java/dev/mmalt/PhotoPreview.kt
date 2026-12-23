package dev.mmalt

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.RetainedEffect
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*

private class PhotoItem(val uri: Uri) {
    var edits by mutableStateOf(PhotoEdits())
    var sourceHash: String? = null
    var preview by mutableStateOf<Bitmap?>(null)
    var editable by mutableStateOf(false)
    var failed by mutableStateOf(false)
}

private class PhotoSelection(val originals: List<Uri>) {
    val photos = originals.map(::PhotoItem).toMutableStateList()
    var transferred = emptySet<Uri>()
}

// Local to a single composer or edit dialog. Never save URI grants or drawing data in a draft.
@Composable
internal fun rememberPhotoPreview(
    enabled: Boolean, remaining: Int, add: (List<Uri>) -> Boolean,
): (List<Uri>) -> Boolean {
    var selected by retain { mutableStateOf<PhotoSelection?>(null) }
    val context = currentAccountContext().applicationContext
    selected?.let { session ->
        key(session) {
            HoldNoticeWhileEditing()
            // Only private copies from the keyboard can pass deleteEditedPhoto's ownership check.
            RetainedEffect(session) {
                onRetire {
                    val unused = session.originals - session.transferred
                    Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext) {
                        unused.forEach { context.deleteEditedPhoto(it) }
                    }
                }
            }
            PhotoPreview(session, enabled && session.photos.size <= remaining, add) { selected = null }
        }
    }
    return { uris ->
        val files = uris.distinct()
        if (!enabled || selected != null || files.size !in 1..remaining) false
        else {
            selected = PhotoSelection(files)
            true
        }
    }
}

@Composable
private fun PhotoPreview(session: PhotoSelection, enabled: Boolean, add: (List<Uri>) -> Boolean, close: () -> Unit) {
    val context = currentAccountContext().applicationContext
    val ui = LocalStrings.current
    val scope = rememberCoroutineScope()
    val photos = session.photos
    val pager = rememberPagerState { photos.size }
    val current = photos[pager.currentPage.coerceIn(photos.indices)]
    var editing by retain(session) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val attach by rememberUpdatedState(add)
    fun cancel() {
        scope.cancel()
        close()
    }
    // Keep the active bitmap while switching between preview and editor, never the whole album.
    RetainedEffect(current) {
        onRetire { current.preview = null }
    }
    fun confirm() {
        if (busy || !enabled) return
        busy = true
        error = false
        scope.launch {
            val copies = mutableListOf<Uri>()
            try {
                // Do not enqueue part of an album or fall back to an unedited original on error.
                val result = photos.map { photo ->
                    exportPhoto(context, photo.uri, photo.edits, photo.sourceHash).also {
                        if (it != photo.uri) copies += it
                        else check(!photo.edits.changed)
                    }
                }
                ensureActive()
                if (attach(result)) {
                    session.transferred = result.toSet()
                    copies.clear()
                    close()
                } else error = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = true
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { copies.forEach { context.deleteEditedPhoto(it) } }
                busy = false
            }
        }
    }

    Dialog(onDismissRequest = {
        if (editing) editing = false else cancel()
    }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize().testTag("photo-preview"), color = Color(0xFF101319), contentColor = Color.White) {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                val source = current.preview
                if (editing && source != null) {
                    PhotoEditor(source, current.edits, onApply = {
                        current.edits = it
                        editing = false
                    }, onCancel = { editing = false })
                } else Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = ::cancel, modifier = Modifier.testTag("photo-cancel")) {
                            Text(ui.cancel, color = Color.White)
                        }
                        Spacer(Modifier.weight(1f))
                        Text("${photos.indexOf(current) + 1} / ${photos.size}", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.weight(1f))
                        Button(
                            onClick = ::confirm, modifier = Modifier.testTag("photo-attach"),
                            enabled = enabled && !busy && source != null && !pager.isScrollInProgress &&
                                photos.none { it.failed },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB9D1FF),
                                contentColor = Color(0xFF10254A), disabledContentColor = Color.LightGray,
                                disabledContainerColor = Color.White.copy(alpha = .12f)),
                        ) { Text(ui.mediaLabel("Attach", "Прикрепить")) }
                    }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    HorizontalPager(state = pager, key = { photos[it].uri.toString() }, userScrollEnabled = !busy,
                        modifier = Modifier.weight(1f).fillMaxWidth()) { index ->
                        PhotoPage(photos[index], photos[index] == current)
                    }
                    if (error || !enabled) Text(
                        ui.mediaLabel("Could not attach photos. Check the draft and try again.",
                            "Не удалось прикрепить фото. Проверьте черновик и попробуйте ещё раз."),
                        color = Color(0xFFFFB4AB), modifier = Modifier.padding(horizontal = 16.dp))
                    if (photos.size > 1) {
                        val strip = rememberLazyListState()
                        LaunchedEffect(current) {
                            val index = photos.indexOf(current)
                            if (index >= 0 && strip.layoutInfo.visibleItemsInfo.none { it.index == index })
                                strip.scrollToItem(index)
                        }
                        LazyRow(Modifier.fillMaxWidth(), state = strip, horizontalArrangement = Arrangement.spacedBy(6.dp),
                            contentPadding = PaddingValues(12.dp)) {
                            itemsIndexed(photos, key = { _, photo -> photo.uri.toString() }) { index, photo ->
                                PhotoThumb(photo, photo == current, index, !busy) {
                                    scope.launch { pager.scrollToPage(index) }
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (photos.size > 1) TextButton(enabled = !busy, modifier = Modifier.testTag("photo-remove"),
                            onClick = { photos.remove(current); error = false }) {
                            Text(ui.mediaLabel("Remove", "Убрать"), color = Color.White)
                        }
                        Spacer(Modifier.weight(1f))
                        if (source != null && current.editable) {
                            TextButton(enabled = !busy && !pager.isScrollInProgress,
                                modifier = Modifier.testTag("photo-edit"), onClick = { editing = true }) {
                                Text(ui.mediaLabel("Edit photo", "Изменить фото"), color = Color(0xFFB9D1FF))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PhotoPage(photo: PhotoItem, active: Boolean) {
    val context = LocalContext.current.applicationContext
    val ui = LocalStrings.current
    LaunchedEffect(photo, active) {
        if (active && photo.preview == null) {
            try {
                photo.failed = false
                val (bitmap, editable, hash) = loadEditablePhoto(context, photo.uri, photo.sourceHash)
                photo.sourceHash = hash
                photo.editable = editable
                photo.preview = bitmap
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                photo.failed = photo.preview == null
            }
        }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val bitmap = photo.preview
        when {
            photo.failed -> Text(ui.mediaLabel("Could not open photo", "Не удалось открыть фото"))
            bitmap != null -> EditedPreview(bitmap, photo.edits, ContentScale.Fit)
            else -> CircularProgressIndicator(color = Color.White)
        }
    }
}

@Composable
private fun PhotoThumb(photo: PhotoItem, selected: Boolean, index: Int, enabled: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val shape = RoundedCornerShape(8.dp)
    val thumbnail by produceState<Bitmap?>(null, photo) {
        try {
            value = loadPhotoPreview(context, photo.uri, 144)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Only the main preview determines availability.
        }
    }
    Box(Modifier.size(54.dp).clip(shape).background(Color.White.copy(alpha = .12f))
        .then(if (selected) Modifier.border(2.dp, Color(0xFFB9D1FF), shape) else Modifier)
        .testTag("photo-thumb-$index").clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center) {
        val bitmap = thumbnail
        if (bitmap == null) Text("${index + 1}") else EditedPreview(bitmap, photo.edits, ContentScale.Crop)
    }
}

@Composable
private fun EditedPreview(bitmap: Bitmap, edits: PhotoEdits, scale: ContentScale) {
    key(bitmap, edits) {
        if (!edits.changed) Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = scale)
        else {
            val result by produceState<Bitmap?>(null) {
                value = withContext(Dispatchers.Default) { renderEditedPhoto(bitmap, edits) }
            }
            result?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = scale) }
        }
    }
}
