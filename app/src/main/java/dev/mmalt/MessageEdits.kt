package dev.mmalt

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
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
        val ids = row.editFileIds()?.takeUnless {
            it.isEmpty() && row.isNull("file_ids") && row.optJSONObject("metadata")?.optJSONArray("files") == null &&
                (edit.post.imageIds.isNotEmpty() || edit.post.files.isNotEmpty() || edit.post.otherFiles > 0)
        }
        val ordered = ids?.let { row.filesInDisplayOrder(it) }
        val files = ordered.orEmpty().map { (id, file) ->
            file?.toAttachment() ?: edit.post.files.firstOrNull { it.id == id } ?: Attachment(id, "")
        }
        return edit.copy(original = text, text = text, busy = false, originalIds = ordered?.keys?.toList(), files = files,
            originalWireIds = ids?.toList(), originalMetadataIds = ids?.let { row.metadataOrder(it) })
    }

    private fun JSONObject.metadataOrder(ids: Set<String>): List<String>? =
        filesInDisplayOrder(ids, desktop = false).takeIf { it.values.none { file -> file == null } }?.keys?.toList()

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
        val existing = current.editFileIds() ?: throw EditConflict()
        val text = current.getString("message")
        val retained = edit.originalIds.filter { it in expected }
        val added = ids.filterNot { it in edit.originalIds }
        val moved = ids != retained + added || edit.beforeReorder?.let { it != edit.files } == true
        val currentIds = existing.toList()
        val originalIds = edit.originalWireIds ?: edit.originalIds
        // A drag from desktop or local album order may land on the original metadata order.
        // Its presence alone cannot confirm a write when file_ids still disagree.
        val matchedBefore = edit.originalMetadataIds == ids
        val alreadyMoved = (currentIds == ids && currentIds != originalIds) ||
            ((!matchedBefore || currentIds == ids) && current.metadataOrder(existing) == ids)
        var result = when {
            existing == expected && text == edit.text && (!moved || alreadyMoved || added.isNotEmpty()) -> current
            existing != edit.originalIds.toSet() || text != edit.original -> throw EditConflict()
            moved && currentIds != originalIds -> throw EditConflict()
            else -> {
                // Keep the server's original ID order unless the user moved retained thumbnails.
                val order = if (moved) ids else existing.filter { it in expected } + added
                request(edit.post, edit.self, edit.text, order)
            }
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
                val ordered = result.filesInDisplayOrder(files, desktop = !moved)
                val complete = if (files.isEmpty()) result.optJSONArray("file_ids") != null || attempt > 0
                    else ordered.values.none { it == null }
                if (moved && (ordered.keys.toList() != ids || matchedBefore && files.toList() != ids)) {
                    // Rejection discards the local album. Show exactly what a fresh read would.
                    if (attempt == 2) {
                        val display = result.filesInDisplayOrder(files)
                        throw EditOrderRejected(fromResponse(result, edit, display.keys))
                    }
                } else if (complete || attempt == 2) return fromResponse(result, edit, ordered.keys)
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
internal class EditOrderRejected(val updated: ChatPost) : IOException()

internal data class EditState(
    val post: ChatPost, val self: String, val original: String? = null, val text: String = "",
    val busy: Boolean = true, val error: Notice? = null,
    val originalIds: List<String>? = null, val files: List<Attachment> = emptyList(),
    val conflict: Boolean = false, val filesRejected: Boolean = false, val orderRejected: Boolean = false,
    val beforeReorder: List<Attachment>? = null,
    val originalWireIds: List<String>? = null,
    val originalMetadataIds: List<String>? = null,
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
    private val savedFiles: ((ChatPost) -> Unit)? = null, private val albums: SentAlbumStore? = null,
    private val saved: (ChatPost, String) -> Unit,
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

    fun attach(id: String, file: Attachment, upload: PendingUpload? = null): Boolean {
        val edit = changes.value?.takeIf { it.post.id == id && it.canAttach } ?: return false
        if (edit.files.none { it.id == file.id })
            changes.value = edit.copy(files = edit.files.withUpload(file, upload), error = null,
                beforeReorder = edit.beforeReorder?.withUpload(file, upload))
        return true
    }

    fun reorderFiles(id: String, files: List<Attachment>) {
        val edit = changes.value ?: return
        if (edit.post.id != id || edit.busy || edit.conflict || edit.originalIds == null ||
            attachments?.pending?.value?.any { it.editId == id } == true || !files.isReorderingOf(edit.files)) return
        changes.value = edit.copy(files = files.toList(), error = null, beforeReorder = edit.beforeReorder ?: edit.files)
    }

    fun detach(id: String) {
        val edit = changes.value ?: return
        if (!edit.busy) changes.value = edit.copy(files = edit.files.filterNot { it.id == id }, error = null,
            beforeReorder = edit.beforeReorder?.filterNot { it.id == id })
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

    private fun EditState.withAlbumOrder(): EditState {
        val album = albums?.sentAlbums?.value?.get(post.id) ?: return this
        if (!album.matches(post.channelId, self, originalIds ?: return this)) return this
        val byId = files.associateBy { it.id }
        // Keep originalWireIds intact for the server-side conflict check.
        return copy(originalIds = album.fileIds, files = album.fileIds.map(byId::getValue))
    }

    private suspend fun rememberAlbum(post: ChatPost, ids: List<String>) {
        try {
            albums?.setSentAlbum(post.id, SentAlbum(post.channelId, post.userId, ids))
        } catch (e: Exception) {
            // A local cache failure must not turn a confirmed edit into a retry.
            currentCoroutineContext().ensureActive()
        }
    }

    private fun submit(edit: EditState) {
        changes.value = edit
        job = scope.launch {
            try {
                if (edit.original == null) {
                    changes.value = withContext(io) { api.load(edit) }.withAlbumOrder()
                } else if (edit.filesChanged || edit.text.isBlank()) {
                    val updated = withContext(io) { api.saveFiles(edit) }
                    if (edit.filesChanged) {
                        rememberAlbum(updated, if (edit.files.size > 1) edit.files.map { it.id } else emptyList())
                    }
                    changes.value = null
                    if (savedFiles != null) savedFiles.invoke(updated) else saved(updated, updated.text)
                } else {
                    val updated = withContext(io) { api.save(edit.post, edit.self, edit.text) }
                    changes.value = null
                    saved(edit.post, updated)
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is EditOrderRejected) rememberAlbum(e.updated, emptyList())
                if (e is ChatHttpException && e.status == 401) {
                    changes.value = null
                    expired()
                } else if (e is EditOrderRejected && changes.value === edit) {
                    changes.value = edit.copy(busy = false, conflict = true, orderRejected = true)
                    if (savedFiles != null) savedFiles.invoke(e.updated) else saved(e.updated, e.updated.text)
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
    HoldNoticeWhileEditing()
    val loading = edit.original == null
    val saving = edit.busy && !loading
    val reader = editor.attachments
    val items = reader?.pending?.collectAsStateWithLifecycle()?.value.orEmpty().filter { it.editId == edit.post.id }
    val ui = LocalStrings.current
    Dialog(onDismissRequest = { if (!saving) editor.close() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // This edge-to-edge window owns its status bar independently of the conversation.
        val view = LocalView.current
        val background = MaterialTheme.colorScheme.background
        LaunchedEffect(view, background) {
            val window = (view.parent as? DialogWindowProvider)?.window ?: return@LaunchedEffect
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = background.luminance() > .5f
        }
        Surface(Modifier.fillMaxSize().testTag("edit-screen"), color = background) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (saving) Spacer(Modifier.size(48.dp))
                    else Tool(Glyph.Back, ui.cancel, "edit-cancel", editor::close)
                    Text(ui.editMessage, Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = editor::confirm, modifier = Modifier.testTag("edit-save"),
                        enabled = edit.canSave && items.isEmpty()) {
                        Text(if (loading && !edit.busy) ui.retry else ui.save)
                    }
                }
                if (edit.busy) LinearProgressIndicator(Modifier.fillMaxWidth()) else HorizontalDivider()
                if (loading) EditFeedback(edit)
                else key(edit.post.id) { EditPostBody(editor, edit, items) }
            }
        }
    }
}

@Composable
private fun ColumnScope.EditPostBody(editor: PostEditor, edit: EditState, items: List<PendingUpload>) {
    val reader = editor.attachments
    val readOnly = edit.busy || edit.conflict
    val remaining = MAX_ATTACHMENTS - edit.files.size - items.size
    val allowPhotos = reader != null && edit.canAttach
    val preview = rememberPhotoPreview(allowPhotos, remaining) { reader?.addToEdit(edit.post.id, it, editor) == true }
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val requestFocus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var formatting by remember { mutableStateOf(false) }
    var field by remember { mutableStateOf(TextFieldValue(edit.text, TextRange(edit.text.length))) }
    fun change(value: TextFieldValue) {
        if (value.text != field.text) editor.change(value.text)
        field = value
    }

    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        // Keep a line of text above the tools even with attachments and a tall landscape keyboard.
        val panelHeight = (maxHeight - 48.dp).coerceAtLeast(0.dp)
        Column(Modifier.fillMaxSize()) {
            MessageScale {
                PhotoInput(allowPhotos, remaining, preview) { paste ->
                    BasicTextField(
                        value = field, onValueChange = ::change, readOnly = readOnly,
                        keyboardOptions = messageKeyboardOptions,
                        cursorBrush = SolidColor(colors.primary),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onBackground),
                        modifier = Modifier.fillMaxWidth().weight(1f).testTag("edit-text")
                            .then(paste).focusRequester(requestFocus).onFocusChanged { focused = it.isFocused }
                            .semantics { contentDescription = ui.editMessage }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        decorationBox = { inner ->
                            Box {
                                if (field.text.isEmpty()) Text(ui.message, color = colors.onSurfaceVariant)
                                inner()
                            }
                        },
                    )
                }
                LaunchedEffect(Unit) { if (!readOnly) requestFocus.requestFocus() }
            }
            Column(Modifier.fillMaxWidth().heightIn(max = panelHeight)
                .verticalScroll(rememberScrollState(), reverseScrolling = true).padding(horizontal = 8.dp)) {
                if (reader != null) UploadStrip(reader, edit.files, items, readOnly, editor::detach,
                    onReorder = { editor.reorderFiles(edit.post.id, it) }) { reader.uploadEdit(it, editor) }
                if (focused && !readOnly) {
                    EmojiSuggestions(field, ::change)
                    PeopleSuggestions(edit.post.channelId, field, ::change)
                }
                EditFeedback(edit)
            }
        }
    }
    HorizontalDivider()
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("edit-actions"),
        verticalAlignment = Alignment.CenterVertically) {
        if (reader != null) UploadPicker(edit.canAttach, remaining, preview) {
            reader.addToEdit(edit.post.id, it, editor)
        }
        FormatToggle(formatting, !readOnly) { formatting = it }
        if (formatting && !readOnly) FormattingBar(field, ::change)
    }
}

@Composable
private fun EditFeedback(edit: EditState) {
    val ui = LocalStrings.current
    val error = when {
        edit.orderRejected -> ui.mediaLabel("Attachments saved. The server returned a different order.",
            "Вложения сохранены. Сервер вернул их в другом порядке.")
        edit.filesRejected -> ui.mediaLabel("Text saved. The server did not confirm the attachment changes.",
            "Текст сохранён. Сервер не подтвердил изменение вложений.")
        edit.conflict -> ui.mediaLabel("This message changed. Reopen it to edit the latest version.",
            "Сообщение изменилось. Откройте редактор заново.")
        else -> edit.error?.text(ui)
    }
    val message = Modifier.padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite }
    if (error != null) Text(error, message, color = MaterialTheme.colorScheme.error)
    if (edit.original != null && edit.originalIds == null) Text(ui.mediaLabel(
        "The file list is incomplete. Only text can be edited.",
        "Список вложений неполный. Можно изменить только текст."), message, style = MaterialTheme.typography.bodySmall)
}
