package dev.mmalt

import android.widget.Toast
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal fun Directory.destination(link: ChatLink.Channel, from: String?, workspace: String? = null): ChatChannel? {
    val matches = channels.filter { it.slug.equals(link.slug, ignoreCase = true) && it.slug.isNotEmpty() }
    if (link.team != null) return matches.singleOrNull { it.teamSlug.equals(link.team, true) }
    val team = channels.firstOrNull { it.id == from }?.teamId?.takeIf { it.isNotBlank() } ?: workspace
    // A DM has no team. Without a workspace, resolve only globally unique channel names.
    return team?.takeIf { it.isNotBlank() }?.let { id -> matches.singleOrNull { it.teamId == id } }
        ?: matches.singleOrNull()
}

// Disposing the originating screen cancels an outstanding lookup, as does tapping another link.
@Composable
internal fun rememberChatNavigation(
    reader: ChatController, selected: String?, focus: String?, thread: ThreadState,
    originChannelId: String? = null,
): (ChatLink) -> Unit = key(selected, focus, thread.visible, thread.rootId, thread.focusReply, originChannelId) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val ui = LocalStrings.current
    remember(reader, scope, context, ui) {
        var pending: Job? = null
        val threads = checkNotNull(reader.features).threads
        fun hint(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        val follow: (ChatLink) -> Unit = { link ->
            pending?.cancel()
            pending = scope.launch {
                val status = launch { delay(550); hint(ui.openingMessage) }
                try {
                    val state = reader.state.value
                    when (link) {
                        is ChatLink.Channel -> {
                            val row = state.directory.destination(link, originChannelId ?: threads.state.value.channelId ?: selected,
                                reader.features?.workspaces?.state?.value?.selected)
                            if (row == null) hint(ui.noChannel)
                            else {
                                threads.close()
                                reader.open(row)
                            }
                        }
                        is ChatLink.Post -> {
                            val from = threads.state.value
                            val post = reader.linkPost(link.id)
                            if (post == null) hint(ui.gone)
                            else {
                                val current = reader.state.value
                                val detail = threads.state.value
                                if (current.selected?.id != selected || current.focusPost != focus ||
                                    detail.rootId != from.rootId || detail.focusReply != from.focusReply ||
                                    current.directory.selfId != state.directory.selfId) return@launch
                                reader.linkHistory.push(current, detail, post)
                                val fetchedAt = System.currentTimeMillis()
                                val known = if (detail.visible) detail.names else current.displayed.names
                                val author = reader.postPreviews.cached(post.id)?.author
                                val names = if (author == null) known else known + (post.userId to author)
                                if (post.rootId.isNotEmpty()) {
                                    threads.openFromTimeline(post.channelId, post.rootId,
                                        Timeline(listOf(post), fetchedAt, names = names), focusReply = post.id)
                                } else {
                                    threads.close()
                                    reader.original(post, names, fetchedAt)
                                }
                            }
                        }
                    }
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    hint(ui.linkFailed)
                } finally {
                    status.cancel()
                }
            }
        }
        follow
    }
}

internal val LocalPostLinkHistory = staticCompositionLocalOf<PostLinkHistory?> { null }

// Save the row key as well as its index. A newer post or a pending send can move the
// same row between tapping a permalink and returning to the conversation.
internal data class LinkAnchor(val source: String, val key: String?, val index: Int, val pixels: Int)

internal class LinkScroll {
    var pending: LinkAnchor? = null
    var list: LazyListState? = null
    var channel: String? = null

    fun capture(source: String): LinkAnchor? {
        if (channel != null && channel != source) return null
        val active = list ?: return null
        val index = active.firstVisibleItemIndex
        val key = active.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key
        return LinkAnchor(source, key as? String, index, active.firstVisibleItemScrollOffset)
    }
}

