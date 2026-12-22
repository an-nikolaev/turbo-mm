package dev.mmalt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun ChatScreen(
    state: ChatState,
    onOpen: (ChatChannel) -> Unit,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOlder: () -> Unit,
    onSignOut: () -> Unit,
    onVisibleHistory: (IntRange) -> Unit = {},
    sidebar: SidebarState = SidebarState(),
    onToggleFolder: ((String) -> Unit)? = null,
    onThreads: (() -> Unit)? = null,
    onThread: (String) -> Unit = {},
    onLatest: (() -> Unit)? = null,
    onContinue: () -> Unit = {},
    onRead: ((String, String, Boolean) -> Unit)? = null,
    onProgress: ((List<ChatPost>) -> Unit)? = null,
    onMarkRead: ((ChatChannel) -> Unit)? = null,
    active: Boolean = true,
    rawBadges: Map<String, ChatBadge> = sidebar.badges,
    onBookmarks: (() -> Unit)? = null,
    onSearchMessages: (() -> Unit)? = null,
    workspace: WorkspaceState = WorkspaceState(),
    onWorkspace: (String) -> Unit = {},
    onReactions: (() -> Unit)? = null,
    reactionCount: Int = 0,
    onScheduled: (() -> Unit)? = null,
    onDrafts: (() -> Unit)? = null,
    draftCount: Int = 0,
    channelInfo: ChannelInfo? = null,
    hasTabs: Boolean = false,
    onMarkReactionsRead: (() -> Unit)? = null,
    onExtra: ((HomeShortcut) -> Unit)? = null,
) {
    val selected = state.selected
    val ui = LocalStrings.current
    val lists = rememberSaveableStateHolder()
    val directory = remember(state.directory, workspace.selected) { state.directory.inWorkspace(workspace.selected) }
    var filter by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    BackHandler(active && (selected != null || filter.isNotEmpty())) {
        if (selected != null) onBack() else {
            focus.clearFocus()
            filter = ""
        }
    }
    AppTheme(channelList = selected == null, active = active, bottomTabs = hasTabs && selected == null) {
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
            val sync = when {
                selected == null -> state.directorySync
                state.timelineSync.refreshing || state.timelineSync.issue != null -> state.timelineSync
                else -> state.historySync
            }
            val fetched = if (selected == null) state.directory.fetchedAt else state.timeline.fetchedAt
            if (selected == null) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    WorkspaceMenu(workspace, state.directory, sidebar.badges, Modifier.weight(1f)) {
                        focus.clearFocus()
                        filter = ""
                        onWorkspace(it)
                    }
                    Box(Modifier.widthIn(max = 145.dp)) {
                        if (state.readFailed && !sync.refreshing)
                            Text(ui.markReadFailed, color = colors.error, style = MaterialTheme.typography.labelMedium)
                        else SyncStatus(sync, fetched, state.connected)
                    }
                    if (sync.refreshing) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else Tool(Glyph.Refresh, ui.refresh, "refresh", onRefresh)
                    AccountMenu(onSignOut, onBookmarks, onSearchMessages, onScheduled.takeIf { onDrafts == null }, hasTabs)
                }
            } else {
                val manager = LocalChannelManager.current
                CompactHeader(
                    onTitle = if (manager == null) null else ({ manager.info(selected.id) }),
                    subtitle = channelInfo?.takeIf { it.channelId == selected.id }?.memberCount?.let {
                        ui.channelText("Участников · $it", "$it members")
                    },
                    title = selected.label(state.directory, ui), sync = sync, fetched = fetched,
                    onBack = onBack, onRefresh = onRefresh, backTag = "chat-back", refreshTag = "refresh",
                    connected = state.connected, noticeIsError = state.readFailed && !sync.refreshing,
                    notice = when {
                        state.readFailed && !sync.refreshing -> ui.markReadFailed
                        state.locatingUnread -> ui.loadingUnread
                        else -> null
                    },
                )
                if (active && channelInfo?.channelId == selected.id) key(selected.id) {
                    ChannelInfoBar(channelInfo)
                }
            }

            // Keep the directory composed across navigation, without drawing or exposing a hidden list.
            val directoryModifier = if (selected == null) Modifier else Modifier.clearAndSetSemantics {}
            Column(directoryModifier.layout { measurable, constraints ->
                val contents = measurable.measure(constraints)
                if (selected == null) layout(contents.width, contents.height) { contents.place(0, 0) }
                else layout(0, 0) {}
            }) {
                Search(filter, directory, onOpen) { filter = it }
                lists.SaveableStateProvider(workspace.selected ?: "all") {
                    var folded by rememberSaveable { mutableStateOf(emptyList<String>()) }
                    ChannelList(directory, state.directorySync, rememberLazyListState(), filter, sidebar, folded,
                        showStatuses = selected == null && active,
                        onToggle = onToggleFolder ?: { kind ->
                            folded = if (kind in folded) folded - kind else folded + kind
                        }, onOpen = {
                            focus.clearFocus()
                            onOpen(it)
                        }, onRefresh = onRefresh, rawBadges = rawBadges,
                        onMarkRead = if (selected == null && active) onMarkRead else null,
                        onThreads = onThreads, threadBadge = workspace.threads,
                        onReactions = onReactions, reactionCount = reactionCount,
                        onMarkReactionsRead = if (selected == null && active) onMarkReactionsRead else null,
                        onDrafts = onDrafts, draftCount = draftCount, onExtra = onExtra)
                }
            }
            if (selected != null) key(selected.id, state.focusPost) {
                HorizontalDivider(color = colors.onBackground.copy(alpha = .10f))
                Box(Modifier.weight(1f)) {
                    ChatTimeline(state, onOlder, onRefresh, onVisibleHistory, onThread,
                        onLatest ?: { onOpen(selected) }, onContinue, onRead, onProgress, active = active)
                }
                if (active && !state.contextView) MessageInput(selected.id)
            }
        }
    }
}

