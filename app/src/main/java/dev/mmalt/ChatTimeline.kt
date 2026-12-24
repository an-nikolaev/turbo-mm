package dev.mmalt

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun ChatTimeline(
    state: ChatState, onOlder: () -> Unit, onRefresh: () -> Unit, onVisibleHistory: (IntRange) -> Unit,
    onThread: (String) -> Unit, onLatest: () -> Unit,
    onContinue: () -> Unit, onRead: ((String, String, Boolean) -> Unit)?, onProgress: ((List<ChatPost>) -> Unit)?,
    active: Boolean = true,
) {
    val timeline = state.displayed
    val ui = LocalStrings.current
    val posts = timeline.posts
    val pending = if (!state.contextView && state.unreadWindow == null && state.selected != null) {
        pendingMessages(MessageTarget(state.selected.id)).asReversed()
    } else emptyList()
    val offset = pending.size
    if (posts.isEmpty() && timeline.before == null && pending.isEmpty()) {
        if (state.timelineSync.issue == SyncIssue.Missing) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                TextButton(onClick = onLatest) { Text(ui.latestMessages) }
            }
        } else EmptyChat(state.timelineSync, timeline.fetchedAt, ui.emptyChat, onRefresh)
        return
    }
    val place = if (!state.contextView && state.unreadWindow == null && state.unreadStart == null)
        state.selected?.let { LocalRecentChats.current?.anchor(it.id) } else null
    val (list, restored) = rememberLinkList(LocalPostLinkHistory.current?.chat, posts, offset, place, state.selected?.id)
    val startedWithQueue = remember(list) { posts.isEmpty() }
    val folds = remember(list) { MessageFolds(list) }
    val density = LocalDensity.current
    val padding = remember(folds, density) {
        // Read the reserve in the list's measure pass. A compositional padding update
        // arrives one pass after a lazy item's resize, when its anchor is already lost.
        object : PaddingValues by PaddingValues(bottom = 16.dp) {
            override fun calculateTopPadding() = with(density) { 8.dp + folds.extraTopPx.toDp() }
        }
    }
    if (active && !state.contextView && state.unreadWindow == null && state.selected != null) {
        RevealSentMessage(list, MessageTarget(state.selected.id), posts, offset)
        FollowPending(list, pending.firstOrNull(), reverse = true)
    }
    val scope = rememberCoroutineScope()
    val showJump by remember { derivedStateOf { list.canScrollBackward } }
    var dragged by rememberSaveable { mutableStateOf(false) }
    if (startedWithQueue) LaunchedEffect(list, posts.isEmpty()) {
        if (!dragged && place != null && posts.isNotEmpty()) {
            val index = posts.indexOfFirst { it.id == place.key }
            if (index >= 0) list.scrollToItem(index + offset, place.pixels)
        }
    }
    val unreadIndex = remember(posts, state.unreadStart, state.openingPosition) {
        timeline.firstUnread(state.unreadStart, state.openingPosition)
    }
    val marker = posts.getOrNull(unreadIndex)?.id
    val cachedBoundary = state.openingPosition != null &&
        posts.getOrNull(unreadIndex + 1)?.id == state.openingPosition.postId
    val gap = state.unreadWindow != null
    var positioned by rememberSaveable(state.unreadStart) { mutableStateOf(restored && place == null) }
    val head = posts.firstOrNull()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = LocalWindowInfo.current
    // A single fling can span several pages. Tie it to the actual newest post,
    // not the temporary head of the unread window.
    val newest = state.timeline.posts.firstOrNull()?.id
    val canRead = active && !state.contextView && onRead != null
    var manualEnd by remember(newest, canRead, state.readRevision) { mutableStateOf(false) }
    LaunchedEffect(list, lifecycle, newest, canRead, state.readRevision) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                list.interactionSource.interactions.collect { event ->
                    if (event is DragInteraction.Start) {
                        dragged = true
                        manualEnd = window.isWindowFocused && canRead
                    } else if (event is DragInteraction.Cancel) manualEnd = false
                }
            } finally {
                manualEnd = false
            }
        }
    }
    val ready = marker == null || positioned
    val arrivals = arrivals(list, posts, enabled = active && ready && !gap && !state.contextView &&
        state.focusPost == null && !state.locatingUnread && !state.unreadIssue) { it.id }
    if (active && gap && head != null && ready && !state.contextView && !state.locatingUnread && !state.unreadIssue) {
        LaunchedEffect(list, lifecycle, head.id) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                snapshotFlow {
                    val row = list.layoutInfo.visibleItemsInfo.firstOrNull()
                    // Ignore a frame measured before the latest page was prepended.
                    window.isWindowFocused && row != null && row.index <= 20 && posts.getOrNull(row.index)?.id == row.key
                }.first { it }
                onContinue()
            }
        }
    }
    if (active && onProgress != null && !state.contextView && ready &&
        (gap || !state.unreadIssue && !state.locatingUnread)) {
        TrackChannelProgress(list, posts, offset, gap, onProgress)
    }
    if (canRead && head != null && !gap && !state.unreadIssue &&
        !state.locatingUnread && state.timelineSync == SyncState() && ready) {
        val reachedHead = state.positions[head.channelId]?.postId == head.id
        LaunchedEffect(list, lifecycle, head.id, timeline.fetchedAt, reachedHead, state.readRevision) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var reported = false
                snapshotFlow {
                    when {
                        !window.isWindowFocused -> false
                        list.isScrollInProgress -> null
                        else -> !list.canScrollBackward && list.layoutInfo.visibleItemsInfo.any { it.key == head.id }
                    }
                }.collectLatest { atEnd ->
                    if (atEnd == false) {
                        manualEnd = false
                        reported = false
                    }
                    // Drag and fling may both settle at the same row. Consume the gesture once.
                    if (atEnd == true && (manualEnd || !reported && (reachedHead || onProgress == null))) {
                        reported = true
                        onRead(head.channelId, head.id, manualEnd)
                        manualEnd = false
                    }
                }
            }
        }
    }

    // Report only changes of page, ignoring the footer. Page zero is already polled.
    LaunchedEffect(list, posts.size, offset) {
        snapshotFlow {
            val first = (list.firstVisibleItemIndex - offset) / POSTS_PER_PAGE
            val last = (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) - offset
            first.coerceAtLeast(1)..(minOf(last, posts.lastIndex) / POSTS_PER_PAGE)
        }.collect { onVisibleHistory(it) }
    }

    // Reverse layout pins the latest post to the bottom. Stable keys anchor a reader in history.
    LaunchedEffect(head?.id, state.focusPost, marker, cachedBoundary, state.locatingUnread, state.timelineSync.refreshing) {
        if (state.focusPost != null && !restored) {
            val index = posts.indexOfFirst { it.id == state.focusPost }
            if (index >= 0) list.scrollToItem(index + offset, -list.layoutInfo.viewportSize.height / 4)
        } else if (marker != null && !positioned && !state.locatingUnread && !state.unreadIssue &&
            (cachedBoundary || !state.timelineSync.refreshing)) {
            if (!dragged && !list.isScrollInProgress) {
                list.scrollToItem(unreadIndex + offset)
                val layout = list.layoutInfo
                val height = layout.visibleItemsInfo.firstOrNull { it.key == marker }?.size
                if (height != null) list.scrollToItem(unreadIndex + offset, height - layout.viewportSize.height * 4 / 5)
            }
            positioned = true
        }
    }
    if (active && ready && !state.locatingUnread && timeline.before != null && !state.loadingOlder &&
        !state.olderFailed && state.timelineSync.issue == null) {
        LaunchedEffect(timeline.before, gap, offset) {
            snapshotFlow {
                list.canScrollBackward &&
                    (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1) >= offset + posts.size - 4
            }.first { it }
            onOlder()
        }
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
            LazyColumn(
                Modifier.fillMaxSize().testTag("timeline"), state = list, reverseLayout = true,
                contentPadding = padding,
            ) {
                itemsIndexed(pending, key = { _, item -> item.key }) { _, item ->
                    Box(Modifier.padding(horizontal = 16.dp)) { OutgoingPost(item) }
                }
                itemsIndexed(posts, key = { _, post -> post.id }) { index, post ->
                    val author = post.displayAuthor {
                        if (post.webhook) ui.peopleText("Webhook", "Вебхук")
                        else if (post.userId == state.directory.selfId) ui.you
                        else timeline.names[post.userId] ?: state.directory.names[post.userId] ?: ui.user
                    }
                    val time = localTime(post.createdAt)
                    val previous = posts.getOrNull(index + 1)
                    val firstOfDay = previous == null || localTime(previous.createdAt).toLocalDate() != time.toLocalDate()
                    val highlight = if (state.focusPost == post.id) {
                        Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = .12f))
                    } else Modifier
                    Column(Modifier.fillMaxWidth().testTag("post-${post.id}").then(highlight).padding(horizontal = 16.dp)) {
                        if (firstOfDay) DayDivider(time.toLocalDate())
                        if (index == unreadIndex) NewMessagesDivider()
                        if (post.system || post.deleted) {
                            Text(
                                if (post.deleted) ui.deleted else post.displayText(ui),
                                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall,
                            )
                        } else {
                            val grouped = index != unreadIndex && !firstOfDay && !previous.system && !previous.deleted &&
                                !previous.fromIntegration && !post.fromIntegration &&
                                previous.userId == post.userId && previous.iconUrl == post.iconUrl &&
                                post.createdAt - previous.createdAt in 0L..300_000L && !post.reply && !previous.reply
                            PostRowContent(post, author, time.format(clock), grouped, folds, showStatus = active) {
                                onThread(post.rootId.ifBlank { post.id })
                            }
                        }
                    }
                }
                if (timeline.before != null) item(key = "older") {
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                        if (state.loadingOlder) {
                            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        } else TextButton(onClick = onOlder, enabled = !state.locatingUnread, modifier = Modifier.testTag("older")) {
                            Text(if (state.olderFailed) ui.retryHistory else ui.loadHistory)
                        }
                    }
                }
            }
            if (!gap && !state.contextView && (showJump || state.unreadIssue || state.locatingUnread)) FilledTonalButton(
                onClick = {
                    manualEnd = false
                    if (state.unreadIssue || state.locatingUnread) onLatest()
                    scope.launch { list.scrollToItem(0) }
                },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp).testTag("latest"),
            ) { Text(ui.jumpLabel(arrivals)) }
        }
        if (active) SelectionBar(folds.selection, posts)
        if (state.contextView) {
            FilledTonalButton(onClick = onLatest,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(vertical = 8.dp).testTag("latest")) {
                Text(ui.latest)
            }
        } else if (gap || state.unreadIssue) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (state.unreadIssue) {
                TextButton(onClick = onContinue, enabled = active, modifier = Modifier.weight(1f)) {
                    Text(ui.retryUnread)
                }
            } else {
                if (state.locatingUnread) {
                    CircularProgressIndicator(Modifier.padding(start = 16.dp).size(18.dp), strokeWidth = 2.dp)
                }
                Spacer(Modifier.weight(1f))
            }
            if (gap) TextButton(onClick = {
                manualEnd = false
                onLatest()
                scope.launch { list.scrollToItem(0) }
            }, modifier = Modifier.testTag("latest")) { Text(ui.latest) }
        }
    }
}

