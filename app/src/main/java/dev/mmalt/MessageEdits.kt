package dev.mmalt

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

internal class MattermostEdits(private val token: String, private val execute: suspend (Request) -> String) {
    private val id = Regex("[a-zA-Z0-9]{26}")

    fun allowed(post: ChatPost, self: String) = id.matches(self) && self == post.userId &&
        id.matches(post.id) && id.matches(post.channelId) && !post.deleted && !post.system &&
        !post.webhook && post.authorOverride.isBlank() && post.caption != PostCaption.Disappearing

    // Read the latest raw version even if the cached post predates separate attachment captions.
    suspend fun original(post: ChatPost, self: String): String =
        request(post, self, null).getString("message")

    suspend fun save(post: ChatPost, self: String, text: String): String {
        require(text.isNotBlank())
        return request(post, self, text).toPost(post.id, post.channelId).text
    }

    private suspend fun request(post: ChatPost, self: String, text: String?): JSONObject {
        require(allowed(post, self))
        val url = "$SERVER/api/v4/posts/${post.id}"
        val request = Request.Builder().header("Authorization", "Bearer $token")
            .header("Accept", "application/json").header("Cache-Control", "no-store")
        if (text == null) request.url(url)
        else request.url("$url/patch").put(
            JSONObject().put("message", text).toString().toRequestBody("application/json".toMediaType())
        )
        val row = JSONObject(execute(request.build()))
        if (row.optString("id") != post.id || row.optString("user_id") != self ||
            row.optString("channel_id") != post.channelId || row.optString("root_id") != post.rootId ||
            row.optLong("delete_at") != 0L || row.optString("type").isNotEmpty() ||
            row.optJSONObject("props")?.optBoolean("from_webhook") == true || row.opt("message") !is String
        ) throw IOException("Invalid edit target")
        if (text != null && row.getString("message") != text) throw IOException("Edit not confirmed")
        return row
    }
}

internal data class EditState(
    val post: ChatPost, val self: String, val original: String? = null, val text: String = "",
    val busy: Boolean = true, val error: Notice? = null,
)

/** The edit belongs to the login, independent of recycled rows and unsent composer drafts. */
internal class PostEditor(
    private val scope: CoroutineScope, private val api: MattermostEdits, private val io: CoroutineDispatcher,
    private val expired: () -> Unit, private val saved: (ChatPost, String) -> Unit,
) {
    private val changes = MutableStateFlow<EditState?>(null)
    val state = changes.asStateFlow()
    private var job: Job? = null

    fun allowed(post: ChatPost, self: String) = api.allowed(post, self)

    fun open(post: ChatPost, self: String) {
        if (!allowed(post, self) || job?.isActive == true) return
        submit(EditState(post, self))
    }

    fun change(text: String) {
        val edit = changes.value ?: return
        if (!edit.busy) changes.value = edit.copy(text = text, error = null)
    }

    fun close() {
        if (changes.value?.original == null) job?.cancel()
        changes.value = null
    }

    fun confirm() {
        val edit = changes.value ?: return
        if (edit.busy || (edit.original != null && (edit.text.isBlank() || edit.text == edit.original))) return
        submit(edit.copy(busy = true, error = null))
    }

    private fun submit(edit: EditState) {
        changes.value = edit
        job = scope.launch {
            try {
                if (edit.original == null) {
                    val raw = withContext(io) { api.original(edit.post, edit.self) }
                    changes.value = edit.copy(original = raw, text = raw, busy = false)
                } else {
                    val updated = withContext(io) { api.save(edit.post, edit.self, edit.text) }
                    changes.value = null
                    saved(edit.post, updated)
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is ChatHttpException && e.status == 401) {
                    changes.value = null
                    expired()
                } else if (changes.value === edit) {
                    val error = when {
                        e is ChatHttpException && e.status in listOf(403, 404) -> Notice.CannotEdit
                        edit.original == null -> Notice.EditLoadFailed
                        else -> Notice.EditFailed
                    }
                    changes.value = edit.copy(busy = false, error = error)
                }
            }
        }
    }
}

@Composable
internal fun EditPostDialog(editor: PostEditor, directory: Directory) {
    val edit = editor.state.collectAsStateWithLifecycle().value ?: return
    if (edit.self != directory.selfId || directory.channels.none { it.id == edit.post.channelId }) {
        LaunchedEffect(edit.post.id) { editor.close() }
        return
    }
    val loading = edit.original == null
    val saving = edit.busy && !loading
    AlertDialog(
        onDismissRequest = { if (!saving) editor.close() },
        title = { Text(LocalStrings.current.editMessage) },
        text = {
            Column {
                if (edit.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!loading) {
                    var focused by remember { mutableStateOf(false) }
                    var field by remember(edit.post.id) {
                        mutableStateOf(TextFieldValue(edit.text, TextRange(edit.text.length)))
                    }
                    fun change(value: TextFieldValue) {
                        field = value
                        if (value.text != edit.text) editor.change(value.text)
                    }
                    var formatting by remember(edit.post.id) { mutableStateOf(false) }
                    // Let long messages scroll inside the field, keeping the tools visible above the IME.
                    OutlinedTextField(
                        value = field, onValueChange = ::change, readOnly = saving,
                        keyboardOptions = messageKeyboardOptions,
                        trailingIcon = { FormatToggle(formatting, !saving) { formatting = it } },
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                            .testTag("edit-text").onFocusChanged { focused = it.isFocused },
                        minLines = 2, maxLines = 7,
                    )
                    if (formatting && !saving) FormattingBar(field, ::change)
                    if (focused && !saving) {
                        EmojiSuggestions(field, ::change)
                        PeopleSuggestions(edit.post.channelId, field, ::change)
                    }
                }
                edit.error?.let { Text(it.text(LocalStrings.current), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = editor::confirm, modifier = Modifier.testTag("edit-save"),
                enabled = !edit.busy && (loading || (edit.text.isNotBlank() && edit.text != edit.original))) {
                Text(if (loading) LocalStrings.current.retry else LocalStrings.current.save)
            }
        },
        dismissButton = { TextButton(onClick = editor::close, enabled = !saving) { Text(LocalStrings.current.cancel) } },
    )
}
