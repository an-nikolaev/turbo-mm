package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal data class UnreadEvent(
    val userId: String?,
    val lastViewedAt: Long,
    val msgCount: Long? = null,
    val msgCountRoot: Long? = null,
    val mentionCount: Long? = null,
    val mentionCountRoot: Long? = null,
)

internal sealed interface LiveEvent {
    data object Ready : LiveEvent
    data object Offline : LiveEvent
    data class Route(val available: Boolean) : LiveEvent
    data object Expired : LiveEvent
    data class OpenDialog(val form: BotForm) : LiveEvent
    data class Ephemeral(val target: MessageTarget, val recipient: String?, val text: String) : LiveEvent
    data class Change(
        val channelId: String?,
        val posts: Boolean = false,
        val folders: Boolean = false,
        val threads: Boolean = false,
        val threadId: String? = null,
        val unread: UnreadEvent? = null,
        val following: Boolean? = null,
        val preferences: Boolean = false,
        val emojis: Boolean = false,
        val scheduled: Boolean = false,
        val reaction: FeedReaction? = null,
        val postChange: FeedPostChange? = null,
        val delivery: DeliveryReceipt? = null,
        val channelInfo: Boolean = false,
        val people: PeopleEvent? = null,
        val membership: Boolean = false,
        val rootCreatedAt: Long? = null,
    ) : LiveEvent {
        fun affects(view: ThreadState): Boolean {
            if (!threads || !view.visible) return false
            if (view.rootId == null) {
                return !posts || threadId == null || view.entries.any { it.post.id == threadId }
            }
            return (channelId == null || channelId == view.channelId) && (threadId == null || threadId == view.rootId)
        }
    }
}

private fun JSONObject.payload(name: String): JSONObject? = when (val field = opt(name)) {
    is JSONObject -> field
    is String -> try { JSONObject(field) } catch (_: JSONException) { null }
    else -> null
}

internal fun JSONObject.unreadEvent(userId: String?): UnreadEvent? {
    fun count(key: String) = optString(key).toLongOrNull()?.takeIf { it >= 0 }
    val viewed = count("last_viewed_at")?.takeIf { it > 0 } ?: return null
    val event = UnreadEvent(userId, viewed, count("msg_count"), count("msg_count_root"),
        count("mention_count"), count("mention_count_root"))
    // Partial frames still invalidate REST, but cannot safely replace a badge or reading position.
    val roots = has("msg_count_root") || has("mention_count_root")
    val totals = has("msg_count") || has("mention_count")
    if (roots && (event.msgCountRoot == null || event.mentionCountRoot == null)) return null
    if (totals && (event.msgCount == null || event.mentionCount == null)) return null
    return event.takeIf { roots || totals }
}

