package dev.mmalt

// Mattermost counts replies with CreateAt > LastViewed, but looks for mentions
// with CreateAt >= LastViewed. Only cross that boundary at the verified end.
internal fun ThreadEntry.completeReadTime(newest: Long = activity, lastEdit: Long = 0L): Long {
    val through = maxOf(viewedAt ?: 0L, activity, lastEdit)
    return if (mentions > 0 && through == newest && through < Long.MAX_VALUE) through + 1 else through
}

internal fun ThreadEntry.stillUnreadAfter(previous: ThreadEntry): Boolean =
    activity == previous.activity && post.replyCount == previous.post.replyCount &&
        (unread > 0 || mentions > 0)

// A leftover mention or an edit after the reply cursor advanced has no safe
// partial cursor. Match a complete, current detail snapshot before writing.
internal data class FullThreadRead(val marker: ThreadEntry, val through: Long) {
    fun matches(latest: ThreadEntry) = latest.activity == marker.activity &&
        latest.post.replyCount == marker.post.replyCount && latest.viewedAt == marker.viewedAt &&
        latest.unread == marker.unread && latest.mentions == marker.mentions
}

internal fun ThreadEntry.fullRead(page: ThreadPage, replies: List<ChatPost>): FullThreadRead? {
    val viewed = viewedAt ?: return null
    val newest = replies.lastOrNull()?.createdAt ?: return null
    if (page.next != null || replies.size != post.replyCount || page.rows.size != replies.size + 1 ||
        page.rows.first().post.id != post.id || activity < newest || unread == 0 && mentions == 0) return null
    if (unread > 0 && activity == newest && replies.count { it.createdAt > viewed } == unread) return null
    var lastEdit = 0L
    var matched = activity == newest
    for ((index, reply) in replies.withIndex()) {
        val row = page.rows[replies.size - index]
        if (row.post != reply || reply.createdAt <= 0 || reply.deleted || reply.rootId != post.id ||
            reply.caption == PostCaption.Disappearing) return null
        if (reply.edited) {
            lastEdit = maxOf(lastEdit, row.activity)
            if (row.activity == activity) matched = true
        }
    }
    val atBoundary = unread == 0 && mentions > 0 && viewed == newest && activity == newest
    if (!matched || lastEdit == 0L && !atBoundary) return null
    return FullThreadRead(this, completeReadTime(newest, lastEdit))
}

// A single edited reply can have a stale count or an activity timestamp at
// edit time. Only relax the count check when a complete detail page and the
// membership agree that no other reply could be acknowledged.
internal fun ThreadEntry.readCursor(replies: List<ChatPost>, complete: Boolean, lastEdit: Long?): Long? {
    val newest = replies.lastOrNull() ?: return null
    val cursor = viewedAt ?: return null
    if (cursor >= activity) return null
    if (activity == newest.createdAt && unread > 0 && replies.count { it.createdAt > cursor } == unread) {
        return cursor
    }
    if (!complete || replies.size != 1 || !newest.edited || post.replyCount != 1 ||
        newest.createdAt <= 0 || activity < newest.createdAt ||
        (activity != newest.createdAt && activity != lastEdit)) return null
    return minOf(cursor, newest.createdAt - 1)
}

/** A timestamp receipt also acknowledges every other reply from the same millisecond. */
internal fun threadProgress(replies: List<ChatPost>, after: Long, seen: Set<String>): Long? {
    var through: Long? = null
    for ((index, reply) in replies.withIndex()) {
        if (reply.createdAt <= after) continue
        if (reply.id !in seen) break
        if (replies.getOrNull(index + 1)?.createdAt != reply.createdAt) through = reply.createdAt
    }
    return through
}

/** Tall replies require a continuous sweep from the top to the bottom. */
internal class ThreadExposure {
    private val covered = mutableMapOf<String, Pair<Int, Int>>()

    fun visible(id: String, height: Int, available: Int, start: Int, end: Int): Boolean {
        if (height <= 0 || end <= start) return false
        val previous = covered[id]?.takeIf { it.first == height }?.second ?: 0
        if (height <= available && previous == 0) return start <= 0 && end >= height
        if (start > previous) return false
        covered[id] = height to maxOf(previous, end)
        return end >= height
    }
}
