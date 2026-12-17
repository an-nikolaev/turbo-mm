package dev.mmalt

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

internal val LocalMedia = staticCompositionLocalOf<ChatMedia?> { null }
internal val LocalGallery = compositionLocalOf<() -> List<String>> { { emptyList() } }

@Composable
internal fun PersonAvatar(userId: String, name: String, size: Dp = 38.dp) {
    val people = LocalPeople.current
    if (people != null && threadIdPattern.matches(userId)) {
        PresenceAvatar(people, userId, name, size)
    } else AvatarPhoto(userId, name, size)
}

@Composable
internal fun AvatarPhoto(userId: String, name: String, size: Dp) {
    val media = LocalMedia.current
    if (media == null || userId.isEmpty()) {
        Initials(name, userId, size)
        return
    }
    var bitmap by remember(media, userId) { mutableStateOf(media.cached(userId, MediaSize.Avatar)) }
    LaunchedEffect(media, userId) { bitmap = media.load(userId, MediaSize.Avatar) }
    val photo = bitmap
    if (photo == null) Initials(name, userId, size)
    else Image(photo.asImageBitmap(), LocalStrings.current.profilePhoto, Modifier.size(size).clip(CircleShape), contentScale = ContentScale.Crop)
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
internal fun PostImages(ids: List<String>) {
    val media = LocalMedia.current ?: return
    val gallery = LocalGallery.current
    val revision by media.revision.collectAsStateWithLifecycle()
    for (id in ids) key(media, id) {
        var pages by remember { mutableStateOf<List<String>?>(null) }
        var preview by remember { mutableStateOf(media.cached(id, MediaSize.Preview)) }
        var loading by remember { mutableStateOf(preview == null) }
        LaunchedEffect(revision) {
            preview = media.load(id, MediaSize.Preview, automatic = true)
            loading = false
        }
        val colors = MaterialTheme.colorScheme
        val picture = preview
        Box(
            Modifier.padding(top = 6.dp).fillMaxWidth().height(172.dp)
                .clip(RoundedCornerShape(12.dp)).background(colors.onBackground.copy(alpha = .06f))
                .clickable(onClickLabel = LocalStrings.current.openImage) {
                    pages = gallery().takeIf { id in it }?.distinct() ?: ids.distinct()
                }
                .testTag("media-preview"),
            contentAlignment = Alignment.Center,
        ) {
            when {
                picture != null -> Image(
                    picture.asImageBitmap(), LocalStrings.current.imageAttachment, Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                )
                loading -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                else -> Text(LocalStrings.current.openImage, color = colors.primary)
            }
        }
        pages?.let { MediaViewer(media, it, id, picture) { pages = null } }
    }
}

@Composable
internal fun MediaViewer(
    media: ChatMedia, ids: List<String>, initial: String, preview: Bitmap?,
    cardUrls: Boolean = false, dismiss: () -> Unit,
) {
    // Dialog installs its own Android URI handler. Keep the host's link policy.
    val openExternal = rememberExternalLink()
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val pager = rememberPagerState(initialPage = ids.indexOf(initial)) { ids.size }
        Box(
            Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding().testTag("media-viewer"),
            contentAlignment = Alignment.Center,
        ) {
            HorizontalPager(pager, Modifier.fillMaxSize().testTag("gallery"), beyondViewportPageCount = 1,
                key = { ids[it] }) { index ->
                val id = ids[index]
                val selected = index == pager.settledPage
                val first = if (id == initial) preview else null
                if (cardUrls) CardGalleryPage(media, id, first, selected, openExternal)
                else GalleryPage(media, id, first, selected, neighbor = kotlin.math.abs(index - pager.settledPage) == 1)
            }
            if (ids.size > 1) Text("${pager.currentPage + 1} / ${ids.size}", color = Color.White,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp)
                    .background(Color.Black.copy(alpha = .65f), RoundedCornerShape(16.dp)).padding(horizontal = 8.dp, vertical = 4.dp))
            if (!cardUrls) key(pager.currentPage) {
                CompositionLocalProvider(LocalContentColor provides Color.White) {
                    SaveOriginal(ids[pager.currentPage], Modifier.align(Alignment.TopStart)
                        .background(Color.Black.copy(alpha = .65f), RoundedCornerShape(22.dp)))
                }
            }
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
        (original ?: media.cached(id, MediaSize.Original) ?: preview)?.let { ZoomablePicture(it, animation) }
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
    val gestures = rememberTransformableState { zoom, pan, _ ->
        val next = (scale * zoom).coerceIn(1f, 6f)
        val target = pivot + (translation - pivot) * (next / scale) + pan
        val fit = minOf(size.width.toFloat() / bitmap.width, size.height.toFloat() / bitmap.height)
        val dx = ((bitmap.width * fit * next - size.width) / 2f).coerceAtLeast(0f)
        val dy = ((bitmap.height * fit * next - size.height) / 2f).coerceAtLeast(0f)
        translation = Offset(target.x.coerceIn(-dx, dx), target.y.coerceIn(-dy, dy))
        scale = next
    }
    val modifier = Modifier.fillMaxSize().onSizeChanged { size = it }
        .pointerInput(Unit) {
            detectTapGestures(onDoubleTap = {
                scale = if (scale == 1f) 2.5f else 1f
                translation = Offset.Zero
            })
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
