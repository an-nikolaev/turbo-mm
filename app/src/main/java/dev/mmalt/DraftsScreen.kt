package dev.mmalt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

internal class DraftsState(
    val composer: MessageComposer?,
    val reader: ScheduledReader?,
    val channels: Set<String>,
    local: State<DraftIndex>?,
    remote: State<ScheduledState>?,
    queue: State<List<Outgoing>>? = null,
) {
    val unsent by derivedStateOf { local?.value ?: DraftIndex(loading = false) }
    val scheduled by derivedStateOf { remote?.value ?: ScheduledState() }
    // A preview can change frequently while typing. Only a new count should recompose the sidebar.
    val queued by derivedStateOf { queue?.value.orEmpty() }
    val count by derivedStateOf { unsent.items.size + scheduled.posts.size + queued.size }
}

@Composable
internal fun rememberDrafts(directory: Directory): DraftsState {
    val composer = LocalComposer.current
    val reader = LocalScheduled.current
    val local = composer?.drafts?.collectAsStateWithLifecycle()
    val remote = reader?.state?.collectAsStateWithLifecycle()
    val queue = composer?.outbox?.items?.collectAsStateWithLifecycle()
    val channels = remember(directory.channels) { directory.channels.mapTo(mutableSetOf()) { it.id } }
    LaunchedEffect(composer, directory.selfId, channels) {
        if (directory.selfId.isNotEmpty()) composer?.loadDrafts(channels)
    }
    // Receive the initial count and live updates on the channel list, without polling off-screen.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, reader) {
        if (reader == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            reader.visible(true)
            try {
                awaitCancellation()
            } finally {
                reader.visible(false)
            }
        }
    }
    return remember(composer, reader, channels, local, remote, queue) {
        DraftsState(composer, reader, channels, local, remote, queue)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DraftsScreen(
    drafts: DraftsState,
    directory: Directory,
    scheduledTab: Boolean,
    onTab: (Boolean) -> Unit,
    onBack: () -> Unit,
    onOpen: (MessageTarget) -> Unit,
) {
    val ui = LocalStrings.current
    val reader = drafts.reader
    val scheduled = drafts.scheduled
    val unsent = drafts.unsent
    val queue = drafts.queued
    val showScheduled = scheduledTab && reader != null
    BackHandler(onBack = onBack)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, reader) {
        if (reader == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val previous = reader.state.value
            if (previous.fetchedAt > 0 && !previous.loading && previous.issue == null &&
                System.currentTimeMillis() - previous.fetchedAt >= 60_000) reader.refresh()
            while (isActive) {
                delay(60_000)
                if (reader.state.value.issue != ScheduledIssue.Save) reader.onChanged()
            }
        }
    }
    AppTheme {
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
            if (showScheduled) {
                val sync = SyncState(scheduled.loading || scheduled.saving,
                    issue = if (scheduled.issue == null) null else SyncIssue.Server)
                CompactHeader(ui.drafts, sync, scheduled.fetchedAt, onBack, reader::refresh,
                    "scheduled-back", "scheduled-refresh")
            } else {
                val web = LocalWebDrafts.current
                CompactHeader(ui.drafts, SyncState(unsent.loading, if (unsent.failed) SyncIssue.Storage else null),
                    0L, onBack, { drafts.composer?.loadDrafts(drafts.channels) }, "drafts-back", "drafts-refresh",
                    statusAction = if (web == null || unsent.failed) null else {
                        { WebDraftControls(web, directory, !unsent.loading) }
                    })
            }
            PrimaryTabRow(selectedTabIndex = if (showScheduled) 1 else 0) {
                DraftTab(ui.scheduleText("Неотправленные", "Unsent"), "drafts-unsent", !showScheduled,
                    (unsent.items.size + queue.size).takeUnless { it == 0 && (unsent.loading || unsent.failed) }) { onTab(false) }
                if (reader != null) DraftTab(ui.scheduledLabel, "drafts-scheduled", showScheduled,
                    scheduled.posts.size.takeUnless { it == 0 && scheduled.fetchedAt == 0L }) { onTab(true) }
            }
            if (showScheduled) ScheduledScreen(reader, directory, scheduled)
            else {
                if (unsent.failed) Text(ui.scheduleText("Часть черновиков не удалось загрузить.",
                    "Some drafts could not be loaded."), Modifier.padding(16.dp), color = colors.error)
                if (unsent.items.isEmpty() && queue.isEmpty() && !unsent.loading && !unsent.failed)
                    Text(ui.scheduleText("Нет неотправленных сообщений", "No unsent messages"),
                        Modifier.padding(16.dp), color = colors.onSurfaceVariant)
                val rows = remember(unsent.items) { unsent.items.values.sortedByDescending { it.updatedAt } }
                var chosen by remember { mutableStateOf<String?>(null) }
                val outbox = drafts.composer?.outbox
                if (outbox != null) queue.firstOrNull { it.id == chosen }?.let {
                    DeliveryDialog(outbox, it) { chosen = null }
                }
                LazyColumn(Modifier.fillMaxSize().testTag("drafts-list")) {
                    items(queue, key = { it.key }) { item ->
                        DraftRow(directory, item.target, "queued-${item.id}", item.text, item.at,
                            item.files.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.name },
                            ui.delivery(item), priority = item.priority) { chosen = item.id }
                    }
                    items(rows, key = { it.target.key }) { row ->
                        val issue = when (row.issue) {
                            SendIssue.ScheduleUnknown -> ui.scheduleUnknown
                            SendIssue.Unconfirmed -> ui.unconfirmed
                            null -> null
                            else -> ui.scheduleText("Не отправлено", "Not sent")
                        }
                        DraftRow(directory, row.target, "draft-${row.target.channelId}-${row.target.rootId}",
                            row.text, row.updatedAt, row.files.takeIf { it.isNotEmpty() }?.joinToString(", "), issue,
                            priority = row.priority) {
                            onOpen(row.target)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DraftTab(label: String, tag: String, selected: Boolean, count: Int?, select: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Tab(selected, onClick = select, modifier = Modifier.testTag(tag)) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.width(6.dp))
            Badge(containerColor = if (selected) colors.primary else colors.surfaceVariant) {
                Text(count?.toString() ?: "…")
            }
        }
    }
}

@Composable
internal fun DraftRow(
    directory: Directory, target: MessageTarget, tag: String, text: String, at: Long,
    files: String?, error: String?, enabled: Boolean = true, priority: MessagePriority? = null, open: () -> Unit,
) {
    val channel = remember(directory.channels, target) { directory.channels.firstOrNull { it.id == target.channelId } }
        ?: return
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val title = channel.peerId?.let(directory.names::get) ?: channel.displayTitle(ui)
    Column(Modifier.fillMaxWidth().testTag(tag).clickable(enabled = enabled, onClick = open)
        .padding(horizontal = 16.dp, vertical = 12.dp)) {
        val info = listOf(title, channel.teamName, if (target.rootId.isNotEmpty()) ui.threadReply else "")
        Text(info.filter(String::isNotBlank).joinToString(" · "), color = colors.onBackground,
            style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (at > 0L) Text(ui.scheduledDate(at), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        priority?.let { PriorityLabel(it) }
        if (text.isNotBlank()) Text(text, Modifier.padding(top = 6.dp), color = colors.onBackground,
            style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
        if (files != null) Text(files, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (error != null) Text(error, color = colors.error, style = MaterialTheme.typography.bodySmall)
    }
    HorizontalDivider()
}
