package dev.mmalt

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal val LocalScheduled = staticCompositionLocalOf<ScheduledReader?> { null }

@Composable
internal fun ScheduledFeedback(reader: ScheduledReader) {
    val ui = LocalStrings.current
    val context = LocalContext.current
    LaunchedEffect(reader, ui) {
        reader.feedback.collect { event ->
            val text = when (event) {
                ScheduledEvent.Created -> ui.scheduleText("Сообщение запланировано", "Message scheduled")
                ScheduledEvent.Updated -> ui.scheduleText("Изменения сохранены", "Changes saved")
                ScheduledEvent.Sending -> ui.scheduleText("Сообщение в очереди на отправку", "Queued for immediate delivery")
                ScheduledEvent.Removed -> ui.scheduleText("Отправка отменена", "Scheduled message deleted")
            }
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        }
    }
}

private fun UiStrings.description(issue: ScheduledIssue) = when (issue) {
    ScheduledIssue.Load -> loadFailed
    ScheduledIssue.Unavailable -> scheduleText("Сервер не поддерживает отложенную отправку или она отключена.",
        "Scheduling is disabled or unavailable on this server.")
    ScheduledIssue.Save -> scheduleText("Изменение не подтверждено. Обновите список перед повтором.",
        "Change not confirmed. Refresh before trying again.")
    ScheduledIssue.Changed -> scheduleText("Сообщение изменилось. Проверьте его перед повтором.",
        "The message changed. Review it before trying again.")
}

@Composable
internal fun ScheduledScreen(reader: ScheduledReader, directory: Directory, state: ScheduledState) {
    val ui = LocalStrings.current
    var settings by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<ScheduledPost?>(null) }
    LaunchedEffect(reader) {
        reader.feedback.collect { if (it != ScheduledEvent.Created) selected = null }
    }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(java.time.ZoneId.systemDefault().id, Modifier.weight(1f), color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { settings = true }, modifier = Modifier.testTag("scheduled-settings")) {
                Text(ui.customize)
            }
        }
        HorizontalDivider()
        val issue = state.issue
        if (issue != null) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(ui.description(issue), Modifier.weight(1f), color = colors.error)
            TextButton(onClick = reader::refresh) { Text(ui.retry) }
        } else if (state.fetchedAt > 0 && !state.loading && state.posts.isEmpty()) {
            Text(ui.scheduleText("Удерживайте кнопку отправки в чате или треде, чтобы выбрать время.",
                "Touch and hold Send in a channel or thread to schedule a message."),
                Modifier.padding(16.dp), color = colors.onSurfaceVariant)
        }
        LazyColumn(Modifier.fillMaxSize().testTag("scheduled-list")) {
            items(state.posts, key = { it.id }) { post ->
                DraftRow(directory, post.target, "scheduled-${post.id}", post.message, post.at,
                    files = if (post.fileIds.isEmpty()) null else "${ui.attachments} · ${post.fileIds.size}",
                    error = if (post.error.isEmpty()) null else ui.scheduleText("Ошибка отправки", "Delivery failed"),
                    enabled = !state.saving && !state.loading && issue == null) { selected = post }
            }
        }
    }
    if (settings) ScheduleSettings { settings = false }
    selected?.let { post ->
        if (state.posts.any { it.id == post.id }) {
            ScheduledActions(reader, state, post) { selected = null }
        } else LaunchedEffect(post) { selected = null }
    }
}

private enum class ScheduleAction { Menu, Edit, SendNow, Remove }

@Composable
private fun ScheduledActions(reader: ScheduledReader, state: ScheduledState, post: ScheduledPost, close: () -> Unit) {
    val ui = LocalStrings.current
    val send = ui.scheduleText("Отправить сейчас", "Send now")
    val remove = ui.scheduleText("Отменить отправку", "Delete scheduled message")
    var action by remember(post) { mutableStateOf(ScheduleAction.Menu) }
    var text by remember(post) { mutableStateOf(post.message) }
    var at by remember(post) { mutableLongStateOf(post.at) }
    var choose by remember(post) { mutableStateOf(false) }
    if (choose) {
        ScheduleDialog({ choose = false }, at) { at = it; choose = false }
        return
    }
    val title = when (action) {
        ScheduleAction.Menu -> ui.scheduledDate(post.at)
        ScheduleAction.Edit -> ui.editMessage
        ScheduleAction.SendNow -> send
        ScheduleAction.Remove -> remove
    }
    val changed = post !in state.posts
    val enabled = !changed && !state.saving && !state.loading && state.issue == null
    AlertDialog(
        onDismissRequest = { if (!state.saving) close() },
        title = { Text(title) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (action == ScheduleAction.Edit) {
                    OutlinedTextField(value = text, onValueChange = { text = it }, readOnly = state.saving,
                        minLines = 2, maxLines = 6, modifier = Modifier.fillMaxWidth().testTag("scheduled-text"))
                    TextButton(onClick = { choose = true }, enabled = enabled, modifier = Modifier.testTag("scheduled-time")) {
                        Text(ui.scheduledDate(at))
                    }
                } else {
                    Text(post.message, maxLines = 6, overflow = TextOverflow.Ellipsis)
                }
                if (post.fileIds.isNotEmpty()) Text("${ui.attachments} · ${post.fileIds.size}")
                if (action == ScheduleAction.Menu) {
                    if (post.editable) {
                        TextButton(onClick = { action = ScheduleAction.Edit }, modifier = Modifier.testTag("scheduled-edit")) {
                            Text(ui.editMessage)
                        }
                        TextButton(onClick = { action = ScheduleAction.Edit; choose = true },
                            modifier = Modifier.testTag("scheduled-reschedule")) { Text(ui.reschedule) }
                        TextButton(onClick = { action = ScheduleAction.SendNow }, modifier = Modifier.testTag("scheduled-now")) {
                            Text(send)
                        }
                    }
                    TextButton(onClick = { action = ScheduleAction.Remove }, modifier = Modifier.testTag("scheduled-delete")) {
                        Text(remove, color = MaterialTheme.colorScheme.error)
                    }
                }
                if (state.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                val issue = if (changed) ScheduledIssue.Changed else state.issue
                if (issue != null) Text(ui.description(issue), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            if (action != ScheduleAction.Menu) {
                val valid = action != ScheduleAction.Edit ||
                    ((text.isNotBlank() || post.fileIds.isNotEmpty()) && (text != post.message || at != post.at))
                TextButton(enabled = enabled && valid, modifier = Modifier.testTag("scheduled-confirm"), onClick = {
                    when (action) {
                        ScheduleAction.Edit -> reader.save(post, text, at)
                        ScheduleAction.SendNow -> reader.save(post, post.message, post.at, sendNow = true)
                        ScheduleAction.Remove -> reader.remove(post)
                        else -> Unit
                    }
                }) { Text(if (action == ScheduleAction.Edit) ui.save else title) }
            }
        },
        dismissButton = { TextButton(onClick = close, enabled = !state.saving) { Text(ui.cancel) } },
    )
}