@Composable
internal fun SyncStatus(sync: SyncState, fetched: Long, connected: Boolean? = null, compact: Boolean = false) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val time = if (fetched > 0) shortDate(fetched) else ""
    val caption = when {
        sync.refreshing -> if (time.isEmpty()) ui.loading else ui.updating
        sync.issue == SyncIssue.Offline -> ui.offline
        sync.issue == SyncIssue.Server -> ui.syncFailed
        sync.issue == SyncIssue.Storage -> ui.storageError
        sync.issue == SyncIssue.NoAccess -> ui.noAccess
        sync.issue == SyncIssue.Missing -> ui.unavailable
        time.isEmpty() -> ui.opening
        else -> ui.updated
    }
    val failed = !sync.refreshing && sync.issue != null
    val indicator = when {
        failed -> colors.error
        sync.refreshing || time.isEmpty() -> colors.primary
        connected == false -> colors.onSurfaceVariant
        else -> if (colors.background.luminance() < .5f) Color(0xFF6AF0C3) else Color(0xFF098367)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.size(7.dp).background(indicator, CircleShape).semantics {
            if (connected != null) contentDescription = if (connected) ui.live else ui.polling
        })
        Spacer(Modifier.width(6.dp))
        Text(
            when {
                time.isEmpty() -> caption
                !compact -> "$caption · $time"
                failed || sync.refreshing -> caption
                else -> time
            },
            Modifier.testTag("sync-status"), color = if (failed) colors.error else colors.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End,
            maxLines = if (compact && failed) 2 else 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AccountMenu(
    onSignOut: () -> Unit, onBookmarks: (() -> Unit)?, onSearchMessages: (() -> Unit)?, onScheduled: (() -> Unit)?,
    hasTabs: Boolean,
) {
    val focus = LocalFocusManager.current
    val ui = LocalStrings.current
    var expanded by remember { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf(false) }
    Box {
        if (hasTabs) Tool(Glyph.Add, ui.channelText("Чаты и каналы", "Chats and channels"), "add-chat") { expanded = true }
        else Tool(Glyph.More, ui.menu, "menu") { expanded = true }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            PeopleMenuItem(showProfile = !hasTabs) { expanded = false; focus.clearFocus() }
            ChannelTools { expanded = false; focus.clearFocus() }
            if (hasTabs) return@DropdownMenu
            if (onSearchMessages != null) DropdownMenuItem(
                text = { Text(ui.searchMessages) }, modifier = Modifier.testTag("search-messages"),
                onClick = { expanded = false; focus.clearFocus(); onSearchMessages() },
            )
            if (onBookmarks != null) DropdownMenuItem(
                text = { Text(ui.bookmarks) }, modifier = Modifier.testTag("bookmarks"),
                onClick = { expanded = false; focus.clearFocus(); onBookmarks() },
            )
            if (onScheduled != null) DropdownMenuItem(
                text = { Text(ui.scheduledLabel) }, modifier = Modifier.testTag("scheduled"),
                onClick = { expanded = false; focus.clearFocus(); onScheduled() },
            )
            DropdownMenuItem(
                text = { Text(ui.settingsTitle) }, modifier = Modifier.testTag("settings"),
                onClick = { expanded = false; focus.clearFocus(); settings = true },
            )
        }
    }
    if (settings) SettingsPage(onSignOut, dismiss = { settings = false })
}

