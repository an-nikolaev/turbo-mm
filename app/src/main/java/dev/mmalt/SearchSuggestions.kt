package dev.mmalt

import android.app.DatePickerDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.time.LocalDate

private val filters = listOf("from", "in", "before", "after")

internal data class SearchFilter(val key: String, val prefix: String, val start: Int, val end: Int) {
    fun complete(text: String, name: String): TextFieldValue {
        val token = "$key:$name"
        val suffix = if (end == text.length) " " else ""
        return TextFieldValue(text.replaceRange(start, end, token + suffix), TextRange(start + token.length + 1))
    }
}

internal fun TextFieldValue.searchFilter(): SearchFilter? {
    if (!selection.collapsed) return null
    val cursor = selection.start
    var start = cursor
    while (start > 0 && !text[start - 1].isWhitespace()) start--
    if (':' !in text.substring(start, cursor)) {
        while (start > 0 && text[start - 1].isWhitespace()) start--
        if (start == 0 || text[start - 1] != ':') return null
        while (start > 0 && !text[start - 1].isWhitespace()) start--
    }
    val word = text.substring(start, cursor)
    if (':' !in word || text.take(start).count { it == '"' } % 2 != 0) return null
    val key = word.substringBefore(':').lowercase()
    if (key !in filters) return null
    val prefix = word.substringAfter(':').trimStart()
    if (prefix.length > 64 || prefix.any { !it.isLetterOrDigit() && it !in "@~_.-" }) return null
    var end = cursor
    while (end < text.length && !text[end].isWhitespace()) end++
    return SearchFilter(key, prefix, start, end)
}

internal fun TextFieldValue.addFilter(key: String): TextFieldValue {
    var at = selection.end
    // Never split a word or quoted phrase when a filter chip is pressed.
    if (text.take(at).count { it == '"' } % 2 != 0) at = text.length
    while (at in 1 until text.length && !text[at].isWhitespace() && !text[at - 1].isWhitespace()) at++
    val token = if (at > 0 && !text[at - 1].isWhitespace()) " $key:" else "$key:"
    val suffix = if (at < text.length && !text[at].isWhitespace()) " " else ""
    return TextFieldValue(text.replaceRange(at, at, token + suffix), TextRange(at + token.length))
}

internal data class SearchOption(val id: String, val token: String, val label: String, val subtitle: String)

private fun Directory.author(id: String, people: PeopleReader?): Person? {
    if (id == selfId) return Person(id, names[id].orEmpty(), username.removePrefix("@"))
    return people?.cached(id) ?: names[id]?.let { Person(id, it, if (it.startsWith('@')) it.drop(1) else "") }
}

internal fun Directory.searchAuthors(
    channels: List<ChatChannel>, people: PeopleReader?, query: String, local: Boolean, remote: List<Person>, ui: UiStrings,
): List<SearchOption> {
    val recent = channels.asSequence().mapNotNull { it.peerId }
    val known = (sequenceOf(selfId) + recent).mapNotNull { author(it, people) }.filter { it.matches(query) }
    val others = if (query.isBlank()) emptyList() else people?.recent(query, mentions = true).orEmpty()
    return (known + remote + others).distinctBy { it.id }.mapNotNull { person ->
        val handle = person.username.ifBlank { if (local) person.id else return@mapNotNull null }
        val name = if (person.id == selfId) ui.you else person.name
        val subtitle = "@${person.username}".takeIf { person.username.isNotBlank() && it != name }.orEmpty()
        SearchOption(person.id, handle, name, subtitle)
    }.take(25).toList()
}

