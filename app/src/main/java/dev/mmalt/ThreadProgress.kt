package dev.mmalt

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
