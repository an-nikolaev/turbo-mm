package dev.mmalt

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal val threadIdPattern = Regex("[a-zA-Z0-9]{26}")

internal data class ThreadEntry(
    val post: ChatPost,
    val activity: Long = post.createdAt,
    val unread: Int = 0,
    val mentions: Int = 0,
    val teamId: String = "",
    val viewedAt: Long? = null,
)

// Detail pages contain the root first, then replies from newest to oldest.
// List pages contain followed roots ordered by the most recent reply.
internal data class ThreadPage(
    val rows: List<ThreadEntry>,
    val next: String? = null,
    val fetchedAt: Long = System.currentTimeMillis(),
    val names: Map<String, String> = emptyMap(),
) {
    fun append(older: ThreadPage, detail: Boolean): ThreadPage {
        val merged = if (detail) listOf(older.rows.first()) + rows.drop(1) + older.rows.drop(1)
            else rows + older.rows
        return copy(rows = merged.distinctBy { it.post.id }, next = older.next)
    }

    fun refreshWith(latest: ThreadPage): ThreadPage {
        // A server request is bounded at 200 rows. Reattach only a contiguous older tail.
        val overlap = latest.next?.let { id -> rows.indexOfFirst { it.post.id == id } } ?: -1
        if (overlap < 0 || overlap == rows.lastIndex) return latest.copy(names = names)
        val joined = (latest.rows + rows.drop(overlap + 1)).distinctBy { it.post.id }
        return latest.copy(rows = joined, next = next, names = names)
    }

    fun replaceWindow(start: Int, page: ThreadPage, detail: Boolean): ThreadPage {
        // Preserve the newer prefix. The thread endpoint also repeats the root on every page.
        val prefix = if (detail) listOf(page.rows.first()) + rows.drop(1).take(start) else rows.take(start)
        val suffix = if (detail) page.rows.drop(1) else page.rows
        val window = page.copy(rows = (prefix + suffix).distinctBy { it.post.id }, fetchedAt = fetchedAt)
        return refreshWith(window)
    }
}

internal class ThreadApi(private val http: ChatHttp) {
    suspend fun followed(team: String, allowed: Set<String>, before: String?, size: Int): ThreadPage {
        require(threadIdPattern.matches(team) && (before == null || threadIdPattern.matches(before)))
        val path = "/users/me/teams/$team/threads?per_page=$size&threadsOnly=true" +
            (before?.let { "&before=$it" } ?: "")
        val data = JSONObject(http.request(path, null))
        val entries = if (data.has("threads") && data.isNull("threads")) JSONArray() else data.getJSONArray("threads")
        var cursor: String? = null
        val rows = buildList {
            for (i in 0 until entries.length()) {
                val item = entries.getJSONObject(i)
                val id = item.getString("id")
                if (!threadIdPattern.matches(id) || id == before) throw JSONException("Invalid thread cursor")
                cursor = id
                if (item.optLong("delete_at") != 0L || item.isNull("post")) continue
                val raw = item.getJSONObject("post")
                val channelId = raw.getString("channel_id")
                if (channelId !in allowed) continue
                if (raw.getString("id") != id) throw JSONException("Mismatched thread")
                val post = raw.toPost(id, channelId)
                if (post.deleted || post.reply || post.following == false) continue
                add(ThreadEntry(
                    post.copy(replyCount = item.optInt("reply_count", post.replyCount).coerceAtLeast(0), following = true)
                        .withParticipants(item.optJSONArray("participants")),
                    item.optLong("last_reply_at").coerceAtLeast(post.createdAt),
                    item.optInt("unread_replies").coerceAtLeast(0),
                    item.optInt("unread_mentions").coerceAtLeast(0),
                    team,
                    item.optLong("last_viewed_at", -1).takeIf { it >= 0 },
                ))
            }
        }
        // Advance on the raw page even when the last row is a deleted or inaccessible thread.
        return ThreadPage(rows, cursor.takeIf { entries.length() >= size })
    }

