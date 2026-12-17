package dev.mmalt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.format.DateTimeFormatter

private val searchDate = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")

@Composable
internal fun MessageSearchScreen(
    reader: MessageSearch, directory: Directory, onBack: () -> Unit, onOpen: (ChatPost) -> Unit,
) {
    val state by reader.state.collectAsStateWithLifecycle()
    val recent by reader.recent.collectAsStateWithLifecycle()
    val saved by reader.saved.state.collectAsStateWithLifecycle()
    val ui = LocalStrings.current
    val channels = remember(directory.channels) { directory.channels.associateBy { it.id } }
    val list = key(reader, state.local, state.filters) {
        rememberLazyListState(reader.position.first, reader.position.second)
    }
    val focus = LocalFocusManager.current
    val input = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var field by remember(reader, directory.selfId) { mutableStateOf(TextFieldValue(state.query, TextRange(state.query.length))) }
    fun edit(value: TextFieldValue, target: Pair<String, String>? = null) {
        field = value
        reader.edit(value.text, target)
    }
    fun close() {
        focus.clearFocus()
        reader.clear()
        onBack()
    }
    fun submit() {
        if (!state.canSubmit || state.loading) return
        focus.clearFocus()
        list.requestScrollToItem(0)
        reader.submit()
    }
    fun replay(entry: RecentSearch) {
        focus.clearFocus()
        field = TextFieldValue(entry.query, TextRange(entry.query.length))
        reader.replay(entry)
        list.requestScrollToItem(0)
    }
    BackHandler(onBack = ::close)
    AppTheme {
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Tool(Glyph.Back, ui.back, "search-back", ::close)
                Text(ui.searchMessages, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    color = colors.onBackground, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (state.query.isNotBlank()) {
                    val entry = reader.entry()
                    val pinned = entry in saved.entries
                    val label = if (pinned) ui.peopleText("Unsave search", "Убрать запрос из сохранённых")
                        else ui.peopleText("Save search", "Сохранить запрос")
                    IconToggleButton(checked = pinned, onCheckedChange = { reader.saved.toggle(entry) },
                        enabled = saved.ready && (pinned || saved.entries.size < MAX_SAVED_SEARCHES),
                        modifier = Modifier.testTag("save-search").semantics { contentDescription = label }) {
                        Text(if (pinned) "★" else "☆", style = MaterialTheme.typography.headlineSmall)
                    }
                }
                if (reader.supportsLocal) AssistChip(onClick = {
                    reader.position = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
                    if (state.canSubmit) focus.clearFocus()
                    reader.useLocal(!state.local)
                }, label = { Text(if (state.local) ui.localSearch else ui.onlineSearch) }, leadingIcon = {
                    Box(Modifier.size(10.dp).background(
                        if (state.local) Color(0xffdb4343) else Color(0xff1baf69), CircleShape))
                }, modifier = Modifier.testTag("search-local"))
            }
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = field, onValueChange = { edit(it) }, singleLine = true,
                    modifier = Modifier.weight(1f).focusRequester(input).onFocusChanged { focused = it.isFocused }
                        .testTag("search-query"),
                    placeholder = {
                        val hint = when {
                            state.filters.bookmarked -> ui.peopleText("Search bookmarks", "Поиск в закладках")
                            state.filters.type != SearchFileType.Messages -> ui.peopleText("File name", "Имя файла")
                            else -> ui.allChats
                        }
                        Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { submit() }),
                    trailingIcon = if (state.query.isEmpty()) null else ({
                        Tool(Glyph.Close, ui.clearSearch, "search-clear") { edit(TextFieldValue()); input.requestFocus() }
                    }),
                )
                TextButton(enabled = state.canSubmit && !state.loading && directory.selfId.isNotBlank(),
                    onClick = ::submit, modifier = Modifier.testTag("search-submit")) { Text(ui.search) }
            }
            LaunchedEffect(reader) { if (state.query.isEmpty() && state.fetchedAt == 0L) input.requestFocus() }
            if (!focused || field.searchFilter() == null) {
                SearchFilterBar(state.filters, reader.supportsBookmarks, reader::filter)
            }
            if (state.fetchedAt == 0L && !state.loading && state.issue == null) {
                val hint = when {
                    state.local && state.filters.bookmarked -> ui.peopleText(
                        "Up to 300 bookmarks cached on this device.", "До 300 закладок из кеша телефона.")
                    state.local -> ui.localSearchHint
                    state.filters.bookmarked -> ui.peopleText(
                        "Search bookmarks from the server. Leave blank to show all.",
                        "Поиск по загруженным с сервера закладкам. Пустой запрос покажет все.")
                    state.filters.type != SearchFileType.Messages -> ui.peopleText(
                        "Search file names across chats.", "Поиск по именам файлов во всех чатах.")
                    else -> ui.searchHint
                }
                Text(hint,
                    Modifier.padding(horizontal = 16.dp).padding(bottom = 4.dp).testTag("search-mode-hint"),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            if (focused && !state.loading) SearchSuggestions(field, directory, state.local || state.filters.bookmarked, ::edit)
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("search-loading"))
            else HorizontalDivider()
            if (saved.failed || saved.entries.size >= MAX_SAVED_SEARCHES && state.query.isNotBlank() && reader.entry() !in saved.entries) {
                Text(if (saved.failed) ui.peopleText("Saved searches unavailable", "Сохранённые запросы недоступны")
                    else ui.peopleText("Remove a saved search to add another", "Уберите один из сохранённых запросов, чтобы добавить новый"),
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
            }
            val issue = state.issue
            if (issue != null) Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(when (issue) {
                    SearchIssue.Offline -> ui.searchOffline
                    SearchIssue.Timeout -> ui.peopleText("Search timed out. Try again or narrow the query.",
                        "Сервер не успел ответить. Повторите поиск или уточните запрос.")
                    SearchIssue.Unavailable -> if (reader.supportsLocal && !state.local) ui.peopleText(
                        "Server search unavailable. Try Offline.", "Поиск на сервере недоступен. Попробуйте «Офлайн».")
                        else ui.searchUnavailable
                    SearchIssue.InvalidQuery -> ui.searchInvalid
                    SearchIssue.DirectChoice -> ui.peopleText("Select an existing direct message from the in: suggestions.",
                        "Выберите личный чат из подсказок in:")
                    SearchIssue.Server -> ui.searchFailed
                }, Modifier.weight(1f), color = colors.error, style = MaterialTheme.typography.bodyMedium)
                if (issue != SearchIssue.DirectChoice) {
                    TextButton(onClick = reader::retry, modifier = Modifier.testTag("search-retry")) { Text(ui.retry) }
                }
            }
            fun applicable(entry: RecentSearch): Boolean =
                (!state.local || entry.local) && (state.filters == SearchFilters() || state.filters == entry.filters)
            val suggestions = recent.filter(::applicable)
            val pins = saved.entries.filter(::applicable)
            if (state.query.isEmpty() && (suggestions.isNotEmpty() || pins.isNotEmpty()) &&
                state.fetchedAt == 0L && !state.loading && issue == null) {
                LazyColumn(Modifier.fillMaxSize().testTag("recent-searches")) {
                    if (pins.isNotEmpty()) item {
                        Text(ui.peopleText("Saved searches", "Сохранённые запросы"),
                            Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            color = colors.onBackground, style = MaterialTheme.typography.titleSmall)
                    }
                    itemsIndexed(pins) { index, entry ->
                        SearchHistoryRow(entry, reader.supportsLocal, "search-saved-$index", { replay(entry) }) {
                            TextButton(enabled = saved.ready, onClick = { reader.saved.toggle(entry) },
                                modifier = Modifier.testTag("search-unsave-$index")) {
                                Text(ui.peopleText("Remove", "Убрать"))
                            }
                        }
                    }
                    if (suggestions.isNotEmpty()) item {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(ui.peopleText("Recent searches", "Последние запросы"), Modifier.weight(1f),
                                color = colors.onBackground, style = MaterialTheme.typography.titleSmall)
                            TextButton(onClick = reader::clearHistory, modifier = Modifier.testTag("search-clear-history")) {
                                Text(ui.peopleText("Clear all", "Очистить всё"))
                            }
                        }
                    }
                    itemsIndexed(suggestions) { index, entry ->
                        SearchHistoryRow(entry, reader.supportsLocal, "search-recent-$index", { replay(entry) })
                    }
                }
                return@Column
            }
            if (state.fetchedAt != 0L && state.posts.isEmpty() && state.nextPage == null && !state.loading &&
                issue == null && (!focused || field.searchFilter() == null)) {
                Text(ui.searchEmpty,
                    Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            LazyColumn(Modifier.fillMaxSize().testTag("search-results"), state = list) {
                items(state.posts, key = { it.id }) { post ->
                    val channel = channels[post.channelId] ?: return@items
                    val title = channel.peerId?.let { directory.names[it] ?: state.names[it] } ?: channel.displayTitle(ui)
                    val author = post.authorOverride.ifBlank {
                        if (post.userId == directory.selfId) ui.you
                        else directory.names[post.userId] ?: state.names[post.userId].orEmpty()
                    }
                    val details = listOfNotNull(author.ifBlank { null }, if (post.reply) ui.threadReply else null,
                        localTime(post.createdAt).format(searchDate))
                    Column(Modifier.fillMaxWidth().testTag("search-result-${post.id}").clickable {
                        focus.clearFocus()
                        reader.position = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
                        onOpen(post)
                    }.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Text(listOf(title, channel.teamName).filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.titleSmall, color = colors.onBackground,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(details.joinToString(" · "), color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val filename = remember(post, state.filters, state.query, state.fileNames[post.id]) {
                            state.fileNames[post.id] ?: state.filters.type.filename(post, state.query)
                        }
                        if (!filename.isNullOrBlank()) Text(filename, color = colors.primary,
                            style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (filename.isNullOrBlank() || post.text.isNotBlank() || post.hasBotCards) ResultSnippet(post, state.query)
                    }
                    HorizontalDivider()
                }
                if (state.nextPage != null && issue == null) item(key = "more") {
                    TextButton(onClick = reader::more, enabled = !state.loading,
                        modifier = Modifier.fillMaxWidth().testTag("search-more")) { Text(ui.searchMore) }
                }
            }
        }
    }
}

@Composable
private fun SearchHistoryRow(entry: RecentSearch, showMode: Boolean, tag: String, replay: () -> Unit,
    trailing: @Composable () -> Unit = {}) {
    val ui = LocalStrings.current
    val labels = listOfNotNull(
        if (showMode) { if (entry.local) ui.localSearch else ui.onlineSearch } else null,
        if (entry.filters.bookmarked) ui.bookmarkFilter() else null,
        if (entry.filters.type != SearchFileType.Messages) ui.fileType(entry.filters.type) else null,
        if (entry.filters.scope != SearchScope.All) ui.scopeTitle(entry.filters.scope) else null,
    )
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).heightIn(min = 48.dp).testTag(tag).clickable(onClick = replay)
            .padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.Center) {
            Text(entry.query, color = MaterialTheme.colorScheme.onBackground,
                style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (labels.isNotEmpty()) Text(labels.joinToString(" · "),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        }
        trailing()
    }
}

private fun UiStrings.scopeTitle(scope: SearchScope) = when (scope) {
    SearchScope.All -> peopleText("All chats", "Все чаты")
    SearchScope.Direct -> peopleText("DMs & groups", "Личные и групповые")
    SearchScope.Channels -> peopleText("Channels", "Каналы")
    SearchScope.Replies -> peopleText("Thread replies", "Ответы в тредах")
    SearchScope.TopLevel -> peopleText("Top-level messages", "Без ответов из тредов")
    SearchScope.Links -> peopleText("With links", "Со ссылками")
}

private fun UiStrings.bookmarkFilter() = peopleText("Bookmarked", "В закладках")

private fun UiStrings.fileType(type: SearchFileType) = when (type) {
    SearchFileType.Messages -> peopleText("All messages", "Все сообщения")
    SearchFileType.Files -> peopleText("All files", "Все файлы")
    SearchFileType.Images -> peopleText("Images", "Изображения")
    SearchFileType.Video -> peopleText("Video", "Видео")
    SearchFileType.Audio -> peopleText("Audio", "Аудио")
    SearchFileType.Documents -> peopleText("Documents", "Документы")
    SearchFileType.Archives -> peopleText("Archives", "Архивы")
}

@Composable
private fun SearchFilterBar(filters: SearchFilters, supportsBookmarks: Boolean, onChange: (SearchFilters) -> Unit) {
    val ui = LocalStrings.current
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (supportsBookmarks) FilterChip(selected = filters.bookmarked,
            onClick = { onChange(filters.copy(bookmarked = !filters.bookmarked)) },
            label = { Text(ui.bookmarkFilter()) }, modifier = Modifier.testTag("search-bookmarked"))
        Box {
            var open by remember { mutableStateOf(false) }
            val label = if (filters.type == SearchFileType.Messages) ui.peopleText("Files", "Файлы") else ui.fileType(filters.type)
            FilterChip(selected = filters.type != SearchFileType.Messages, onClick = { open = true },
                label = { Text("$label ▾") }, modifier = Modifier.testTag("search-type"))
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (type in SearchFileType.entries) DropdownMenuItem(
                    text = { Text(ui.fileType(type)) }, modifier = Modifier.testTag("search-type-$type"),
                    onClick = {
                        open = false
                        if (type != filters.type) onChange(filters.copy(type = type))
                    },
                )
            }
        }
        Box {
            var open by remember { mutableStateOf(false) }
            FilterChip(selected = filters.scope != SearchScope.All, onClick = { open = true },
                label = { Text(ui.scopeTitle(filters.scope) + " ▾") }, modifier = Modifier.testTag("search-scope"))
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (scope in SearchScope.entries) DropdownMenuItem(text = { Text(ui.scopeTitle(scope)) },
                    modifier = Modifier.testTag("search-scope-$scope"),
                    onClick = { open = false; onChange(filters.copy(scope = scope)) })
            }
        }
    }
}

@Composable
private fun ResultSnippet(post: ChatPost, query: String) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val term = remember(query) {
        query.trim().split(' ').firstOrNull { it.isNotBlank() && ':' !in it }?.trim('"').orEmpty()
    }
    // The regular Markdown preview ends after 512 characters. Locate matches in long posts too.
    val text = remember(post, term, ui) {
        val body = post.displayText(ui)
        val at = if (term.isEmpty()) 0 else body.indexOf(term, ignoreCase = true)
        val start = (at - 50).coerceAtLeast(0)
        if (start == 0) body else "…" + body.substring(start)
    }
    val preview = markdownPreview(text).ifBlank { ui.attachment }
    val annotated = buildAnnotatedString {
        append(preview)
        val index = preview.indexOf(term, ignoreCase = true)
        if (index >= 0 && term.isNotEmpty()) addStyle(
            SpanStyle(background = colors.primaryContainer, color = colors.onPrimaryContainer, fontWeight = FontWeight.Bold),
            index, index + term.length,
        )
    }
    Text(annotated, Modifier.padding(top = 4.dp), color = colors.onBackground,
        style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
}
