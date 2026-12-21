package dev.mmalt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter

@Composable
internal fun ThreadScreen(
    state: ThreadState,
    directory: Directory,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpen: (String, String) -> Unit,
    onOriginal: (String, String) -> Unit,
    onMore: () -> Unit,
    onVisible: (IntRange) -> Unit = {},
    onRead: (String) -> Unit = {},
) {
    if (!state.visible) return
    val ui = LocalStrings.current
    BackHandler(onBack = onBack)
    val colors = MaterialTheme.colorScheme
    val followedList = rememberLazyListState()
    val channels = remember(directory.channels) { directory.channels.associateBy { it.id } }
    fun channelName(id: String): String {
        val channel = channels[id] ?: return ui.thread
        return channel.peerId?.let { directory.names[it] } ?: channel.displayTitle(ui)
    }
    fun author(post: ChatPost): String = post.authorOverride.ifBlank {
        if (post.webhook) ui.peopleText("Webhook", "Вебхук")
        else if (post.userId == directory.selfId) ui.you
        else state.names[post.userId] ?: directory.names[post.userId] ?: ui.user
    }
    val sync = SyncState(state.refreshing, state.issue)
    Column(Modifier.fillMaxSize()) {
        CompactHeader(
            title = state.channelId?.let { "${ui.thread} · ${channelName(it)}" } ?: ui.threads,
            sync = sync, fetched = state.fetchedAt, onBack = onBack, onRefresh = onRefresh,
            backTag = "thread-back", refreshTag = "thread-refresh",
            notice = when {
                state.focusReply != null && state.issue == SyncIssue.Missing -> ui.replyUnavailable
                state.readFailed -> ui.markReadFailed
                else -> null
            },
            noticeIsError = true,
        )
        HorizontalDivider(color = colors.onBackground.copy(alpha = .10f))

        if (state.rootId == null) {
            if (state.entries.isEmpty() && !state.hasMore) {
                EmptyChat(sync, state.fetchedAt, ui.noThreads, onRefresh)
                return@Column
            }
            VisibleRows(followedList, state.entries.size, 0, onVisible)
            LatestFirstList("thread-list", followedList, state.entries, { it.post.id }) {
                items(state.entries, key = { it.post.id }) { row ->
                    ThreadPreview(row, channelName(row.post.channelId), author(row.post)) {
                        onOpen(row.post.channelId, row.post.id)
                    }
                    HorizontalDivider(color = colors.onBackground.copy(alpha = .08f))
                }
                if (state.hasMore) item(key = "more") {
                    MoreButton(ui.moreThreads, state.refreshing, onMore)
                }
            }
        } else if (state.root == null && state.replies.isEmpty()) {
            EmptyChat(sync, state.fetchedAt, ui.threadUnavailable, onRefresh)
        } else key(state.rootId, state.focusReply) {
            val replyCount = maxOf(state.root?.replyCount ?: 0, state.replies.size)
            val headers = (if (replyCount > 0) 1 else 0) + (if (state.root != null) 1 else 0) + (if (state.hasMore) 1 else 0)
            val (list, restored) = rememberLinkList(LocalPostLinkHistory.current?.thread, state.replies, headers)
            val folds = remember(list) { MessageFolds(list) }
            SideEffect { folds.retainThreadAnchor(state.root, state.replies) }
            val density = LocalDensity.current
            val padding = remember(folds, density) {
                // Apply the fold anchor during the same measure pass as the expanding text.
                object : PaddingValues by PaddingValues(horizontal = 16.dp, vertical = 8.dp) {
                    override fun calculateTopPadding() = with(density) { 8.dp + folds.extraTopPx.toDp() }
                }
            }
            val scope = rememberCoroutineScope()
            val jump by remember { derivedStateOf { list.canScrollForward } }
            val pending = if (state.channelId != null) pendingMessages(MessageTarget(state.channelId, state.rootId))
                else emptyList()
            if (state.channelId != null) {
                FollowThreadKeyboard(list)
                FollowPending(list, pending.lastOrNull(), reverse = false)
                RevealSentMessage(list, MessageTarget(state.channelId, state.rootId), state.replies, headers)
            }
            // A single search hit can arrive before its thread. It has no final list offset.
            val canPosition = state.focusReply == null || state.root != null &&
                state.replies.any { it.id == state.focusReply }
            var positioned by rememberSaveable(state.rootId, canPosition) { mutableStateOf(restored) }
            LaunchedEffect(state.firstUnreadId, state.refreshing, headers, state.replies.size, canPosition) {
                if (!canPosition || positioned || state.fetchedAt == 0L) return@LaunchedEffect
                if (state.focusReply == null && (state.refreshing || state.issue != null)) return@LaunchedEffect
                val index = state.replies.indexOfFirst { it.id == (state.focusReply ?: state.firstUnreadId) }
                if (state.focusReply != null && index < 0) return@LaunchedEffect
                if (index >= 0 && (state.focusReply != null || !list.canScrollBackward) && !list.isScrollInProgress) {
                    list.scrollToItem(headers + index)
                }
                positioned = true
            }
            val last = state.replies.lastOrNull()
            val arrivals = arrivals(list, state.replies, enabled = positioned && state.focusReply == null,
                lastItem = headers + state.replies.size + pending.size - 1) { it.id }
            if (positioned && state.focusReply == null && !state.refreshing && state.issue == null &&
                last != null && last.createdAt == state.readThrough) {
                TrackRead(list, state.rootId, state.replies, headers, state.firstUnreadId, folds, onVisible, onRead)
            } else VisibleRows(list, state.replies.size, headers, onVisible)
            Box(Modifier.fillMaxWidth().weight(1f)) {
                LazyColumn(
                    Modifier.fillMaxSize().testTag("thread-detail"),
                    state = list, contentPadding = padding, verticalArrangement = Arrangement.Bottom,
                ) {
                    state.root?.let { root ->
                        item(key = root.id) {
                            PostRowContent(root, author(root), threadTime(root.createdAt), grouped = false, folds = folds)
                            TextButton(
                                onClick = { onOriginal(root.channelId, root.id) }, modifier = Modifier.testTag("thread-original"),
                            ) { Text(ui.goToMessage) }
                        }
                    }
                    if (replyCount > 0) item(key = "divider") {
                        HorizontalDivider(color = colors.onBackground.copy(alpha = .12f))
                        Text(
                            "${ui.replies} · $replyCount",
                            Modifier.padding(vertical = 10.dp),
                            style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                        )
                    }
                    if (state.hasMore) item(key = "older") {
                        MoreButton(ui.olderReplies, state.refreshing, onMore)
                    }
                    items(state.replies, key = { it.id }) { reply ->
                        val highlight = if (reply.id == state.focusReply) Modifier.fillMaxWidth()
                            .background(colors.primary.copy(alpha = .14f)).testTag("focused-reply") else Modifier
                        Column(highlight) {
                            if (reply.id == state.firstUnreadId) NewMessagesDivider()
                            PostRowContent(reply, author(reply), threadTime(reply.createdAt), grouped = false, folds = folds)
                        }
                    }
                    items(pending, key = { it.key }) { OutgoingPost(it) }
                }
                if (jump) FilledTonalButton(
                    onClick = { scope.launch { list.scrollToItem((list.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)) } },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp).testTag("thread-latest"),
                ) { Text(ui.jumpLabel(arrivals)) }
            }
            SelectionBar(folds.selection, state.replies, state.root, thread = true)
            if (state.root?.deleted == false && state.channelId != null) MessageInput(state.channelId, state.rootId)
        }
    }
}