@Composable
internal fun rememberLinkList(
    scroll: LinkScroll?, posts: List<ChatPost>, offset: Int, saved: LinkAnchor? = null,
    channel: String? = null,
): Pair<LazyListState, Boolean> {
    val anchor = remember(scroll) {
        scroll?.pending ?: saved?.takeIf { candidate -> posts.any { it.id == candidate.key } }
    }
    val index = remember(anchor) {
        if (anchor == null) 0 else {
            val row = posts.indexOfFirst { it.id == anchor.key }
            if (row < 0) anchor.index else offset + row
        }
    }
    val list = rememberLazyListState(index, anchor?.pixels ?: 0)
    if (scroll != null) DisposableEffect(scroll, list, channel) {
        scroll.list = list
        scroll.channel = channel
        scroll.pending = null
        onDispose {
            if (scroll.list === list) {
                scroll.list = null
                scroll.channel = null
            }
        }
    }
    return list to (anchor != null)
}

internal class PostLinkHistory {
    val chat = LinkScroll()
    val thread = LinkScroll()

    private data class Origin(
        val owner: String,
        val channel: String?,
        val focus: String?,
        val chatAnchor: LinkAnchor?,
        var window: Timeline?,
        val threadChannel: String?,
        val root: String?,
        val reply: String?,
        val threadAnchor: LinkAnchor?,
        var detachedReply: ChatPost?,
        val destination: String,
        val toReply: Boolean,
    )

    private val entries = ArrayDeque<Origin>()

    fun clear() {
        entries.clear()
        chat.pending = null
        thread.pending = null
    }

    fun invalidate(channel: String?, post: String?) {
        for (entry in entries) {
            if ((channel == null || entry.channel == channel) &&
                (post == null || entry.window?.posts?.any { it.id == post } == true)) entry.window = null
            if ((channel == null || entry.threadChannel == channel) &&
                (post == null || entry.reply == post || entry.root == post)) entry.detachedReply = null
        }
    }

    fun retain(directory: Directory) {
        if (entries.any { entry ->
            entry.owner != directory.selfId || listOfNotNull(entry.channel, entry.threadChannel).any { id ->
                directory.channels.none { it.id == id }
            }
        }) clear()
    }

    fun reconcile(state: ChatState, detail: ThreadState) {
        if (chat.pending?.source != state.selected?.id) chat.pending = null
        if (thread.pending?.source != detail.rootId) thread.pending = null
        val entry = entries.lastOrNull() ?: return
        val destination = if (entry.toReply) detail.focusReply else state.focusPost
        if (destination != entry.destination) clear()
    }

    fun push(state: ChatState, detail: ThreadState, target: ChatPost) {
        val toReply = target.rootId.isNotEmpty()
        // Opening a reply over a channel leaves its LazyColumn in composition.
        if (detail.rootId == null && (toReply || state.selected == null || state.focusPost == target.id)) return
        if (toReply && detail.focusReply == target.id) return
        if (entries.size == 3) entries.removeFirst()
        entries.addLast(Origin(
            state.directory.selfId, state.selected?.id, state.focusPost, state.selected?.let { chat.capture(it.id) },
            // Room owns ordinary histories. Only detached unread windows and a permalink's
            // context are temporary, and must be invalidated on edits and deletions.
            if (toReply) null else if (state.contextView) state.timeline else state.unreadWindow,
            detail.channelId, detail.rootId, detail.focusReply, detail.rootId?.let(thread::capture),
            // A focused hit can be visible offline without any cached thread page.
            if (detail.root == null) detail.replies.singleOrNull { it.id == detail.focusReply } else null,
            target.id, toReply,
        ))
    }

    fun back(reader: ChatController): Boolean {
        val threads = checkNotNull(reader.features).threads
        val state = reader.state.value
        val detail = threads.state.value
        retain(state.directory)
        reconcile(state, detail)
        val entry = entries.lastOrNull() ?: return false
        // A regular thread opened on top of a linked post has its own Back action.
        if (entry.toReply != detail.visible) return false
        entries.removeLast()
        threads.close()
        if (!entry.toReply) {
            val channel = state.directory.channels.firstOrNull { it.id == entry.channel }
            chat.pending = entry.chatAnchor
            if (channel == null) reader.back()
            else reader.restoreConversation(channel, entry.focus, entry.window)
        }
        if (entry.threadChannel != null && entry.root != null) {
            thread.pending = entry.threadAnchor
            threads.openFromTimeline(entry.threadChannel, entry.root, Timeline(listOfNotNull(entry.detachedReply)),
                focusReply = entry.reply)
        }
        return true
    }
}
