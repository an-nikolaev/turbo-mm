package dev.mmalt

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

@Composable
internal fun CardIcon(url: String, tag: String) {
    val media = LocalMedia.current ?: return
    CardPreview(media, url, MediaSize.Avatar, Modifier.size(20.dp)) { bitmap ->
        if (bitmap != null) Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize().testTag(tag))
    }
}

@Composable
internal fun CardPicture(url: String, gallery: List<String>, small: Boolean) {
    val media = LocalMedia.current ?: return
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    var show by remember(media, url, gallery) { mutableStateOf(false) }
    val frame = if (small) Modifier.size(76.dp) else Modifier.fillMaxWidth().height(172.dp)
    CardPreview(media, url, MediaSize.Preview,
        frame.clip(RoundedCornerShape(8.dp)).background(colors.onBackground.copy(alpha = .06f))
            .clickable(onClickLabel = ui.openImage) { show = true }
            .testTag(if (small) "card-thumb" else "card-image"), paused = show,
    ) { bitmap ->
        if (bitmap != null) Image(bitmap.asImageBitmap(), ui.imageAttachment,
            Modifier.fillMaxSize().testTag("card-bitmap"), contentScale = ContentScale.Fit)
        else Text(ui.openImage, Modifier.padding(6.dp), style = MaterialTheme.typography.labelLarge, color = colors.primary)
        if (show) MediaViewer(media, gallery, url, bitmap, cardUrls = true) { show = false }
    }
}

// One post can be much taller than the viewport. Defer even the cache read
// while an individual image is clipped, and skip posts flung past quickly.
@Composable
private fun CardPreview(
    media: ChatMedia, url: String, size: MediaSize, modifier: Modifier,
    paused: Boolean = false, content: @Composable (Bitmap?) -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    // A tall post must not pin all of its full-width previews as it scrolls.
    val preview = if (visible) {
        var bitmap by remember(media, url, size) { mutableStateOf(media.cachedCard(url, size)) }
        if (!paused) {
            val revision by media.revision.collectAsStateWithLifecycle()
            LaunchedEffect(media, url, size, revision) {
                delay(120)
                bitmap = media.cardImage(url, size, automatic = true)
            }
        }
        bitmap
    } else null
    Box(modifier.onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }, contentAlignment = Alignment.Center) {
        content(preview)
    }
}

@Composable
internal fun CardGalleryPage(
    media: ChatMedia, url: String, initial: Bitmap?, active: Boolean, openExternal: (String) -> Unit,
) {
    var original by remember { mutableStateOf(media.cachedCard(url, MediaSize.Original)) }
    var loading by remember { mutableStateOf(original == null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(active, attempt) {
        if (!active) {
            original = null
            return@LaunchedEffect
        }
        loading = original == null
        original = media.cardImage(url, MediaSize.Original, automatic = false)
        loading = false
    }
    Box(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
        val picture = original ?: media.cachedCard(url, MediaSize.Preview) ?: initial
        if (picture == null) ViewerPlaceholder() else ZoomablePicture(picture, null)
        if (active && loading) {
            CircularProgressIndicator(Modifier.align(Alignment.BottomCenter).padding(20.dp).size(24.dp),
                color = Color.White, strokeWidth = 2.dp)
        } else if (active && original == null) {
            val ui = LocalStrings.current
            val external = remember(url) { WebhookPolicy.externalPicture(url, serverOrigin) }
            Column(Modifier.align(Alignment.BottomCenter).background(Color.Black.copy(alpha = .8f)),
                horizontalAlignment = Alignment.CenterHorizontally) {
                TextButton(onClick = { attempt++ }) { Text(ui.retryOriginal, color = Color.White) }
                if (external != null) {
                    TextButton(onClick = { openExternal(external.toString()) }, modifier = Modifier.testTag("card-open-external")) {
                        Text(ui.mediaLabel("Open in browser", "Открыть в браузере") + " ↗ " + external.host, color = Color.White)
                    }
                }
            }
        }
    }
}
