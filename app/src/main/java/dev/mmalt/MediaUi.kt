package dev.mmalt

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

internal val LocalMedia = staticCompositionLocalOf<ChatMedia?> { null }
internal val LocalGallery = compositionLocalOf<() -> List<ChatPost>> { { emptyList() } }
internal val LocalSentAlbums = compositionLocalOf<State<Map<String, SentAlbum>>?> { null }

@Composable
internal fun PersonAvatar(userId: String, name: String, size: Dp = 38.dp, clickable: Boolean = true) {
    val people = LocalPeople.current
    if (people != null && threadIdPattern.matches(userId)) {
        PresenceAvatar(people, userId, name, size, clickable = clickable)
    } else AvatarPhoto(userId, name, size)
}

@Composable
internal fun AvatarPhoto(userId: String, name: String, size: Dp, expandPhoto: Boolean = false) {
    val media = LocalMedia.current
    if (media == null || userId.isEmpty()) {
        Initials(name, userId, size)
        return
    }
    var bitmap by remember(media, userId) { mutableStateOf(media.cached(userId, MediaSize.Avatar)) }
    LaunchedEffect(media, userId) { bitmap = media.load(userId, MediaSize.Avatar) }
    val photo = bitmap
    if (photo == null) {
        Initials(name, userId, size)
        return
    }
    val modifier = Modifier.size(size).clip(CircleShape)
    val action = if (!expandPhoto) modifier else key(media, userId) {
        var open by remember { mutableStateOf(false) }
        if (open) ViewerDialog({ open = false }) {
            var picture by remember { mutableStateOf(photo) }
            LaunchedEffect(photo) { picture = media.fullAvatar(userId) ?: photo }
            ZoomablePicture(picture, null)
        }
        modifier.testTag("profile-photo").clickable(onClickLabel = LocalStrings.current.openImage) { open = true }
    }
    Image(photo.asImageBitmap(), LocalStrings.current.profilePhoto, action, contentScale = ContentScale.Crop)
}

