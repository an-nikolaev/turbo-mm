package dev.mmalt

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
