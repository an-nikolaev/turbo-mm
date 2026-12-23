package dev.mmalt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.format.DateTimeFormatter

private val mentionDate = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")

@Composable
internal fun MentionsScreen(
    reader: MentionsReader, directory: Directory, onBack: () -> Unit, activeTeam: String? = null,
    onOpen: (ChatPost, Long, Map<String, String>) -> Unit,
) {
    val ui = LocalStrings.current
    val state by reader.state.collectAsStateWithLifecycle()
    var currentOnly by rememberSaveable(directory.selfId) { mutableStateOf(false) }
    var directOnly by rememberSaveable(directory.selfId) { mutableStateOf(false) }
    val team = activeTeam.takeIf { currentOnly }
    val channels = remember(directory.channels, team) { directory.inWorkspace(team).channels.associateBy { it.id } }
    val hits = remember(state.hits, channels, directOnly, state.handle) {
        state.hits.filter { it.post.channelId in channels && (!directOnly || it.key.equals(state.handle, ignoreCase = true)) }
    }
    val lists = rememberSaveableStateHolder()
    LaunchedEffect(reader, directory.selfId) {
        reader.updateDirectory(directory)
        reader.show()
    }
    fun refresh() {
        reader.refresh()
    }
    BackHandler(onBack = onBack)
    AppTheme {
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
            CompactHeader(
                title = ui.channelText("Упоминания", "Mentions"),
                sync = state.sync, fetched = state.fetchedAt, onBack = onBack, onRefresh = ::refresh,
                backTag = "mentions-back", refreshTag = "mentions-refresh",
                notice = when {
                    state.timedOut -> ui.channelText("Время вышло", "Timed out")
                    state.noServerMatches -> ui.channelText("На сервере нет совпадений", "No server matches")
                    else -> null
                },
                noticeIsError = state.timedOut,
            )
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = team != null, enabled = activeTeam != null, onClick = { currentOnly = !currentOnly },
                    modifier = Modifier.testTag("mentions-workspace"), label = {
                        Text(if (team == null) ui.channelText("Все пространства", "All workspaces")
                            else ui.channelText("Текущее", "Current workspace"))
                    })
                val handle = state.handle.ifEmpty { "@${directory.username}" }
                FilterChip(selected = directOnly, enabled = handle.length > 1, onClick = { directOnly = !directOnly },
                    modifier = Modifier.testTag("mentions-direct"),
                    label = { Text(ui.channelText("Только $handle", "Only $handle")) })
            }
            if (state.localPreview || state.recentQuery != null) {
                Text(if (state.localPreview && state.fetchedAt != 0L) ui.channelText("Предыдущие результаты из кеша", "Cached previous results")
                    else if (state.localPreview) ui.channelText("Из кеша недавних чатов", "Cached from recent chats")
                    else ui.channelText("Прямые упоминания за 30 дней", "Direct mentions from the last 30 days"),
                    Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            HorizontalDivider()
            if (state.hits.isEmpty() && state.next == null) {
                EmptyChat(state.sync, state.fetchedAt, ui.channelText("Личных упоминаний пока нет", "No personal mentions yet"),
                    ::refresh, filtered = state.noServerMatches)
            } else lists.SaveableStateProvider("${directory.selfId}:${team.orEmpty()}:$directOnly") {
                val unfiltered = team == null && !directOnly
                val initial = if (unfiltered) reader.position else 0 to 0
                val list = rememberLazyListState(initial.first, initial.second)
                if (unfiltered) DisposableEffect(reader, list) {
                    onDispose { reader.position = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset }
                }
                LatestFirstList("mentions-list", list, hits, { it.post.id }) {
                    if (hits.isEmpty()) item(key = "no-matches") {
                        Text(ui.channelText("Нет совпадений среди загруженных", "No matches in loaded messages"),
                            Modifier.padding(16.dp).testTag("mentions-no-matches"), color = colors.onSurfaceVariant)
                    }
                    items(hits, key = { it.post.id }) { hit ->
                        val post = hit.post
                        val channel = channels[post.channelId] ?: return@items
                        val title = channel.peerId?.let { directory.names[it] ?: state.names[it] } ?: channel.displayTitle(ui)
                        val name = post.displayAuthor {
                            if (post.userId == directory.selfId) ui.you
                            else directory.names[post.userId] ?: state.names[post.userId] ?: ui.user
                        }
                        Row(Modifier.fillMaxWidth().testTag("mention-${post.id}").clickable {
                            onOpen(post, state.fetchedAt, state.names + directory.names)
                        }.padding(horizontal = 16.dp, vertical = 12.dp)) {
                            AvatarPhoto(post.userId, name, 36.dp)
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(name, color = colors.onBackground, fontWeight = FontWeight.SemiBold,
                                    style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val details = listOfNotNull(title, channel.teamName.ifBlank { null },
                                    if (hit.cached) ui.channelText("Из кеша", "Cached") else null,
                                    if (post.reply) ui.threadReply else null, localTime(post.createdAt).format(mentionDate))
                                Text(details.joinToString(" · "), color = colors.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                val text = buildAnnotatedString {
                                    append(hit.preview)
                                    addStyle(SpanStyle(color = colors.onPrimaryContainer,
                                        background = colors.primaryContainer, fontWeight = FontWeight.Bold), hit.start, hit.start + hit.key.length)
                                }
                                Text(text, Modifier.padding(top = 4.dp), color = colors.onBackground,
                                    style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        HorizontalDivider()
                    }
                    if (state.next != null) item(key = "more") {
                        TextButton(onClick = reader::more, enabled = !state.sync.refreshing,
                            modifier = Modifier.fillMaxWidth().testTag("mentions-more")) { Text(ui.searchMore) }
                    }
                }
            }
        }
    }
}