    // Unlike the post endpoint, this requires an active thread membership (404 if not followed).
    suspend fun membership(team: String, channel: String, root: String): ThreadEntry {
        require(threadIdPattern.matches(team) && threadIdPattern.matches(root))
        val response = JSONObject(http.request("/users/me/teams/$team/threads/$root", null))
        val post = response.getJSONObject("post")
        if (response.getString("id") != root || post.getString("id") != root ||
            post.getString("channel_id") != channel || response.optLong("delete_at") > 0 ||
            post.optLong("delete_at") > 0 || post.optString("root_id").isNotBlank()) {
            throw JSONException("Invalid thread membership")
        }
        if (post.opt("is_following") == false) throw ChatHttpException(404)
        val original = post.toPost(root, channel)
        return ThreadEntry(
            original.copy(following = true, replyCount = response.optInt("reply_count", original.replyCount)),
            response.getLong("last_reply_at"),
            response.getInt("unread_replies").coerceAtLeast(0),
            response.optInt("unread_mentions").coerceAtLeast(0), team,
            response.getLong("last_viewed_at").takeIf { it >= 0 } ?: throw JSONException("Invalid read cursor"),
        )
    }

    suspend fun detail(channelId: String, root: String, olderThan: ChatPost?, size: Int): ThreadPage {
        require(threadIdPattern.matches(root) && threadIdPattern.matches(channelId))
        val cursor = olderThan?.let {
            require(threadIdPattern.matches(it.id) && it.createdAt > 0 && it.rootId == root)
            "&fromPost=${it.id}&fromCreateAt=${it.createdAt}"
        }.orEmpty()
        val path = "/posts/$root/thread?collapsedThreads=true&direction=up&perPage=$size$cursor"
        val data = JSONObject(http.request(path, null))
        if (data.optLong("first_inaccessible_post_time") > 0) throw ChatHttpException(404)
        val posts = data.getJSONObject("posts")
        fun post(id: String): ChatPost {
            val raw = posts.getJSONObject(id)
            if (!threadIdPattern.matches(id) || raw.getString("id") != id || raw.getString("channel_id") != channelId) {
                throw JSONException("Foreign thread post")
            }
            return raw.toPost(id, channelId)
        }
        val original = post(root)
        if (original.deleted || original.reply) throw ChatHttpException(404)
        val order = data.getJSONArray("order")
        val replies = buildList {
            for (i in 0 until order.length()) {
                val id = order.getString(i)
                if (id == root) continue
                val reply = post(id)
                if (reply.rootId != root || reply.id == olderThan?.id) throw JSONException("Unexpected reply")
                if (!reply.deleted) {
                    val edit = posts.getJSONObject(id).optLong("edit_at")
                    add(ThreadEntry(reply, activity = maxOf(reply.createdAt, edit)))
                }
            }
        }.distinctBy { it.post.id }.sortedWith(compareByDescending<ThreadEntry> { it.post.createdAt }.thenByDescending { it.post.id })
        val next = if (data.optBoolean("has_next", replies.size >= size)) replies.lastOrNull()?.post?.id else null
        return ThreadPage(listOf(ThreadEntry(original)) + replies, next)
    }
}

// Room and thread snapshots can both hold the same post. Keep only the cursor and
// structural data for a deleted post or a message that must disappear after reading.
internal fun ChatPost.withoutHiddenContent(): ChatPost =
    if (!deleted && caption != PostCaption.Disappearing) this
    else ChatPost(id, channelId, userId, "", createdAt, reply = reply, deleted = deleted, rootId = rootId,
        caption = caption)

