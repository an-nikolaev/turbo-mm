package dev.mmalt

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.LocalTime
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// No message bodies, profile names, search terms or credentials are needed in the baseline.
internal data class BackgroundUnread(
    val channelId: String,
    val lastViewedAt: Long,
    val direct: Long,
    val mentions: Long,
    val lastUpdateAt: Long = 0,
    val muted: Boolean = false,
) {
    init {
        require(threadIdPattern.matches(channelId) && lastViewedAt >= 0 && lastUpdateAt >= 0)
        require(direct >= 0 && mentions >= 0 && (direct == 0L || mentions == 0L))
    }
}

internal data class BackgroundDelta(val direct: Long = 0, val mentions: Long = 0)

internal val backgroundIntervals = listOf(15, 30, 60)

// A slower account shares the faster account's wake-ups. Include failed attempts so
// an unavailable server does not get retried on every tick. Allow for scheduler jitter.
internal fun backgroundCheckDue(minutes: Int, attemptedAt: Long, now: Long = System.currentTimeMillis()): Boolean =
    attemptedAt <= 0L || now < attemptedAt || now - attemptedAt >= (minutes - 1) * 60_000L

internal data class NotificationOptions(
    val direct: Boolean = true,
    val mentions: Boolean = true,
    val quiet: Boolean = false,
    val start: Int = 22 * 60,
    val end: Int = 8 * 60,
    val intervalMinutes: Int = 15,
) {
    init {
        require(direct || mentions)
        require(start in 0..1439 && end in 0..1439 && start != end)
        require(intervalMinutes in backgroundIntervals)
    }

    fun silent(now: LocalTime = LocalTime.now()): Boolean {
        if (!quiet) return false
        val minute = now.hour * 60 + now.minute
        return if (start < end) minute in start until end else minute >= start || minute < end
    }

    fun accepts(row: BackgroundUnread) =
        !row.muted && ((direct && row.direct > 0) || (mentions && row.mentions > 0))
}

internal data class BackgroundNotice(val delta: BackgroundDelta, val target: BackgroundUnread?)

internal fun backgroundDelta(previous: List<BackgroundUnread>?, current: List<BackgroundUnread>): BackgroundDelta =
    backgroundNotice(previous, current, NotificationOptions()).delta

internal fun backgroundNotice(
    previous: List<BackgroundUnread>?, current: List<BackgroundUnread>, options: NotificationOptions,
): BackgroundNotice {
    if (previous == null) return BackgroundNotice(BackgroundDelta(), null)
    val before = previous.associateBy { it.channelId }
    var direct = 0L
    var mentions = 0L
    var target: BackgroundUnread? = null
    for (row in current.distinctBy { it.channelId }) {
        if (!options.accepts(row)) continue
        val old = before[row.channelId]
        if (old != null && row.lastViewedAt < old.lastViewedAt) continue // Marked unread manually.
        // Only reset the comparison after the prior snapshot's unread messages were viewed.
        // A partial read can change last_viewed_at without delivering any new messages.
        val fresh = old == null || (row.lastViewedAt > old.lastViewedAt &&
            old.lastUpdateAt > 0 && row.lastViewedAt >= old.lastUpdateAt)
        val prior = if (old == null || fresh) 0L else old.direct + old.mentions
        if (row.direct + row.mentions <= prior) continue
        direct += (row.direct - prior).coerceAtLeast(0)
        mentions += (row.mentions - prior).coerceAtLeast(0)
        if (target == null || row.lastUpdateAt > target.lastUpdateAt) {
            // Restrict the tap lookup to this delivery. Older, still-unread @names
            // must not match a new keyword-only alert. Keep the actual snapshot intact.
            target = when {
                row.mentions == 0L || old == null -> row
                old.mentions > 0 && old.lastUpdateAt <= old.lastViewedAt ->
                    row.copy(lastViewedAt = maxOf(row.lastViewedAt, row.lastUpdateAt))
                else -> row.copy(lastViewedAt = maxOf(row.lastViewedAt, old.lastUpdateAt))
            }
        }
    }
    return BackgroundNotice(BackgroundDelta(direct, mentions), target)
}

