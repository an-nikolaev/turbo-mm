package dev.mmalt

import android.widget.Toast
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.launch

internal enum class PostTool { Quote, Forward, Delete }
internal data class ToolRequest(
    val post: ChatPost, val author: String, val action: PostTool,
    val additional: List<SelectedMessage> = emptyList(),
)

internal fun ToolRequest.quotation(ui: UiStrings, link: (ChatPost) -> String): String = buildString {
    append(quotedMessage(author, post.copyableText(), link(post), ui))
    for ((other, name) in additional) append(quotedMessage(name, other.copyableText(), link(other), ui))
}

internal fun quotedMessage(author: String, text: String, link: String, ui: UiStrings): String {
    // Use the permalink for files. An attachment ID from one channel cannot be reused in another.
    val who = author.replace(Regex("[\\r\\n\\[\\]]"), " ").trim()
    val excerpt = text.lineSequence().joinToString("\n") { "> $it" }
    return "> $who · [${ui.sourceMessage}]($link)\n$excerpt\n\n"
}

internal class PostTools(private val reader: ChatController, private val link: (ChatPost) -> String) {
    var pending by mutableStateOf<ToolRequest?>(null)
    val canDelete get() = reader.features?.api != null
    fun canCompose(post: ChatPost) = reader.features?.composer != null && !post.deleted && !post.system &&
        post.caption != PostCaption.Disappearing && threadIdPattern.matches(post.id)

    fun select(post: ChatPost, author: String, action: PostTool) {
        pending = ToolRequest(post, author, action)
    }

    fun forward(rows: List<SelectedMessage>) {
        val first = rows.first()
        pending = ToolRequest(first.post, first.author, PostTool.Forward, rows.drop(1))
    }

    suspend fun apply(request: ToolRequest, channel: String, ui: UiStrings, peer: String? = null): Boolean {
        val post = request.post
        if (request.action == PostTool.Delete) return reader.deletePost(post)
        val features = reader.features ?: return false
        val composer = features.composer ?: return false
        val destination = if (peer != null) {
            reader.resolveChannel(channel)?.takeIf { it.forwardPeer(reader.state.value.directory.selfId) == peer }
        } else reader.state.value.directory.channels.firstOrNull { it.id == channel }
        if (destination == null) return false
        val thread = features.threads.state.value
        val reply = request.action == PostTool.Quote && thread.visible && thread.channelId == channel && thread.rootId != null
        val target = MessageTarget(channel, if (reply) thread.rootId.orEmpty() else "")
        if (!canCompose(post) || request.additional.any { !canCompose(it.post) || it.post.channelId != post.channelId }) return false
        // Append all excerpts in one edit so a failed target cannot leave a half-written draft.
        if (!composer.appendText(target, request.quotation(ui, link))) return false
        if (!reply) {
            features.threads.close()
            reader.open(destination)
        }
        return true
    }
}

@Composable
internal fun PostToolHost(tools: PostTools, directory: Directory) {
    val request = tools.pending ?: return
    val ui = LocalStrings.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(request) { mutableStateOf(false) }
    fun apply(channel: String) {
        if (busy) return
        busy = true
        scope.launch {
            val success = tools.apply(request, channel, ui)
            if (!success) Toast.makeText(context,
                if (request.action == PostTool.Delete) ui.removeFailed else ui.draftFailed, Toast.LENGTH_LONG).show()
            if (tools.pending == request) tools.pending = null
        }
    }
    fun close() { if (!busy) tools.pending = null }
    when (request.action) {
        PostTool.Quote -> LaunchedEffect(request) { apply(request.post.channelId) }
        PostTool.Delete -> AlertDialog(onDismissRequest = ::close,
            title = { Text(ui.confirmRemovePost) },
            text = { Text(request.post.displayText(ui), maxLines = 5, overflow = TextOverflow.Ellipsis) },
            confirmButton = { TextButton(enabled = !busy, onClick = { apply(request.post.channelId) },
                modifier = Modifier.testTag("confirm-delete")) { Text(ui.removePost, color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(enabled = !busy, onClick = ::close) { Text(ui.cancel) } })
        PostTool.Forward -> key(request, directory.selfId) {
            ForwardDialog(directory, ::close) { channel, peer -> tools.apply(request, channel, ui, peer) }
        }
    }
}
