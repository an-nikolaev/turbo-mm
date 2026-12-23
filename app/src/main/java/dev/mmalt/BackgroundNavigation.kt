package dev.mmalt

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal val LocalNoticeTap = staticCompositionLocalOf<MutableState<String?>?> { null }
internal val LocalNoticeEditors = staticCompositionLocalOf<MutableIntState?> { null }

// MainActivity is exported. Before switching accounts, look up the one-time key in
// local state and verify that its issuing session still owns it. Call on IO only.
internal fun notificationAccount(context: Context, noticeKey: String?, todoKey: String?): String? {
    if ((noticeKey == null) == (todoKey == null)) return null
    if ((noticeKey ?: todoKey)?.length != 36) return null
    return AccountStore(context).keys().singleOrNull { key ->
        val scope = context.forAccount(key)
        if (noticeKey != null) BackgroundChecks.destination(scope, noticeKey) != null
        else TodoReminders.acceptsTap(scope, checkNotNull(todoKey))
    }
}

// Opening another chat disposes profile and channel sheets. Wait for any
// unsaved editor in them before following a notification.
@Composable
internal fun HoldNoticeWhileEditing() {
    val count = LocalNoticeEditors.current ?: return
    DisposableEffect(count) {
        count.intValue++
        onDispose { count.intValue-- }
    }
}

// Membership counters do not identify a post. In DMs the normal unread cursor gives
// the first unread message and a working composer. For a mention, resolve only a
// verified direct hit in the notified interval, and only after the user taps.
internal fun noticeMention(response: String, target: BackgroundUnread, directory: Directory): ChatPost? {
    if (target.mentions == 0L || target.lastUpdateAt <= target.lastViewedAt || directory.username.isBlank() ||
        directory.channels.none { it.id == target.channelId }) return null
    val profile = JSONObject().put("id", directory.selfId).put("username", directory.username)
    val keys = MentionKeys(profile, directory.selfId)
    val page = JSONObject(response)
    val posts = page.getJSONObject("posts")
    val order = page.getJSONArray("order")
    for (i in 0 until minOf(order.length(), POSTS_PER_PAGE)) {
        val id = order.getString(i)
        val row = posts.optJSONObject(id) ?: continue
        if (!threadIdPattern.matches(id) || row.optString("id") != id ||
            row.optString("channel_id") != target.channelId || row.optLong("delete_at") != 0L) continue
        val stamp = row.optLong("create_at")
        if (stamp <= target.lastViewedAt || stamp > target.lastUpdateAt) continue
        val post = row.toPost(id, target.channelId)
        if (post.userId == directory.selfId || (post.reply && post.rootId.isEmpty())) continue
        if (keys.hit(post) != null) return post
    }
    return null
}

@Composable
internal fun NoticeTap(
    reader: ChatController, tab: MainTab, feed: Boolean, drafts: Boolean,
    onOpen: (ChatChannel, ChatPost?) -> Unit,
) {
    val pending = LocalNoticeTap.current ?: return
    val key = pending.value ?: return
    val editors = LocalNoticeEditors.current
    val context = currentAccountContext()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ui = LocalStrings.current
    val route by rememberUpdatedState(Triple(tab, feed, drafts))
    val open by rememberUpdatedState(onOpen)
    LaunchedEffect(reader, key, lifecycle) {
        val origin = route
        val from = reader.state.value
        val detail = reader.features?.threads?.state?.value
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            snapshotFlow { editors?.intValue ?: 0 }.first { it == 0 }
            val target = withContext(Dispatchers.IO) { BackgroundChecks.destination(context, key) }
            if (target == null) {
                if (pending.value == key) pending.value = null
                return@repeatOnLifecycle
            }
            val id = target.channelId
            // Start with the local directory. A membership missing from the cache
            // may turn up in the already-running directory refresh on a cold start.
            val directory = withTimeoutOrNull(12_000L) {
                reader.state.first { state ->
                    !state.directorySync.refreshing || state.directory.channels.any { it.id == id }
                }.directory
            }
            val api = reader.features?.api
            var denied = false
            val post = if (target.mentions > 0 && directory != null && api != null &&
                directory.channels.any { it.id == id } && directory.username.isNotBlank()) {
                withTimeoutOrNull(3_000L) {
                    try {
                        withContext(Dispatchers.IO) {
                            val data = api.get("/channels/$id/posts?per_page=$POSTS_PER_PAGE&collapsedThreads=false")
                            noticeMention(data, target, directory)
                        }
                    } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                        denied = error is ChatHttpException && error.status in setOf(401, 403, 404)
                        null
                    }
                }
            } else null
            currentCoroutineContext().ensureActive()
            snapshotFlow { editors?.intValue ?: 0 }.first { it == 0 }
            if (pending.value != key) return@repeatOnLifecycle
            pending.value = null
            if (!BackgroundChecks.consume(context, key)) return@repeatOnLifecycle
            val current = reader.state.value
            val thread = reader.features?.threads?.state?.value
            // Never override navigation that happened while waiting for a slow lookup.
            if (origin != route || from.selected?.id != current.selected?.id || from.focusPost != current.focusPost ||
                detail?.visible != thread?.visible || detail?.rootId != thread?.rootId ||
                detail?.focusReply != thread?.focusReply) return@repeatOnLifecycle
            val channel = current.directory.channels.firstOrNull { it.id == id }
            if (denied || channel == null || directory?.selfId != current.directory.selfId) {
                Toast.makeText(context, ui.noChannel, Toast.LENGTH_SHORT).show()
            } else open(channel, post)
        }
    }
}
