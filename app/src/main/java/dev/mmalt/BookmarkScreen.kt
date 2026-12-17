package dev.mmalt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.format.DateTimeFormatter

internal val LocalBookmarks = staticCompositionLocalOf<BookmarkReader?> { null }

@Composable
internal fun BookmarkMenuItem(post: ChatPost, onDismiss: () -> Unit) {
    val ui = LocalStrings.current
    val reader = LocalBookmarks.current ?: return
    val state by reader.state.collectAsStateWithLifecycle()
    val saved = state.ids?.contains(post.id)
    val pending = post.id in state.pending
    val label = when {
        pending -> ui.saving
        saved == true -> ui.removeBookmark
        saved == false -> ui.bookmark
        state.checking -> ui.checkingBookmarks
        else -> ui.retryBookmarks
    }
    DropdownMenuItem(
        text = { Text(label) }, modifier = Modifier.testTag("message-bookmark"),
        enabled = !pending && (saved != null || !state.checking),
        onClick = {
            if (saved == null) reader.refresh() else {
                reader.change(post, !saved)
                onDismiss()
            }
        },
    )
}

private val bookmarkDate = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")

@Composable
internal fun BookmarkScreen(
    reader: BookmarkReader, directory: Directory, onBack: () -> Unit, onOpen: (ChatPost) -> Unit,
) {
    BackHandler(onBack = onBack)
    val ui = LocalStrings.current
    DisposableEffect(reader) {
        reader.show()
        onDispose { reader.hide() }
    }
    val state by reader.state.collectAsStateWithLifecycle()
    val channels = remember(directory.channels) { directory.channels.associateBy { it.id } }
    AppTheme {
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
            CompactHeader(
                title = ui.bookmarks, sync = state.sync, fetched = state.fetchedAt,
                onBack = onBack, onRefresh = reader::refresh,
                backTag = "bookmarks-back", refreshTag = "bookmarks-refresh",
            )
            HorizontalDivider()
            if (state.posts.isEmpty() && state.next == null) {
                EmptyChat(state.sync, state.fetchedAt, ui.emptyBookmarks, reader::refresh)
            } else LazyColumn(Modifier.fillMaxSize().testTag("bookmark-list")) {
                items(state.posts, key = { it.id }) { post ->
                    val channel = channels[post.channelId] ?: return@items
                    val title = channel.peerId?.let(directory.names::get) ?: channel.displayTitle(ui)
                    val sender = post.authorOverride.ifBlank {
                        if (post.userId == directory.selfId) ui.you else directory.names[post.userId].orEmpty()
                    }
                    val preview = markdownPreview(post.displayText(ui)).ifBlank {
                        if (post.imageIds.isEmpty()) ui.attachment else ui.image
                    }
                    Row(
                        Modifier.fillMaxWidth().testTag("bookmark-${post.id}")
                            .clickable { onOpen(post) }
                            .padding(start = 16.dp, top = 12.dp, end = 4.dp, bottom = 12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(title, style = MaterialTheme.typography.titleSmall, color = colors.onBackground,
                                fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val details = listOfNotNull(sender.takeIf { it.isNotBlank() },
                                if (post.reply) ui.threadReply else null, localTime(post.createdAt).format(bookmarkDate))
                            Text(details.joinToString(" · "), color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(preview, Modifier.padding(top = 6.dp), maxLines = 4, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium, color = colors.onBackground)
                        }
                        if (post.id in state.pending) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else Tool(Glyph.Close, ui.removeBookmark, "remove-bookmark-${post.id}") {
                            reader.change(post, save = false)
                        }
                    }
                    HorizontalDivider()
                }
                if (state.next != null) item(key = "more") {
                    TextButton(onClick = reader::more, enabled = !state.sync.refreshing,
                        modifier = Modifier.fillMaxWidth().testTag("bookmarks-more")) {
                        Text(ui.moreBookmarks)
                    }
                }
            }
        }
    }
}
