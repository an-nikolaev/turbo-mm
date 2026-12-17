package dev.mmalt

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private val UiStrings.newFolder get() = channelText("Создать папку", "New folder")
private val UiStrings.deleteFolder get() = channelText("Удалить папку", "Delete folder")
private val UiStrings.orderFolders get() = channelText("Порядок папок", "Folder order")
private val UiStrings.orderChats get() = channelText("Порядок чатов", "Chat order")

private fun SidebarFolder.label(ui: UiStrings) = when (type) {
    "favorites" -> ui.favorites
    "channels" -> ui.channels
    "direct_messages" -> ui.directs
    else -> title
}

private fun FolderSort.title(ui: UiStrings) = when (this) {
    FolderSort.Manual -> ui.channelText("Вручную", "Manual")
    FolderSort.Recent -> ui.channelText("По активности", "Recent activity")
    FolderSort.Alphabetical -> ui.channelText("По алфавиту", "Alphabetical")
}

@Composable
internal fun ManageFolders(panel: ChannelPanel.Folders, manager: ChannelManager, directory: Directory) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val sidebar by manager.state.collectAsStateWithLifecycle()
    val team = sidebar.folders.filter { it.teamId == panel.team }
    val channel = directory.channels.firstOrNull { it.id == panel.channelId }
    if (channel == null && panel.channelId != null) return
    val movable = team.filter { it.canReorder }
    val chats = remember(directory, team, channel, ui) {
        if (channel != null) emptyMap() else {
            val sections = sidebarSections(directory.inWorkspace(panel.team), SidebarState(folders = team), ui = ui)
                .associateBy { it.id }
            team.filter { it.canReorder || it.type == "favorites" }.associate { folder ->
                val members = folder.channels.toHashSet()
                val visible = sections[folder.id]?.channels.orEmpty().filter { it.id in members }
                folder.id to visible.associate { it.id to (it.peerId?.let(directory.names::get) ?: it.displayTitle(ui)) }
            }
        }
    }
    val folders = if (channel == null) {
        team.filter { it.type == "custom" || chats[it.id].orEmpty().size >= 2 }.sortedBy { it.type != "favorites" }
    } else team.filter { it.supports(channel) }
    val currentId = if (channel == null) null else folders.filter { channel.id in it.channels }
        .minByOrNull { when (it.type) { "favorites" -> 0; "custom" -> 1; else -> 2 } }?.id
    var editor by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<SidebarFolder?>(null) }
    var order by remember { mutableStateOf<OrderDraft?>(null) }
    order?.let { draft ->
        val folder = draft.folder
        val close = { order = null }
        OrderDialog(
            title = folder?.label(ui) ?: ui.orderFolders,
            caption = if (folder == null) ui.channelText(
                "Избранное остаётся сверху, личные сообщения — внизу.",
                "Favorites stays at the top and Direct Messages at the bottom.",
            ) else ui.channelText(
                "При сохранении чаты в этой папке будут отсортированы вручную.",
                "Saving sets this folder to manual chat order.",
            ),
            labels = draft.labels, busy = manager.busy, close = close,
        ) { ids ->
            if (folder == null) manager.reorderFolders(panel.team, draft.folders, ids, close)
            else manager.reorderChats(folder, ids, close)
        }
    }
    if (editor) FolderEditor(panel.team, manager, selected) {
        editor = false
        selected = null
    }
    if (channel != null) {
        val name = channel.peerId?.let(directory.names::get) ?: channel.displayTitle(ui)
        Text(name, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleSmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        TextButton(onClick = { selected = null; editor = true },
            modifier = Modifier.weight(1f).testTag("create-folder"), enabled = !manager.busy) {
            Text("+  ${ui.newFolder}")
        }
        if (channel == null && movable.size > 1) TextButton(
            onClick = { order = OrderDraft(movable.associate { it.id to it.label(ui) }, folders = movable) },
            modifier = Modifier.weight(1f).testTag("folder-order"), enabled = !manager.busy,
        ) { Text(ui.orderFolders) }
    }
    if (team.isEmpty()) {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(ui.channelText("Папки ещё не загружены", "Folders have not loaded yet"), Modifier.weight(1f))
            TextButton(onClick = manager::refreshFolders) { Text(ui.refresh) }
        }
    } else if (folders.isEmpty()) {
        Text(ui.channelText("Здесь будут ваши папки", "Your custom folders will appear here"),
            Modifier.padding(16.dp), color = colors.onSurfaceVariant)
    }
    LazyColumn(Modifier.fillMaxSize().testTag("folder-list")) {
        items(folders, key = { it.id }) { folder ->
            val current = currentId == folder.id
            val edit = channel == null && folder.type == "custom"
            val clickable = if (channel == null && !edit) Modifier else Modifier
                .clickable(enabled = !manager.busy && !current) {
                    if (channel == null) {
                        selected = folder
                        editor = true
                    } else manager.move(channel, folder)
                }
            Row(Modifier.fillMaxWidth().testTag("folder-${folder.id}")
                .then(clickable).heightIn(min = 52.dp).padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    Text(folder.label(ui), style = MaterialTheme.typography.bodyLarge,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (edit) Text(ui.channelText("Изменить", "Edit"),
                        style = MaterialTheme.typography.labelLarge, color = colors.primary)
                }
                if (current) Text("✓", Modifier.padding(horizontal = 8.dp), color = colors.primary)
                val members = chats[folder.id].orEmpty()
                if (members.size > 1) TextButton(
                    onClick = { order = OrderDraft(members, folder = folder) },
                    enabled = !manager.busy, modifier = Modifier.widthIn(max = 132.dp).testTag("order-chats-${folder.id}"),
                ) { Text(ui.orderChats) }
            }
        }
    }
}