// Store only fields used by the UI. No raw post props, participant profiles or ephemeral payloads.
internal fun ThreadPage.serialize(): String {
    val array = JSONArray()
    val authors = JSONObject()
    var cursor = next
    var bytes = 0
    for (row in rows) {
        val p = row.post.withoutHiddenContent()
        val item = JSONObject().put("id", p.id).put("channel", p.channelId).put("user", p.userId)
            .put("created", p.createdAt).put("text", p.text).put("author", p.authorOverride)
            .put("edited", p.edited).put("system", p.system).put("root", p.rootId)
            .put("count", p.replyCount).put("images", JSONArray(p.imageIds))
            .put("reactions", JSONArray(p.reactions))
            .put("priority", p.priority?.name)
            .put("following", p.following)
            .put("caption", p.caption?.name).put("otherFiles", p.otherFiles)
            .put("files", JSONArray(p.files.map { it.toJson() }))
            .put("preview", p.linkPreview)
            .put("participants", JSONArray(p.participantIds)).put("people", p.participantCount)
            .put("at", row.activity).put("unread", row.unread).put("mentions", row.mentions)
            .put("team", row.teamId).put("viewed", row.viewedAt)
        if (p.deleted) item.put("deleted", true)
        if (p.cardsJson != null) item.put("cards", p.cardsJson)
        if (p.webhook) item.put("webhook", true).put("icon", p.iconUrl)
        bytes += item.toString().toByteArray().size
        if (bytes > 3_000_000 && array.length() >= 2) {
            cursor = array.getJSONObject(array.length() - 1).getString("id")
            break
        }
        array.put(item)
        names[p.userId]?.let { authors.put(p.userId, it) }
    }
    return JSONObject().put("posts", array).put("fetched", fetchedAt).put("before", cursor)
        .put("names", authors).toString()
}

internal fun parseCachedThread(text: String, allowed: Set<String>, root: String?, allowReplies: Boolean = false): ThreadPage {
    val data = JSONObject(text)
    val entries = data.getJSONArray("posts")
    val names = mutableMapOf<String, String>()
    val authors = data.getJSONObject("names")
    val rows = buildList {
        for (index in 0 until entries.length()) {
            val row = entries.getJSONObject(index)
            val channel = row.getString("channel")
            if (channel !in allowed) continue
            val id = row.getString("id")
            val parent = row.getString("root")
            if (!threadIdPattern.matches(id) || (root == null && parent.isNotEmpty() &&
                    !(allowReplies && threadIdPattern.matches(parent))) ||
                (root != null && if (index == 0) id != root || parent.isNotEmpty() else parent != root)
            ) throw JSONException("Invalid saved thread")
            val images = row.getJSONArray("images")
            val user = row.getString("user")
            val webhook = row.optBoolean("webhook")
            if (authors.has(user)) names[user] = authors.getString(user)
            val post = ChatPost(id, channel, user, row.getString("text"), row.getLong("created"),
                edited = row.getBoolean("edited"), reply = parent.isNotEmpty(), system = row.getBoolean("system"),
                authorOverride = row.getString("author"), rootId = parent, replyCount = row.getInt("count"),
                imageIds = List(images.length()) { images.getString(it) }.filter(threadIdPattern::matches),
                reactions = row.optJSONArray("reactions")?.let { keys ->
                    List(keys.length()) { keys.getString(it) }.filter(::validReactionKey).distinct()
                }.orEmpty(), following = row.opt("following") as? Boolean,
                caption = PostCaption.entries.find { it.name == row.optString("caption") },
                priority = MessagePriority.entries.find { it.name == row.optString("priority") },
                otherFiles = row.optInt("otherFiles").coerceAtLeast(0),
                files = row.optJSONArray("files")?.attachments().orEmpty(),
                linkPreview = row.opt("preview") as? String,
                deleted = row.optBoolean("deleted"),
                cardsJson = row.opt("cards") as? String,
                webhook = webhook,
                iconUrl = if (webhook) (row.opt("icon") as? String)?.let(::webhookIconUrl) else null,
                participantIds = row.optJSONArray("participants")?.let { ids ->
                    List(minOf(3, ids.length())) { ids.optString(it) }.filter(threadIdPattern::matches).distinct()
                }.orEmpty(),
                participantCount = row.optInt("people").coerceAtLeast(0)).withoutHiddenContent()
            add(ThreadEntry(post, row.getLong("at"), row.getInt("unread"), row.getInt("mentions"),
                row.optString("team"), row.optLong("viewed", -1).takeIf { it >= 0 }))
        }
    }
    if (root != null && rows.firstOrNull()?.post?.id != root) throw JSONException("Missing saved root")
    val cursor = data.optString("before").takeIf(threadIdPattern::matches)
    return ThreadPage(rows, cursor, data.getLong("fetched"), names)
}
