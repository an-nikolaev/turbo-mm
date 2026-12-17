package dev.mmalt

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

@Composable
internal fun BrowseChannels(
    panel: ChannelPanel.Browse, manager: ChannelManager, directory: Directory, open: suspend (String) -> Boolean,
) {
    val ui = LocalStrings.current
    var query by rememberSaveable { mutableStateOf("") }
    val term = query.trim().removePrefix("~").trim()
    val known = remember(directory.channels) { directory.channels.mapTo(hashSetOf()) { it.id } }
    var confirm by remember { mutableStateOf<BrowseChannel?>(null) }
    val join = ui.channelText("Вступить", "Join")
    confirm?.let { row ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(ui.channelText("Вступить в канал?", "Join channel?")) },
            text = { Text("${row.title}  ~${row.slug}") },
            confirmButton = {
                TextButton(enabled = !manager.busy, modifier = Modifier.testTag("confirm-channel-join"),
                    onClick = { confirm = null; manager.join(row.id, open) }) { Text(join) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(ui.cancel) } },
        )
    }
    OutlinedTextField(query, { query = it }, singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).testTag("browse-query"),
        placeholder = { Text(ui.channelText("Поиск открытых каналов", "Search public channels"), maxLines = 1) })
    key(term) {
        ChannelPages<BrowseChannel>(manager, ui.noResults, { it.id },
            load = { page ->
                if (term.isNotEmpty() && page == 0) delay(300)
                browse(panel.team, term, page)
            }) { row ->
            val joined = row.id in known
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(row.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("~${row.slug}", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (row.purpose.isNotEmpty()) Text(row.purpose, style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                TextButton(enabled = !manager.busy, modifier = Modifier.testTag("browse-${row.id}"),
                    onClick = { if (joined) manager.openExisting(row.id, open) else confirm = row }) {
                    Text(if (joined) ui.channelText("Открыть", "Open") else join)
                }
            }
            HorizontalDivider()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChannelDetails(panel: ChannelPanel.Info, manager: ChannelManager, directory: Directory) {
    val channel = directory.channels.firstOrNull { it.id == panel.id } ?: return
    val team = channel.teamId.takeIf { it.isNotEmpty() }
    val ui = LocalStrings.current
    val people = LocalPeople.current
    val follow = LocalChatLink.current
    if (people?.dialog != null) {
        SideEffect { manager.close() }
        return
    }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val library = remember(channel.id, team) { ChannelLibraryState() }
    val labels = listOf(ui.channelText("Участники", "Members"), ui.channelText("Закрепы", "Pinned"),
        ui.channelText("Файлы", "Files")) + if (channel.hasDescription) listOf(ui.channelText("О чате", "About")) else emptyList()
    PrimaryTabRow(tab) {
        labels.forEachIndexed { index, name ->
            Tab(tab == index, onClick = { tab = index }, modifier = Modifier.heightIn(min = 48.dp).testTag("channel-tab-$index")) {
                Text(name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    when (tab) {
        0 -> ChannelMembers(channel, directory.selfId, manager)
        1 -> ChannelPages<ChatPost>(manager, ui.channelText("Нет закреплённых сообщений", "No pinned messages"),
            { it.id }, { pins(panel.id) }) { row ->
            val name = row.authorOverride.ifBlank {
                if (row.userId == directory.selfId) ui.you else directory.names[row.userId].orEmpty()
            }
            Column(Modifier.fillMaxWidth().testTag("pin-${row.id}").clickable {
                manager.close()
                follow(ChatLink.Post(row.id))
            }.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(listOf(name, ui.scheduledDate(row.createdAt)).filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(markdownPreview(row.displayText(ui)).ifBlank { ui.attachment }, maxLines = 5, overflow = TextOverflow.Ellipsis)
            }
            HorizontalDivider()
        }
        2 -> ChannelLibrary(channel.id, team, manager, library)
        3 -> if (channel.hasDescription) ChannelAbout(channel, manager)
    }
}

@Composable
private fun ChannelMembers(channel: ChatChannel, self: String, manager: ChannelManager) {
    val ui = LocalStrings.current
    val people = LocalPeople.current
    var inviting by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var confirm by remember(channel.title, channel.slug, channel.kind, self) { mutableStateOf<ChannelPerson?>(null) }
    val invite = inviting && channel.hasDescription
    val term = query.trim().removePrefix("@").trim()
    val add = ui.channelText("Добавить", "Add")
    val remove = ui.channelText("Исключить", "Remove")
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(
            query, { query = it }, singleLine = true, modifier = Modifier.weight(1f).testTag("member-search"),
            label = { Text(if (invite) ui.channelText("Найти в пространстве", "Search workspace")
                else ui.channelText("Поиск участников", "Find members"), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        )
        if (channel.hasDescription) TextButton(
            onClick = { inviting = !invite; query = "" }, enabled = !manager.busy,
            modifier = Modifier.testTag("invite-mode"),
        ) { Text(if (invite) ui.cancel else add) }
    }
    confirm?.let { person ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (invite) ui.channelText("Добавить в канал?", "Add to channel?")
                else ui.channelText("Исключить из канала?", "Remove from channel?")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(channel.displayTitle(ui), style = MaterialTheme.typography.titleMedium)
                    Text(person.title)
                    if (person.title != "@${person.username}") Text("@${person.username}")
                    if (invite && channel.kind == ChannelKind.Private) Text(ui.channelText(
                        "Участник получит доступ к истории закрытого канала.",
                        "The member will have access to this private channel’s history.",
                    ))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirm = null
                        manager.changeMember(channel, person, invite) {
                            if (invite) { inviting = false; query = "" }
                        }
                    },
                    enabled = !manager.busy, modifier = Modifier.testTag("confirm-member-change"),
                ) { Text(if (invite) add else remove, color = if (invite) LocalContentColor.current else MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(ui.cancel) } },
        )
    }
    if (invite && term.isEmpty()) {
        Text(ui.channelText("Введите имя или @логин нового участника.", "Enter the new member’s name or @username."),
            Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    key(term, invite, manager.membershipRevision) {
        ChannelPages<ChannelPerson>(manager, ui.noResults, { it.id }, { page ->
            if (term.isEmpty()) members(channel.id, page) else {
                delay(275)
                val found = findPeople(channel, term, invite)
                if (invite) found.copy(rows = found.rows.filterNot { it.id == self }) else found
            }
        }) { row ->
            Row(Modifier.fillMaxWidth().clickable(enabled = people != null && !invite) {
                manager.close()
                people?.profile(row.id, row.title)
            }.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                PersonAvatar(row.id, row.title, 36.dp)
                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                    val name = if (row.id == self) ui.you else row.title
                    Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (name != "@${row.username}") Text("@${row.username}", maxLines = 1,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!invite) CopyMemberName(row)
                if (row.id != self && (invite || channel.canLeave)) {
                    val verb = if (invite) add else remove
                    IconButton(
                        onClick = { confirm = row }, enabled = !manager.busy,
                        modifier = Modifier.testTag("change-member-${row.id}").semantics {
                            contentDescription = "$verb @${row.username}"
                        },
                    ) {
                        Text(if (invite) "+" else "−", style = MaterialTheme.typography.headlineSmall,
                            color = if (invite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

// Keep a tab's work scoped to its lifetime. Old searches and slow previous tabs cannot publish
// into a new query, and the server only sees additional pages on explicit demand.
@Composable
private fun <T> ChannelPages(
    manager: ChannelManager, empty: String, id: (T) -> String,
    load: suspend ChannelManagementApi.(Int) -> ChannelPage<T>,
    content: @Composable (T) -> Unit,
) {
    val ui = LocalStrings.current
    var rows by remember { mutableStateOf(emptyList<T>()) }
    var loading by remember { mutableStateOf(true) }
    var denied by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var more by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(page, attempt) {
        loading = true
        failed = false
        try {
            val result = manager.load { load(page) }
            val updated = (rows + result.rows).distinctBy(id)
            more = result.more && (result.rows.isEmpty() || updated.size > rows.size)
            rows = updated
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            denied = error is ChatHttpException && (error.status == 403 || error.status == 404)
            if (denied) {
                rows = emptyList()
                more = false
            }
            failed = true
        } finally {
            loading = false
        }
    }
    LazyColumn(Modifier.fillMaxSize().testTag("channel-results")) {
        items(rows, key = id) { content(it) }
        item {
            Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                when {
                    loading -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    failed -> {
                        Text(if (denied) ui.noAccess else ui.loadFailed, color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { if (denied) page = 0; attempt++ }) { Text(ui.retry) }
                    }
                    more -> TextButton(onClick = { if (!loading) { loading = true; page++ } },
                        modifier = Modifier.testTag("channel-more")) { Text(ui.channelText("Показать ещё", "Load more")) }
                    rows.isEmpty() -> Text(empty, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
