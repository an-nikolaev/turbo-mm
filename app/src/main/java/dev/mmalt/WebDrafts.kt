package dev.mmalt

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal data class DraftContents(val text: String, val files: List<Attachment>) {
    val fileIds get() = files.map { it.id }
    fun same(other: DraftContents?) = text == other?.text && fileIds == other.fileIds
}

internal data class WebDraft(val target: MessageTarget, val contents: DraftContents, val updated: Long, val extra: Boolean)
internal data class DraftDifference(val target: MessageTarget, val local: DraftContents?, val web: WebDraft?)
internal enum class WebIssue { Unsupported, Failed, Changed, Network, Access, InvalidResponse, Storage, NoTeam }
internal data class DraftProblem(val issue: WebIssue, val httpStatus: Int? = null, val field: String? = null)
internal data class WebDraftState(
    val differences: List<DraftDifference> = emptyList(), val busy: Boolean = false,
    val issue: WebIssue? = null, val skipped: Int = 0,
    val problems: List<DraftProblem> = emptyList(), val teamsChecked: Int = 0,
)

// Never put response bodies, JSON exceptions, URLs or identifiers in UI diagnostics.
private class InvalidDraft(val field: String) : IOException()
private class NoDraftTeam : IOException()
private class DraftStorageFailure : IOException()
private fun Exception.problem(): DraftProblem = when (this) {
    is ChatHttpException -> DraftProblem(when (status) {
        404, 501 -> WebIssue.Unsupported
        403 -> WebIssue.Access
        else -> WebIssue.Failed
    }, status)
    is NoDraftTeam -> DraftProblem(WebIssue.NoTeam)
    is DraftStorageFailure -> DraftProblem(WebIssue.Storage)
    is InvalidDraft -> DraftProblem(WebIssue.InvalidResponse, field = field)
    is org.json.JSONException -> DraftProblem(WebIssue.InvalidResponse, field = "JSON")
    is IOException -> DraftProblem(WebIssue.Network)
    else -> DraftProblem(WebIssue.Failed)
}

internal data class DraftSnapshot(
    val rows: Map<MessageTarget, WebDraft>,
    val checked: Set<String>,
    val problems: List<DraftProblem>,
) {
    fun covers(channel: ChatChannel) = when (channel.kind) {
        ChannelKind.Direct, ChannelKind.Group -> checked.isNotEmpty()
        else -> channel.teamId in checked
    }
}

internal class DraftApi(private val api: AccountApi) {
    private fun decode(row: JSONObject, self: String): WebDraft {
        val channel = row.optString("channel_id")
        val root = if (row.isNull("root_id")) "" else row.optString("root_id")
        if (row.opt("user_id") != self) throw InvalidDraft("user_id")
        if (!threadIdPattern.matches(channel)) throw InvalidDraft("channel_id")
        if (root.isNotEmpty() && !threadIdPattern.matches(root)) throw InvalidDraft("root_id")
        val metadata = row.optJSONObject("metadata")?.optJSONArray("files")?.attachments()?.associateBy { it.id }.orEmpty()
        val ids = if (row.isNull("file_ids")) JSONArray() else row.optJSONArray("file_ids") ?: throw InvalidDraft("file_ids")
        val files = List(ids.length()) { index ->
            val id = ids.opt(index) as? String ?: throw InvalidDraft("file_ids")
            if (!threadIdPattern.matches(id)) throw InvalidDraft("file_ids")
            metadata[id] ?: Attachment(id, "")
        }
        // Do not replace an advanced web draft (priority, plugin data, custom type) with a plain one.
        val extra = (!row.isNull("type") && row.optString("type").isNotBlank()) ||
            listOf("props", "priority").any { !row.isNull(it) && row.optJSONObject(it)?.length() != 0 } ||
            files.size > MAX_ATTACHMENTS
        val updated = row.optLong("update_at")
        if (updated <= 0L) throw InvalidDraft("update_at")
        val message = row.opt("message") as? String ?: throw InvalidDraft("message")
        return WebDraft(MessageTarget(channel, root), DraftContents(message, files), updated, extra)
    }

