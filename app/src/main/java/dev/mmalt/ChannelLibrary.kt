package dev.mmalt

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class LibraryCursor(val page: Int = 0, val history: Boolean = false, val before: String? = null)
internal data class LibraryBatch(val files: List<ChannelFile>, val next: LibraryCursor?, val history: Boolean)

// Some database-backed installations return exactly the same search results for each page.
// Continue via post history there, or when the server does not offer file search at all.
internal suspend fun ChannelManagementApi.libraryBatch(
    channel: String, team: String?, cursor: LibraryCursor, known: Set<String>,
): LibraryBatch {
    if (!cursor.history) {
        try {
            val result = gallery(channel, team, cursor.page)
            if (result.rows.isEmpty() && !result.more || result.rows.any { it.attachment.id !in known }) {
                return LibraryBatch(result.rows, if (result.more) LibraryCursor(page = cursor.page + 1) else null, false)
            }
        } catch (e: ChatHttpException) {
            if (e.status != 501 && e.status != 404) throw e
        }
    }
    val posts = galleryHistory(channel, cursor.before)
    val oldest = posts.rows.lastOrNull()?.id
    val more = posts.more && oldest != null && oldest != cursor.before
    return LibraryBatch(posts.rows.flatMap { it.files },
        if (more) LibraryCursor(history = true, before = oldest) else null, true)
}

// Keep only file metadata and scroll positions for the lifetime of the channel panel.
// Image decoding and eviction are shared with the chat timeline.
internal class ChannelLibraryState {
    var rows by mutableStateOf(emptyList<ChannelFile>())
        private set
    var next by mutableStateOf<LibraryCursor?>(LibraryCursor())
        private set
    var history by mutableStateOf(false)
        private set
    var photos by mutableStateOf(false)
    val grid = LazyGridState()
    val list = LazyGridState()

    fun append(batch: LibraryBatch) {
        rows = (rows + batch.files).distinctBy { it.attachment.id }
        next = batch.next
        history = batch.history
    }

    fun clear() {
        rows = emptyList()
        next = LibraryCursor()
        history = false
    }
}

@Composable
internal fun ChannelLibrary(channel: String, team: String?, manager: ChannelManager, state: ChannelLibraryState) {
    val ui = LocalStrings.current
    val media = LocalMedia.current
    val follow = LocalChatLink.current
    var selection by remember { mutableStateOf<Pair<String, Bitmap?>?>(null) }
    var requesting by remember { mutableStateOf(state.next == LibraryCursor()) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(requesting) {
        if (!requesting) return@LaunchedEffect
        problem = null
        try {
            val cursor = state.next ?: return@LaunchedEffect
            val loaded = state.rows
            val batch = manager.load { libraryBatch(channel, team, cursor, loaded.mapTo(hashSetOf()) { it.attachment.id }) }
            state.append(batch)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is ChatHttpException && e.status in listOf(403, 404)) {
                state.clear()
                selection = null
                problem = ui.noAccess
            } else problem = ui.loadFailed
        } finally {
            requesting = false
        }
    }
    val photos = remember(state.rows) { state.rows.filter { it.photo } }
    val sources = remember(photos) { photos.map { it.attachment.id } }
    val selected = selection
    if (media != null && selected != null && selected.first in sources) {
        MediaViewer(media, sources, selected.first, selected.second) { selection = null }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(!state.photos, onClick = { state.photos = false },
            label = { Text(ui.channelText("Все файлы", "All files")) }, modifier = Modifier.testTag("library-all"))
        FilterChip(state.photos, onClick = { state.photos = true },
            label = { Text(ui.channelText("Фото", "Photos")) }, modifier = Modifier.testTag("library-photos"))
    }
    val entries = if (state.photos) photos else state.rows
    val view = if (state.photos) state.grid else state.list
    LazyVerticalGrid(
        columns = if (state.photos) GridCells.Adaptive(96.dp) else GridCells.Fixed(1),
        state = view, modifier = Modifier.fillMaxSize().testTag("channel-results"),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(entries, key = { it.attachment.id }, contentType = { state.photos }) { row ->
            val file = row.attachment
            if (state.photos && media != null) {
                PhotoTile(file.id, Modifier.fillMaxWidth().aspectRatio(1f).testTag("photo-${file.id}")
                    .semantics { contentDescription = file.name.ifBlank { ui.imageAttachment } }) {
                    selection = file.id to it
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { AttachmentList(listOf(file)) }
                    row.postId?.let { post ->
                        IconButton(
                            onClick = { manager.close(); follow(ChatLink.Post(post)) },
                            modifier = Modifier.testTag("file-post-${file.id}").semantics { contentDescription = ui.goToMessage },
                        ) { Text("↗", style = MaterialTheme.typography.titleLarge) }
                    }
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                when {
                    requesting -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    problem != null -> {
                        Text(problem.orEmpty(), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { requesting = true }) { Text(ui.retry) }
                    }
                    else -> {
                        if (state.history) Text(ui.channelText("Файлы из истории сообщений", "Files from message history"),
                            style = MaterialTheme.typography.bodySmall)
                        if (state.next != null) {
                            if (entries.isEmpty()) Text(ui.channelText(
                                "В этой части истории совпадений нет", "No matching files in this part of the history"))
                            TextButton(onClick = { requesting = true }, modifier = Modifier.testTag("channel-more")) {
                                Text(ui.channelText("Показать ещё", "Load more"))
                            }
                        } else if (entries.isEmpty()) {
                            Text(if (state.photos) ui.channelText("Нет фотографий", "No photos")
                                else ui.channelText("В чате нет файлов", "No files in this chat"))
                        }
                    }
                }
            }
        }
    }
}
