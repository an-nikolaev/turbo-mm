package dev.mmalt

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun ChatChannel.forwardPeer(self: String): String? = when {
    kind != ChannelKind.Direct -> null
    generatedTitle == GeneratedTitle.Self -> self.takeIf { it.isNotBlank() }
    else -> peerId
}

internal data class ForwardRecipient(
    val title: String, val detail: String, val channel: String?, val peer: String?, val alias: String,
) {
    val key get() = peer?.let { "user-$it" } ?: "channel-$channel"
}

internal fun Directory.forwardRecipients(
    query: String, ui: UiStrings, users: List<Person>, allowNew: Boolean,
): List<ForwardRecipient> {
    val peopleOnly = query.startsWith('@')
    val channelsOnly = query.startsWith('~')
    val term = query.removePrefix("@").removePrefix("~").trim()
    val direct = channels.mapNotNull { channel -> channel.forwardPeer(selfId)?.let { it to channel } }.toMap()
    val rows = linkedMapOf<String, ForwardRecipient>()
    fun person(user: Person) {
        if (channelsOnly) return
        val channel = direct[user.id]?.id
        if (channel == null && !allowNew) return
        val title = if (user.id == selfId) ui.you else user.name
        val handle = "@${user.username}".takeIf { user.username.isNotBlank() && title != it }
        val row = ForwardRecipient(title, handle ?: ui.directChat, channel, user.id, user.username)
        rows.putIfAbsent(row.key, row)
    }

    val self = users.firstOrNull { it.id == selfId }
    val localSelf = Person(selfId, names[selfId].orEmpty(), username)
    if (selfId.isNotEmpty() && (self != null || ui.you.contains(term, true) || localSelf.matches(term))) {
        person(self ?: localSelf)
    }
    // Leave room for recent channels as well as people on the first screen.
    val suggestions = if (query.isEmpty()) users.take(3) else users
    suggestions.forEach(::person)
    for (channel in channels) {
        val peer = channel.forwardPeer(selfId)
        if (peer == selfId || peopleOnly && peer == null ||
            channelsOnly && channel.kind !in listOf(ChannelKind.Private, ChannelKind.Public)) continue
        val title = names[peer] ?: channel.displayTitle(ui)
        if (!title.contains(term, true) && !channel.slug.contains(term, true) &&
            (peopleOnly || !channel.teamName.contains(term, true))) continue
        if (peer != null) person(Person(peer, title))
        else {
            val detail = when (channel.kind) {
                ChannelKind.Group -> ui.groupChat
                ChannelKind.Direct -> ui.directChat
                else -> {
                    val kind = if (channel.kind == ChannelKind.Private) ui.privateChannel else ui.publicChannel
                    val team = channel.teamName.ifBlank { kind }
                    if (channel.slug.isBlank()) team else "~${channel.slug} · $team"
                }
            }
            val row = ForwardRecipient(title, detail, channel.id, null, channel.slug)
            rows[row.key] = row
        }
    }
    val result = rows.values.toList()
    if (term.isEmpty()) return result
    return result.sortedBy {
        val title = it.title.removePrefix("@")
        when {
            it.peer == selfId || title.equals(term, true) || it.alias.equals(term, true) -> 0
            title.startsWith(term, true) || it.alias.startsWith(term, true) -> 1
            else -> 2
        }
    }
}

internal data class RecipientMatches(val rows: List<ForwardRecipient>, val searching: Boolean, val failed: Boolean)

@Composable
internal fun recipientMatches(directory: Directory, filter: String, allowNew: Boolean = true): RecipientMatches {
    val ui = LocalStrings.current
    val people = LocalPeople.current
    val term = if (filter.startsWith('~')) "" else filter.removePrefix("@").trim()
    var remote by remember(people, term) { mutableStateOf(emptyList<Person>()) }
    var searching by remember(people, term) { mutableStateOf(people != null && term.isNotEmpty()) }
    var failed by remember(people, term) { mutableStateOf(false) }
    LaunchedEffect(people, term) {
        if (people == null || term.isEmpty()) return@LaunchedEffect
        delay(300)
        val result = people.search(term)
        remote = result.orEmpty()
        failed = result == null
        searching = false
    }
    val rows = remember(directory, filter, remote, people, ui, allowNew) {
        directory.forwardRecipients(filter, ui, remote + people?.recent(term).orEmpty(), allowNew && people != null)
    }
    return RecipientMatches(rows, searching, failed)
}

@Composable
internal fun ForwardDialog(directory: Directory, close: () -> Unit, forward: suspend (String, String?) -> Boolean) {
    val ui = LocalStrings.current
    val people = LocalPeople.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    val filter = query.trim()
    val (rows, searching, failed) = recipientMatches(directory, filter)
    var opening by remember { mutableStateOf(false) }
    var error by remember(filter) { mutableStateOf(false) }
    // Retry a failed directory refresh without creating the conversation a second time.
    val created = remember { mutableMapOf<String, String>() }
    fun choose(row: ForwardRecipient) {
        if (opening) return
        opening = true
        error = false
        scope.launch {
            val channel = row.channel ?: row.peer?.let { id ->
                created[id] ?: people?.conversation(listOf(id))?.also { created[id] = it }
            }
            if (channel != null && forward(channel, row.peer)) close()
            else {
                opening = false
                error = true
            }
        }
    }
    Dialog(onDismissRequest = { if (!opening) close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val focus = LocalFocusManager.current
        Surface(Modifier.padding(16.dp).widthIn(max = 520.dp).fillMaxWidth().heightIn(max = 540.dp),
            shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(ui.forward, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = close, enabled = !opening) { Text(ui.cancel) }
                }
                Text(ui.forwardHint, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(query, { query = it.take(128) }, singleLine = true, enabled = !opening,
                    placeholder = { Text(ui.peopleText("Find people or chats", "Поиск людей и чатов")) },
                    modifier = Modifier.padding(vertical = 8.dp).fillMaxWidth().testTag("forward-filter"))
                Box(Modifier.fillMaxWidth().height(4.dp)) {
                    if (opening || searching) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (error || failed) Text(
                    if (error) ui.peopleText("Could not prepare the draft. Try again.", "Не удалось подготовить черновик. Попробуйте ещё раз.")
                    else ui.peopleText("People search unavailable", "Поиск людей недоступен"),
                    Modifier.testTag("forward-error"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                )
                if (rows.isEmpty() && !searching && !failed) Text(ui.noResults, Modifier.padding(vertical = 12.dp))
                key(filter) {
                    LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("forward-list")) {
                        items(rows, key = { it.key }) { row ->
                            Row(Modifier.fillMaxWidth().testTag("forward-${row.key}")
                                .clickable(enabled = !opening) { focus.clearFocus(); choose(row) }
                                .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (people != null && row.peer != null) {
                                    PresenceAvatar(people, row.peer, row.title, 36.dp, clickable = false)
                                    Spacer(Modifier.width(10.dp))
                                }
                                Column {
                                    Text(row.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(row.detail, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
