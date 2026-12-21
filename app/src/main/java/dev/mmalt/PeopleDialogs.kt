package dev.mmalt

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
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

@Composable
internal fun PeopleDialogContent(people: PeopleReader, dialog: PeopleDialog, onOpen: suspend (String) -> Boolean) {
    val ui = LocalStrings.current
    val scope = rememberCoroutineScope()
    val profile = dialog as? PeopleDialog.Profile
    val initial = (dialog as? PeopleDialog.Search)?.initial
    var selected by remember { mutableStateOf(listOfNotNull(initial)) }
    var pending by remember { mutableStateOf<Pair<List<String>, String>?>(null) }
    var opening by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val peers = profile?.let { listOf(it.user) } ?: selected.map { it.id }

    Dialog(
        onDismissRequest = { people.dialog = null },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val focus = LocalFocusManager.current
        Surface(Modifier.padding(14.dp).widthIn(max = 520.dp).fillMaxWidth().heightIn(max = 620.dp)
            .testTag("people-dialog"), shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                if (profile == null) {
                    Text(ui.newChat, style = MaterialTheme.typography.titleLarge)
                    PeopleSearch(people, selected, !opening) {
                        selected = it
                        failed = false
                    }
                } else {
                    ProfileContent(people, profile)
                }
                if (failed) Text(
                    ui.peopleText("Could not open this chat. Please try again.", "Не удалось открыть чат. Попробуйте ещё раз."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                )
                if (opening) LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(Modifier.padding(top = 4.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { people.dialog = null }) { Text(ui.close) }
                    Spacer(Modifier.weight(1f))
                    Button(
                        enabled = peers.isNotEmpty() && !opening && people.directory.selfId.isNotEmpty(),
                        modifier = Modifier.testTag("start-conversation"),
                        onClick = {
                            if (!opening) {
                                opening = true
                                failed = false
                                focus.clearFocus()
                                scope.launch {
                                    // A successful POST followed by a failed directory refresh needs only a new lookup.
                                    val id = pending?.takeIf { it.first == peers }?.second ?: people.conversation(peers)
                                    if (id != null) pending = peers to id
                                    if (id != null && onOpen(id)) people.dialog = null
                                    else {
                                        failed = true
                                        opening = false
                                    }
                                }
                            }
                        },
                    ) {
                        Text(when {
                            failed -> ui.retry
                            peers.size > 1 -> ui.peopleText("Group chat", "Групповой чат")
                            else -> ui.peopleText("Open chat", "Открыть чат")
                        }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.PeopleSearch(
    people: PeopleReader, selected: List<Person>, enabled: Boolean, change: (List<Person>) -> Unit,
) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    var query by remember { mutableStateOf("") }
    val term = query.trim().removePrefix("@")
    var busy by remember(term) { mutableStateOf(term.isNotBlank()) }
    var failed by remember(term) { mutableStateOf(false) }
    var remote by remember(term) { mutableStateOf(emptyList<Person>()) }
    LaunchedEffect(term) {
        if (term.isBlank()) return@LaunchedEffect
        delay(300)
        val result = people.search(term)
        failed = result == null
        remote = result.orEmpty()
        busy = false
    }
    val directory = people.directory
    val rows = remember(term, remote, directory.channels, directory.names) {
        val recent = people.recent(term)
        (remote + recent).filter { it.id != directory.selfId }.distinctBy { it.id }.take(25)
    }
    OutlinedTextField(
        value = query, onValueChange = { query = it.take(128) }, enabled = enabled, singleLine = true,
        label = { Text(ui.peopleText("Name or username", "Имя или логин")) },
        modifier = Modifier.fillMaxWidth().testTag("people-query"),
    )
    if (selected.isNotEmpty()) Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (person in selected) InputChip(
            selected = true, onClick = { change(selected - person) }, enabled = enabled,
            label = { Text(person.name, Modifier.widthIn(max = 140.dp), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            trailingIcon = { Text("×") }, modifier = Modifier.testTag("remove-peer-${person.id}"),
        )
    }
    if (selected.size == MAX_PEERS) Text(
        ui.peopleText("Up to 7 other people", "Можно выбрать до 7 собеседников"),
        style = MaterialTheme.typography.bodySmall,
    )
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (failed) Text(ui.loadFailed, color = colors.error, style = MaterialTheme.typography.bodySmall)
    if (rows.isEmpty() && !busy && !failed && term.isNotEmpty()) Text(ui.noResults, Modifier.padding(vertical = 12.dp))
    LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("people-list")) {
        items(rows, key = { it.id }) { person ->
            val picked = selected.firstOrNull { it.id == person.id }
            val available = enabled && (picked != null || selected.size < MAX_PEERS)
            Row(Modifier.fillMaxWidth().testTag("peer-${person.id}").clickable(enabled = available) {
                if (picked == null) {
                    change(selected + person)
                    query = ""
                } else change(selected - picked)
            }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                PresenceAvatar(people, person.id, person.name, 36.dp, clickable = false)
                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Text(person.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (person.username.isNotEmpty() && person.name != "@${person.username}") {
                        Text("@${person.username}", color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Checkbox(checked = picked != null, onCheckedChange = null, enabled = available)
            }
        }
    }
}

@Composable
private fun ColumnScope.ProfileContent(people: PeopleReader, profile: PeopleDialog.Profile) {
    val ui = LocalStrings.current
    val id = profile.user
    var person by remember { mutableStateOf(people.cached(id)) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    LaunchedEffect(id) {
        val data = if (profile.loaded) people.cached(id) ?: people.load(id) else people.load(id)
        if (data != null) person = data else failed = true
        busy = false
    }
    val row = person
    val name = row?.name ?: people.name(id) ?: profile.name
    Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        PresenceAvatar(people, id, name, 80.dp, clickable = false, expandPhoto = true)
        val own = id == people.directory.selfId
        Text(if (own) ui.you else name, style = MaterialTheme.typography.titleLarge)
        if (own && name != ui.you) Text(name)
        val slot = remember(id) { people.slot(id) }
        slot.presence?.let { Text(it.title(ui), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (!own && !busy && !failed && row?.showLastActive == true && !row.bot && !slot.bot && slot.showLastActive)
            slot.lastActivityAt?.let { ProfileLastOnline(it) }
        ProfileStatus(slot.custom)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (row != null) SelectionContainer {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (name != "@${row.username}") Text("@${row.username}")
                if (row.bot) Text(ui.peopleText("Bot", "Бот"), style = MaterialTheme.typography.labelMedium)
                if (row.nickname.isNotEmpty() && row.nickname != name) Text(row.nickname)
                if (row.position.isNotEmpty()) Text(row.position)
                if (row.email.isNotEmpty()) Text(row.email)
            }
        }
        if (failed) Text(ui.loadFailed, color = MaterialTheme.colorScheme.error)
        if (own && !busy && !failed && row != null && !row.bot) {
            OwnProfileActions(people, id, slot) { person = people.cached(id) ?: person }
        }
        if (row != null && row.id != people.directory.selfId) TextButton(onClick = {
            people.dialog = PeopleDialog.Search(row)
        }) { Text(ui.peopleText("Add more people", "Добавить собеседников")) }
    }
}