@Composable
internal fun ThreadFaces(post: ChatPost) {
    val ids = post.participantIds
    if (ids.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val more = post.participantCount - ids.size
    Row(Modifier.padding(end = 6.dp).testTag("participants-${post.id}"),
        horizontalArrangement = Arrangement.spacedBy((-5).dp)) {
        for (id in ids) key(id) {
            Box(Modifier.background(colors.background, CircleShape).padding(1.dp)) {
                PersonAvatar(id, "", 22.dp)
            }
        }
        if (more > 0) Box(Modifier.background(colors.background, CircleShape).padding(1.dp)
            .height(22.dp).widthIn(min = 22.dp).background(colors.surfaceVariant, RoundedCornerShape(50))
            .padding(horizontal = 3.dp), contentAlignment = Alignment.Center) {
            Text("+$more", color = colors.onSurfaceVariant, fontSize = 10.sp, lineHeight = 12.sp)
        }
    }
}

@Composable
internal fun PostImages(post: ChatPost) = PostImages(post.imageIds, post)

@Composable
internal fun PostImages(ids: List<String>) = PostImages(ids, null)

@Composable
private fun PostImages(source: List<String>, post: ChatPost?) {
    val media = LocalMedia.current ?: return
    if (source.isEmpty()) return
    val albums = LocalSentAlbums.current
    val ids = if (source.size > 1 && post != null) post.orderedImages(albums?.value.orEmpty()) else source
    val gallery = LocalGallery.current
    // A socket post can precede its send receipt. Reordering must not dismiss the viewer.
    var opened by remember(media, post?.id ?: source) { mutableStateOf<OpenedImage?>(null) }
    fun open(id: String, preview: Bitmap?) {
        val posts = gallery().filter { it.imageIds.isNotEmpty() }
        val postIds = if (posts.any { id in it.imageIds }) posts.map { it.id } else emptyList()
        opened = OpenedImage(id, postIds, preview)
    }
    val frame = Modifier.padding(top = 6.dp)
    if (ids.size == 1) {
        val id = ids.first()
        PhotoTile(id, frame, crop = false) { open(id, it) }
    } else {
        // A keyed LazyRow would otherwise follow the old first photo to its new index.
        val strip = key(ids) { rememberLazyListState() }
        Box(frame.fillMaxWidth().height(152.dp)) {
            LazyRow(Modifier.matchParentSize().testTag("photo-strip"), state = strip,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(ids, key = { it }) { id ->
                    PhotoTile(id, Modifier.widthIn(max = 220.dp).fillParentMaxWidth(.48f).fillMaxHeight()) { open(id, it) }
                }
            }
            PhotoStripHints(strip, ids.size)
        }
    }
    opened?.let { image ->
        val orders = albums?.value.orEmpty()
        // Freeze the range of posts, not their files. A remote edit can remove a photo
        // in another album while this gallery is open.
        val rows = gallery()
        val pages = if (image.postIds.isEmpty()) ids else remember(image, rows, orders) {
            val current = rows.associateBy { it.id }
            image.postIds.mapNotNull(current::get).filterNot { it.deleted }
                .flatMap { it.orderedImages(orders) }.distinct()
        }
        if (pages.isEmpty()) SideEffect { opened = null }
        else MediaViewer(media, pages, image.id, image.preview) { opened = null }
    }
}

@Composable
private fun BoxScope.PhotoStripHints(strip: LazyListState, count: Int) {
    val before = strip.canScrollBackward
    val after = strip.canScrollForward
    if (!before && !after) return

    val surface = MaterialTheme.colorScheme.background
    val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val (startFade, endFade) = remember(surface, ltr) {
        val colors = listOf(surface.copy(alpha = .78f), surface.copy(alpha = 0f))
        val left = Brush.horizontalGradient(colors)
        val right = Brush.horizontalGradient(colors.reversed())
        if (ltr) left to right else right to left
    }
    val edge = Modifier.width(32.dp).fillMaxHeight()
    if (before) Spacer(edge.align(Alignment.CenterStart).testTag("photo-strip-start").background(startFade))
    if (after) Spacer(edge.align(Alignment.CenterEnd).testTag("photo-strip-end").background(endFade))
    Text(LocalStrings.current.mediaLabel("Photos · $count", "Фото · $count"),
        modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp)
            .background(Color.Black.copy(alpha = .65f), RoundedCornerShape(12.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp),
        color = Color.White, fontSize = 11.sp, lineHeight = 14.sp, maxLines = 1)
}

private data class OpenedImage(val id: String, val postIds: List<String>, val preview: Bitmap?)

@Composable
internal fun PhotoTile(id: String, modifier: Modifier, crop: Boolean = true, onOpen: (Bitmap?) -> Unit) {
    val media = LocalMedia.current ?: return
    val revision by media.revision.collectAsStateWithLifecycle()
    var preview by remember(media, id) { mutableStateOf(media.cached(id, MediaSize.Preview)) }
    var loading by remember(media, id) { mutableStateOf(preview == null) }
    LaunchedEffect(media, id, revision) {
        preview = media.load(id, MediaSize.Preview, automatic = true)
        loading = false
    }
    val picture = preview
    val tile = when {
        crop -> modifier
        picture == null -> modifier.size(172.dp)
        else -> modifier.heightIn(max = 172.dp).aspectRatio(picture.width.toFloat() / picture.height)
    }
    Box(tile.clip(RoundedCornerShape(8.dp)).clickable(onClickLabel = LocalStrings.current.openImage) {
        onOpen(picture)
    }.testTag("media-preview"), contentAlignment = Alignment.Center) {
        when {
            picture != null -> Image(
                picture.asImageBitmap(), LocalStrings.current.imageAttachment, Modifier.fillMaxSize(),
                contentScale = if (crop) ContentScale.Crop else ContentScale.Fit,
            )
            loading -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            else -> Text(LocalStrings.current.openImage, color = MaterialTheme.colorScheme.primary)
        }
    }
}

private class ViewerGestures(val toggle: () -> Unit, val dismiss: () -> Unit)
private val LocalViewerGestures = staticCompositionLocalOf<ViewerGestures?> { null }

// A page without even a thumbnail still needs a way to restore the toolbar.
@Composable
internal fun ViewerPlaceholder() {
    val viewer = LocalViewerGestures.current ?: return
    Box(Modifier.fillMaxSize().clickable(
        onClickLabel = LocalStrings.current.mediaLabel("Toggle controls", "Показать или скрыть кнопки"),
        onClick = viewer.toggle,
    ))
}

@Composable
internal fun MediaViewer(
    media: ChatMedia, ids: List<String>, initial: String, preview: Bitmap?,
    cardUrls: Boolean = false, dismiss: () -> Unit,
) {
    // Dialog installs its own Android URI handler. Keep the host's link policy.
    val openExternal = rememberExternalLink()
    ViewerDialog(dismiss) { controls ->
        // Resolve a changed album by photo before selecting a full-size download by page.
        var current by remember(initial) { mutableStateOf(initial) }
        if (current !in ids) {
            SideEffect { dismiss() }
            return@ViewerDialog
        }
        val pager = key(ids) {
            val start = remember { ids.indexOf(current).coerceAtLeast(0) }
            rememberPagerState(initialPage = start) { ids.size }
        }
        val selectedPhoto = ids[pager.currentPage]
        SideEffect { current = selectedPhoto }
        HorizontalPager(pager, Modifier.fillMaxSize().testTag("gallery"), beyondViewportPageCount = 1,
            key = { ids[it] }) { index ->
            val id = ids[index]
            val selected = index == pager.settledPage
            val first = if (id == initial) preview else null
            if (cardUrls) CardGalleryPage(media, id, first, selected, openExternal)
            else GalleryPage(media, id, first, selected, neighbor = kotlin.math.abs(index - pager.settledPage) == 1)
        }
        if (!controls) return@ViewerDialog
        if (ids.size > 1) Text("${pager.currentPage + 1} / ${ids.size}", color = Color.White,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp)
                .background(Color.Black.copy(alpha = .65f), RoundedCornerShape(16.dp)).padding(horizontal = 8.dp, vertical = 4.dp))
        if (!cardUrls) key(selectedPhoto) {
            CompositionLocalProvider(LocalContentColor provides Color.White) {
                SaveOriginal(selectedPhoto, Modifier.align(Alignment.TopStart)
                    .background(Color.Black.copy(alpha = .65f), RoundedCornerShape(22.dp)))
            }
        }
    }
}

