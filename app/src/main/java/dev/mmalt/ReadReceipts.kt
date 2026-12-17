package dev.mmalt

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

internal interface ReadReceipts {
    suspend fun channel(channelId: String): Long
    suspend fun thread(teamId: String, rootId: String, through: Long)
}

// Keep mutations separate from the general-purpose read client. Nothing is queued for replay.
internal class MattermostReceipts(
    private val token: String,
    private val execute: suspend (Request) -> String,
) : ReadReceipts {
    private val id = Regex("[a-zA-Z0-9]{26}")

    private fun request(path: String) = Request.Builder().url("$SERVER/api/v4$path")
        .header("Authorization", "Bearer $token")
        .header("Accept", "application/json")

    override suspend fun channel(channelId: String): Long {
        require(id.matches(channelId))
        // Never pass prev_channel_id. It would acknowledge a second, possibly unread channel.
        val body = JSONObject().put("channel_id", channelId).put("collapsed_threads_supported", true)
        val call = request("/channels/members/me/view")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val result = JSONObject(execute(call))
        if (result.optString("status") != "OK") throw IOException("Channel view not confirmed")
        return result.optJSONObject("last_viewed_at_times")?.optLong(channelId) ?: 0L
    }

    override suspend fun thread(teamId: String, rootId: String, through: Long) {
        require(id.matches(teamId) && id.matches(rootId) && through > 0)
        val call = request("/users/me/teams/$teamId/threads/$rootId/read/$through")
            .put(ByteArray(0).toRequestBody()).build()
        val result = JSONObject(execute(call))
        if (result.optString("id") != rootId || result.optLong("last_viewed_at") < through) {
            throw IOException("Thread view not confirmed")
        }
    }
}

internal fun ChatBadge.hasUnread() = unread > 0 || mentions > 0

// Posts are newest first. The counter is a fallback for accounts without a read timestamp.
internal fun Timeline.firstUnread(badge: ChatBadge?, position: ReadPosition? = null): Int {
    if (badge == null || !badge.hasUnread() || posts.isEmpty()) return -1
    if (position != null && position.matches(badge)) {
        val read = posts.indexOfFirst { it.id == position.postId }
        if (read >= 0) {
            // Use the actual ordering even for an old cursor on a membership event or tied timestamps.
            for (index in read - 1 downTo 0) if (!posts[index].membership) return index
            return -1
        }
        return posts.indexOfLast { !it.membership && it.createdAt > position.readAt }
    }
    if (badge.lastViewedAt > 0) return posts.indexOfLast { !it.membership && it.createdAt > badge.lastViewedAt }
    var remaining = badge.unread.coerceAtLeast(1)
    var oldest = -1
    for (index in posts.indices) {
        if (posts[index].membership) continue
        oldest = index
        if (--remaining == 0L) break
    }
    return oldest
}
