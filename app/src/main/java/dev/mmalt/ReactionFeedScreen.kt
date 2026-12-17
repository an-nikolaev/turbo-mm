package dev.mmalt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.time.format.DateTimeFormatter

internal val UiStrings.reactionFeed get() = if (locale.language == "ru") "Реакции" else "Reactions"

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
    val entries = remember(state.entries, channels) { state.entries.filter { it.post.channelId in channels } }
    val list = rememberLazyListState(reader.position.first, reader.position.second)
    val owner = LocalLifecycleOwner.current
    DisposableEffect(reader) {
        reader.show()
        onDispose { reader.hide() }
    }
    // A reaction is read on this device only. Do not mark its chat or another team's feed as read.
    LaunchedEffect(reader, owner, list, entries) {
        if (entries.none { it.unread }) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow {
                val layout = list.layoutInfo
                layout.visibleItemsInfo.mapNotNullTo(hashSetOf()) { item ->
                    if (item.offset >= layout.viewportStartOffset &&
                        item.offset + item.size <= layout.viewportEndOffset) item.key as? String else null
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
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
            CompactHeader(
                title = ui.reactionFeed, sync = state.sync, fetched = state.fetchedAt,
                onBack = ::back, onRefresh = ::refresh,
                backTag = "reaction-feed-back", refreshTag = "reaction-feed-refresh",
            )
            HorizontalDivider()
            if (entries.isEmpty()) {
                EmptyChat(state.sync, state.fetchedAt, ui.emptyReactionFeed, ::refresh)
            } else LazyColumn(Modifier.fillMaxSize().testTag("reaction-feed-list"), state = list) {
                items(entries, key = { it.id }) { entry ->
                    val post = entry.post
                    val channel = channels.getValue(post.channelId)
                    val title = channel.peerId?.let(directory.names::get) ?: channel.displayTitle(ui)
                    val actor = directory.names[entry.actor] ?: state.names[entry.actor] ?: "@${entry.actor.take(6)}"
                    val preview = markdownPreview(post.displayText(ui)).ifBlank {
                        if (post.imageIds.isEmpty()) ui.attachment else ui.image
                    }
                    Row(Modifier.fillMaxWidth().testTag("received-${entry.id}").clickable {
                        reader.markSeen(setOf(entry.id))
                        reader.position = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
                        onOpen(post)
                    }.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Box(Modifier.widthIn(min = 36.dp, max = 88.dp).semantics {
                            contentDescription = ":${entry.name}:"
                        }, contentAlignment = Alignment.CenterStart) {
                            EmojiGlyph(entry.name, EmojiCatalog.label(entry.name), LocalCustomEmoji.current[entry.name],
                                26.dp, animations = LocalMedia.current?.emojiAnimations)
                        }
                        Column(Modifier.weight(1f).padding(start = 8.dp)) {
                            Text(actor, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                                color = if (entry.unread) colors.primary else colors.onBackground)
                            val details = listOfNotNull(title, if (post.reply) ui.threadReply else null,
                                localTime(entry.at).format(reactionDate))
                            Text(details.joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                            Text(preview, Modifier.padding(top = 5.dp), maxLines = 3, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium, color = colors.onBackground)
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}