@Composable
private fun ViewerDialog(dismiss: () -> Unit, content: @Composable BoxScope.(Boolean) -> Unit) {
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        var controls by remember { mutableStateOf(true) }
        val close by rememberUpdatedState(dismiss)
        val gestures = remember { ViewerGestures({ controls = !controls }, { close() }) }
        Box(
            Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding().testTag("media-viewer"),
            contentAlignment = Alignment.Center,
        ) {
            CompositionLocalProvider(LocalViewerGestures provides gestures) { content(controls) }
            if (!controls) return@Box
            TextButton(onClick = dismiss, modifier = Modifier.align(Alignment.TopEnd)
                .background(Color.Black.copy(alpha = .65f), RoundedCornerShape(22.dp))) {
                Text(LocalStrings.current.close, color = Color.White)
            }
        }
    }
}

@Composable
private fun GalleryPage(media: ChatMedia, id: String, initial: Bitmap?, active: Boolean, neighbor: Boolean) {
    var preview by remember { mutableStateOf(initial ?: media.cached(id, MediaSize.Preview)) }
    var original by remember { mutableStateOf(media.cached(id, MediaSize.Original)) }
    var animation by remember { mutableStateOf<GifImage?>(null) }
    var loading by remember { mutableStateOf(original == null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(active, neighbor, attempt) {
        animation = null
        if (!active) {
            // A full-sized image is only fetched after settling on it. Preload a small
            // preview on either side, respecting manual and unmetered-only preferences.
            original = null
            if (neighbor && preview == null && media.cached(id, MediaSize.Original) == null) {
                delay(100)
                preview = media.load(id, MediaSize.Preview, automatic = true)
            }
            return@LaunchedEffect
        }
        original = original ?: media.cached(id, MediaSize.Original)
        if (original == null) {
            loading = true
            original = media.load(id, MediaSize.Original)
            if (original == null && preview == null) preview = media.load(id, MediaSize.Preview)
        }
        loading = false
        if (original != null) animation = media.animation(id)
    }
    Box(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
        val picture = original ?: media.cached(id, MediaSize.Original) ?: preview
        if (picture == null) ViewerPlaceholder() else ZoomablePicture(picture, animation)
        if (active && loading) CircularProgressIndicator(
            Modifier.align(Alignment.BottomCenter).padding(20.dp).size(24.dp),
            color = Color.White, strokeWidth = 2.dp,
        ) else if (active && original == null) {
            TextButton(onClick = { attempt++ }, modifier = Modifier.align(Alignment.BottomCenter)
                .background(Color.Black.copy(alpha = .75f), RoundedCornerShape(20.dp))) {
                Text(LocalStrings.current.retryOriginal, color = Color.White)
            }
        }
    }
}

@Composable
internal fun ZoomablePicture(bitmap: Bitmap, animation: GifImage?) {
    var scale by remember { mutableFloatStateOf(1f) }
    var translation by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    var pivot by remember { mutableStateOf(Offset.Zero) }
    val viewer = LocalViewerGestures.current
    fun transform(zoom: Float, pan: Offset, center: Offset) {
        val next = (scale * zoom).coerceIn(1f, 6f)
        val target = center + (translation - center) * (next / scale) + pan
        val fit = minOf(size.width.toFloat() / bitmap.width, size.height.toFloat() / bitmap.height)
        val dx = ((bitmap.width * fit * next - size.width) / 2f).coerceAtLeast(0f)
        val dy = ((bitmap.height * fit * next - size.height) / 2f).coerceAtLeast(0f)
        translation = Offset(target.x.coerceIn(-dx, dx), target.y.coerceIn(-dy, dy))
        scale = next
    }
    val gestures = rememberTransformableState { zoom, pan, _ -> transform(zoom, pan, pivot) }
    val toggleLabel = LocalStrings.current.mediaLabel("Toggle controls", "Показать или скрыть кнопки")
    val modifier = Modifier.fillMaxSize().onSizeChanged { size = it }
        .semantics { if (viewer != null) onClick(toggleLabel) { viewer.toggle(); true } }
        .pointerInput(viewer, bitmap.width, bitmap.height) {
            detectTapGestures(onDoubleTap = { point ->
                if (scale == 1f) transform(2.5f, Offset.Zero, point - Offset(size.width / 2f, size.height / 2f))
                else { scale = 1f; translation = Offset.Zero }
            }, onTap = { viewer?.toggle() })
        }
        .pointerInput(viewer) {
            // A pinch, a pan at non-unit scale and a horizontal page turn must never dismiss.
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (scale > 1f || viewer == null) return@awaitEachGesture
                var dragging = false
                while (true) {
                    val change = awaitPointerEvent().changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed || scale > 1f) break
                    val delta = change.position - down.position
                    if (!dragging) {
                        if (kotlin.math.abs(delta.x) > viewConfiguration.touchSlop || delta.y < -viewConfiguration.touchSlop) break
                        if (delta.y <= viewConfiguration.touchSlop) {
                            if (!change.pressed) break
                            continue
                        }
                        dragging = true
                    }
                    change.consume()
                    if (!change.pressed) {
                        if (delta.y > 88.dp.toPx() && delta.y > kotlin.math.abs(delta.x)) viewer.dismiss()
                        break
                    }
                }
            }
        }
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val center = event.calculateCentroid()
                    if (center.isSpecified) pivot = center - Offset(size.width / 2f, size.height / 2f)
                }
            }
        }
        .transformable(gestures, canPan = { scale > 1f })
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
            translationX = translation.x
            translationY = translation.y
        }
    if (animation != null) PlayingGif(animation, modifier)
    else Image(bitmap.asImageBitmap(), LocalStrings.current.image, modifier, contentScale = ContentScale.Fit)
}