// Reconcile socket changes with REST even when an explicit rewind can be applied immediately.
internal fun liveEvent(text: String): LiveEvent? {
    val row = try { JSONObject(text) } catch (_: JSONException) { return null }
    val broadcast = row.optJSONObject("broadcast")
    val id = broadcast?.optString("channel_id")?.takeIf { it.length == 26 }
    return when (val event = row.optString("event")) {
        "hello" -> LiveEvent.Ready
        "open_dialog" -> row.optJSONObject("data")?.botForm()?.let { LiveEvent.OpenDialog(it) }
        "ephemeral_message" -> row.optJSONObject("data")?.payload("post")?.ephemeralReply(id,
            broadcast?.optString("user_id")?.ifBlank { null })
        "user_updated" -> {
            val user = row.optJSONObject("data")?.payload("user") ?: return null
            val userId = user.optString("id").takeIf(threadIdPattern::matches) ?: return null
            if (!user.has("props")) return null
            val visibility = if (user.optJSONObject("props")?.has("show_last_active") == true) user.showLastActive() else null
            LiveEvent.Change(null, people = PeopleEvent.Profile(userId, user.userStatus(), visibility))
        }
        "typing", "stop_typing", "status_change" -> {
            val signal = row.optJSONObject("data")?.peopleEvent(event, id) ?: return null
            LiveEvent.Change(id, people = signal)
        }
        "emoji_added", "emoji_deleted" -> LiveEvent.Change(null, emojis = true)
        "scheduled_post_created", "scheduled_post_updated", "scheduled_post_deleted" ->
            LiveEvent.Change(id, scheduled = true)
        "reaction_added", "reaction_removed" -> {
            val reaction = row.optJSONObject("data")?.payload("reaction")
            LiveEvent.Change(id ?: reaction?.optString("channel_id")?.takeIf { it.length == 26 },
                posts = true, threads = true, reaction = reaction?.feedReaction(event == "reaction_added"))
        }
        "posted", "post_edited", "post_deleted" -> {
            val post = row.optJSONObject("data")?.payload("post")
            val root = post?.optString("root_id")?.ifBlank { post.optString("id") }
            val change = post?.optString("id")?.takeIf(threadIdPattern::matches)?.let {
                FeedPostChange(it, post.optString("user_id"), event == "post_deleted", event == "post_edited")
            }
            LiveEvent.Change(id ?: post?.optString("channel_id")?.takeIf { it.length == 26 },
                posts = true, threads = true, threadId = root?.takeIf { it.length == 26 }, postChange = change,
                membership = event == "posted" && isMembershipPost(post?.optString("type").orEmpty()),
                rootCreatedAt = post?.optLong("create_at")?.takeIf {
                    event == "posted" && it > 0 && post.has("type") && post.optString("root_id").isEmpty()
                },
                delivery = if (event == "posted") post?.receipt()?.takeIf { id == null || it.target.channelId == id } else null)
        }
        "thread_updated", "thread_read_changed", "thread_follow_changed" -> {
            val data = row.optJSONObject("data")
            val thread = data?.optString("thread_id")?.takeIf { it.length == 26 }
                ?: data?.payload("thread")?.optString("id")?.takeIf { it.length == 26 }
            val following = if (row.optString("event") == "thread_follow_changed") data?.opt("state") as? Boolean else null
            LiveEvent.Change(id, threads = true, threadId = thread, following = following)
        }
        "post_unread" -> {
            val data = row.optJSONObject("data")
            val channel = id ?: data?.optString("channel_id")?.takeIf { it.length == 26 }
            val user = broadcast?.optString("user_id")?.ifBlank { null } ?: data?.optString("user_id")?.ifBlank { null }
            LiveEvent.Change(channel, unread = if (channel != null) data?.unreadEvent(user) else null)
        }
        "channel_viewed", "multiple_channels_viewed", "channel_member_updated" -> LiveEvent.Change(id)
        "preferences_changed", "preferences_deleted" -> LiveEvent.Change(id, folders = true, preferences = true)
        "channel_bookmark_created", "channel_bookmark_updated", "channel_bookmark_deleted", "channel_bookmark_sorted" ->
            LiveEvent.Change(id, channelInfo = true)
        "channel_updated", "channel_created", "channel_deleted", "channel_restored",
        "user_added", "user_removed", "direct_added", "group_added",
        "sidebar_category_created", "sidebar_category_updated", "sidebar_category_deleted",
        "sidebar_category_order_updated", "added_to_team", "leave_team" -> LiveEvent.Change(id, folders = true)
        else -> null
    }
}

private const val PING_INTERVAL_MS = 25_000L

internal fun liveEvents(client: OkHttpClient, token: String, typing: TypingSender? = null): Flow<LiveEvent> {
    val transport = client.newBuilder().pingInterval(PING_INTERVAL_MS, TimeUnit.MILLISECONDS).build()
    val request = Request.Builder().url("$SERVER/api/v4/websocket")
        .header("Authorization", "Bearer $token").build()
    val connection = callbackFlow<LiveEvent> {
        val ready = CompletableDeferred<Unit>()
        val timeout = launch {
            delay(15_000)
            close()
        }
        val socket = transport.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val event = liveEvent(text) ?: return
                if (event == LiveEvent.Ready) {
                    timeout.cancel()
                    ready.complete(Unit)
                }
                // Ephemeral indicators are safe to drop when the socket buffer is full.
                if (event is LiveEvent.Change && event.people != null) {
                    trySend(event)
                    return
                }
                // On overrun reconnect and reconcile instead of missing a change silently.
                if (!trySend(event).isSuccess) close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response?.code == 401) trySend(LiveEvent.Expired)
                close()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { close() }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { close() }
        })
        val outgoing = if (typing == null) null else launch {
            ready.await()
            var sequence = 1L
            typing.events.collect { target -> socket.send(target.typingFrame(sequence++)) }
        }
        awaitClose {
            outgoing?.cancel()
            timeout.cancel()
            socket.cancel()
        }
    }
    return reconnecting(connection)
}

internal fun reconnecting(
    connection: Flow<LiveEvent>,
    elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) = flow {
    var retry = 1_000L
    var shortLived = false
    while (currentCoroutineContext().isActive) {
        var expired = false
        var connectedAt: Long? = null
        connection.collect {
            if (it == LiveEvent.Ready) {
                if (connectedAt != null) return@collect
                connectedAt = elapsedMillis()
            }
            if (it == LiveEvent.Expired) expired = true
            emit(it)
        }
        if (expired) return@flow
        // Allow one quick recovery. A proxy that repeatedly drops us just after
        // hello must not trigger a new socket and full REST sync every second.
        connectedAt?.let { start ->
            val earlyClose = elapsedMillis() - start < PING_INTERVAL_MS
            if (!earlyClose || !shortLived) retry = 1_000L
            shortLived = earlyClose
        }
        emit(LiveEvent.Offline)
        delay(retry)
        retry = (retry * 2).coerceAtMost(30_000)
    }
}
