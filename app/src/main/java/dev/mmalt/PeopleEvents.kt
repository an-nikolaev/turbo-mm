package dev.mmalt

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONObject

internal sealed interface PeopleEvent {
    data class Status(val user: String, val presence: Presence, val lastActivityAt: Long? = null) : PeopleEvent
    data class Profile(val user: String, val custom: UserStatus?, val showLastActive: Boolean? = null) : PeopleEvent
    data class Typing(val user: String, val target: MessageTarget, val active: Boolean) : PeopleEvent
}

internal fun JSONObject.presenceEvent(): PeopleEvent.Status? {
    val user = optString("user_id").takeIf(threadIdPattern::matches) ?: return null
    val presence = Presence.parse(optString("status")) ?: return null
    val last = if (presence == Presence.Online || presence == Presence.Offline && optBoolean("manual")) null
        else optString("last_activity_at").toLongOrNull()?.takeIf { it > 0 }
    return PeopleEvent.Status(user, presence, last)
}

internal fun JSONObject.peopleEvent(event: String, channel: String?): PeopleEvent? {
    if (event == "status_change") return presenceEvent()
    val user = optString("user_id").takeIf(threadIdPattern::matches) ?: return null
    val id = (channel ?: optString("channel_id")).takeIf(threadIdPattern::matches) ?: return null
    val root = if (isNull("parent_id")) "" else optString("parent_id")
    if (root.isNotEmpty() && !threadIdPattern.matches(root)) return null
    return PeopleEvent.Typing(user, MessageTarget(id, root), event == "typing")
}

// A disconnected socket drops typing notifications. Neither the input text nor an old event is replayed.
internal class TypingSender(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val messages = MutableSharedFlow<MessageTarget>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events = messages.asSharedFlow()
    private var last: MessageTarget? = null
    private var sentAt = 0L

    fun send(target: MessageTarget) {
        if (messages.subscriptionCount.value == 0 || !threadIdPattern.matches(target.channelId) ||
            target.rootId.isNotEmpty() && !threadIdPattern.matches(target.rootId)) return
        val time = now()
        if (target == last && time - sentAt < 3_000L) return
        sentAt = time
        last = target
        messages.tryEmit(target)
    }
}

internal fun MessageTarget.typingFrame(sequence: Long): String {
    val data = JSONObject().put("channel_id", channelId)
    if (rootId.isNotEmpty()) data.put("parent_id", rootId)
    return JSONObject().put("action", "user_typing").put("seq", sequence).put("data", data).toString()
}
