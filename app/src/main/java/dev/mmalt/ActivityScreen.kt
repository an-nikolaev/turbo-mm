package dev.mmalt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.format.DateTimeFormatter

internal enum class ActivityFilter {
    All, Direct, Threads, Mentions, Reactions;

    fun title(ui: UiStrings) = when (this) {
        All -> ui.channelText("Все", "All")
        Direct -> ui.channelText("ЛС", "DMs")
        Threads -> ui.channelText("Треды", "Threads")
        Mentions -> ui.channelText("@ Упоминания", "@ Mentions")
        Reactions -> ui.reactionFeed
    }
}

internal data class ActivityEvent(
    val type: ActivityFilter,
    val post: ChatPost,
    val at: Long,
    val fetched: Long,
    val reaction: ReceivedReaction? = null,
    val mention: String? = null,
) {
    val key = reaction?.let { "reaction:${it.id}" } ?:
        if (type == ActivityFilter.Threads) "thread:${post.id}" else "message:${post.id}"
}

internal fun activityEvents(
    filter: ActivityFilter,
    channels: Map<String, ChatChannel>,
    self: String,
    snapshot: ActivitySnapshot,
    mentions: MentionsState,
    feed: ReactionFeedState,
    follows: Map<String, ThreadFollow>,
    hidden: Set<String>,
): List<ActivityEvent> {
    fun accepts(kind: ActivityFilter) = filter == ActivityFilter.All || filter == kind
    fun ChatPost.visible() = channelId in channels && !deleted && !system && caption != PostCaption.Disappearing &&
        id !in hidden && rootId !in hidden
    val rows = mutableListOf<ActivityEvent>()
    if (accepts(ActivityFilter.Mentions) && mentions.sync.issue != SyncIssue.NoAccess) {
        for (hit in mentions.hits) {
            if (hit.post.visible()) rows += ActivityEvent(ActivityFilter.Mentions, hit.post, hit.post.createdAt,
                mentions.fetchedAt, mention = hit.preview)
        }
    }
    if (accepts(ActivityFilter.Direct)) {
        for (post in snapshot.direct.posts) {
            val kind = channels[post.channelId]?.kind
            if (kind != ChannelKind.Direct && kind != ChannelKind.Group) continue
            if (post.visible() && post.userId != self) rows += ActivityEvent(ActivityFilter.Direct, post, post.createdAt,
                snapshot.direct.fetchedAt)
        }
    }
    if (accepts(ActivityFilter.Threads)) {
        snapshot.threads?.let { page ->
            for (row in page.rows) {
                val post = row.post
                if (post.visible() && (follows[post.id]?.enabled ?: post.following) != false) {
                    rows += ActivityEvent(ActivityFilter.Threads, post, row.activity, page.fetchedAt)
                }
            }
        }
    }
    if (accepts(ActivityFilter.Reactions)) {
        for (event in feed.entries) {
            if (event.post.visible()) rows += ActivityEvent(ActivityFilter.Reactions, event.post, event.at, event.fetchedAt,
                reaction = event)
        }
    }
    // A direct message mentioning the user is one event, still available under both filters.
    return rows.distinctBy { it.key }.sortedWith(compareByDescending<ActivityEvent> { it.at }.thenBy { it.key })
}

