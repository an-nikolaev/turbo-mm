package dev.mmalt

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.time.format.DateTimeFormatter

internal class MattermostUnread(private val token: String, private val execute: suspend (Request) -> String) {
    private val id = Regex("[a-zA-Z0-9]{26}")

    private fun request(path: String) = Request.Builder().url("$SERVER/api/v4/users/me/$path")
        .header("Authorization", "Bearer $token").header("Accept", "application/json")

    suspend fun channel(post: ChatPost, self: String): UnreadEvent {
        require(id.matches(post.id) && post.rootId.isEmpty())
        val body = """{"collapsed_threads_supported":true}""".toRequestBody("application/json".toMediaType())
        val result = JSONObject(execute(request("posts/${post.id}/set_unread").post(body).build()))
        if (result.optString("channel_id") != post.channelId || result.optString("user_id", self) != self) {
            throw IOException("Unexpected channel membership")
        }
        return result.unreadEvent(self) ?: throw IOException("Missing unread counts")
    }

    suspend fun thread(post: ChatPost, team: String) {
        require(id.matches(team) && id.matches(post.id) && id.matches(post.rootId))
        execute(request("teams/$team/threads/${post.rootId}/set_unread/${post.id}")
            .post(ByteArray(0).toRequestBody()).build())
    }
}

internal class PostActions(private val reader: ChatController) {
    val tools = PostTools(reader, ::link)
    fun canEdit(post: ChatPost) = reader.editor?.allowed(post, reader.state.value.directory.selfId) == true
    fun edit(post: ChatPost) = reader.editor?.open(post, reader.state.value.directory.selfId)
    fun hasHistory(post: ChatPost) = post.edited && canEdit(post) && reader.features?.api != null
    suspend fun history(post: ChatPost) = reader.editHistory(post)

    fun link(post: ChatPost): String {
        val team = reader.state.value.directory.channels.firstOrNull { it.id == post.channelId }?.teamSlug
        return "$SERVER/${team?.takeIf { it.isNotBlank() } ?: "_redirect"}/pl/${post.id}"
    }

    fun unread(post: ChatPost) = reader.markUnread(post)
}

internal val LocalPostActions = staticCompositionLocalOf<PostActions?> { null }

internal fun ChatPost.copyableText(): String =
    if (deleted || caption == PostCaption.Disappearing) "" else text.ifEmpty { botCardText() }

private val messageTimestamp = DateTimeFormatter.ofPattern("d MMM yyyy · HH:mm:ss")

// The sheet opens fully expanded. Don't launch its spring with the list's leftover upward velocity.
private object MessageMenuScroll : NestedScrollConnection {
    override suspend fun onPostFling(consumed: Velocity, available: Velocity) =
        Velocity(0f, available.y.coerceAtMost(0f))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessageMenuSheet(close: () -> Unit, content: @Composable () -> Unit) {
    val menu = Modifier.fillMaxWidth().nestedScroll(MessageMenuScroll)
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = {
            // A swipe starting on the handle otherwise bypasses the list's nested scroll.
            Box(menu.verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
                BottomSheetDefaults.DragHandle()
            }
        },
    ) {
        Column(menu.verticalScroll(rememberScrollState()).padding(bottom = 12.dp)) { content() }
    }
}

@Composable
internal fun MessageActions(
    actions: PostActions, post: ChatPost, author: String, onThread: (() -> Unit)?,
    selection: MessageSelection? = null, close: () -> Unit,
) {
    val context = LocalContext.current
    val ui = LocalStrings.current
    val appName = androidx.compose.ui.res.stringResource(R.string.app_name)
    var fragment by remember(post.id) { mutableStateOf(false) }
    var history by remember(post.id) { mutableStateOf(false) }
    var choosing by remember(post.id) { mutableStateOf(false) }
    if (choosing) {
        ReactionPicker(post, onDismiss = close)
        return
    }
    fun copy(text: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(appName, text))
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, ui.copied, Toast.LENGTH_SHORT).show()
        close()
    }
    if (fragment) {
        MessageFragment(post.copyableText(), ::copy, close)
        return
    }
    if (history && actions.hasHistory(post)) {
        EditHistoryDialog(actions, post, close)
        return
    }
    MessageMenuSheet(close) {
        QuickReactionBar(post, choose = { choosing = true }, close = close)
        Text(author, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleSmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(localTime(post.createdAt).format(messageTimestamp.withLocale(ui.locale)),
            Modifier.padding(horizontal = 16.dp).testTag("message-timestamp"),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Text(markdownPreview(post.displayText(ui)).ifBlank { ui.attachment },
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        HorizontalDivider()
        if (onThread != null) DropdownMenuItem(
            text = { Text(ui.replyInThread) }, modifier = Modifier.testTag("message-reply"),
            onClick = { close(); onThread() },
        )
        BookmarkMenuItem(post, onDismiss = close)
        TodoMenuItem(post, close)
        ThreadFollowAction(post, close)
        if (actions.canEdit(post)) DropdownMenuItem(
            text = { Text(ui.edit) }, modifier = Modifier.testTag("message-edit"),
            onClick = { close(); actions.edit(post) },
        )
        val copyable = remember(post) { post.copyableText() }
        if (copyable.isNotBlank()) DropdownMenuItem(
            text = { Text(ui.copyText) }, modifier = Modifier.testTag("message-copy"),
            onClick = { copy(copyable) },
        )
        DropdownMenuItem(text = { Text(ui.copyLink) }, modifier = Modifier.testTag("message-link"),
            onClick = { copy(actions.link(post)) })
        DropdownMenuItem(text = { Text(ui.markUnread) }, modifier = Modifier.testTag("message-unread"),
            onClick = { close(); actions.unread(post) })
        if (selection != null && post.selectableMessage()) DropdownMenuItem(
            text = { Text(ui.channelText("Выбрать сообщения", "Select messages")) },
            modifier = Modifier.testTag("message-select"),
            onClick = { close(); selection.toggle(post, author) },
        )
        if (copyable.isNotBlank()) DropdownMenuItem(
            text = { Text(ui.channelText("Выделить текст", "Select text")) },
            modifier = Modifier.testTag("message-fragment"),
            onClick = { fragment = true },
        )
        if (actions.hasHistory(post)) DropdownMenuItem(
            text = { Text(ui.channelText("История правок", "Edit history")) },
            modifier = Modifier.testTag("message-history"),
            onClick = { history = true },
        )
        if (actions.tools.canCompose(post)) {
            DropdownMenuItem(text = { Text(ui.quote) }, modifier = Modifier.testTag("message-quote"),
                onClick = { close(); actions.tools.select(post, author, PostTool.Quote) })
            DropdownMenuItem(text = { Text(ui.forward) }, modifier = Modifier.testTag("message-forward"),
                onClick = { close(); actions.tools.select(post, author, PostTool.Forward) })
        }
        if (actions.canEdit(post) && actions.tools.canDelete) DropdownMenuItem(
            text = { Text(ui.removePost, color = MaterialTheme.colorScheme.error) },
            modifier = Modifier.testTag("message-delete"),
            onClick = { close(); actions.tools.select(post, author, PostTool.Delete) },
        )
    }
}