// REST and the WebSocket can arrive in either order. Only reveal the confirmed post
// in the destination that is still open, without following unrelated incoming traffic.
@Composable
internal fun RevealSentMessage(list: LazyListState, target: MessageTarget, posts: List<ChatPost>, headers: Int = 0) {
    val composer = LocalComposer.current ?: return
    val currentPosts by rememberUpdatedState(posts)
    val offset by rememberUpdatedState(headers)
    LaunchedEffect(list, composer, target) {
        composer.sent.filter { it.target == target }.collectLatest { sent ->
            withTimeoutOrNull(15_000) {
                val index = snapshotFlow { currentPosts.indexOfFirst { it.id == sent.postId } }.first { it >= 0 }
                list.scrollToItem(offset + index)
            }
        }
    }
}

@Composable
private fun TrackChannelProgress(
    list: LazyListState, posts: List<ChatPost>, offset: Int, gap: Boolean,
    progress: (List<ChatPost>) -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = LocalWindowInfo.current
    val button = if (gap) 0 else with(LocalDensity.current) { 56.dp.roundToPx() }
    val report by rememberUpdatedState(progress)
    val coverage = remember(list) { MessageCoverage() }
    var initial by remember(list) { mutableStateOf(true) }
    LaunchedEffect(list, lifecycle, posts, button, offset) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Give only the first layout a chance to settle. Continuing an unread
            // range must not create a new blind spot on every page.
            if (initial) {
                delay(120)
                initial = false
            }
            var previous = emptyList<ChatPost>()
            snapshotFlow { if (window.isWindowFocused) list.layoutInfo else null }.collect { layout ->
                if (layout == null) return@collect
                val bottom = layout.viewportStartOffset + if (list.canScrollBackward) button else 0
                val top = layout.viewportEndOffset
                if (top <= bottom) return@collect
                // Reverse layout measures offsets from the bottom of the viewport.
                val fullySeen = layout.visibleItemsInfo.mapNotNull { row ->
                    val post = posts.getOrNull(row.index - offset)?.takeIf { it.id == row.key } ?: return@mapNotNull null
                    post.takeIf { coverage.visible(it.id, row.size, row.offset, bottom, top) }
                }
                if (fullySeen != previous && fullySeen.isNotEmpty()) report(fullySeen)
                previous = fullySeen
            }
        }
    }
}