    private suspend fun teamDrafts(
        self: String, team: String, channels: Map<String, ChatChannel>, selected: MessageTarget?,
    ): List<WebDraft> {
        val body = api.get("/users/$self/teams/$team/drafts").trim()
        // Go's JSON encoder emits null for a nil slice. Malformed and empty bodies are not an empty remote.
        if (body == "null") return emptyList()
        val rows = JSONArray(body)
        return buildList {
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: throw InvalidDraft("draft")
                if (row.optLong("delete_at") > 0) continue
                val id = row.opt("channel_id") as? String ?: throw InvalidDraft("channel_id")
                if (!threadIdPattern.matches(id)) throw InvalidDraft("channel_id")
                val channel = channels[id] ?: continue
                if (channel.kind != ChannelKind.Direct && channel.kind != ChannelKind.Group && channel.teamId != team) continue
                if (selected != null && id != selected.channelId) continue
                val draft = decode(row, self)
                if (selected == null || draft.target == selected) add(draft)
            }
        }
    }

    suspend fun list(directory: Directory, selected: MessageTarget? = null, partial: Boolean = false): DraftSnapshot {
        val channels = directory.channels.associateBy { it.id }
        val all = directory.channels.map { it.teamId }.filter(threadIdPattern::matches).distinct()
        val teams = if (selected == null) all else {
            val channel = channels[selected.channelId] ?: throw NoDraftTeam()
            // Each team list also includes all direct and group conversations.
            when (channel.kind) {
                ChannelKind.Direct, ChannelKind.Group -> all
                else -> all.filter { it == channel.teamId }
            }
        }
        if (teams.isEmpty() || !threadIdPattern.matches(directory.selfId)) throw NoDraftTeam()
        val checked = mutableSetOf<String>()
        val problems = mutableListOf<DraftProblem>()
        val result = mutableMapOf<MessageTarget, WebDraft>()
        for ((index, team) in teams.withIndex()) {
            // Commit only complete team responses. Otherwise an unread record could look safe to overwrite.
            val drafts = try {
                teamDrafts(directory.selfId, team, channels, selected)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is ChatHttpException && e.status == 401) throw e
                if (!partial && (selected == null || index == teams.lastIndex)) throw e
                problems += e.problem()
                continue
            }
            checked += team
            for (draft in drafts) {
                if ((result[draft.target]?.updated ?: -1L) < draft.updated) result[draft.target] = draft
            }
            if (selected != null) break
        }
        return DraftSnapshot(result, checked, problems)
    }

    suspend fun upload(target: MessageTarget, value: DraftContents, self: String) {
        require(threadIdPattern.matches(target.channelId) && (target.rootId.isEmpty() || threadIdPattern.matches(target.rootId)))
        // Mattermost treats an empty message as DELETE even if file_ids is non-empty.
        require(value.text.isNotBlank())
        require(value.files.size <= MAX_ATTACHMENTS && value.fileIds.all(threadIdPattern::matches))
        val json = JSONObject().put("channel_id", target.channelId).put("root_id", target.rootId)
            .put("message", value.text).put("file_ids", JSONArray(value.fileIds))
        val result = decode(JSONObject(api.post("/drafts", json.toString())), self)
        if (result.target != target || !value.same(result.contents)) throw InvalidDraft("confirmation")
    }
}

// Explicit, on-demand two-way sync. An absent record is never a request to delete the other copy.
internal class WebDrafts(
    private val scope: CoroutineScope, private val api: DraftApi, private val composer: MessageComposer,
    private val expire: () -> Unit, private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val updates = MutableStateFlow(WebDraftState())
    val state = updates.asStateFlow()
    private var work: Job? = null
    private var directory = Directory()

    fun updateDirectory(value: Directory) {
        if (directory.selfId != value.selfId || directory.channels.map { it.id }.toSet() != value.channels.map { it.id }.toSet()) {
            work?.cancel()
            updates.value = WebDraftState()
        }
        directory = value
    }

    fun refresh() = process(emptyList())

    fun process(choices: List<Pair<DraftDifference, Boolean>>) {
        if (updates.value.busy) return
        if (choices.any { it.first !in updates.value.differences } ||
            choices.size > 1 && choices.any { it.second || it.first.local != null }) {
            updates.value = WebDraftState(issue = WebIssue.Changed)
            return
        }
        updates.value = updates.value.copy(busy = true)
        work = scope.launch {
            try {
                val owner = directory
                val queue = try {
                    composer.outbox?.pendingTargets().orEmpty()
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    throw DraftStorageFailure()
                }
                val upload = choices.singleOrNull()?.takeIf { it.second }?.first
                if (upload != null) {
                    uploadChecked(owner, upload)
                    updates.value = updates.value.copy(busy = false, differences = updates.value.differences - upload)
                    return@launch
                }
                val snapshot = withContext(io) { api.list(owner, partial = true) }
                val remote = snapshot.rows
                val local = composer.drafts.value
                if (local.loading || local.failed) throw DraftStorageFailure()
                val allowed = owner.channels.filter(snapshot::covers).mapTo(hashSetOf()) { it.id }
                val differences = mutableListOf<DraftDifference>()
                var skipped = 0
                val targets = local.items.keys + remote.keys + choices.map { it.first.target }
                for (target in targets) {
                    val web = remote[target]
                    if (target.channelId !in allowed) continue
                    if (web?.extra == true || target in queue) {
                        skipped++
                        continue
                    }
                    val draft = composer.draftForSync(target)
                    if (draft == null) { skipped++; continue }
                    val phone = draft.takeIf { it.text.isNotBlank() || it.files.isNotEmpty() }
                    if (phone != null && phone.text.isBlank() && web == null) { skipped++; continue }
                    val choice = choices.firstOrNull { it.first.target == target }
                    if (choice != null && web == null) throw DraftChanged()
                    if (phone == null && web == null || phone?.same(web?.contents) == true) continue
                    val diff = DraftDifference(target, phone, web)
                    if (choice == null) { differences += diff; continue }
                    if (diff != choice.first) throw DraftChanged()
                    if (!composer.importDraft(target, draft, checkNotNull(web).contents)) throw DraftChanged()
                }
                updates.value = WebDraftState(differences, skipped = skipped,
                    issue = snapshot.problems.firstOrNull()?.issue, problems = snapshot.problems,
                    teamsChecked = snapshot.checked.size)
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val code = (error as? ChatHttpException)?.status
                if (code == 401) { expire(); return@launch }
                val problem = if (error is DraftChanged) DraftProblem(WebIssue.Changed) else error.problem()
                updates.value = WebDraftState(issue = problem.issue, problems = listOf(problem))
            }
        }
    }

    private suspend fun uploadChecked(owner: Directory, item: DraftDifference) {
        val target = item.target
        val value = item.local ?: throw DraftChanged()
        if (value.text.isBlank() || item.web?.extra == true || composer.draftForSync(target) != value) throw DraftChanged()
        // The server has no conditional POST. Re-read just this team immediately before upload.
        val current = withContext(io) { api.list(owner, target).rows[target] }
        if (current != item.web || composer.draftForSync(target) != value) throw DraftChanged()
        withContext(io) { api.upload(target, value, owner.selfId) }
        if (composer.draftForSync(target) != value) throw DraftChanged()
    }

    private class DraftChanged : Exception()
}
