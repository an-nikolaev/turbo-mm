package dev.mmalt

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

internal data class DraftPreview(
    val target: MessageTarget,
    val text: String,
    val files: List<String>,
    val updatedAt: Long,
    val issue: SendIssue?,
    val priority: MessagePriority? = null,
)

internal data class DraftIndex(
    val items: Map<MessageTarget, DraftPreview> = emptyMap(),
    val loading: Boolean = true,
    val failed: Boolean = false,
)

internal data class StoredDraft(val draft: MessageDraft, val updatedAt: Long = 0L) {
    fun preview(target: MessageTarget): DraftPreview? {
        if (draft.text.isBlank() && draft.files.isEmpty()) return null
        return DraftPreview(target, draft.text.take(500), draft.files.map { it.name }, updatedAt, draft.issue, draft.priority)
    }
}

// Decode the same payload for the preview and the actual editor, including old drafts without a date.
internal suspend fun FeatureCache.readDraft(target: MessageTarget): StoredDraft? {
    val json = read(target.key)?.let(::JSONObject) ?: return null
    val pending = json.optString("pending").takeIf { it.isNotBlank() }
    val at = json.optLong("scheduled_at").takeIf { it > 0L && pending != null }
    val priority = if (json.isNull("priority")) null else {
        require(target.rootId.isEmpty() && at == null)
        requireNotNull(MessagePriority.parse(json.getString("priority")))
    }
    val files = json.optJSONArray("files") ?: JSONArray()
    val draft = MessageDraft(json.getString("text"), pendingId = pending, scheduledAt = at, priority = priority,
        files = List(files.length()) { checkNotNull(files.getJSONObject(it).toAttachment()) },
        issue = when {
            at != null -> SendIssue.ScheduleUnknown
            pending != null -> SendIssue.Unconfirmed
            else -> null
        })
    return StoredDraft(draft, json.optLong("updated_at"))
}

private val draftKey = Regex("thread:([a-zA-Z0-9]+):draft:([a-zA-Z0-9]*)")

internal suspend fun FeatureCache.readDraftIndex(channelIds: Set<String>): DraftIndex {
    val items = mutableMapOf<MessageTarget, DraftPreview>()
    var failed = false
    for (key in draftKeys()) {
        val (channel, root) = draftKey.matchEntire(key)?.destructured ?: continue
        if (channel !in channelIds) continue
        val target = MessageTarget(channel, root)
        try {
            readDraft(target)?.preview(target)?.let { items[target] = it }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // One broken record must not hide the other drafts or clear the original payload.
            failed = true
        }
    }
    return DraftIndex(items, loading = false, failed = failed)
}