@Composable
internal fun NewMessagesDivider() {
    val ui = LocalStrings.current
    val dark = MaterialTheme.colorScheme.background.luminance() < .4f
    val color = if (dark) Color(0xFFF3C36B) else Color(0xFF885B00)
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("new-messages"), verticalAlignment = Alignment.CenterVertically) {
        HorizontalDivider(Modifier.weight(1f), color = if (dark) color else Color(0xFFD6A138))
        Text(ui.newMessages, Modifier.padding(start = 10.dp), color = color,
            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
    }
}

private val dayFormat = DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("ru"))
private val fullDayFormat = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("ru"))

@Composable
private fun DayDivider(day: LocalDate) {
    val ui = LocalStrings.current
    val today = LocalDate.now()
    val label = when (day) {
        today -> ui.today
        today.minusDays(1) -> ui.yesterday
        else -> day.format((if (day.year == today.year) dayFormat else fullDayFormat).withLocale(ui.locale))
    }
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        HorizontalDivider(Modifier.weight(1f), color = tint.copy(alpha = .20f))
        Text(label, Modifier.padding(horizontal = 12.dp), color = tint, style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold)
        HorizontalDivider(Modifier.weight(1f), color = tint.copy(alpha = .20f))
    }
}

@Composable
internal fun PostRowContent(
    post: ChatPost, author: String, time: String, grouped: Boolean,
    folds: MessageFolds? = null, showStatus: Boolean = true, onThread: (() -> Unit)? = null,
) {
    MessageScale {
        SelectablePost(folds?.selection, post, author) {
            MessageRow(post, author, time, grouped, folds, showStatus, onThread)
        }
    }
}

