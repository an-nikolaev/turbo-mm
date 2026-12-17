package dev.mmalt

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey

// Scoped to the server cursor it started from. A read or manual "mark unread" on another
// device supersedes the local prefix. A cursor contains no post text and cannot enqueue a write.
@Entity(
    tableName = "read_positions",
    foreignKeys = [ForeignKey(ChannelRow::class, ["id"], ["channelId"], onDelete = ForeignKey.CASCADE)],
)
internal data class ReadPosition(
    @PrimaryKey val channelId: String,
    val postId: String,
    val readAt: Long,
    val serverAt: Long,
    val seen: Long,
) {
    fun matches(badge: ChatBadge?) = badge != null && badge.hasUnread() &&
        badge.lastViewedAt == serverAt && readAt > serverAt
}

internal fun SidebarState.withProgress(
    positions: Map<String, ReadPosition>,
    pending: Map<String, ChatBadge> = emptyMap(),
    failed: Set<String> = emptySet(),
    raw: Map<String, ChatBadge> = badges,
): SidebarState {
    if (positions.isEmpty() && pending.isEmpty()) return this
    val adjusted = badges.toMutableMap()
    for ((id, position) in positions) {
        val badge = badges[id] ?: continue
        if (position.matches(badge) && !(id in failed && position.seen >= badge.unread)) {
            // Mention counts are authoritative on the server. Text matching cannot reliably infer them.
            adjusted[id] = badge.copy(unread = (badge.unread - position.seen).coerceAtLeast(0))
        }
    }
    // A view covers the snapshot submitted, not messages that arrived while it was in flight.
    for ((id, submitted) in pending) {
        val badge = badges[id] ?: continue
        if (badge.lastViewedAt == submitted.lastViewedAt) {
            val delta = (raw[id] ?: badge).afterViewing(submitted)
            adjusted[id] = badge.copy(unread = minOf(delta.unread, badge.unread), mentions = delta.mentions)
        }
    }
    return copy(badges = adjusted)
}

internal fun Timeline.advance(
    badge: ChatBadge, position: ReadPosition?, visible: List<ChatPost>,
    knownBoundary: Boolean = false,
): ReadPosition? {
    val previous = position?.takeIf { it.matches(badge) }
    val first = firstUnread(badge, previous)
    if (first < 0 || visible.isEmpty()) return null
    // An older edge made of membership events is not evidence of a complete unread range.
    // A known cursor, a row at/before its timestamp, or the explicit unread window is.
    val boundary = previous?.readAt ?: badge.lastViewedAt
    if (!knownBoundary && before != null && (boundary == 0L || posts.last().createdAt > boundary) &&
        (first + 1..posts.lastIndex).all { posts[it].membership && posts[it].id != previous?.postId } &&
        badge.unread - (previous?.seen ?: 0L) > posts.count { !it.membership }) return null
    val seen = visible.associateBy { it.id }
    var index = first
    var count = 0L
    while (index >= 0) {
        val post = posts[index]
        if (!post.membership) {
            if (seen[post.id] != post) break
            count++
        }
        index--
    }
    if (count == 0L) return null
    // The acknowledgement must point at the real head even when the last few rows are
    // membership events. They never contribute to the number of visible messages.
    val last = posts[index + 1]
    return ReadPosition(last.channelId, last.id, last.createdAt, badge.lastViewedAt,
        (previous?.seen ?: 0L) + count)
}

// A post taller than the screen is read only when its visible slices cover it from top to bottom.
internal class MessageCoverage {
    private var current: String? = null
    private var height = 0
    private var through = 0

    fun visible(id: String, size: Int, offset: Int, bottom: Int, top: Int): Boolean {
        if (size <= 0) return false
        if (offset >= bottom && offset + size <= top) return true
        val first = (offset + size - top).coerceAtLeast(0)
        val end = size - (bottom - offset).coerceAtLeast(0)
        if (size > top - bottom && first == 0) {
            current = id
            height = size
            through = end
        }
        if (current != id || height != size || first > through) return false
        through = maxOf(through, end)
        return through >= size
    }
}
