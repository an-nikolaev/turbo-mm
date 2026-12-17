package dev.mmalt

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private fun UiStrings.notifyTitle(field: ChannelNotifyField) = when (field) {
    ChannelNotifyField.Unread -> channelText("Считать непрочитанными", "Mark as unread")
    ChannelNotifyField.Desktop -> channelText("На компьютере", "Desktop notifications")
    ChannelNotifyField.Mobile -> channelText("Мобильные push в Mattermost", "Mattermost mobile push")
    ChannelNotifyField.Email -> channelText("По почте", "Email notifications")
    ChannelNotifyField.IgnoreMentions -> channelText("Игнорировать @channel и @here", "Ignore @channel and @here")
}

private fun UiStrings.notifyLevel(value: String) = when (value) {
    "all" -> channelText("Все сообщения", "All messages")
    "mention" -> channelText("Только упоминания", "Mentions only")
    "none" -> channelText("Никогда", "Never")
    "default" -> channelText("Как в профиле", "Account default")
    "true", "on" -> channelText("Да", "Yes")
    "false", "off" -> channelText("Нет", "No")
    else -> channelText("Другое", "Custom")
}

@Composable
internal fun ChannelAlertButton(channel: ChatChannel, self: String, manager: ChannelManager, modifier: Modifier) {
    val ui = LocalStrings.current
    var open by remember(channel.id, self) { mutableStateOf(false) }
    TextButton(enabled = !manager.busy, modifier = modifier.testTag("channel-notifications"),
        onClick = { open = true }) {
        Text(ui.channelText("Уведомления", "Notifications"))
    }
    if (!open) return
    HoldNoticeWhileEditing()
    var original by remember { mutableStateOf<ChannelNotifications?>(null) }
    var levels by remember { mutableStateOf(emptyMap<ChannelNotifyField, String>()) }
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(attempt) {
        error = null
        try {
            val loaded = manager.load { notifications(channel.id, self) }
            levels = loaded.levels
            original = loaded
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            error = if (e is ChatHttpException && e.status in listOf(403, 404)) ui.noAccess else ui.loadFailed
        }
    }
    val before = original
    AlertDialog(
        onDismissRequest = { if (!manager.busy) open = false },
        title = { Text(channel.displayTitle(ui), maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (before == null) {
                    if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else {
                        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { attempt++ }) { Text(ui.retry) }
                    }
                } else {
                    Text(ui.channelText(
                        "Настройки сохраняются в Mattermost на всех устройствах.",
                        "Changes apply to your Mattermost account on all devices.",
                    ))
                    ChannelNotifyField.entries.forEach { field ->
                        if (field == ChannelNotifyField.IgnoreMentions && !channel.hasDescription) return@forEach
                        var expanded by remember(field) { mutableStateOf(false) }
                        Text(ui.notifyTitle(field), style = MaterialTheme.typography.labelLarge)
                        Box {
                            OutlinedButton(
                                onClick = { expanded = true }, enabled = !manager.busy,
                                modifier = Modifier.fillMaxWidth().testTag("channel-level-${field.key}"),
                            ) {
                                Text(ui.notifyLevel(levels.getValue(field)), Modifier.weight(1f))
                                Text("▾")
                            }
                            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                                field.choices.forEach { choice ->
                                    DropdownMenuItem(
                                        text = { Text(ui.notifyLevel(choice)) },
                                        modifier = Modifier.testTag("channel-level-${field.key}-$choice"),
                                        onClick = { levels = levels + (field to choice); expanded = false },
                                    )
                                }
                            }
                        }
                    }
                    Text(ui.channelText(
                        "Фоновая проверка личных сообщений и упоминаний в Turbo MM пропускает чаты, где непрочитанными считаются только упоминания или для push выбрано «Никогда».",
                        "Turbo MM’s background check for direct messages and mentions skips chats marked unread only for mentions or with mobile push set to Never.",
                    ), style = MaterialTheme.typography.bodySmall)
                    if (manager.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            TextButton(enabled = before != null && before.levels != levels && !manager.busy,
                modifier = Modifier.testTag("channel-save-notifications"),
                onClick = { if (before != null) manager.saveNotifications(before, levels) { open = false } },
            ) { Text(ui.save) }
        },
        dismissButton = { TextButton(enabled = !manager.busy, onClick = { open = false }) { Text(ui.cancel) } },
    )
}
