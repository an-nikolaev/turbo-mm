package dev.mmalt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.time.format.DateTimeFormatter

internal val UiStrings.reactionFeed get() = if (locale.language == "ru") "Реакции" else "Reactions"
internal val UiStrings.markAllReactionsRead get() = channelText("Прочитать все", "Mark all as read")

private val UiStrings.emptyReactionFeed get() = if (locale.language == "ru")
    "Здесь появятся реакции других людей на ваши сообщения и ответы"
else "Reactions to your messages and replies will appear here"

private val reactionDate = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")

@Composable
internal fun ReactionFeedScreen(
    reader: ReactionFeed, directory: Directory, onBack: () -> Unit, onOpen: (ChatPost) -> Unit, teamId: String? = null,
) {
    val ui = LocalStrings.current
    val state by reader.state.collectAsStateWithLifecycle()
    val channels = remember(directory.channels, teamId) {
        directory.inWorkspace(teamId).channels.associateBy { it.id }
    }
    val events = remember(state.entries, channels) {
        state.entries.filter { it.post.channelId in channels }
    }
    val groups = remember(events) { events.groupByPost() }
    val unread = groups.any { it.unread }
    val catalog = emojiCatalog()
    var inspecting by remember(reader, teamId) { mutableStateOf<Pair<String, String>?>(null) }
    val list = rememberLazyListState(reader.position.first, reader.position.second)
    val owner = LocalLifecycleOwner.current
    val window = LocalWindowInfo.current
    DisposableEffect(reader) {
        reader.show()
        onDispose { reader.hide() }
    }
    // A reaction is read on this device only. Do not mark its chat or another team's feed as read.
    LaunchedEffect(reader, owner, list, groups, inspecting != null) {
        if (!unread || inspecting != null) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow {
                val layout = list.layoutInfo
                buildSet<String> {
                    if (!window.isWindowFocused) return@buildSet
                    for (item in layout.visibleItemsInfo) {
                        val group = groups.getOrNull(item.index) ?: continue
                        if (item.key == group.post.id && group.unread && item.offset >= layout.viewportStartOffset &&
                            item.offset + item.size <= layout.viewportEndOffset) {
                            group.entries.filter { it.unread }.mapTo(this) { it.id }
                        }
                    }
                }
            }.collect { reader.markSeen(it) }
        }
    }
    fun back() {
        reader.position = 0 to 0
        onBack()
    }
    fun refresh() = reader.refresh(force = true)
    BackHandler(onBack = ::back)
    AppTheme {
        val colors = MaterialTheme.colorScheme
        inspecting?.let { (id, name) ->
            val group = groups.firstOrNull { it.post.id == id }
            if (group == null) LaunchedEffect(id) { inspecting = null }
            else {
                val names = remember(group.actors, state.names, directory.names) {
                    buildMap {
                        for (actor in group.actors) {
                            val label = directory.names[actor] ?: state.names[actor] ?: continue
                            put(actor, label)
                        }
                    }
                }
                CompositionLocalProvider(LocalReactorNames provides names) {
                    ReactorDialog(name, group.keys, group.counts, catalog, directory.selfId,
                        select = { inspecting = id to it }, dismiss = { inspecting = null })
                }
            }
        }
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
            CompactHeader(
                title = ui.reactionFeed, sync = state.sync, fetched = state.fetchedAt,
                onBack = ::back, onRefresh = ::refresh,
                backTag = "reaction-feed-back", refreshTag = "reaction-feed-refresh",
                statusAction = if (!unread) null else ({
                    TextButton({ reader.markAllSeen(directory, teamId) }, Modifier.testTag("reaction-feed-read-all")) {
                        Text(ui.markAllReactionsRead)
                    }
                }),
            )
            HorizontalDivider()
            if (unread && state.sync.issue != null) {
                SyncStatus(state.sync, state.fetchedAt, null, compact = false)
            }
            if (groups.isEmpty()) {
                EmptyChat(state.sync, state.fetchedAt, ui.emptyReactionFeed, ::refresh)
            } else LatestFirstList("reaction-feed-list", list, events, { it.id }, unread = { it.unread }) {
                // The jump button counts new events even when the first card stays the same.
                items(groups, key = { it.post.id }) { group ->
                    val post = group.post
                    val channel = channels.getValue(post.channelId)
                    val title = channel.peerId?.let(directory.names::get) ?: channel.displayTitle(ui)
                    ReactionPost(group, title, catalog, actorName = {
                        directory.names[it] ?: state.names[it] ?: "@${it.take(6)}"
                    }, inspect = { inspecting = post.id to it }) {
                        reader.markSeen(group.entries.mapTo(hashSetOf()) { it.id })
                        reader.position = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
                        onOpen(post)
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun ReactionPost(
    group: ReactionGroup, title: String, catalog: EmojiCatalog?, actorName: (String) -> String,
    inspect: (String) -> Unit, open: () -> Unit,
) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val post = group.post
    val actors = group.actors.take(2).joinToString(", ", transform = actorName)
    val more = group.actors.size - 2
    Column(Modifier.fillMaxWidth().testTag("received-${post.id}").clickable(onClick = open)
        .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (post.reply) "$title · ${ui.threadReply}" else title,
                Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                color = if (group.unread) colors.primary else colors.onBackground)
            Text(localTime(group.latest.at).format(reactionDate), style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant)
        }
        val previewModifier = Modifier.padding(top = 4.dp).testTag("received-preview-${post.id}")
        if (post.imageIds.isNotEmpty() && post.text.isBlank() && !post.hasBotCards) {
            val label = if (post.imageIds.size == 1) ui.image
                else "${ui.channelText("Фото", "Photos")} · ${post.imageIds.size}"
            val files = if (post.otherFiles > 0) " [${ui.attachments} · ${post.otherFiles}]" else ""
            Text("[$label]$files", previewModifier, style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant)
        } else {
            ReactionPreview(post.displayText(ui), if (post.imageIds.isEmpty()) ui.attachment else ui.image, previewModifier)
        }
        Text(if (more > 0) "$actors +$more" else actors, Modifier.padding(top = 6.dp),
            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(group.counts.keys.toList(), key = { it }) { name ->
                Box(Modifier.testTag("received-emoji-${post.id}-$name").clickable(
                    role = Role.Button, onClickLabel = ui.channelText("Кто отреагировал", "See who reacted"),
                    onClick = { inspect(name) },
                ).heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.background(colors.onSurface.copy(alpha = .075f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 5.dp)) {
                        ReactionLabel(name, group.counts.getValue(name), catalog, LocalMedia.current?.emojiAnimations)
                    }
                }
            }
        }
    }
}