@Composable
private fun Search(value: String, directory: Directory, open: (ChatChannel) -> Unit, onChange: (String) -> Unit) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    BasicTextField(
        value = value, onValueChange = onChange, singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp)
            .background(colors.onBackground.copy(alpha = .085f), RoundedCornerShape(10.dp))
            .testTag("filter").semantics { contentDescription = ui.findChats },
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onBackground),
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
    ) { field ->
        Row(Modifier.heightIn(min = 40.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Mark(Glyph.Search, colors.onSurfaceVariant)
            Box(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                if (value.isEmpty()) Text(ui.findChats, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                field()
            }
            if (value.isNotEmpty()) Tool(Glyph.Close, ui.clearSearch, "clear-filter") {
                onChange("")
                focus.clearFocus()
            } else RecentButton(directory) { focus.clearFocus(); open(it) }
        }
    }
}

@Composable
private fun RecentButton(directory: Directory, open: (ChatChannel) -> Unit) {
    val history = LocalRecentChats.current ?: return
    val ui = LocalStrings.current
    val title = ui.channelText("Недавние чаты", "Recent chats")
    var expanded by remember { mutableStateOf(false) }
    IconButton(onClick = { expanded = true }, modifier = Modifier.size(40.dp)
        .testTag("recent-chats").semantics { contentDescription = title }) {
        val tint = MaterialTheme.colorScheme.onSurfaceVariant
        Canvas(Modifier.size(22.dp)) {
            val width = 1.8.dp.toPx()
            drawCircle(tint, size.width * .425f, style = Stroke(width))
            drawLine(tint, center, Offset(center.x, size.height * .24f), width, StrokeCap.Round)
            drawLine(tint, center, Offset(size.width * .68f, size.height * .61f), width, StrokeCap.Round)
        }
    }
    if (!expanded) return
    val visits by history.visits.collectAsState()
    val rows = remember(visits, directory.channels) {
        val channels = directory.channels.associateBy { it.id }
        visits.mapNotNull { channels[it.channel] }
    }
    var clearing by remember { mutableStateOf(false) }
    val clear = ui.channelText("Очистить историю", "Clear history")
    AlertDialog(onDismissRequest = { expanded = false }, title = { Text(if (clearing) clear else title) },
        text = {
            if (clearing) Text(ui.channelText("Удалить историю и позиции прокрутки во всех пространствах?",
                "Remove recent chats and scroll positions in all workspaces?"))
            else if (rows.isEmpty()) Text(ui.channelText("Здесь появятся чаты, которые вы открывали.", "Chats you open will appear here."))
            else LazyColumn {
                items(rows, key = { it.id }) { channel ->
                    Text(channel.label(directory, ui), Modifier.fillMaxWidth().testTag("recent-${channel.id}")
                        .clickable { expanded = false; open(channel) }.padding(vertical = 14.dp),
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        confirmButton = { TextButton(onClick = { expanded = false }) { Text(if (clearing) ui.cancel else ui.close) } },
        dismissButton = {
            if (visits.isNotEmpty()) TextButton(onClick = {
                if (clearing) { history.clear(); expanded = false } else clearing = true
            }, modifier = Modifier.testTag("clear-recent")) { Text(clear, color = MaterialTheme.colorScheme.error) }
        })
}

internal fun ChatChannel.label(directory: Directory, ui: UiStrings): String {
    if (generatedTitle == GeneratedTitle.Self) {
        val name = directory.names[directory.selfId]?.trim()?.takeIf { it.isNotEmpty() }
            ?: directory.username.trim().takeIf { it.isNotEmpty() }?.let { "@$it" }
            ?: return ui.selfChat
        return "$name (${ui.you.lowercase(ui.locale)})"
    }
    return peerId?.let { directory.names[it] }?.takeIf { it.isNotBlank() } ?: displayTitle(ui)
}

private fun sections(ui: UiStrings) = linkedMapOf(
    ChannelKind.Public to ui.channels,
    ChannelKind.Private to ui.privateChannels,
    ChannelKind.Direct to ui.directs,
    ChannelKind.Group to ui.groups,
)

@Composable
private fun ChannelList(
    directory: Directory, sync: SyncState, list: LazyListState, filter: String,
    sidebar: SidebarState, folded: List<String>, showStatuses: Boolean,
    onToggle: (String) -> Unit, onOpen: (ChatChannel) -> Unit, onRefresh: () -> Unit,
    rawBadges: Map<String, ChatBadge>, onMarkRead: ((ChatChannel) -> Unit)?,
    onThreads: (() -> Unit)?, threadBadge: ChatBadge, onReactions: (() -> Unit)?, reactionCount: Int,
    onMarkReactionsRead: (() -> Unit)?,
    onDrafts: (() -> Unit)?, draftCount: Int,
    onExtra: ((HomeShortcut) -> Unit)?,
) {
    val query = filter.trim()
    val ui = LocalStrings.current
    val titles = remember(ui) { sections(ui) }
    val sorted = directory.channels
    val groups = remember(sorted, directory.names, directory.selfId, directory.username, sidebar.folders, sidebar.folds, query, ui) {
        sidebarSections(directory, sidebar, query, ui)
    }
    if (groups.isEmpty() && (query.isNotEmpty() || onExtra == null)) {
        val noResults = query.isNotEmpty() && sorted.isNotEmpty()
        EmptyChat(sync, directory.fetchedAt, if (noResults) ui.noResults else ui.noChats, onRefresh, noResults)
        return
    }

    val colors = MaterialTheme.colorScheme
    val direction = LocalLayoutDirection.current
    val showUnread = LocalThemePreferences.current?.showUnreadCounts == true
    val showFolderCounts = LocalThemePreferences.current?.showFolderCounts != false
    val focus = LocalFocusManager.current
    // Keep the unfiltered scroll position when searching or returning from a conversation.
    val results = rememberLazyListState()
    var allDirects by rememberSaveable { mutableStateOf(false) }
    val prefs = LocalThemePreferences.current
    val todos = LocalTodos.current
    val unread = remember(directory.channels, sidebar.badges, onExtra != null) {
        if (onExtra != null) directory.unreadChats(sidebar, null).size else 0
    }
    val actions = buildMap<HomeShortcut, () -> Unit> {
        if (onThreads != null) put(HomeShortcut.Threads, onThreads)
        if (onReactions != null) put(HomeShortcut.Reactions, onReactions)
        if (onDrafts != null) put(HomeShortcut.Drafts, onDrafts)
        if (onExtra != null) {
            put(HomeShortcut.CatchUp) { onExtra(HomeShortcut.CatchUp) }
            put(HomeShortcut.Activity) { onExtra(HomeShortcut.Activity) }
        }
        if (todos != null) put(HomeShortcut.Todos) { todos.showList() }
    }
    val pinned = (prefs?.shortcuts ?: HomeShortcut.defaults).filter { it in actions }
    val hidden = actions.keys - pinned.toSet()
    var more by rememberSaveable { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf(false) }
    val shortcut: @Composable (HomeShortcut) -> Unit = { item ->
        val badge = when (item) {
            HomeShortcut.Threads -> threadBadge
            HomeShortcut.Reactions -> ChatBadge(reactionCount.toLong())
            HomeShortcut.Drafts -> ChatBadge(draftCount.toLong())
            HomeShortcut.CatchUp -> ChatBadge(unread.toLong())
            HomeShortcut.Activity -> ChatBadge(0)
            HomeShortcut.Todos -> ChatBadge(todos?.activeCount?.toLong() ?: 0L)
        }
        val count = when (item) {
            HomeShortcut.Threads -> showUnread
            HomeShortcut.CatchUp -> showFolderCounts
            else -> true
        }
        Shortcut(item.icon, item.title(ui), item.tag, badge, count,
            markReactionsRead = onMarkReactionsRead.takeIf { item == HomeShortcut.Reactions }) {
            more = false
            focus.clearFocus()
            actions[item]?.invoke()
        }
    }
    val moreTitle = ui.channelText("Ещё", "More")
    if (more && showStatuses) AlertDialog(
        onDismissRequest = { more = false }, title = { Text(moreTitle) },
        text = { LazyColumn { items(hidden.toList(), key = { it.tag }) { shortcut(it) } } },
        confirmButton = {
            if (prefs != null) TextButton({ more = false; settings = true }, Modifier.testTag("home-edit")) {
                Text(ui.channelText("Настроить", "Customize"))
            }
        },
        dismissButton = { TextButton({ more = false }) { Text(ui.cancel) } },
    )
    if (settings && prefs != null && showStatuses) ShortcutSettings(prefs) { settings = false }
    LaunchedEffect(query) { if (query.isNotEmpty()) results.scrollToItem(0) }
    LazyColumn(
        Modifier.fillMaxSize().testTag("channels"),
        state = if (query.isEmpty()) list else results, contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        if (query.isEmpty()) {
            items(pinned, key = { it.tag }, contentType = { "shortcut" }) { shortcut(it) }
            if (hidden.isNotEmpty()) item("home-more", contentType = "shortcut") {
                Shortcut(Glyph.Other, moreTitle, "home-more", ChatBadge(0)) { more = true }
            }
            if (groups.isEmpty()) item("empty-home") {
                EmptyChat(sync, directory.fetchedAt, ui.noChats, onRefresh)
            }
        }
        groups.forEach { group ->
            val channels = group.channels
            val heading = group.title.ifBlank { titles.getValue(channels.first().kind) }
            val expanded = query.isNotEmpty() || (!group.folded && group.id !in folded)
            val preview = group.preview(sidebar.badges, expanded)
            val canShowAll = expanded && group.recentDirects && preview.size < channels.size
            val rows = if (canShowAll && allDirects) channels else preview
            item(key = "section-${group.id}", contentType = "section") {
                val total = if (expanded) null else channels.totalBadge(sidebar.badges)
                Row(
                    Modifier.fillMaxWidth().testTag("section-${group.id}")
                        .then(if (group.workspace) Modifier.background(colors.primary.copy(alpha = .07f)) else Modifier)
                        .clickable(enabled = query.isEmpty()) {
                            if (group.recentDirects) allDirects = false
                            onToggle(group.id)
                        }
                        .semantics {
                            heading()
                            stateDescription = when {
                                expanded -> ui.expanded
                                !showUnread && (total?.unread ?: 0) > 0 -> "${ui.collapsed}, ${ui.newMessages}"
                                else -> ui.collapsed
                            }
                        }.heightIn(min = 40.dp).padding(start = if (group.parentId == null) 16.dp else 32.dp, end = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (query.isEmpty()) Box(Modifier.semantics {
                        contentDescription = when {
                            group.workspace -> ui.workspace
                            group.id.contains(':') -> ui.folder
                            else -> ui.section
                        }
                    }) {
                        Mark(if (expanded) Glyph.Down else Glyph.Right, colors.onSurfaceVariant)
                    }
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Text(heading, Modifier.weight(1f, fill = false).padding(horizontal = 6.dp), color = colors.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                        if (showFolderCounts || group.workspace) {
                            val size = if (canShowAll) rows.size else channels.size
                            Text(size.toString(), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (canShowAll) {
                        TextButton(onClick = { allDirects = !allDirects }, modifier = Modifier.testTag("directs-toggle"),
                            contentPadding = PaddingValues(horizontal = 6.dp)) {
                            Text(if (allDirects) ui.recent else ui.showAll)
                        }
                    } else if (total != null) {
                        Counts(total, showUnread)
                    }
                }
            }
            items(rows, key = { it.id }, contentType = { "channel" }) { channel ->
                val title = channel.label(directory, ui)
                val badge = channel.listBadge(sidebar.badges)
                val muted = sidebar.badges[channel.id]?.muted == true
                val mutedTint = if (colors === Navy) Color(0xFF818B9E) else colors.onSurfaceVariant.copy(alpha = .74f)
                val mentions = badge?.mentions ?: 0L
                val showRowCount = showUnread || channel.kind == ChannelKind.Direct || channel.kind == ChannelKind.Group
                val hiddenUnread = !showRowCount && (badge?.unread ?: 0) > 0
                var menuOpen by remember(channel.id, query, onMarkRead != null) { mutableStateOf(false) }
                var anchor by remember(channel.id) { mutableStateOf(0.dp) }
                val actions = if (onMarkRead == null) Modifier.clickable { onOpen(channel) }
                else Modifier.pointerInput(channel.id, direction) {
                    // Observe only the initial point. Scrolling and cancellation belong to combinedClickable.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        val start = if (direction == LayoutDirection.Rtl) size.width - down.position.x else down.position.x
                        anchor = start.toDp() - 18.dp
                    }
                }.combinedClickable(
                    onClick = { onOpen(channel) }, onLongClickLabel = ui.chatActions,
                    onLongClick = { menuOpen = true },
                )
                Row(
                    Modifier.fillMaxWidth().testTag("channel-${channel.id}")
                        .then(if (muted || mentions > 0 || hiddenUnread) Modifier.semantics {
                            stateDescription = listOfNotNull(ui.muted.takeIf { muted },
                                ui.newMessages.takeIf { hiddenUnread },
                                "${ui.mentions} — $mentions".takeIf { mentions > 0 }).joinToString(", ")
                        } else Modifier)
                        .then(actions)
                        .heightIn(min = 32.dp).padding(horizontal = 18.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (menuOpen && onMarkRead != null) Box(Modifier.offset { IntOffset(anchor.roundToPx(), 0) }) {
                        DropdownMenu(expanded = true, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(ui.markRead) },
                                modifier = Modifier.testTag("mark-read"),
                                enabled = rawBadges[channel.id]?.hasUnread() == true,
                                onClick = {
                                    menuOpen = false
                                    onMarkRead(channel)
                                },
                            )
                            ChannelActions(channel) { menuOpen = false }
                        }
                    }
                    when (channel.kind) {
                        ChannelKind.Public, ChannelKind.Private -> Box(
                            Modifier.size(24.dp)
                                .semantics {
                                    contentDescription = if (channel.kind == ChannelKind.Public) ui.publicChannel else ui.privateChannel
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            val tint = when {
                                muted -> mutedTint
                                colors !== Navy -> colors.primary
                                badge != null -> Color.White
                                else -> NavyReadIcon
                            }
                            Mark(if (channel.kind == ChannelKind.Public) Glyph.Globe else Glyph.Lock, tint)
                        }
                        ChannelKind.Direct, ChannelKind.Group -> Box(if (muted) Modifier.alpha(.55f) else Modifier) {
                            if (channel.kind == ChannelKind.Direct) PersonAvatar(
                                channel.peerId ?: directory.selfId, title, 24.dp, clickable = false,
                            )
                            else Initials(title, channel.id, 24.dp)
                        }
                    }
                    Row(Modifier.weight(1f).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f, fill = false),
                            color = when {
                                muted -> mutedTint
                                badge == null && colors === Navy -> NavyReadTitle
                                else -> colors.onBackground
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (badge != null && !muted) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (channel.kind == ChannelKind.Direct && channel.peerId != null) DirectTypingHint(channel.peerId)
                        if (showStatuses && channel.kind == ChannelKind.Direct) {
                            val peer = channel.peerId ?: directory.selfId.takeIf { channel.generatedTitle == GeneratedTitle.Self }
                            if (peer != null) UserStatusIcon(peer, muted)
                        }
                    }
                    if (badge != null) Counts(badge, showRowCount)
                }
            }
        }
    }
}

@Composable
private fun WorkspaceMenu(
    workspace: WorkspaceState, directory: Directory, badges: Map<String, ChatBadge>,
    modifier: Modifier, onSwitch: (String) -> Unit,
) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    val current = workspace.current
    val switchable = workspace.teams.size > 1
    Box(modifier) {
        Row(
            Modifier.testTag("workspace-switch").heightIn(min = 48.dp)
                .clickable(enabled = switchable, onClickLabel = ui.workspace) { expanded = true },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(current?.name ?: ui.chats, Modifier.weight(1f, fill = false), maxLines = 1,
                overflow = TextOverflow.Ellipsis, color = colors.onBackground,
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            if (switchable) Mark(Glyph.Down, colors.onSurfaceVariant)
        }
        if (expanded && switchable) DropdownMenu(true, onDismissRequest = { expanded = false }) {
            val showUnread = LocalThemePreferences.current?.showUnreadCounts == true
            val totals = remember(directory.channels, badges) {
                directory.channels.filter { it.teamId.isNotEmpty() }.groupBy { it.teamId }.mapValues { (_, rows) ->
                    rows.totalBadge(badges)
                }
            }
            workspace.teams.forEach { team ->
                val total = totals[team.id]
                DropdownMenuItem(
                    text = { Text(team.name, fontWeight = if (team == current) FontWeight.Bold else FontWeight.Normal) },
                    trailingIcon = { total?.let { Counts(it, showUnread) } },
                    modifier = Modifier.testTag("workspace-${team.id}").semantics {
                        if (!showUnread && (total?.unread ?: 0) > 0) stateDescription = ui.newMessages
                    },
                    onClick = { expanded = false; if (team != current) onSwitch(team.id) },
                )
            }
        }
    }
}

@Composable
private fun Shortcut(
    icon: Glyph, title: String, tag: String, badge: ChatBadge, showCount: Boolean = true,
    markReactionsRead: (() -> Unit)? = null, open: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val unread = badge.hasUnread()
    val text = if (unread || colors !== Navy) colors.onBackground else NavyReadTitle
    val ui = LocalStrings.current
    var menuOpen by remember(markReactionsRead != null) { mutableStateOf(false) }
    val actions = if (markReactionsRead == null) Modifier.clickable(onClick = open)
    else Modifier.combinedClickable(
        onClick = open, onLongClickLabel = ui.channelText("Действия с реакциями", "Reaction actions"),
        onLongClick = { menuOpen = true },
    )
    Row(Modifier.fillMaxWidth().testTag(tag).semantics {
        if (!showCount && badge.unread > 0) stateDescription = ui.newMessages
    }.then(actions).heightIn(min = 36.dp)
        .padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            Mark(icon, if (!unread && colors === Navy) NavyReadIcon else text)
            if (menuOpen && markReactionsRead != null) DropdownMenu(true, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text(ui.markAllReactionsRead) },
                    modifier = Modifier.testTag("home-read-reactions"),
                    enabled = unread,
                    onClick = {
                        menuOpen = false
                        markReactionsRead()
                    },
                )
            }
        }
        Text(title, Modifier.weight(1f).padding(horizontal = 10.dp), color = text,
            fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal,
            style = MaterialTheme.typography.bodyLarge)
        if (unread) Counts(badge, showCount)
    }
}

@Composable
private fun Counts(badge: ChatBadge, showCount: Boolean) {
    val number = showCount && badge.unread > 0
    if (!number && badge.mentions <= 0) return
    val colors = MaterialTheme.colorScheme
    Row(Modifier.testTag("chat-counts"), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (number) Badge(containerColor = colors.primary, contentColor = colors.onPrimary) {
            Text(if (badge.unread > 999) "999+" else badge.unread.toString())
        }
        if (badge.mentions > 0) Badge(containerColor = colors.error, contentColor = colors.onError) {
            Text("@${badge.mentions}")
        }
    }
}

@Composable
internal fun EmptyChat(sync: SyncState, fetched: Long, empty: String, onRefresh: () -> Unit, filtered: Boolean = false) {
    val ui = LocalStrings.current
    val waiting = fetched == 0L && (sync.refreshing || sync.issue == null) && !filtered
    Column(
        Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (waiting) CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
        Text(
            when {
                waiting -> ui.loading
                filtered || sync.issue == null -> empty
                sync.issue == SyncIssue.Offline -> ui.offlineEmpty
                sync.issue == SyncIssue.NoAccess -> ui.noAccess
                sync.issue == SyncIssue.Missing -> ui.unavailable
                sync.issue == SyncIssue.Storage -> ui.cacheFailed
                else -> ui.loadFailed
            },
            Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!filtered && !sync.refreshing && sync.issue != null) {
            TextButton(onClick = onRefresh) { Text(ui.retry) }
        }
    }
}

private val avatarDay = listOf(0xFF1958CB, 0xFF006B65, 0xFF8341A2, 0xFFA04425, 0xFF8D3562)
private val avatarNight = listOf(0xFFACC8FF, 0xFF66E9C8, 0xFFD5AAFF, 0xFFFFBB93, 0xFFFFACCF)

@Composable
internal fun Initials(name: String, id: String, size: Dp = 38.dp) {
    val palette = if (MaterialTheme.colorScheme.background.luminance() < .5f) avatarNight else avatarDay
    val tint = Color(palette[Math.floorMod(id.hashCode(), palette.size)])
    val initials = remember(name) {
        name.trim().split(' ', '.', '-', '_').filter { it.isNotEmpty() }.take(2)
            .joinToString("") { it.take(1).uppercase() }.ifEmpty { "?" }
    }
    Box(Modifier.size(size).background(tint.copy(alpha = .14f), CircleShape), contentAlignment = Alignment.Center) {
        Text(initials, color = tint, fontWeight = FontWeight.Bold, fontSize = if (size < 30.dp) 10.sp else 14.sp,
            lineHeight = if (size < 30.dp) 12.sp else 18.sp, maxLines = 1)
    }
}

internal val clock: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val date = DateTimeFormatter.ofPattern("dd.MM")
internal fun localTime(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())
private fun shortDate(time: Long): String {
    val whenLocal = localTime(time)
    return whenLocal.format(if (whenLocal.toLocalDate() == LocalDate.now()) clock else date)
}

internal enum class Glyph {
    Back, Search, Close, Down, Right, Refresh, More, Add, Hash, Globe, Lock,
    Threads, Reactions, Drafts, CatchUp, Activity, Todos, Other,
}

@Composable
internal fun Tool(glyph: Glyph, description: String, tag: String, action: () -> Unit) {
    IconButton(onClick = action, modifier = Modifier.testTag(tag).semantics { contentDescription = description }) {
        Mark(glyph, MaterialTheme.colorScheme.onBackground)
    }
}

@Composable
private fun Mark(glyph: Glyph, tint: Color) {
    Canvas(Modifier.size(22.dp)) {
        val u = size.width / 24f
        val stroke = Stroke(2 * u, cap = StrokeCap.Round)
        fun line(x: Int, y: Int, x2: Int, y2: Int) =
            drawLine(tint, Offset(x * u, y * u), Offset(x2 * u, y2 * u), stroke.width, StrokeCap.Round)
        when (glyph) {
            Glyph.Back -> { line(4, 12, 20, 12); line(4, 12, 12, 4); line(4, 12, 12, 20) }
            Glyph.Search -> {
                drawCircle(tint, 7 * u, Offset(10 * u, 10 * u), style = stroke)
                line(15, 15, 21, 21)
            }
            Glyph.Close -> { line(6, 6, 18, 18); line(6, 18, 18, 6) }
            Glyph.Down -> { line(7, 10, 12, 15); line(12, 15, 17, 10) }
            Glyph.Right -> { line(10, 7, 15, 12); line(15, 12, 10, 17) }
            Glyph.Threads -> {
                drawPath(Path().apply {
                    moveTo(3 * u, 4 * u); lineTo(21 * u, 4 * u); lineTo(21 * u, 17 * u)
                    lineTo(7 * u, 17 * u); lineTo(3 * u, 21 * u); close()
                }, tint, style = Stroke(2 * u, join = StrokeJoin.Round))
                line(7, 9, 17, 9); line(7, 13, 14, 13)
            }
            Glyph.Drafts -> {
                drawPath(Path().apply {
                    moveTo(14*u, 3*u); lineTo(5*u, 3*u); lineTo(5*u, 21*u)
                    lineTo(19*u, 21*u); lineTo(19*u, 8*u); close()
                    moveTo(14*u, 3*u); lineTo(14*u, 8*u); lineTo(19*u, 8*u)
                }, tint, style = Stroke(1.8f*u, join = StrokeJoin.Round))
                line(9, 12, 15, 12); line(9, 16, 13, 16)
            }
            Glyph.Reactions -> {
                drawCircle(tint, 9 * u, style = stroke)
                for (x in listOf(9, 15)) drawCircle(tint, 1.15f * u, Offset(x * u, 10 * u))
                drawArc(tint, 25f, 130f, false, Offset(8 * u, 9 * u), Size(8 * u, 8 * u), style = stroke)
            }
            Glyph.More -> for (y in listOf(5, 12, 19)) drawCircle(tint, 1.9f * u, Offset(12 * u, y * u))
            Glyph.Other -> for (x in listOf(5, 12, 19)) drawCircle(tint, 1.7f * u, Offset(x * u, 12 * u))
            Glyph.CatchUp -> {
                drawRoundRect(tint, Offset(3*u, 4*u), Size(18*u, 12*u), CornerRadius(2*u), style = stroke)
                line(6, 20, 18, 20); line(8, 10, 11, 13); line(11, 13, 16, 8)
            }
            Glyph.Activity -> {
                line(2, 12, 7, 12); line(7, 12, 10, 4); line(10, 4, 14, 20)
                line(14, 20, 17, 12); line(17, 12, 22, 12)
            }
            Glyph.Todos -> {
                drawCircle(tint, 9*u, style = stroke)
                line(7, 12, 11, 16); line(11, 16, 17, 9)
            }
            Glyph.Add -> { line(4, 12, 20, 12); line(12, 4, 12, 20) }
            Glyph.Refresh -> {
                // Finish at -45° and continue along the tangent into the arrowhead.
                val arrow = Path().apply {
                    arcTo(Rect(3.5f * u, 3.5f * u, 20.5f * u, 20.5f * u), 12f, 303f, true)
                    lineTo(19.5f * u, 7.5f * u)
                    moveTo(19.5f * u, 2f * u)
                    lineTo(19.5f * u, 7.5f * u)
                    lineTo(14f * u, 7.5f * u)
                }
                drawPath(arrow, tint, style = Stroke(2 * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            Glyph.Globe -> {
                val grid = Stroke(1.8f * u, cap = StrokeCap.Round)
                drawCircle(tint, 9.6f * u, style = grid)
                drawOval(tint, Offset(8.1f * u, 2.4f * u), Size(7.8f * u, 19.2f * u), style = grid)
                for (y in listOf(8f, 16f)) {
                    val middle = if (y < 12) 11f else 13f
                    drawPath(Path().apply {
                        moveTo(3.5f * u, y * u)
                        quadraticTo(12 * u, middle * u, 20.5f * u, y * u)
                    }, tint, style = grid)
                }
            }
            Glyph.Hash -> {
                line(5, 9, 21, 9); line(3, 15, 19, 15)
                line(10, 4, 7, 20); line(17, 4, 14, 20)
            }
            Glyph.Lock -> {
                drawRoundRect(tint, Offset(5 * u, 10 * u), Size(14 * u, 10 * u), CornerRadius(2 * u), style = stroke)
                drawArc(tint, 180f, 180f, false, Offset(8 * u, 3 * u), Size(8 * u, 10 * u), style = stroke)
                line(8, 8, 8, 10); line(16, 8, 16, 10)
            }
        }
    }
}