internal fun Directory.searchChannels(
    channels: List<ChatChannel>, people: PeopleReader?, query: String, local: Boolean, ui: UiStrings,
    marker: Char? = null,
): List<SearchOption> = channels.asSequence().mapNotNull { channel ->
    if (marker == '@' && channel.kind != ChannelKind.Direct ||
        marker == '~' && channel.kind != ChannelKind.Public && channel.kind != ChannelKind.Private) return@mapNotNull null
    val peer = channel.peerId?.let { author(it, people) }
    val name = peer?.name?.takeIf { it.isNotBlank() } ?: channel.label(this, ui)
    val token = when (channel.kind) {
        ChannelKind.Private, ChannelKind.Public -> channel.slug
        ChannelKind.Direct -> {
            val handle = if (channel.generatedTitle == GeneratedTitle.Self) username else peer?.username.orEmpty()
            if (handle.isNotBlank()) "@" + handle.removePrefix("@") else ""
        }
        ChannelKind.Group -> ""
    }.ifBlank { if (local) channel.id else return@mapNotNull null }
    if (!name.contains(query, true) && !token.contains(query, true)) return@mapNotNull null
    val extra = listOf(token.takeIf { it != channel.id && it != name }.orEmpty(), channel.teamName)
        .filter { it.isNotBlank() }.joinToString(" · ")
    SearchOption(channel.id, token, name, extra)
}.take(25).toList()

@Composable
internal fun SearchSuggestions(
    value: TextFieldValue, directory: Directory, local: Boolean, onChange: (TextFieldValue, Pair<String, String>?) -> Unit,
) {
    val filter = value.searchFilter()
    if (filter == null) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            filters.forEach { key ->
                AssistChip(onClick = { onChange(value.addFilter(key), null) }, label = { Text("$key:") },
                    modifier = Modifier.testTag("search-filter-$key"))
            }
        }
    } else if (filter.key == "before" || filter.key == "after") {
        SearchDate(filter, value.text) { onChange(it, null) }
    } else {
        val people = LocalPeople.current
        val ui = LocalStrings.current
        val channels = remember(directory.channels) { directory.channels.sortedByDescending { it.updatedAt } }
        val query = filter.prefix.trimStart('@', '~')
        key(filter.key, filter.prefix, local, directory, people) {
            fun choices(remote: List<Person> = emptyList()) = if (filter.key == "from") {
                directory.searchAuthors(channels, people, query, local, remote, ui)
            } else directory.searchChannels(channels, people, query, local, ui, filter.prefix.firstOrNull())
            var options by remember { mutableStateOf(choices()) }
            if (!local && people != null) LaunchedEffect(Unit) {
                delay(240)
                if (filter.prefix.startsWith('~')) return@LaunchedEffect
                if (query.isNotEmpty() && (filter.key == "from" || filter.prefix.startsWith('@'))) {
                    options = choices(people.search(query).orEmpty())
                } else {
                    // Resolve visible DM names in one batch without sending a channel query.
                    val peers = channels.asSequence().mapNotNull { it.peerId }.distinct()
                        .filter { query.isEmpty() || directory.names[it]?.contains(query, true) == true }.take(20).toList()
                    people.preload(peers)
                    options = choices()
                }
            }
            // The containing Column already excludes IME and system bars. Its remaining height
            // is the scroll viewport, so short lists wrap and long ones reach the keyboard.
            LazyColumn(Modifier.fillMaxWidth().testTag("search-suggestions")) {
                items(options, key = { it.id }) { item ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("search-option-${item.id}")
                        .clickable { onChange(filter.complete(value.text, item.token), "${filter.key}:${item.token}" to item.id) }
                        .padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(item.label, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onBackground)
                        if (item.subtitle.isNotBlank()) Text(item.subtitle, Modifier.padding(start = 8.dp).widthIn(max = 172.dp),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchDate(filter: SearchFilter, text: String, onChange: (TextFieldValue) -> Unit) {
    val ui = LocalStrings.current
    val context = pickerContext()
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("yyyy-MM-dd", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        TextButton(onClick = { open = true }, modifier = Modifier.testTag("search-calendar")) {
            Text(ui.peopleText("Choose date", "Выбрать дату"))
        }
    }
    if (open) DisposableEffect(context, filter, text) {
        val date = runCatching { LocalDate.parse(filter.prefix) }.getOrNull()?.takeIf { it.year in 1900..2100 }
            ?: LocalDate.now()
        val dialog = DatePickerDialog(context, { _, year, month, day ->
            onChange(filter.complete(text, LocalDate.of(year, month + 1, day).toString()))
        }, date.year, date.monthValue - 1, date.dayOfMonth)
        dialog.setOnDismissListener { open = false }
        dialog.show()
        onDispose { dialog.dismiss() }
    }
}
