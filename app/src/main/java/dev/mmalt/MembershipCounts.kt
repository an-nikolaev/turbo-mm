package dev.mmalt

import org.json.JSONArray
import org.json.JSONObject

// Use events only after a directory fetch on this same connection. Keep no body
// or author. If the stream breaks, a post is deleted, or an interval overflows,
// leave the aggregate untouched until a fresh page establishes the boundary.
internal class LiveMembership {
    private class Window(val after: Long, val posts: MutableList<ChatPost> = mutableListOf())
    private val heads = hashMapOf<String, Long>()
    private val windows = linkedMapOf<String, Window>()

    fun clear() {
        heads.clear()
        windows.clear()
    }

    fun baseline(directory: Directory) {
        heads.clear()
        directory.channels.associateTo(heads) { it.id to it.updatedAt }
        windows.entries.removeAll { (id, window) ->
            val head = heads[id]
            head == null || head > (window.posts.firstOrNull()?.createdAt ?: 0L)
        }
    }

    fun record(event: LiveEvent.Change) {
        val id = event.channelId ?: return
        val change = event.postChange ?: return
        val previous = heads[id] ?: return
        if (change.deleted) {
            windows.remove(id)
            heads.remove(id)
            return
        }
        val time = event.rootCreatedAt ?: return
        if (time <= previous) return
        val window = windows.getOrPut(id) { Window(previous) }
        if (window.posts.any { it.id == change.id }) return
        if (window.posts.size >= POSTS_PER_PAGE || time <= (window.posts.firstOrNull()?.createdAt ?: 0)) {
            windows.remove(id)
            heads.remove(id)
            return
        }
        window.posts.add(0, ChatPost(change.id, id, "", "", time, membership = event.membership))
        if (windows.size > 64) {
            val oldest = windows.keys.first()
            windows.remove(oldest)
            heads.remove(oldest)
        }
    }

    fun limits(directory: Directory, badges: Map<String, ChatBadge>): Map<String, MembershipLimit> {
        if (windows.isEmpty()) return emptyMap()
        return buildMap {
            for (channel in directory.channels) {
                val window = windows[channel.id] ?: continue
                val badge = badges[channel.id] ?: continue
                if (badge.lastViewedAt < window.after || window.posts.none { it.membership }) continue
                val cap = Timeline(window.posts).membershipLimit(channel, badge) ?: continue
                put(channel.id, cap)
            }
        }
    }
}

// A display-only upper bound. An ordinary Mattermost server already skips most
// membership posts. Never subtract those posts blindly from its counters.
internal data class MembershipLimit(
    val head: Long, val total: Long, val roots: Long, val viewed: Long,
    val unread: Long, val mentions: Long, val count: Long,
) {
    fun applies(channel: ChatChannel, badge: ChatBadge) =
        !badge.includesReplies && head == channel.updatedAt && total == channel.totalCount && roots == channel.totalRootCount &&
            viewed == badge.lastViewedAt && unread == badge.unread && mentions == badge.mentions

    fun encode() = JSONArray().put(head).put(total).put(roots).put(viewed).put(unread).put(mentions).put(count)

    companion object {
        fun decode(row: JSONArray): MembershipLimit? {
            if (row.length() != 7) return null
            val fields = List(7) { row.optLong(it, -1) }
            if (fields.any { it < 0 } || fields[6] > fields[4]) return null
            return MembershipLimit(fields[0], fields[1], fields[2], fields[3], fields[4], fields[5], fields[6])
        }
    }
}

internal fun Timeline.membershipLimit(channel: ChatChannel, badge: ChatBadge): MembershipLimit? {
    if (badge.unread <= 0 || badge.includesReplies || channel.kind == ChannelKind.Direct || posts.isEmpty() ||
        posts.first().createdAt != channel.updatedAt || channel.updatedAt <= badge.lastViewedAt) return null
    val boundary = badge.lastViewedAt
    var complete = before == null
    var ordinary = 0L
    var members = 0L
    var last = Long.MAX_VALUE
    for (post in posts) {
        if (post.channelId != channel.id || post.createdAt > last || post.createdAt <= 0) return null
        last = post.createdAt
        if (post.createdAt <= boundary) {
            complete = true
            break
        }
        if (post.reply || post.rootId.isNotEmpty()) return null
        if (post.deleted) continue
        if (post.membership) members++ else ordinary++
    }
    if (!complete || members == 0L || badge.unread > ordinary + members) return null
    if (boundary == 0L && badge.unread != ordinary + members) return null
    if (ordinary > 0 && badge.unread <= ordinary) return null
    return MembershipLimit(channel.updatedAt, channel.totalCount, channel.totalRootCount,
        boundary, badge.unread, badge.mentions, ordinary)
}

internal fun SidebarState.forList(directory: Directory): SidebarState {
    if (membership.isEmpty()) return this
    val adjusted = badges.toMutableMap()
    for (channel in directory.channels) {
        val limit = membership[channel.id] ?: continue
        val badge = badges[channel.id] ?: continue
        if (limit.applies(channel, badge)) {
            adjusted[channel.id] = badge.copy(unread = limit.count)
        }
    }
    return copy(badges = adjusted)
}

// Fetch just enough rows to cross the read boundary. Never fetch files, resolve
// profiles, persist bodies or send a view receipt as part of checking the badge.
internal suspend fun ChatHttp.badgeWindow(channelId: String, count: Long): Timeline {
    require(threadIdPattern.matches(channelId))
    val size = (count.coerceIn(1, 48) + 2).toInt()
    val json = JSONObject(request("/channels/$channelId/posts?per_page=$size&collapsedThreads=true&skipFetchThreads=true", null))
    val order = json.getJSONArray("order")
    val rows = json.getJSONObject("posts")
    val seen = hashSetOf<String>()
    val posts = List(order.length()) { index ->
        val id = order.getString(index)
        val row = rows.getJSONObject(id)
        require(threadIdPattern.matches(id) && seen.add(id) && row.getString("id") == id &&
            row.getString("channel_id") == channelId && row.optString("root_id").isEmpty() && row.has("type"))
        val type = row.getString("type")
        ChatPost(id, channelId, "", "", row.getLong("create_at"), deleted = row.optLong("delete_at") > 0,
            system = type.startsWith("system_"), membership = isMembershipPost(type))
    }
    val full = if (json.has("prev_post_id")) json.opt("prev_post_id") == "" else posts.size < size
    return Timeline(posts, before = if (full) null else posts.lastOrNull()?.id)
}
