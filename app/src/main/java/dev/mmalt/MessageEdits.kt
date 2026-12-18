package dev.mmalt

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import org.json.JSONArray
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

    suspend fun load(edit: EditState): EditState {
        val row = request(edit.post, edit.self, null)
        val text = row.getString("message")
        val ids = row.editFileIds()?.toList()?.takeUnless {
            it.isEmpty() && row.isNull("file_ids") && row.optJSONObject("metadata")?.optJSONArray("files") == null &&
                (edit.post.imageIds.isNotEmpty() || edit.post.files.isNotEmpty() || edit.post.otherFiles > 0)
        }
        val known = row.optJSONObject("metadata")?.optJSONArray("files")?.attachments().orEmpty()
        val files = ids.orEmpty().map { id ->
            known.firstOrNull { it.id == id } ?: edit.post.files.firstOrNull { it.id == id } ?: Attachment(id, "")
        }
        return edit.copy(original = text, text = text, busy = false, originalIds = ids, files = files)
    }

    // A partial or redacted list cannot safely replace all the attachments on a post.
    private fun JSONObject.editFileIds(): Set<String>? {
        val metadata = optJSONObject("metadata")
        if (metadata != null && (metadata.optInt("redacted_file_count") > 0 ||
                !metadata.isNull("files") && metadata.optJSONArray("files") == null)) return null
        // Do not resurrect stale metadata when the post explicitly has no visible files.
        if (has("file_ids") && (optJSONArray("file_ids")?.length() ?: 0) == 0 &&
            (metadata?.optJSONArray("files")?.length() ?: 0) > 0) return null
        return receiptFiles()
    }

    suspend fun saveFiles(edit: EditState): ChatPost {
        val ids = edit.files.map { it.id }
        val expected = ids.toSet()
        require(edit.originalIds != null && ids.size <= MAX_ATTACHMENTS && expected.size == ids.size &&
            ids.all(id::matches) && (edit.text.isNotBlank() || ids.isNotEmpty()))
        // A second device may have attached files since the editor was opened. Also recover
        // an interrupted response without submitting the same changes a second time.
        val current = request(edit.post, edit.self, null)
        val existing = current.editFileIds()
        val text = current.getString("message")
        var result = when {
            existing == expected && text == edit.text -> current
            existing != edit.originalIds.toSet() || text != edit.original -> throw EditConflict()
            else -> request(edit.post, edit.self, edit.text, ids)
        }
        // The server can return the same uploads in another order. A partial patch response
        // or an old first read calls for a bounded recheck, never a second write.
        for (attempt in 0..2) {
            if (attempt == 2) delay(200)
            if (attempt > 0) result = request(edit.post, edit.self, null)
            val caption = result.getString("message")
            if (attempt > 0 && caption != edit.text && caption != edit.original) throw EditConflict()
            val files = result.editFileIds()
            if (caption == edit.text && files == expected) {
                // IDs alone prove membership, but the gallery also needs the image metadata.
                val metadata = result.optJSONObject("metadata")?.optJSONArray("files")?.attachments().orEmpty()
                val complete = if (files.isEmpty()) result.optJSONArray("file_ids") != null || attempt > 0
                    else files.all { id -> metadata.any { it.id == id } }
                if (complete || attempt == 2) return fromResponse(result, edit, files)
            } else if (attempt == 2 && caption == edit.text) throw EditFilesRejected()
        }
        throw EditConflict()
    }

    private fun fromResponse(row: JSONObject, edit: EditState, ids: Set<String>): ChatPost {
        val result = row.toPost(edit.post.id, edit.post.channelId)
        val images = ids.filter { it in result.imageIds || it in edit.post.imageIds }
        val documents = result.files.filterNot { it.id in images }.map { file ->
            if (file.name.isNotBlank()) file else edit.files.first { it.id == file.id }
        }
        return result.copy(imageIds = images, files = documents, otherFiles = documents.size)
    }

    suspend fun save(post: ChatPost, self: String, text: String): String {
        require(text.isNotBlank())
        return request(post, self, text).toPost(post.id, post.channelId).text
    }

    private suspend fun request(post: ChatPost, self: String, text: String?, files: List<String>? = null): JSONObject {
        require(allowed(post, self))
        val url = "$SERVER/api/v4/posts/${post.id}"
        val request = Request.Builder().header("Authorization", "Bearer $token")
            .header("Accept", "application/json").header("Cache-Control", "no-store")
        if (text == null) request.url(url)
        else request.url("$url/patch").put(
            JSONObject().put("message", text).apply { if (files != null) put("file_ids", JSONArray(files)) }
                .toString().toRequestBody("application/json".toMediaType())
        )
        val row = JSONObject(execute(request.build()))
        if (row.optString("id") != post.id || row.optString("user_id") != self ||
            row.optString("channel_id") != post.channelId || row.optString("root_id") != post.rootId ||
            row.optLong("delete_at") != 0L || row.optString("type").isNotEmpty() ||
            row.optJSONObject("props")?.optBoolean("from_webhook") == true || row.opt("message") !is String
        ) throw IOException("Invalid edit target")
        if (text != null && files == null && row.getString("message") != text) throw IOException("Edit not confirmed")
        return row
    }
}

