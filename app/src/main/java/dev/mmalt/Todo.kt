package dev.mmalt

import org.json.JSONObject
import java.time.ZonedDateTime
import java.util.UUID

// Never snapshot message text. Only the optional note explicitly written here is private to the device.
internal data class Todo(
    val postId: String, val channelId: String, val createdAt: Long,
    val note: String = "", val dueAt: Long = 0L, val done: Boolean = false,
    val key: String = UUID.randomUUID().toString(),
) {
    fun edit(text: String, due: Long, now: Long = System.currentTimeMillis()): Todo = copy(
        note = text.trim().take(200), dueAt = if (done && due <= now) 0 else due, done = false,
        key = if (done || due != dueAt) UUID.randomUUID().toString() else key,
    )

    fun toggle(now: Long): Todo = copy(
        done = !done, dueAt = if (done && dueAt <= now) 0 else dueAt, key = UUID.randomUUID().toString(),
    )

    fun encode() = JSONObject().put("channel", channelId).put("created", createdAt)
        .put("note", note).put("due", dueAt).put("done", done).put("key", key).toString()

    companion object {
        fun decode(post: String, data: String): Todo? = runCatching {
            val item = JSONObject(data)
            Todo(post, item.getString("channel"), item.getLong("created"), item.getString("note"),
                item.getLong("due"), item.getBoolean("done"), item.getString("key")).takeIf {
                threadIdPattern.matches(post) && threadIdPattern.matches(it.channelId) &&
                    it.key.length == 36 && UUID.fromString(it.key).toString() == it.key && it.dueAt >= 0
            }
        }.getOrNull()
    }
}

internal fun todoTomorrow(now: ZonedDateTime): Long =
    now.toLocalDate().plusDays(1).atTime(9, 0).atZone(now.zone).toInstant().toEpochMilli()

internal fun List<Todo>.pendingReminders(fired: Set<String>): List<Todo> =
    filter { !it.done && it.dueAt > 0 && it.key !in fired }.sortedBy { it.dueAt }

internal suspend fun TodoController.cachedPreview(item: Todo, ui: UiStrings): String? {
    suspend fun visible(id: String) = preview(id)?.takeIf {
        it.channelId == item.channelId && it.id == id && !it.deleted && it.caption != PostCaption.Disappearing
    }
    val post = visible(item.postId) ?: return null
    if (post.rootId.isNotEmpty() && visible(post.rootId) == null) return null
    return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
        readMarkdown(post.displayText(ui).take(400)).preview
    }
}