private data class OrderDraft(
    val labels: Map<String, String>,
    val folders: List<SidebarFolder> = emptyList(),
    val folder: SidebarFolder? = null,
)

@Composable
private fun OrderDialog(
    title: String, caption: String, labels: Map<String, String>, busy: Boolean,
    close: () -> Unit, save: (List<String>) -> Unit,
) {
    val ui = LocalStrings.current
    val initial = remember(labels) { labels.keys.toList() }
    var order by remember(initial) { mutableStateOf(initial) }
    val scroll = rememberLazyListState()
    Dialog(onDismissRequest = { if (!busy) close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.safeDrawingPadding().padding(horizontal = 12.dp)
            .widthIn(max = 560.dp).fillMaxWidth().fillMaxHeight(.84f), shape = MaterialTheme.shapes.extraLarge) {
            Column {
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp))
                Text(caption, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth()) else HorizontalDivider()
                LazyColumn(Modifier.weight(1f).testTag("order-list"), state = scroll) {
                    itemsIndexed(order, key = { _, id -> id }) { index, id ->
                        val label = labels.getValue(id)
                        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            for (up in listOf(true, false)) {
                                val target = if (up) index - 1 else index + 1
                                val description = if (up) ui.channelText("Поднять «$label»", "Move $label up")
                                    else ui.channelText("Опустить «$label»", "Move $label down")
                                IconButton(onClick = {
                                    order = order.toMutableList().apply { add(target, removeAt(index)) }
                                    // Keep the moved row in view when crossing a viewport boundary.
                                    val first = scroll.firstVisibleItemIndex
                                    val last = scroll.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: first
                                    if (target < first) scroll.requestScrollToItem(target)
                                    else if (target >= last) scroll.requestScrollToItem((first + 1).coerceAtMost(target))
                                }, enabled = !busy && target in order.indices,
                                    modifier = Modifier.testTag(if (up) "order-up-$id" else "order-down-$id")) {
                                    Text(if (up) "↑" else "↓", style = MaterialTheme.typography.headlineSmall,
                                        modifier = Modifier.clearAndSetSemantics { contentDescription = description })
                                }
                            }
                        }
                    }
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = close, enabled = !busy) { Text(ui.cancel) }
                    TextButton(onClick = { save(order) }, enabled = !busy && order != initial,
                        modifier = Modifier.testTag("save-order")) { Text(ui.save) }
                }
            }
        }
    }
}

@Composable
private fun FolderEditor(team: String, manager: ChannelManager, folder: SidebarFolder?, close: () -> Unit) {
    val ui = LocalStrings.current
    val busy = manager.busy
    var title by rememberSaveable { mutableStateOf(folder?.title.orEmpty()) }
    var sort by rememberSaveable {
        mutableStateOf(FolderSort.entries.firstOrNull { it.wire == folder?.sorting } ?: FolderSort.Manual)
    }
    var delete by rememberSaveable { mutableStateOf(false) }
    if (delete && folder != null) {
        AlertDialog(
            onDismissRequest = { if (!busy) delete = false },
            title = { Text(ui.deleteFolder) },
            text = { Text(ui.channelText("Удалить «${folder.title}»? Каналы и сообщения сохранятся.",
                "Delete “${folder.title}”? Your channels and messages will be kept.")) },
            confirmButton = {
                TextButton(onClick = { manager.remove(folder, close) }, enabled = !busy,
                    modifier = Modifier.testTag("confirm-delete-folder")) {
                    Text(ui.deleteFolder, color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { delete = false }, enabled = !busy) { Text(ui.cancel) } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text(if (folder == null) ui.newFolder else ui.channelText("Изменить папку", "Edit folder")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(title, { if (it.length <= 64) title = it }, singleLine = true, enabled = !busy,
                    label = { Text(ui.channelText("Название", "Name")) }, modifier = Modifier.testTag("folder-title"))
                Text(ui.channelText("Сортировка чатов", "Sort chats"),
                    Modifier.padding(top = 16.dp), style = MaterialTheme.typography.labelLarge)
                Column(Modifier.selectableGroup()) {
                    for (choice in FolderSort.entries) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("folder-sort-${choice.wire}")
                            .selectable(choice == sort, enabled = !busy, role = Role.RadioButton) { sort = choice },
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(choice == sort, onClick = null, enabled = !busy)
                            Text(choice.title(ui), Modifier.padding(start = 12.dp))
                        }
                    }
                }
                if (folder != null) TextButton(onClick = { delete = true }, enabled = !busy,
                    modifier = Modifier.testTag("delete-folder")) {
                    Text(ui.deleteFolder, color = MaterialTheme.colorScheme.error)
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(onClick = { manager.save(team, folder, title, sort, close) },
                enabled = !busy && title.isNotBlank(), modifier = Modifier.testTag("save-folder")) { Text(ui.save) }
        },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text(ui.cancel) } },
    )
}