@Composable
private fun MessageRow(
    post: ChatPost, author: String, time: String, grouped: Boolean,
    folds: MessageFolds?, showStatus: Boolean, onThread: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val actions = LocalPostActions.current
    val ui = LocalStrings.current
    var showMenu by remember(post.id, post.deleted, actions != null) { mutableStateOf(false) }
    var press by remember(post.id) { mutableStateOf<Animatable<Float, AnimationVector1D>?>(null) }
    val layout = LocalThemePreferences.current?.layout ?: MessageLayout()
    // Preserve the hit targets of links, thumbnails and reactions inside the message.
    val expandFirst = layout.expandFirst && folds != null
    val open by rememberUpdatedState<() -> Unit> {
        if (!expandFirst || folds?.expand(post.id) != true) onThread?.invoke()
    }
    val gestures = if (post.deleted || actions == null && onThread == null) Modifier else Modifier
        .semantics {
            if (onThread != null) onClick(ui.openThread) { open(); true }
            if (actions != null) onLongClick(ui.messageActions) { showMenu = true; true }
        }
        .pointerInput(post.id, actions != null, onThread != null, expandFirst) {
            detectTapGestures(
                onPress = {
                    val current = Animatable(.10f)
                    press = current
                    try {
                        if (tryAwaitRelease() && !showMenu) current.animateTo(0f, tween(120))
                    } finally {
                        // A second press can start before the previous fade finishes.
                        if (press === current) press = null
                    }
                },
                onTap = if (onThread != null || expandFirst) { _ -> open() } else null,
                onLongPress = if (actions != null) { _ -> press = null; showMenu = true } else null,
            )
        }
    val menuHighlight = if (showMenu && actions != null) {
        MessageActions(actions, post, author, onThread, folds?.selection) { showMenu = false }
        Modifier.background(colors.primary.copy(alpha = .16f), MaterialTheme.shapes.small)
            .semantics { selected = true }
    } else Modifier.drawBehind {
        press?.let { drawRect(colors.onSurface, alpha = it.value) }
    }
    val action = when {
        post.deleted -> RightSwipe.Off
        layout.swipe == RightSwipe.Thread -> if (onThread == null) RightSwipe.Off else RightSwipe.Thread
        actions == null -> RightSwipe.Off
        layout.swipe == RightSwipe.Quote && !actions.tools.canCompose(post) -> RightSwipe.Off
        else -> layout.swipe
    }
    val swipe = messageSwipe(post.id, action) {
        when (action) {
            RightSwipe.Menu -> showMenu = true
            RightSwipe.Thread -> onThread?.invoke()
            RightSwipe.Quote -> actions?.tools?.select(post, author, PostTool.Quote)
            RightSwipe.Off -> Unit
        }
    }
    val spacing = layout.spacing
    // The first post in a run can be off screen. Observe the same batched profile
    // as a visible byline so that a late is_bot also expands the remaining rows.
    val botHeader = post.fromIntegration ||
        grouped && observedProfileSlot(post.userId, showStatus, presence = false)?.bot == true
    val showHeader = !grouped || botHeader
    val largeText = LocalDensity.current.fontScale > 1.2f
    Row(Modifier.testTag("message-body-${post.id}").then(gestures).then(swipe).then(menuHighlight)
        .padding(top = if (showHeader) spacing.first.dp else spacing.grouped.dp, bottom = spacing.bottom.dp)) {
        when {
            showHeader -> PostAvatar(post, author, showStatus)
            largeText -> Spacer(Modifier.width(38.dp))
            else -> Text(time, Modifier.width(38.dp).padding(top = 3.dp), color = colors.onSurfaceVariant,
                fontSize = 11.sp, textAlign = TextAlign.Center, maxLines = 1)
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            if (showHeader) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(author, Modifier.weight(1f, fill = false), color = colors.onBackground, maxLines = if (largeText) 2 else 1,
                    overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                if (botHeader) BotBadge()
                else if (showStatus) UserStatusIcon(post.userId, post = true)
                if (!largeText) PostTime(time, post.reply && onThread != null, Modifier.padding(start = 8.dp))
            }
            // A scaled timestamp no longer fits in the avatar gutter or beside a byline.
            if (largeText) Row(verticalAlignment = Alignment.CenterVertically) {
                PostTime(time, showHeader && post.reply && onThread != null)
            }
            if (!post.deleted) post.priority?.let { PriorityLabel(it) }
            val body = if (post.files.isEmpty()) post else post.copy(otherFiles = 0)
            if (body.hasBotCards || body.messageText(ui).isNotEmpty() || body.edited) {
                if (folds != null) CollapsibleMessage(body, folds) else MessageContents(body)
            }
            if (post.imageIds.isNotEmpty()) PostImages(post)
            MessagePreviews(post)
            if (post.files.isNotEmpty()) AttachmentList(post.files)
            PostReactions(post)
            if (onThread != null && (post.replyCount > 0 || post.rootId.isNotEmpty())) {
                FlowRow(Modifier.testTag("replies-${post.id}").clickable(onClickLabel = ui.openThread, onClick = onThread)
                    .heightIn(min = if (largeText) 48.dp else 38.dp), verticalArrangement = Arrangement.Center,
                    itemVerticalAlignment = Alignment.CenterVertically) {
                    ThreadFaces(post)
                    ReplyCount(post)
                    if (post.replyCount > 0) ThreadFollowBadge(post)
                }
            }
        }
    }
}

@Composable
private fun PostTime(time: String, reply: Boolean, modifier: Modifier = Modifier) {
    Text(time, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    if (reply) Text(LocalStrings.current.reply, Modifier.padding(start = 8.dp),
        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
}

@Composable
private fun ReplyCount(post: ChatPost) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (post.replyCount > 0) Canvas(Modifier.size(18.dp)) {
            val u = size.width / 24f
            val stroke = Stroke(1.9f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
            val arrow = Path().apply {
                moveTo(10 * u, 5 * u)
                lineTo(3 * u, 11 * u)
                lineTo(10 * u, 17 * u)
                lineTo(10 * u, 13 * u)
                quadraticTo(17 * u, 13 * u, 21 * u, 19 * u)
                quadraticTo(20 * u, 9 * u, 10 * u, 9 * u)
                close()
            }
            drawPath(arrow, colors.onSurfaceVariant, style = stroke)
        }
        Text(
            if (post.replyCount > 0) ui.replyCount(post.replyCount) else "${ui.openThread}  ›",
            Modifier.padding(horizontal = 2.dp), color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

internal val webLink = Regex("""https?://[^\s<>"`]+""", RegexOption.IGNORE_CASE)