internal class EditConflict : IOException()
internal class EditFilesRejected : IOException()

internal data class EditState(
    val post: ChatPost, val self: String, val original: String? = null, val text: String = "",
    val busy: Boolean = true, val error: Notice? = null,
    val originalIds: List<String>? = null, val files: List<Attachment> = emptyList(),
    val conflict: Boolean = false, val filesRejected: Boolean = false,
) {
    val filesChanged get() = originalIds != null && files.map { it.id } != originalIds
    val canAttach get() = !busy && originalIds != null && files.size < MAX_ATTACHMENTS && !conflict
    val canSave get() = !busy && !conflict && (original == null ||
        (text.isNotBlank() || files.isNotEmpty()) && (text != original || filesChanged))
}

// Preserve reactions, subscription state, and thread counts from the destination surface.
internal fun ChatPost.applyEdit(text: String, attachments: ChatPost?): ChatPost =
    if (attachments == null) copy(text = text, edited = true, linkPreview = null)
    else copy(text = text, edited = true, linkPreview = null, caption = attachments.caption,
        imageIds = attachments.imageIds, files = attachments.files, otherFiles = attachments.otherFiles)

/** The edit belongs to the login, independent of recycled rows and unsent composer drafts. */
internal class PostEditor(
    private val scope: CoroutineScope, private val api: MattermostEdits, private val io: CoroutineDispatcher,
    private val expired: () -> Unit, val attachments: AttachmentReader? = null,
    private val savedFiles: ((ChatPost) -> Unit)? = null, private val saved: (ChatPost, String) -> Unit,
) {
    private val changes = MutableStateFlow<EditState?>(null)
    val state = changes.asStateFlow()
    private var job: Job? = null

    fun allowed(post: ChatPost, self: String) = api.allowed(post, self)

    fun open(post: ChatPost, self: String) {
        if (!allowed(post, self) || job?.isActive == true || changes.value != null) return
        submit(EditState(post, self))
    }

    fun change(text: String) {
        val edit = changes.value ?: return
        if (!edit.busy) changes.value = edit.copy(text = text, error = null)
    }

    fun attach(id: String, file: Attachment): Boolean {
        val edit = changes.value?.takeIf { it.post.id == id && it.canAttach } ?: return false
        if (edit.files.none { it.id == file.id }) changes.value = edit.copy(files = edit.files + file, error = null)
        return true
    }

    fun detach(id: String) {
        val edit = changes.value ?: return
        if (!edit.busy) changes.value = edit.copy(files = edit.files.filterNot { it.id == id }, error = null)
    }

    fun close() {
        val id = changes.value?.post?.id ?: return
        attachments?.let { reader ->
            reader.pending.value.filter { it.editId == id }.forEach { reader.remove(it.key) }
        }
        if (changes.value?.original == null) job?.cancel()
        changes.value = null
    }

    fun confirm() {
        val edit = changes.value ?: return
        if (!edit.canSave || attachments?.pending?.value?.any { it.editId == edit.post.id } == true) return
        submit(edit.copy(busy = true, error = null))
    }

    private fun submit(edit: EditState) {
        changes.value = edit
        job = scope.launch {
            try {
                if (edit.original == null) {
                    changes.value = withContext(io) { api.load(edit) }
                } else if (edit.filesChanged || edit.text.isBlank()) {
                    val updated = withContext(io) { api.saveFiles(edit) }
                    changes.value = null
                    if (savedFiles != null) savedFiles.invoke(updated) else saved(updated, updated.text)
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
                    changes.value = edit.copy(busy = false, error = error,
                        conflict = e is EditConflict || e is EditFilesRejected, filesRejected = e is EditFilesRejected)
                    if (e is EditFilesRejected && edit.text != edit.original) saved(edit.post, edit.text)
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
    val reader = editor.attachments
    val items = reader?.pending?.collectAsStateWithLifecycle()?.value.orEmpty().filter { it.editId == edit.post.id }
    AlertDialog(
        onDismissRequest = { if (!saving) editor.close() },
        title = {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(LocalStrings.current.editMessage, Modifier.weight(1f))
                if (reader != null && !loading) key(edit.post.id) {
                    UploadPicker(edit.canAttach, MAX_ATTACHMENTS - edit.files.size - items.size) {
                        reader.addToEdit(edit.post.id, it, editor)
                    }
                }
            }
        },
        text = {
            Column {
                if (edit.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!loading) {
                    if (reader != null) UploadStrip(reader, edit.files, items, saving || edit.conflict, editor::detach) {
                        reader.uploadEdit(it, editor)
                    }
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
                        value = field, onValueChange = ::change, readOnly = saving || edit.conflict,
                        keyboardOptions = messageKeyboardOptions,
                        trailingIcon = { FormatToggle(formatting, !saving && !edit.conflict) { formatting = it } },
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                            .testTag("edit-text").onFocusChanged { focused = it.isFocused },
                        minLines = 2, maxLines = 7,
                    )
                    if (formatting && !saving && !edit.conflict) FormattingBar(field, ::change)
                    if (focused && !saving && !edit.conflict) {
                        EmojiSuggestions(field, ::change)
                        PeopleSuggestions(edit.post.channelId, field, ::change)
                    }
                }
                if (edit.filesRejected) Text(LocalStrings.current.mediaLabel(
                    "Text saved. The server did not confirm the attachment changes.",
                    "Текст сохранён. Сервер не подтвердил изменение вложений."), color = MaterialTheme.colorScheme.error)
                else if (edit.conflict) Text(LocalStrings.current.mediaLabel(
                    "This message changed. Reopen it to edit the latest version.",
                    "Сообщение изменилось. Откройте редактор заново."), color = MaterialTheme.colorScheme.error)
                else edit.error?.let { Text(it.text(LocalStrings.current), color = MaterialTheme.colorScheme.error) }
                if (!loading && edit.originalIds == null) Text(LocalStrings.current.mediaLabel(
                    "The file list is incomplete. Only text can be edited.",
                    "Список вложений неполный. Можно изменить только текст."), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = editor::confirm, modifier = Modifier.testTag("edit-save"),
                enabled = edit.canSave && items.isEmpty()) {
                Text(if (loading) LocalStrings.current.retry else LocalStrings.current.save)
            }
        },
        dismissButton = { TextButton(onClick = editor::close, enabled = !saving) { Text(LocalStrings.current.cancel) } },
    )
}
