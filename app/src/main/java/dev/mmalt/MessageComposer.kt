package dev.mmalt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal data class MessageTarget(val channelId: String, val rootId: String = "") {
    // Room checks channel membership on writes and removes this namespace on access loss.
    val key get() = "thread:$channelId:draft:$rootId"
}

internal data class SentMessage(val target: MessageTarget, val postId: String)

internal enum class MessagePriority(val wire: String) {
    Important("important"), Urgent("urgent");

    companion object {
        fun parse(value: String) = entries.firstOrNull { it.wire == value }
    }
}

internal fun interface MessageSender {
    suspend fun send(target: MessageTarget, text: String, pendingId: String): String

    suspend fun lookup(item: Outgoing): DeliveryReceipt? = null

    suspend fun send(
        target: MessageTarget, text: String, pendingId: String, fileIds: List<String>, priority: MessagePriority? = null,
    ): String {
        require(fileIds.isEmpty() && priority == null)
        return send(target, text, pendingId)
    }
}

internal class MattermostSender(
    private val token: String,
    private val execute: suspend (Request) -> String,
) : MessageSender {
    private val id = Regex("[a-zA-Z0-9]{26}")

    override suspend fun send(target: MessageTarget, text: String, pendingId: String) =
        send(target, text, pendingId, emptyList())

    override suspend fun send(
        target: MessageTarget, text: String, pendingId: String, fileIds: List<String>, priority: MessagePriority?,
    ): String {
        require(id.matches(target.channelId) && (target.rootId.isEmpty() || id.matches(target.rootId)))
        require((text.isNotBlank() || fileIds.isNotEmpty()) && pendingId.isNotBlank() && fileIds.all(id::matches))
        val body = JSONObject().put("channel_id", target.channelId).put("message", text)
            .put("pending_post_id", pendingId)
        if (target.rootId.isNotEmpty()) body.put("root_id", target.rootId)
        if (fileIds.isNotEmpty()) body.put("file_ids", JSONArray(fileIds))
        if (priority != null) {
            require(target.rootId.isEmpty() && !text.isSlashCommand())
            body.put("metadata", JSONObject().put("priority", JSONObject().put("priority", priority.wire)))
        }
        val request = Request.Builder().url("$SERVER/api/v4/posts")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType()).oneShot()).build()
        val result = JSONObject(execute(request))
        if (!id.matches(result.optString("id")) || result.optString("channel_id") != target.channelId ||
            (if (result.isNull("root_id")) "" else result.optString("root_id")) != target.rootId)
            throw IOException("Unconfirmed post")
        if (fileIds.isNotEmpty()) {
            val ids = result.receiptFiles()
            if (ids == null || ids.size != fileIds.size || ids != fileIds.toSet()) throw IOException("Unconfirmed files")
        }
        return result.getString("id")
    }

    // Read-only recovery also works after process death when no socket event was seen.
    override suspend fun lookup(item: Outgoing): DeliveryReceipt? {
        val file = item.files.firstOrNull()?.id?.takeIf(id::matches) ?: return null
        suspend fun get(path: String) = JSONObject(execute(Request.Builder().url("$SERVER/api/v4$path")
            .header("Authorization", "Bearer $token").header("Accept", "application/json")
            .header("Cache-Control", "no-store").build()))
        val info = get("/files/$file/info")
        if (info.optString("id") != file) return null
        val postId = info.optString("post_id").takeIf(id::matches) ?: return null
        return get("/posts/$postId").receipt()?.takeIf { it.postId == postId }
    }
}

internal enum class SendIssue { Unconfirmed, Rejected, NoAccess, TooLong, ScheduleUnknown, ScheduleRejected }

