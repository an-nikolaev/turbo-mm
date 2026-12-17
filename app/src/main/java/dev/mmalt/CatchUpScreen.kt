package dev.mmalt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

internal data class UnreadChat(val channel: ChatChannel, val badge: ChatBadge)

internal fun Directory.unreadChats(sidebar: SidebarState, teamId: String?) =
    inWorkspace(teamId).channels.mapNotNull { channel ->
        channel.listBadge(sidebar.badges)?.takeUnless { it.muted }?.let { UnreadChat(channel, it) }
    }

@Composable
internal fun CatchUpScreen(
    reader: ChatController, directory: Directory, sidebar: SidebarState, teamId: String?,
    onBack: () -> Unit, onOpen: (ChatChannel) -> Unit,
) {
    val ui = LocalStrings.current
    val state by reader.state.collectAsStateWithLifecycle()
    val unread = remember(directory.channels, sidebar.badges, teamId) { directory.unreadChats(sidebar, teamId) }
    var skipped by rememberSaveable(directory.selfId, teamId) { mutableStateOf(emptyList<String>()) }
    var focus by rememberSaveable(directory.selfId, teamId) { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var pending by remember(directory.selfId, teamId) { mutableStateOf<UnreadChat?>(null) }
    val remaining = unread.filterNot { it.channel.id in skipped || it.channel.id == pending?.channel?.id }
    val card = remaining.firstOrNull { it.channel.id == focus } ?: remaining.firstOrNull()
    val skippedCount = unread.count { it.channel.id in skipped }
    LaunchedEffect(card?.channel?.id) { focus = card?.channel?.id.orEmpty() }
    // The server marks the whole channel. Cancel if its unread snapshot changed during undo.
    fun commit() {
        val row = pending ?: return
        pending = null
        if (row in unread) reader.markRead(row.channel)
    }
    val commitLatest by rememberUpdatedState(::commit)
    LaunchedEffect(pending) {
        if (pending != null) {
            delay(3500)
            commitLatest()
        }
    }
    fun back() {
        commit()
        onBack()
    }
    BackHandler(onBack = ::back)
    AppTheme {
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
            CompactHeader(ui.channelText("Непрочитанные", "Catch up"), state.directorySync, directory.fetchedAt,
                ::back, { refresh++; reader.refresh() }, "catch-up-back", "catch-up-refresh")
            HorizontalDivider()
            if (state.readFailed) Text(ui.channelText("Не удалось отметить прочитанным", "Could not mark as read"),
                Modifier.padding(horizontal = 16.dp), color = colors.error)
            if (card != null) key(card.channel.id) {
                val channel = card.channel
                val badge = card.badge
                val after = state.positions[channel.id]?.takeIf { it.matches(badge) }?.readAt ?: badge.lastViewedAt
                val hidden by reader.highlights.hidden.collectAsStateWithLifecycle()
                val stream = remember(reader, channel.updatedAt, after, badge, refresh) {
                    reader.highlights.preview(directory, channel, after, badge.includesReplies)
                }
                val preview = key(stream) { stream.collectAsStateWithLifecycle(ChatPreview()).value }
                Text(ui.channelText("Осталось чатов · ${remaining.size}", "Chats left · ${remaining.size}"),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurfaceVariant)
                // A lookup belongs to this card, not the whole reader. Leaving it cancels a slow permalink.
                val thread by checkNotNull(reader.features).threads.state.collectAsStateWithLifecycle()
                val follow = rememberChatNavigation(reader, state.selected?.id, state.focusPost,
                    thread, originChannelId = channel.id)
                val openExternal = rememberExternalLink()
                val browser = remember(openExternal) {
                    object : UriHandler {
                        override fun openUri(uri: String) {
                            commitLatest()
                            openExternal(uri)
                        }
                    }
                }
                CompositionLocalProvider(
                    LocalChatLink provides { commitLatest(); follow(it) },
                    LocalUriHandler provides browser,
                    LocalBotActions provides null,
                ) {
                    CatchUpCard(card, directory, preview, hidden, Modifier.weight(1f),
                        onSkip = {
                            commit()
                            skipped = skipped + channel.id
                        },
                        onRead = {
                            commit()
                            pending = card
                        },
                        onOpen = {
                            commit()
                            onOpen(channel)
                        })
                }
            } else Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Text(if (skippedCount > 0) ui.channelText("Пропущено · $skippedCount", "Skipped · $skippedCount")
                    else if (pending != null || state.pendingReads.isNotEmpty()) ui.channelText("Сохраняем…", "Saving…")
                    else ui.channelText("Нет непрочитанных чатов", "No unread chats"),
                    style = MaterialTheme.typography.titleMedium, color = colors.onBackground)
                if (skippedCount > 0) TextButton(onClick = { skipped = emptyList() },
                    modifier = Modifier.testTag("catch-up-revisit")) {
                    Text(ui.channelText("Вернуться к пропущенным", "Review skipped chats"))
                }
            }
            pending?.let { row ->
                Row(Modifier.fillMaxWidth().background(colors.secondaryContainer).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(row.channel.displayTitle(ui), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = colors.onSecondaryContainer)
                    TextButton(onClick = { focus = row.channel.id; pending = null },
                        modifier = Modifier.testTag("catch-up-undo")) { Text(ui.channelText("Отменить", "Undo")) }
                }
            }
        }
    }
}