// Keep the existing JSON format without allocating a nested JSONArray per membership.
// BackgroundUnread restricts channel IDs to ASCII alphanumerics, all other fields are primitives.
internal fun encodeBackgroundUnread(rows: List<BackgroundUnread>): String = buildString {
    append('[')
    for ((index, row) in rows.withIndex()) {
        if (index != 0) append(',')
        append("[\"").append(row.channelId).append("\",").append(row.lastViewedAt)
            .append(',').append(row.direct).append(',').append(row.mentions)
            .append(',').append(row.lastUpdateAt).append(',').append(row.muted).append(']')
    }
    append(']')
}

internal fun decodeBackgroundUnread(data: String?): List<BackgroundUnread>? {
    if (data == null) return null
    return try {
        val rows = JSONArray(data)
        List(rows.length()) { i ->
            val row = rows.getJSONArray(i)
            BackgroundUnread(row.getString(0), row.getLong(1), row.getLong(2), row.getLong(3),
                row.getLong(4), row.getBoolean(5))
        }
    } catch (_: JSONException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

// page=-1 streams memberships across all teams. A paginated array from an older server is
// not a full snapshot and must never replace the last successful baseline.
internal fun backgroundRequest(session: ServerSession): Request =
    Request.Builder().url("${session.origin}/api/v4/users/me/channel_members?page=-1")
        .header("Authorization", "Bearer ${session.token}")
        .header("Accept", "application/x-ndjson")
        .header("Cache-Control", "no-store")
        .build()

internal fun backgroundMemberships(source: BufferedSource, expectedUserId: String = ""): List<BackgroundUnread> {
    var owner: String? = expectedUserId.takeIf { it.isNotBlank() }
    val rows = mutableListOf<BackgroundUnread>()
    while (!source.exhausted()) {
        val member = JSONObject(source.readUtf8LineStrict(256L * 1024))
        val user = member.getString("user_id")
        require(threadIdPattern.matches(user) && (owner == null || user == owner))
        owner = user
        val count = member.getLong("mention_count")
        // Keep even a zero-count boundary so "mark unread" is not mistaken for a new delivery.
        // Mattermost increments mention_count for incoming DMs and group DMs too.
        // These channels have no team. Never add the same delivery to both categories.
        val direct = member.getString("team_name").isEmpty()
        val props = member.optJSONObject("notify_props")
        val muted = props?.optString("mark_unread") == "mention" || props?.optString("push") == "none"
        rows += BackgroundUnread(member.getString("channel_id"), member.getLong("last_viewed_at"),
            if (direct) count else 0, if (direct) 0 else count, member.optLong("last_update_at"), muted)
    }
    require(rows.isNotEmpty())
    return rows.distinctBy { it.channelId }
}

internal class IncompleteMemberships : IOException("Incomplete membership response")

// One serial job can check several users of the same installation. Reuse its pinned,
// cookie-free connection pool only for that job and exact site (including any subpath).
internal class BackgroundTransport(private val create: (String) -> Call.Factory = { Mattermost(it).client }) {
    private val clients = mutableMapOf<String, Call.Factory>()

    fun newCall(session: ServerSession): Call =
        clients.getOrPut(session.origin) { create(session.origin) }.newCall(backgroundRequest(session))
}

internal suspend fun BackgroundTransport.fetchBackgroundUnread(session: ServerSession): List<BackgroundUnread> {
    val call = newCall(session)
    return suspendCancellableCoroutine { pending ->
        pending.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                pending.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val rows = response.use {
                        if (it.code != 200) throw ChatHttpException(it.code)
                        backgroundMemberships(it.body.source(), session.userId)
                    }
                    pending.resume(rows)
                } catch (e: ChatHttpException) {
                    pending.resumeWithException(e)
                } catch (_: Exception) {
                    // JSON and EOF diagnostics can contain membership data.
                    pending.resumeWithException(IncompleteMemberships())
                }
            }
        })
    }
}
