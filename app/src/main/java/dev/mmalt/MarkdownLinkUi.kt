package dev.mmalt

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp

internal enum class LinkAction { Open, Confirm, Inspect }
private data class LinkReview(val url: String, val action: LinkAction)

@Composable
internal fun rememberReviewedLink(key: Any): (String, LinkAction) -> Unit {
    val open = rememberExternalLink()
    var review by remember(key) { mutableStateOf<LinkReview?>(null) }
    review?.let { link ->
        val target = remember(link) { safeUrl(link.url) } ?: return@let
        val ui = LocalStrings.current
        val context = LocalContext.current
        val close = { review = null }
        AlertDialog(onDismissRequest = close, title = {
            Text(if (link.action == LinkAction.Confirm) ui.channelText("Проверьте адрес ссылки", "Check the link address")
                else ui.channelText("Адрес ссылки", "Link address"))
        }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(target.host, Modifier.testTag("link-host"), style = MaterialTheme.typography.titleMedium)
                Text(link.url, Modifier.padding(top = 8.dp).testTag("link-address"),
                    style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr))
                TextButton(modifier = Modifier.testTag("link-copy"), onClick = {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText(ui.copyLink, link.url))
                    if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, ui.copied, Toast.LENGTH_SHORT).show()
                    close()
                }) { Text(ui.copyLink) }
            }
        }, confirmButton = {
            TextButton(modifier = Modifier.testTag("link-open"), onClick = { close(); open(link.url) }) {
                Text(ui.channelText("Открыть", "Open"))
            }
        }, dismissButton = {
            TextButton(modifier = Modifier.testTag("link-cancel"), onClick = close) { Text(ui.cancel) }
        })
    }
    return remember(key, open) {
        { url, action ->
            if (action == LinkAction.Open) open(url) else review = LinkReview(url, action)
        }
    }
}

internal class MarkdownHitTest {
    var layout: TextLayoutResult? = null

    fun externalLinkAt(point: Offset): String? {
        val result = layout ?: return null
        val text = result.layoutInput.text
        val line = result.getLineForVerticalPosition(point.y)
        val visible = result.getLineStart(line) until result.getLineEnd(line, visibleEnd = true)
        // getOffsetForPosition returns a cursor boundary, including after the last glyph.
        val offset = result.getOffsetForPosition(point)
        for (index in offset downTo offset - 1) {
            if (index !in visible || !result.getBoundingBox(index).contains(point)) continue
            val link = text.getLinkAnnotations(index, index + 1).firstOrNull()?.item
            return (link as? LinkAnnotation.Url)?.url
        }
        return null
    }
}

// Observe the down before Compose's link handles it. Short taps stay with Text and
// drags stay with the surrounding list. Only a completed link hold consumes the up.
@Composable
internal fun Modifier.inspectMarkdownLink(hit: MarkdownHitTest, inspect: (String) -> Unit): Modifier {
    val show by rememberUpdatedState(inspect)
    return pointerInput(hit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val url = hit.externalLinkAt(down.position) ?: return@awaitEachGesture
            val timeout = viewConfiguration.longPressTimeoutMillis
            val cancelled = withTimeoutOrNull(timeout) {
                do {
                    // Skip the Main pass of the same down: the child link consumes it.
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull()
                        ?: return@withTimeoutOrNull true
                    if (change.id != down.id || change.isConsumed ||
                        (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                    ) return@withTimeoutOrNull true
                    // Input can arrive in a batch before the timeout coroutine runs.
                    if (change.uptimeMillis - down.uptimeMillis >= timeout) {
                        change.consume()
                        return@withTimeoutOrNull false
                    }
                    if (!change.pressed) return@withTimeoutOrNull true
                    val moved = awaitPointerEvent(PointerEventPass.Final)
                } while (moved.changes.none { it.isConsumed })
                true
            }
            if (cancelled == true) return@awaitEachGesture
            show(url)
            while (currentEvent.changes.any { it.pressed }) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            }
        }
    }
}