@Composable
internal fun ActivityScreen(
    reader: ChatController, directory: Directory, teamId: String?, onBack: () -> Unit,
    onOpen: (ChatPost, Long, Map<String, String>) -> Unit, onThread: (ChatPost) -> Unit,
) {
    val features = checkNotNull(reader.features)
    val ui = LocalStrings.current
    val mentions = features.mentions?.state?.collectAsStateWithLifecycle()?.value ?: MentionsState()
    val feed = features.feed?.state?.collectAsStateWithLifecycle()?.value ?: ReactionFeedState()
    val follows by features.threads.follows.collectAsStateWithLifecycle()
    val hidden by reader.highlights.hidden.collectAsStateWithLifecycle()
    val channels = remember(directory.channels, teamId) {
        directory.inWorkspace(teamId).channels.associateBy { it.id }
    }
    var filter by rememberSaveable(directory.selfId) { mutableStateOf(ActivityFilter.All) }
    val positions = rememberSaveableStateHolder()
    var refresh by remember { mutableIntStateOf(0) }
    val snapshot = key(reader, directory.selfId, teamId) {
        var saved by remember { mutableStateOf(reader.highlights.lastActivity(directory.selfId, teamId) ?: ActivitySnapshot()) }
        LaunchedEffect(refresh, directory.selfId) {
            reader.highlights.activity(directory.selfId, teamId, refresh > 0).collect { saved = it }
        }
        saved
    }
    LaunchedEffect(reader, directory.selfId) {
        features.mentions?.updateDirectory(directory)
        features.mentions?.show()
        features.feed?.refresh()
    }
    val entries = remember(filter, channels, snapshot, mentions, feed.entries, follows, hidden) {
        activityEvents(filter, channels, directory.selfId, snapshot, mentions, feed, follows, hidden)
    }
    val names = remember(snapshot, mentions.names, feed.names, directory.names) {
        snapshot.threads?.names.orEmpty() + snapshot.direct.names + mentions.names + feed.names + directory.names
    }
    val sync = SyncState(refreshing = snapshot.sync.refreshing || mentions.sync.refreshing || feed.sync.refreshing)
    val partial = snapshot.sync.issue != null || mentions.sync.issue != null || feed.sync.issue != null
    BackHandler(onBack = onBack)
    AppTheme {
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
            CompactHeader(ui.channelText("Активность", "Activity"), sync, 0, onBack, {
                refresh++
                features.mentions?.refresh()
                features.feed?.refresh(force = true)
            }, "activity-back", "activity-refresh",
                notice = when {
                    sync.refreshing -> ui.channelText("Обновляем…", "Updating…")
                    partial -> ui.channelText("Неполные данные", "Partial results")
                    else -> ui.channelText("Недавние", "Recent")
                }, noticeIsError = partial && !sync.refreshing)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActivityFilter.entries.forEach { item ->
                    FilterChip(selected = item == filter, onClick = { filter = item },
                        modifier = Modifier.testTag("activity-filter-$item"), label = { Text(item.title(ui)) })
                }
            }
            val hint = when (filter) {
                ActivityFilter.Direct -> ui.channelText("Входящие из кеша недавних личных и групповых чатов",
                    "Cached incoming messages from recent direct and group chats")
                ActivityFilter.Threads -> ui.channelText("Подписки по времени последнего ответа", "Followed threads by latest reply")
                ActivityFilter.Mentions -> if (mentions.localPreview) ui.channelText("Упоминания из кеша", "Cached mentions")
                    else ui.channelText("Загруженные упоминания", "Loaded mentions")
                ActivityFilter.Reactions -> ui.channelText("Реакции на ваши сообщения", "Reactions to your messages")
                ActivityFilter.All -> ui.channelText("Недавние события и входящие ЛС из кеша", "Recent activity and cached incoming DMs")
            }
            Text(hint, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            if (entries.isEmpty()) {
                Text(if (sync.refreshing) ui.channelText("Загружаем…", "Loading…")
                    else ui.channelText("В загруженных данных нет событий", "No events in loaded data"),
                    Modifier.padding(16.dp), color = colors.onSurfaceVariant)
            } else positions.SaveableStateProvider("${teamId.orEmpty()}:$filter") {
                val list = rememberLazyListState()
                LatestFirstList("activity-list", list, entries, { it.key }) {
                    items(entries, key = { it.key }) { event ->
                        ActivityRow(event, channels.getValue(event.post.channelId), directory.selfId, names) {
                            event.reaction?.let { features.feed?.markSeen(setOf(it.id)) }
                            if (event.type == ActivityFilter.Threads) onThread(event.post)
                            else onOpen(event.post, event.fetched, names)
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

private val activityDate = DateTimeFormatter.ofPattern("dd.MM HH:mm")

@Composable
private fun ActivityRow(
    event: ActivityEvent, channel: ChatChannel, self: String, names: Map<String, String>, onClick: () -> Unit,
) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val post = event.post
    val reaction = event.reaction
    fun name(id: String) = if (id == self) ui.you else names[id] ?: "@${id.take(6)}"
    val title = channel.peerId?.let(names::get) ?: channel.displayTitle(ui)
    val author = reaction?.let { name(it.actor).withoutBidiControls() } ?: post.displayAuthor { name(post.userId) }
    val text = event.mention ?: post.shortPreview(ui)
    Column(Modifier.fillMaxWidth().testTag("activity-${event.key}").clickable(onClick = onClick)
        .padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(event.type.title(ui), color = colors.primary, style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.weight(1f))
            Text(localTime(event.at).format(activityDate), style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (reaction != null) {
                EmojiGlyph(reaction.name, EmojiCatalog.label(reaction.name), LocalCustomEmoji.current[reaction.name],
                    22.dp, animations = LocalMedia.current?.emojiAnimations)
                Spacer(Modifier.width(8.dp))
            }
            Text(listOf(author, title).distinct().joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = colors.onBackground, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        }
        Text(text, maxLines = 3, overflow = TextOverflow.Ellipsis,
            color = colors.onBackground, style = MaterialTheme.typography.bodyMedium)
    }
}