@Composable
internal fun FollowThreadKeyboard(list: LazyListState, ime: WindowInsets = WindowInsets.ime) {
    val density = LocalDensity.current
    // Keep the last visible reply above the keyboard, even in history. Without a
    // keyboard, follow a growing draft only when already at the end of the thread.
    LaunchedEffect(list, ime, density) {
        var previous = 0
        var atEnd = false
        snapshotFlow { list.layoutInfo.viewportSize.height to list.canScrollForward }.collect { (height, clipped) ->
            val lost = previous - height
            previous = height
            if (clipped && height > 0 && lost > 0 && !list.isScrollInProgress &&
                (atEnd || ime.getBottom(density) > 0)) {
                list.scrollBy(lost.toFloat())
            }
            // Growing the viewport clamps the list to the bottom automatically.
            atEnd = !list.canScrollForward
        }
    }
}

@Composable
private fun TrackRead(
    list: LazyListState, root: String, replies: List<ChatPost>, headers: Int,
    firstUnreadId: String?, folds: MessageFolds, onVisible: (IntRange) -> Unit, onRead: (String) -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = LocalWindowInfo.current
    val jumpHeight = with(LocalDensity.current) { 56.dp.roundToPx() }
    LaunchedEffect(list, lifecycle, root, replies, headers, firstUnreadId, jumpHeight) {
        // Newest-first coordinates. ThreadReader independently validates the server cursor.
        var next = replies.lastIndex - replies.indexOfFirst { it.id == firstUnreadId }.coerceAtLeast(0)
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var exposure = ThreadExposure()
            var pending = IntRange.EMPTY
            try {
                snapshotFlow {
                    if (!window.isWindowFocused) null
                    else Triple(list.layoutInfo, list.isScrollInProgress, list.canScrollForward)
                }.map { frame ->
                    if (frame == null) {
                        exposure = ThreadExposure()
                        pending = IntRange.EMPTY
                        return@map IntRange.EMPTY
                    }
                    val (layout, moving, jump) = frame
                    val top = layout.viewportStartOffset
                    val bottom = layout.viewportEndOffset - if (jump) jumpHeight else 0
                    val full = layout.visibleItemsInfo.mapNotNull { row ->
                        val index = row.index - headers
                        val reply = replies.getOrNull(index) ?: return@mapNotNull null
                        if (folds.isCollapsed(reply.id)) return@mapNotNull null
                        if (row.key == reply.id && exposure.visible(reply.id, row.size, bottom - top,
                                top - row.offset, bottom - row.offset)) replies.lastIndex - index else null
                    }
                    // Preserve fully exposed rows during a continuous scroll. A jump to a
                    // disjoint window must never turn skipped rows into read replies.
                    if (full.isNotEmpty()) {
                        // A folded reply can split a viewport into several runs. Prefer the
                        // one with the next unread reply, never bridge the hidden text.
                        val start = full.indexOfFirst { it <= next }.coerceAtLeast(0)
                        var end = start
                        while (end < full.lastIndex && full[end + 1] == full[end] - 1) end++
                        val current = full[end]..full[start]
                        pending = if (pending.isEmpty() || pending.last + 1 < current.first ||
                            current.last + 1 < pending.first) current
                        else minOf(pending.first, current.first)..maxOf(pending.last, current.last)
                    }
                    if (moving) IntRange.EMPTY else pending
                }.distinctUntilChanged().collectLatest { range ->
                    onVisible(range)
                    if (!range.isEmpty()) {
                        delay(350)
                        onRead(root)
                        if (next in range) next = range.first - 1
                        pending = IntRange.EMPTY
                    }
                }
            } finally {
                onVisible(IntRange.EMPTY)
            }
        }
    }
}