internal data class MessageDraft(
    val text: String = "",
    val loading: Boolean = false,
    val sending: Boolean = false,
    val pendingId: String? = null,
    val issue: SendIssue? = null,
    val storageError: Boolean = false,
    val files: List<Attachment> = emptyList(),
    val scheduledAt: Long? = null,
    val priority: MessagePriority? = null,
) {
    val fileIds get() = files.map { it.id }
    val locked get() = loading || sending || issue == SendIssue.ScheduleUnknown
    val canSend get() = !loading && !sending && (text.isNotBlank() || files.isNotEmpty())
}

/** Session-owned, one independent editor per channel or thread. Only a user action sends a draft. */
internal class MessageComposer(
    private val scope: CoroutineScope,
    private val cache: FeatureCache,
    private val sender: MessageSender,
    private val expired: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    val commands: SlashCommands? = null,
) {
    private val editors = mutableMapOf<MessageTarget, Editor>()
    private val delivered = MutableSharedFlow<SentMessage>()
    val sent = delivered.asSharedFlow()
    val sentAlbums = (cache as? SentAlbumStore)?.sentAlbums
    val outbox = (cache as? OutboxStore)?.let { Outbox(scope, it, sender, expired, io, delivered::emit) }
    private val previews = MutableStateFlow(DraftIndex())
    val drafts = previews.asStateFlow()
    private var scan: Job? = null
    private var accessible = emptySet<String>()

    fun loadDrafts(channelIds: Set<String>) {
        accessible = channelIds
        scan?.cancel()
        previews.value = previews.value.copy(loading = true, failed = false,
            items = previews.value.items.filterKeys { it.channelId in channelIds })
        scan = scope.launch {
            val stored = try {
                withContext(io) { cache.readDraftIndex(channelIds) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                previews.value = previews.value.copy(loading = false, failed = true)
                return@launch
            }
            // Edits, clears and completed sends can race the scan and the delayed Room write.
            val items = stored.items.filterKeys { it.channelId in accessible }.toMutableMap()
            for ((target, editor) in editors) {
                if (target.channelId !in accessible || editor.state.value.loading || editor.restoreFailed) continue
                val preview = editor.preview()
                if (preview == null) items.remove(target) else items[target] = preview
            }
            previews.value = stored.copy(items = items)
        }
    }

    private inner class Editor(val target: MessageTarget) {
        val jobs = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        val state = MutableStateFlow(MessageDraft(loading = true))
        private val writes = Mutex()
        var save: Job? = null
        var localCommit: Job? = null
        var updatedAt = 0L
        var restoreFailed = false

        fun preview() = StoredDraft(state.value, updatedAt).preview(target)

        fun publish() {
            if (target.channelId !in accessible) return
            val current = previews.value
            val row = preview()
            if (current.items[target] == row) return
            previews.value = current.copy(items = if (row == null) current.items - target
                else current.items + (target to row))
        }

        fun restore() {
            restoreFailed = false
            state.value = MessageDraft(loading = true)
            jobs.launch {
                state.value = try {
                    val stored = withContext(io) { cache.readDraft(target) }
                    updatedAt = stored?.updatedAt ?: 0L
                    stored?.draft ?: MessageDraft()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    restoreFailed = true
                    MessageDraft(storageError = true)
                }
                if (!restoreFailed) publish()
            }
        }

        suspend fun moveToOutbox(item: Outgoing) = writes.withLock {
            checkNotNull(outbox).enqueue(item)
        }

        // Track local writes without waiting for network delivery during a switch.
        fun saveBeforeSend() = jobs.async { persist() }.also { localCommit = it }

        // A server response may already be clearing the pending record.
        suspend fun awaitWrite(): Boolean {
            if (!writes.isLocked) return false
            writes.withLock { }
            return true
        }

        suspend fun persist() = writes.withLock {
            val draft = state.value
            val timestamp = updatedAt
            publish()
            val failed = try {
                withContext(io) {
                    if (draft.text.isEmpty() && draft.files.isEmpty()) cache.remove(target.key)
                    else cache.write(target.key, JSONObject().put("text", draft.text)
                        .put("updated_at", timestamp)
                        .put("scheduled_at", draft.scheduledAt)
                        .put("priority", draft.priority?.wire)
                        .put("files", JSONArray(draft.files.map { it.toJson() }))
                        .put("pending", draft.pendingId).toString())
                    // A one-shot command must be recoverable before execution.
                    if (draft.pendingId != null && draft.text.isSlashCommand() && draft.scheduledAt == null)
                        check(cache.readDraft(target)?.draft?.pendingId == draft.pendingId)
                }
                false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                true
            }
            state.value = state.value.copy(storageError = failed)
        }
    }

    fun open(target: MessageTarget): StateFlow<MessageDraft> {
        val editor = editors.getOrPut(target) { Editor(target).also { it.restore() } }
        if (editor.restoreFailed) editor.restore()
        return editor.state
    }

    suspend fun appendText(target: MessageTarget, text: String): Boolean {
        val current = open(target).first { !it.loading }
        if (current.locked || current.storageError || current.pendingId != null || text.isBlank()) return false
        // A quote appended to a slash command would become arguments to an integration.
        if (current.text.isSlashCommand()) return false
        val next = if (current.text.isEmpty()) text else current.text + "\n\n" + text
        edit(target, next)
        flush(target)
        return editors[target]?.state?.value?.text == next
    }

    suspend fun draftForSync(target: MessageTarget): DraftContents? {
        if (target.channelId !in accessible || outbox?.items?.value?.any { it.target == target } == true) return null
        val draft = open(target).first { !it.loading }
        if (draft.locked || draft.pendingId != null || draft.storageError || draft.issue != null || draft.priority != null) return null
        return DraftContents(draft.text, draft.files)
    }

    suspend fun importDraft(target: MessageTarget, previous: DraftContents, incoming: DraftContents): Boolean {
        if (draftForSync(target) != previous) return false
        val editor = editors[target] ?: return false
        editor.save?.cancel()
        editor.updatedAt = System.currentTimeMillis()
        editor.state.value = MessageDraft(text = incoming.text, files = incoming.files)
        editor.publish()
        // Once visible, the replacement belongs to the editor. Joining an unrelated channel
        // cancels the comparison, but must not interrupt this editor's pending Room write.
        return editor.jobs.async {
            editor.persist()
            val saved = editor.state.value
            !saved.storageError && saved.text == incoming.text && saved.files == incoming.files
        }.also { editor.localCommit = it }.await()
    }

    fun edit(target: MessageTarget, text: String) {
        val editor = editors[target] ?: return
        val old = editor.state.value
        if (old.locked || old.text == text) return
        editor.restoreFailed = false
        editor.state.value = MessageDraft(text = text, storageError = old.storageError, files = old.files, priority = old.priority)
        editor.updatedAt = System.currentTimeMillis()
        if (old.text.isBlank() != text.isBlank()) editor.publish()
        editor.save?.cancel()
        editor.save = editor.jobs.launch {
            delay(150)
            editor.persist()
        }
    }

    fun setPriority(target: MessageTarget, value: MessagePriority?) {
        val editor = editors[target] ?: return
        val draft = editor.state.value
        if (target.rootId.isNotEmpty() || draft.locked || draft.pendingId != null || draft.priority == value ||
            editor.restoreFailed || value != null && draft.text.isSlashCommand()) return
        editor.keepDraft(draft.copy(priority = value), draft.files)
    }

    fun attach(target: MessageTarget, file: Attachment, upload: PendingUpload? = null): Boolean {
        val editor = editors[target] ?: return false
        val draft = editor.state.value
        if (draft.locked || draft.files.size >= MAX_ATTACHMENTS || file.id in draft.fileIds) return false
        editor.keepDraft(draft, draft.files.withUpload(file, upload))
        return true
    }

    fun reorderFiles(target: MessageTarget, files: List<Attachment>) {
        val editor = editors[target] ?: return
        val draft = editor.state.value
        if (!draft.locked && draft.pendingId == null && files.isReorderingOf(draft.files))
            editor.keepDraft(draft, files.toList())
    }

    fun detach(target: MessageTarget, fileId: String) {
        val editor = editors[target] ?: return
        val draft = editor.state.value
        if (!draft.locked && fileId in draft.fileIds)
            editor.keepDraft(draft, draft.files.filterNot { it.id == fileId })
    }

    fun keepUnconfirmedDraft(target: MessageTarget) {
        val editor = editors[target] ?: return
        val draft = editor.state.value
        if (!draft.sending && draft.issue == SendIssue.ScheduleUnknown) editor.keepDraft(draft, draft.files)
    }

    private fun Editor.keepDraft(draft: MessageDraft, files: List<Attachment>) {
        restoreFailed = false
        state.value = if (draft.text.isSlashCommand() && draft.issue == SendIssue.Unconfirmed)
            draft.copy(files = files)
        else MessageDraft(text = draft.text, storageError = draft.storageError, files = files, priority = draft.priority)
        updatedAt = System.currentTimeMillis()
        publish()
        save?.cancel()
        save = jobs.launch { persist() }
    }

    fun flush(target: MessageTarget) {
        val editor = editors[target] ?: return
        if (editor.save?.isActive != true) return
        editor.publish()
        editor.save?.cancel()
        editor.save = editor.jobs.launch { editor.persist() }
    }

    // Called on Main before cancelling the old account's session. Disposal may replace a
    // pending save while Room is working. Wait for local writes only, never for delivery.
    suspend fun flushForSwitch(): Boolean {
        for ((target, editor) in editors.toMap()) {
            val draft = editor.state.value
            if (draft.storageError && !editor.restoreFailed && !draft.sending &&
                editor.save?.isActive != true && editor.localCommit?.isActive != true) {
                // Retry a failed local write, never the send or a failed restore.
                editor.save = editor.jobs.launch { editor.persist() }
            } else flush(target)
        }
        while (true) {
            val pending = editors.values.flatMap { listOfNotNull(it.save, it.localCommit) }
                .filterNot { it.isCompleted }
            if (pending.isNotEmpty()) pending.joinAll()
            else if (editors.values.toList().none { it.awaitWrite() }) {
                return editors.values.none { !it.restoreFailed && it.state.value.storageError }
            }
        }
    }

    fun send(target: MessageTarget, confirmRetry: Boolean = false) {
        val editor = editors[target] ?: return
        val draft = editor.state.value
        if (!draft.canSend || draft.scheduledAt != null || draft.issue == SendIssue.Unconfirmed && !confirmRetry) return
        if (draft.text.isSlashCommand()) {
            val team = commands?.team(target.channelId)
            if (commands == null || team == null || !draft.canRunCommand()) {
                if (draft.issue != SendIssue.Unconfirmed) editor.state.value = draft.copy(issue = SendIssue.Rejected)
                return
            }
            // Commands have no pending_post_id on the server. Persist a local warning before the
            // one-shot request, so even after process death only an explicit retry can repeat it.
            editor.save?.cancel()
            editor.state.value = draft.copy(sending = true, pendingId = UUID.randomUUID().toString(), issue = null)
            val commit = editor.saveBeforeSend()
            editor.jobs.launch {
                commit.await()
                if (editor.state.value.storageError) {
                    editor.state.value = draft.copy(storageError = true)
                    editor.publish()
                    return@launch
                }
                val issue = commands.run(target, team, draft.text)
                editor.state.value = when (issue) {
                    null -> MessageDraft()
                    SendIssue.Unconfirmed -> editor.state.value.copy(sending = false, issue = issue)
                    else -> draft.copy(pendingId = null, issue = issue)
                }
                editor.persist()
            }
            return
        }
        // Reuse the server's short-lived deduplication key only for the unchanged draft.
        val pending = draft.pendingId ?: UUID.randomUUID().toString()
        editor.save?.cancel()
        editor.state.value = draft.copy(sending = true, pendingId = pending, issue = null)
        val commit = if (outbox != null && !confirmRetry) null else editor.saveBeforeSend()
        val sending = editor.jobs.launch {
            if (commit == null) {
                // The durable queue and the draft share one Room transaction, including attachments.
                try {
                    editor.moveToOutbox(Outgoing(pending, target, draft.text, draft.files, System.currentTimeMillis(),
                        priority = draft.priority))
                    editor.state.value = MessageDraft()
                    editor.publish()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    editor.state.value = draft.copy(storageError = true)
                    editor.publish()
                }
                return@launch
            }
            // If the process dies mid-request, restore a warning, never a queued send.
            commit.await()
            val id = try {
                withContext(io) { sender.send(target, draft.text, pending, draft.fileIds, draft.priority) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val issue = when ((e as? ChatHttpException)?.status) {
                    401 -> { expired(); return@launch }
                    403, 404 -> SendIssue.NoAccess
                    413 -> SendIssue.TooLong
                    400, 422, 429 -> SendIssue.Rejected
                    else -> SendIssue.Unconfirmed
                }
                val retry = pending.takeIf { issue == SendIssue.Unconfirmed }
                editor.state.value = editor.state.value.copy(sending = false, pendingId = retry, issue = issue)
                if (retry == null) editor.persist() else editor.publish()
                return@launch
            }
            outbox?.rememberRetry(target, id, draft.fileIds)
            editor.state.value = MessageDraft()
            editor.persist()
            delivered.emit(SentMessage(target, id))
        }
        if (commit == null) editor.localCommit = sending
    }

    fun schedule(target: MessageTarget, reader: ScheduledReader, at: Long) {
        val editor = editors[target] ?: return
        val draft = editor.state.value
        if (!draft.canSend || draft.priority != null || draft.issue == SendIssue.Unconfirmed ||
            draft.text.isSlashCommand() && draft.scheduledAt == null ||
            (draft.scheduledAt != null && draft.scheduledAt != at)) return
        val pending = draft.pendingId ?: UUID.randomUUID().toString().replace("-", "").take(26)
        editor.save?.cancel()
        editor.state.value = draft.copy(sending = true, pendingId = pending, scheduledAt = at, issue = null)
        val commit = editor.saveBeforeSend()
        editor.jobs.launch {
            commit.await()
            try {
                reader.schedule(target, draft, pending, at)
                editor.state.value = MessageDraft()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val status = (e as? ChatHttpException)?.status
                if (status == 401) { expired(); return@launch }
                val issue = when {
                    draft.scheduledAt != null -> SendIssue.ScheduleUnknown
                    status == 403 -> SendIssue.NoAccess
                    status == 413 -> SendIssue.TooLong
                    status in listOf(400, 404, 422, 429, 501) -> SendIssue.ScheduleRejected
                    else -> SendIssue.ScheduleUnknown
                }
                editor.state.value = if (issue == SendIssue.ScheduleUnknown)
                    editor.state.value.copy(sending = false, issue = issue)
                else draft.copy(issue = issue)
            }
            editor.persist()
        }
    }

    fun retain(channelIds: Set<String>) {
        accessible = channelIds
        previews.value = previews.value.copy(items = previews.value.items.filterKeys { it.channelId in channelIds })
        editors.keys.map { it.channelId }.distinct().filterNot { it in channelIds }.forEach(::forget)
    }

    fun forget(channelId: String) {
        commands?.forget(channelId)
        if (channelId in accessible) {
            accessible = accessible - channelId
            previews.value = previews.value.copy(items = previews.value.items.filterKeys { it.channelId != channelId })
        }
        editors.keys.filter { it.channelId == channelId }.forEach { target ->
            val editor = editors.remove(target) ?: return@forEach
            editor.jobs.cancel()
            // A forward may be waiting for the draft while a directory refresh revokes access.
            if (editor.state.value.loading) editor.state.value = MessageDraft(storageError = true)
        }
    }
}
