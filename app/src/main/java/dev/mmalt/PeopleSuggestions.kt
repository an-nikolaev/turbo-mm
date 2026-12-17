package dev.mmalt

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal data class PeoplePrefix(val marker: Char, val query: String, val start: Int, val end: Int) {
    fun replace(text: String, name: String): TextFieldValue {
        val trailing = text.getOrNull(end)
        val suffix = if (trailing == null || trailing !in ".,:!?;)]}»" && !trailing.isWhitespace()) " " else ""
        val replacement = marker + name + suffix
        return TextFieldValue(text.replaceRange(start, end, replacement), TextRange(start + replacement.length))
    }
}

internal fun peoplePrefix(value: TextFieldValue): PeoplePrefix? {
    if (!value.selection.collapsed) return null
    val text = value.text
    val cursor = value.selection.start
    fun token(ch: Char) = ch.isLetterOrDigit() || ch in "_.-"
    var start = cursor
    while (start > 0 && cursor - start < 64 && token(text[start - 1])) start--
    if (start == 0 || text[start - 1] !in "@~") return null
    val marker = text[--start]
    val before = text.getOrNull(start - 1)
    // Do not submit any part of an email address, URL or strikethrough as a lookup.
    if (before != null && !before.isWhitespace() && before !in "([{>«,\"") return null
    val query = text.substring(start + 1, cursor)
    if (query.endsWith('.') || marker == '~' && '.' in query) return null
    var end = cursor
    while (end < text.length && end - start <= 64 && token(text[end])) end++
    if (end < text.length && token(text[end])) return null
    while (end > cursor && text[end - 1] == '.') end--
    return PeoplePrefix(marker, query, start, end)
}

internal fun Directory.suggestChannels(team: String?, query: String): List<ChatChannel> {
    return channels.asSequence().filter {
        it.slug.isNotBlank() && (it.kind == ChannelKind.Public || it.kind == ChannelKind.Private) &&
            (team == null || it.teamId == team) && (it.slug.contains(query, true) || it.title.contains(query, true))
    }.sortedBy { !it.slug.startsWith(query, true) }.take(12).toList()
}

private data class Suggestion(val token: String, val label: String)

@Composable
internal fun PeopleSuggestions(channelId: String, value: TextFieldValue, onChange: (TextFieldValue) -> Unit) {
    val people = LocalPeople.current ?: return
    val prefix = peoplePrefix(value) ?: return
    val directory = people.directory
    val channel = remember(directory.channels, channelId) { directory.channels.firstOrNull { it.id == channelId } } ?: return
    val team = people.team(channel)
    val query = prefix.query
    val matches = if (prefix.marker == '~') {
        remember(directory.channels, team, query) {
            directory.suggestChannels(team, query).map { Suggestion(it.slug, it.title) }
        }
    } else key(people, channelId, team, query) {
        var users by remember { mutableStateOf(people.recent(query, mentions = true)) }
        LaunchedEffect(Unit) {
            delay(250)
            people.search(query, channel)?.let { users = it }
        }
        val you = LocalStrings.current.you
        remember(users, directory.selfId, you) {
            users.map { Suggestion(it.username, if (it.id == directory.selfId) you else it.name) }
        }
    }
    if (matches.isEmpty()) return
    key(prefix.marker, query) {
        LazyRow(Modifier.fillMaxWidth().height(48.dp).testTag("people-suggestions"),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            items(matches.distinctBy { it.token }, key = { it.token }) { choice ->
                val token = prefix.marker + choice.token
                AssistChip(
                    onClick = { onChange(prefix.replace(value.text, choice.token)) },
                    modifier = Modifier.testTag("suggest-$token"),
                    label = {
                        val label = if (choice.label == token || choice.label == choice.token) token else "$token · ${choice.label}"
                        Text(label, Modifier.widthIn(max = 238.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                )
            }
        }
    }
}