@Composable
private fun VisibleRows(list: LazyListState, count: Int, headers: Int, onVisible: (IntRange) -> Unit) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val window = LocalWindowInfo.current
    LaunchedEffect(list, count, headers) {
        snapshotFlow {
            val first = (list.firstVisibleItemIndex - headers).coerceAtLeast(0)
            val layout = list.layoutInfo
            val item = layout.visibleItemsInfo.lastOrNull()
            val last = ((item?.index ?: -1) - headers).coerceAtMost(count - 1)
            if (last < first) IntRange.EMPTY
            else if (headers == 0) first..last
            else {
                // Invalidate an in-flight membership preflight if a dialog or navigation hides the last reply.
                val canRead = lifecycle == Lifecycle.State.RESUMED && window.isWindowFocused &&
                    !list.isScrollInProgress && item != null && item.offset + item.size <= layout.viewportEndOffset
                maxOf(if (canRead) 0 else 1, count - 1 - last)..(count - 1 - first)
            }
        }.collect { onVisible(it) }
    }
}

@Composable
private fun ThreadPreview(row: ThreadEntry, channel: String, author: String, open: () -> Unit) {
    val ui = LocalStrings.current
    val post = row.post
    val colors = MaterialTheme.colorScheme
    val reader = LocalThreadReader.current
    var menu by remember(post.id, row.activity, row.unread, post.replyCount) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().testTag("thread-${post.id}")
            .combinedClickable(onClick = open, onLongClick = { menu = true })
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        if (menu && reader != null) DropdownMenu(expanded = true, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(ui.channelText("Пометить прочитанным", "Mark as read")) },
                modifier = Modifier.testTag("thread-mark-read"),
                onClick = {
                    menu = false
                    reader.markRead(row)
                },
            )
            ThreadFollowAction(post) { menu = false }
        }
        PostAvatar(post, author)
        Column(Modifier.padding(start = 12.dp).weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    channel, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                    color = colors.onBackground, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (post.fromIntegration) BotBadge() else UserStatusIcon(post.userId, post = true)
                Text(threadTime(row.activity), Modifier.padding(start = 6.dp),
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            }
            val body = markdownPreview(post.displayText(ui)).ifBlank { if (post.imageIds.isNotEmpty()) ui.image else ui.attachment }
            Text(
                "$author · $body", modifier = Modifier.padding(vertical = 4.dp),
                color = colors.onBackground, maxLines = 3, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
            )
            val stats = buildList {
                add("${ui.replies} · ${post.replyCount}")
                if (row.unread > 0) add("${ui.newReplies} · ${row.unread}")
                if (row.mentions > 0) add("@ ${row.mentions}")
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                ThreadFaces(post)
                Text(
                    stats.joinToString("    "), style = MaterialTheme.typography.labelLarge,
                    color = if (row.unread > 0 || row.mentions > 0) colors.primary else colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun MoreButton(label: String, loading: Boolean, action: () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        TextButton(onClick = action, enabled = !loading, modifier = Modifier.testTag("thread-more")) { Text(label) }
    }
}

private val threadDate = DateTimeFormatter.ofPattern("dd.MM HH:mm")
private fun threadTime(value: Long): String {
    val local = localTime(value)
    return local.format(if (local.toLocalDate() == LocalDate.now()) clock else threadDate)
}
