package dev.mmalt

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter

@Composable
internal fun MessagePreviews(post: ChatPost) {
    if (post.deleted || post.caption == PostCaption.Disappearing) return
    // OpenGraph can contain a stale copy of an internal post, even after access is lost.
    post.linkPreview?.let { json ->
        val internalPost = remember(json, serverOrigin) {
            try { safeUrl(JSONObject(json).optString("url"))?.chatLink() is ChatLink.Post }
            catch (_: JSONException) { false }
        }
        if (!internalPost) LinkPreviewCard(json)
    }
    val reader = LocalPostPreviews.current ?: return
    if (!remember(post.text) { mayContainPostPreview(post.text) }) return
    key(reader, serverOrigin, post.id, post.text) {
        // A returning lazy row must reserve its original height on its first measure.
        val cached = remember { cachedMarkdown(post.text)?.postPreviewIds(post.id) }
        val ids = cached ?: produceState(initialValue = emptyList<String>()) {
            value = withContext(Dispatchers.Default) { postPreviewIds(post.text, post.id) }
        }.value
        ids.forEach { id -> key(id, reader) { PostPreviewCard(id, reader) } }
    }
}

private val previewDate = DateTimeFormatter.ofPattern("dd.MM HH:mm")

@Composable
private fun PostPreviewCard(id: String, reader: PostPreviews) {
    val ui = LocalStrings.current
    val follow = LocalChatLink.current
    val directory = LocalBotDirectory.current
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var visible by remember { mutableStateOf(false) }
    // Lazy lists also compose off-screen rows. Keep the space, but subscribe only while
    // the card intersects the viewport and the conversation is actually on screen.
    val preview = if (visible && LocalPreviewsVisible.current && lifecycle.isAtLeast(Lifecycle.State.STARTED)) {
        val watch = remember(id, reader) { reader.watch(id) }
        val result by watch.collectAsState(initial = null)
        result
    } else null
    val post = preview?.post?.takeIf { it.id == id && !it.deleted && it.caption != PostCaption.Disappearing }
    val channel = remember(directory.channels, post?.channelId) {
        post?.let { target -> directory.channels.firstOrNull { it.id == target.channelId } }
    }
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)
        .onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }
        .clip(RoundedCornerShape(8.dp)).background(colors.surfaceContainerHigh)
        .drawBehind { drawRect(colors.primary, size = Size(3.dp.toPx(), size.height)) }
        .testTag("post-preview-$id")
        .clickable(onClickLabel = ui.goToMessage) { follow(ChatLink.Post(id)) }
        .padding(horizontal = 12.dp, vertical = 8.dp)) {
        val available = post != null && channel != null
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (post != null && channel != null) {
                val author = post.authorOverride.ifBlank {
                    when {
                        post.webhook -> ui.peopleText("Webhook", "Вебхук")
                        post.userId == directory.selfId -> ui.you
                        else -> preview?.author ?: directory.names[post.userId] ?: ui.user
                    }
                }
                val title = channel.peerId?.let { directory.names[it] } ?: channel.displayTitle(ui)
                val timestamp = remember(post.createdAt) {
                    val time = localTime(post.createdAt)
                    time.format(if (time.toLocalDate() == LocalDate.now()) clock else previewDate)
                }
                Row(Modifier.weight(1f)) {
                    Text(author, Modifier.weight(1f, fill = false), style = type.labelMedium,
                        color = colors.primary, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(" · $title", Modifier.weight(1.4f), style = type.labelMedium,
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(timestamp, Modifier.padding(start = 6.dp), style = type.labelMedium,
                    color = colors.onSurfaceVariant, maxLines = 1)
            } else Text(ui.sourceMessage, style = type.labelMedium, color = colors.onSurfaceVariant, maxLines = 1)
        }
        val body = if (post != null && channel != null) previewBody(post, ui) else ui.goToMessage
        Text(body, Modifier.padding(top = 3.dp), minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = type.bodySmall, color = if (available) colors.onSurface else colors.primary)
    }
}

@Composable
private fun previewBody(post: ChatPost, ui: UiStrings): String {
    if (post.text.isBlank() && !post.hasBotCards) {
        post.files.firstOrNull()?.let { return it.name.ifBlank { ui.attachment } }
        if (post.imageIds.isNotEmpty()) return ui.image
    }
    val text = remember(post, ui) { post.displayText(ui) }
    return markdownPreview(text).ifBlank { ui.attachment }
}
