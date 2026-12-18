package dev.mmalt

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class FeedPostChange(val id: String, val author: String, val deleted: Boolean, val edited: Boolean)
internal data class FeedReaction(val postId: String, val key: String, val at: Long, val added: Boolean)

internal fun JSONObject.feedReaction(added: Boolean, parent: String = ""): FeedReaction? {
    val id = optString("post_id", parent)
    val key = "${optString("emoji_name")}:${optString("user_id")}"
    if (!threadIdPattern.matches(id) || !validReactionKey(key) || parent.isNotEmpty() && parent != id) return null
    val time = maxOf(optLong("create_at"), optLong("update_at"))
    if (added && (time <= 0 || optLong("delete_at") != 0L)) return null
    return FeedReaction(id, key, time, added)
}

internal data class ReceivedReaction(
    val post: ChatPost, val key: String, val at: Long, val unread: Boolean, val fetchedAt: Long,
) {
    val actor get() = key.substringAfter(':')
    val name get() = key.substringBefore(':')
    val id get() = "${post.id}:$key"
}

// Keep the individual receipts for read state and persistence. One post (including a
// particular reply, not its entire thread) is one row only in the Reactions view.
internal data class ReactionGroup(val entries: List<ReceivedReaction>) {
    val latest = entries.first()
    val post = latest.post
    val unread = entries.any { it.unread }
    val keys = entries.map { it.key }
    val counts = entries.groupingBy { it.name }.eachCount()
    val actors = entries.map { it.actor }.distinct()
}

internal fun List<ReceivedReaction>.groupByPost(): List<ReactionGroup> =
    sortedByDescending { it.at }.groupBy { it.post.id }.values.map(::ReactionGroup)

internal data class ReactionFeedState(
    val entries: List<ReceivedReaction> = emptyList(),
    val names: Map<String, String> = emptyMap(),
    val sync: SyncState = SyncState(),
    val fetchedAt: Long = 0L,
) {
    val unread = entries.count { it.unread }

    fun unread(directory: Directory, teamId: String?): Int {
        if (unread == 0) return unread
        val included = directory.inWorkspace(teamId).channels.mapTo(hashSetOf()) { it.id }
        return entries.count { it.unread && it.post.channelId in included }
    }
}

internal const val FEED_LIMIT = 150
internal const val FEED_KEY = "reactions:received"

// Keep timestamps separately from the per-post reaction keys used by the chat UI.
// Use the same sanitized post codec as threads, storing a popular post only once.
internal fun ReactionFeedState.encodeFeed(self: String): String {
    val posts = entries.distinctBy { it.post.id }.map { ThreadEntry(it.post, activity = it.fetchedAt) }
    val data = JSONObject(ThreadPage(posts, fetchedAt = fetchedAt).serialize()).put("owner", self)
    val rows = JSONArray()
    for (entry in entries) rows.put(JSONArray().put(entry.post.id).put(entry.key).put(entry.at).put(entry.unread))
    return data.put("received", rows).put("actors", JSONObject(names)).toString()
}

internal fun decodeFeed(text: String, self: String, allowed: Set<String>): ReactionFeedState {
    val data = JSONObject(text)
    if (data.optString("owner") != self) return ReactionFeedState()
    val page = parseCachedThread(text, allowed, null, allowReplies = true)
    val byId = page.rows.associateBy { it.post.id }
    val rows = data.getJSONArray("received")
    val actors = data.getJSONObject("actors")
    val entries = buildList {
        for (i in 0 until minOf(FEED_LIMIT, rows.length())) {
            val row = rows.getJSONArray(i)
            val source = byId[row.getString(0)] ?: continue
            val key = row.getString(1)
            if (source.post.userId != self || key !in source.post.reactions || key.substringAfter(':') == self) continue
            add(ReceivedReaction(source.post, key, row.getLong(2), row.getBoolean(3), source.activity))
        }
    }.distinctBy { it.id }
    val names = entries.mapNotNull { entry -> (actors.opt(entry.actor) as? String)?.let { entry.actor to it } }.toMap()
    return ReactionFeedState(entries, names, fetchedAt = page.fetchedAt)
}

internal data class ReactionSnapshot(val post: ChatPost, val times: Map<String, Long>)

// The v12.1 server provides reactions on posts, but no per-author reaction history.
// Fetch one page only. A batch of live IDs may also reference other people's posts.
internal class ReactionFeedApi(private val http: ChatHttp) {
    suspend fun recent(username: String, self: String): List<ReactionSnapshot> {
        val body = JSONObject().put("terms", "from:$username").put("is_or_search", false)
            .put("include_deleted_channels", false).put("page", 0).put("per_page", 60)
        val data = JSONObject(http.request("/posts/search", body.toString()))
        val order = data.getJSONArray("order")
        val posts = data.getJSONObject("posts")
        return buildList {
            for (i in 0 until minOf(order.length(), 60)) {
                val id = order.getString(i)
                val raw = posts.getJSONObject(id)
                if (id != raw.getString("id")) throw JSONException("Mismatched reaction post")
                readPost(raw, self)?.let { add(it) }
            }
        }
    }

    suspend fun batch(ids: Set<String>, self: String): List<ReactionSnapshot> {
        val rows = JSONArray(http.request("/posts/ids", JSONArray(ids).toString()))
        return buildList {
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                if (row.optString("id") in ids) readPost(row, self)?.let { add(it) }
            }
        }
    }

    private fun readPost(row: JSONObject, self: String): ReactionSnapshot? {
        val id = row.getString("id")
        val channel = row.getString("channel_id")
        if (!threadIdPattern.matches(id) || !threadIdPattern.matches(channel) || row.optString("user_id") != self ||
            row.optString("type") == "burn_on_read" || row.optJSONObject("props")?.optBoolean("from_webhook") == true
        ) return null
        val post = row.toPost(id, channel)
        if (post.deleted || post.system || post.reply && post.rootId.isEmpty()) return null
        val rows = row.optJSONObject("metadata")?.optJSONArray("reactions")
        val times = buildMap {
            for (i in 0 until (rows?.length() ?: 0)) {
                val item = rows?.optJSONObject(i)?.feedReaction(true, id) ?: continue
                if (item.key.substringAfter(':') != self) put(item.key, item.at)
            }
        }
        return ReactionSnapshot(post, times)
    }
}