@Composable
internal fun CatchUpCard(
    row: UnreadChat, directory: Directory, preview: ChatPreview, hidden: Set<String>,
    modifier: Modifier = Modifier, onSkip: () -> Unit, onRead: () -> Unit, onOpen: () -> Unit,
) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val (channel, badge) = row
    var drag by remember(row, preview.denied) { mutableFloatStateOf(0f) }
    val skip by rememberUpdatedState(onSkip)
    val read by rememberUpdatedState(onRead)
    val title = channel.peerId?.let { directory.names[it] } ?: channel.displayTitle(ui)
    val posts = preview.timeline.posts.filterNot { it.id in hidden || it.rootId in hidden }
    Column(modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
        Card(Modifier.weight(1f).fillMaxWidth().offset { IntOffset(drag.roundToInt(), 0) }
            .testTag("catch-up-card").pointerInput(row, preview.denied) {
                val threshold = 64.dp.toPx()
                detectHorizontalDragGestures(
                    onDragStart = { drag = 0f },
                    onDragCancel = { drag = 0f },
                    onDragEnd = {
                        if (drag >= threshold && !preview.denied) read()
                        if (drag <= -threshold) skip()
                        drag = 0f
                    },
                ) { _, amount -> drag += amount }
            }, colors = CardDefaults.cardColors(containerColor = colors.surfaceContainer)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                val count = ui.channelText("Непрочитанных · ${badge.unread}", "Unread · ${badge.unread}")
                Text(count + if (badge.mentions > 0) "    @ ${badge.mentions}" else "",
                    color = colors.primary, style = MaterialTheme.typography.labelLarge)
                if (preview.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (posts.isNotEmpty()) {
                    Text(if (preview.cached) ui.channelText("Последние из кеша", "Latest from cache")
                        else ui.channelText("Последние сообщения", "Latest messages"),
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    posts.forEach { post ->
                        val author = post.authorOverride.ifBlank {
                            if (post.userId == directory.selfId) ui.you else
                                directory.names[post.userId] ?: preview.timeline.names[post.userId] ?: ui.user
                        }
                        Column {
                            Text(author, style = MaterialTheme.typography.titleSmall, color = colors.primary)
                            key(post.id) {
                                val body = if (post.files.isEmpty()) post else post.copy(otherFiles = 0)
                                MessageContents(body)
                                if (post.imageIds.isNotEmpty()) {
                                    if (LocalMedia.current != null) PostImages(post.imageIds) else Text(ui.image)
                                } else if (post.files.isEmpty() && !body.hasBotCards && body.messageText(ui).isBlank()) {
                                    Text(ui.attachment)
                                }
                                AttachmentList(post.files)
                            }
                        }
                    }
                } else if (!preview.loading) Text(if (preview.denied) ui.channelText("Чат недоступен", "Chat unavailable")
                    else ui.channelText("Нет доступных сообщений для просмотра", "No preview available"))
            }
        }
        TextButton(onClick = onOpen, enabled = !preview.denied, modifier = Modifier.fillMaxWidth().testTag("catch-up-open")) {
            Text(ui.channelText("Открыть чат", "Open chat"))
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onSkip, modifier = Modifier.weight(1f).testTag("catch-up-skip")) {
                Text(ui.channelText("← Пропустить", "← Skip"))
            }
            Button(onClick = onRead, enabled = !preview.denied, modifier = Modifier.weight(1f).testTag("catch-up-read")) {
                Text(ui.channelText("Прочитано →", "Mark read →"))
            }
        }
    }
}

@Composable
internal fun ChatPost.shortPreview(ui: UiStrings) =
    markdownPreview(displayText(ui).take(800)).ifBlank { if (imageIds.isEmpty()) ui.attachment else ui.image }
