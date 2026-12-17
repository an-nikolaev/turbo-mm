package dev.mmalt

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal fun UiStrings.channelText(ru: String, en: String) = if (locale.language == "ru") ru else en
private val UiStrings.browseTitle get() = channelText("Открытые каналы", "Browse channels")
internal val UiStrings.foldersTitle get() = channelText("Управление папками", "Manage folders")
private val UiStrings.moveTitle get() = channelText("Переместить в папку", "Move to folder")
private val UiStrings.leaveTitle get() = channelText("Выйти из канала", "Leave channel")

@Composable
internal fun ChannelTools(close: () -> Unit) {
    val manager = LocalChannelManager.current ?: return
    val ui = LocalStrings.current
    DropdownMenuItem(
        text = { Text(ui.browseTitle) }, modifier = Modifier.testTag("browse-channels"),
        enabled = manager.team != null, onClick = { close(); manager.browse() },
    )
    DropdownMenuItem(
        text = { Text(ui.foldersTitle) }, modifier = Modifier.testTag("folder-shortcut"),
        enabled = manager.team != null, onClick = { close(); manager.folders() },
    )
}

@Composable
internal fun ChannelActions(channel: ChatChannel, close: () -> Unit) {
    val manager = LocalChannelManager.current ?: return
    val sidebar by manager.state.collectAsStateWithLifecycle()
    val ui = LocalStrings.current
    val muted = sidebar.badges[channel.id]?.muted == true
    val folders = sidebar.folders.filter { it.teamId == manager.team && it.supports(channel) }
    val favorites = folders.firstOrNull { it.type == "favorites" }
    val favorite = favorites?.channels?.contains(channel.id) == true
    val target = if (favorite) folders.firstOrNull { it.type == "channels" || it.type == "direct_messages" }
        else favorites
    DropdownMenuItem(
        text = { Text(if (favorite) ui.channelText("Убрать из избранного", "Remove from Favorites")
            else ui.channelText("Добавить в избранное", "Add to Favorites")) },
        enabled = !manager.busy && target != null, modifier = Modifier.testTag("channel-favorite"),
        onClick = { close(); if (target != null) manager.move(channel, target, favorite) },
    )
    DropdownMenuItem(
        text = { Text(ui.moveTitle) }, modifier = Modifier.testTag("channel-move"),
        enabled = manager.team != null && !manager.busy, onClick = { close(); manager.folders(channel.id) },
    )
    DropdownMenuItem(
        text = { Text(if (muted) ui.channelText("Включить уведомления", "Unmute")
            else ui.channelText("Отключить уведомления", "Mute")) },
        enabled = !manager.busy, modifier = Modifier.testTag("channel-mute"),
        onClick = { close(); manager.mute(channel.id, !muted) },
    )
    DropdownMenuItem(
        text = { Text(ui.channelText("Сведения о чате", "Channel info")) },
        modifier = Modifier.testTag("channel-info"), onClick = { close(); manager.info(channel.id) },
    )
    if (channel.canLeave) DropdownMenuItem(
        text = { Text(ui.leaveTitle) }, modifier = Modifier.testTag("channel-leave"),
        colors = MenuDefaults.itemColors(textColor = MaterialTheme.colorScheme.error),
        enabled = !manager.busy, onClick = { close(); manager.requestLeave(channel) },
    )
}

private fun UiStrings.notice(value: ChannelNotice) = when (value) {
    ChannelNotice.Saved -> channelText("Изменения сохранены", "Changes saved")
    ChannelNotice.Left -> channelText("Вы вышли из канала", "You left the channel")
    ChannelNotice.Denied -> channelText("Нет прав для этого действия", "Permission denied")
    ChannelNotice.Conflict -> channelText("Состав папок изменился. Проверьте список.", "Folders changed. Check the list.")
    ChannelNotice.DetailsConflict -> channelText("Данные канала изменились. Откройте сведения заново.",
        "Channel details changed. Reopen channel info.")
    ChannelNotice.Failed -> channelText("Сервер не подтвердил изменение. Обновите список.",
        "Change not confirmed. Refresh the list before trying again.")
    ChannelNotice.Duplicate -> channelText("Папка с таким именем уже есть", "A folder with this name already exists")
    ChannelNotice.Reload -> channelText("Обновите список чатов, чтобы открыть канал", "Refresh the chat list to open this channel")
}

@Composable
internal fun ChannelManagementHost(
    directory: Directory, selected: String?, onJoin: suspend (String) -> Boolean,
) {
    val manager = LocalChannelManager.current ?: return
    val context = LocalContext.current
    val ui = LocalStrings.current
    SideEffect { manager.bind(directory, selected) }
    LaunchedEffect(manager, context, ui) {
        manager.feedback.collect { Toast.makeText(context, ui.notice(it), Toast.LENGTH_SHORT).show() }
    }
    manager.panel?.let { ChannelPanelDialog(it, manager, directory, onJoin) }
    manager.leaving?.let { channel ->
        AppTheme(active = false) {
            AlertDialog(
                onDismissRequest = manager::cancelLeave,
                title = { Text(ui.channelText("Выйти из канала?", "Leave channel?")) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(channel.displayTitle(ui), style = MaterialTheme.typography.titleMedium)
                        if (channel.kind == ChannelKind.Private) Text(ui.channelText(
                            "Чтобы вернуться в закрытый канал, понадобится приглашение.",
                            "You’ll need an invitation to rejoin this private channel.",
                        ))
                        Text(ui.channelText(
                            "Черновики и очередь отправки этого канала на устройстве будут удалены.",
                            "Drafts and queued messages for this channel will be deleted from this device.",
                        ))
                    }
                },
                confirmButton = {
                    TextButton(onClick = manager::confirmLeave, enabled = !manager.busy,
                        modifier = Modifier.testTag("confirm-channel-leave"),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                        Text(ui.channelText("Выйти", "Leave"))
                    }
                },
                dismissButton = { TextButton(onClick = manager::cancelLeave) { Text(ui.cancel) } },
            )
        }
    }
}

@Composable
private fun ChannelPanelDialog(
    panel: ChannelPanel, manager: ChannelManager, directory: Directory, onJoin: suspend (String) -> Boolean,
) {
    val ui = LocalStrings.current
    val channel = if (panel is ChannelPanel.Info) directory.channels.firstOrNull { it.id == panel.id } else null
    val title = when (panel) {
        is ChannelPanel.Info -> channel?.peerId?.let(directory.names::get) ?: channel?.displayTitle(ui) ?: return
        is ChannelPanel.Folders -> if (panel.channelId == null) ui.foldersTitle else ui.moveTitle
        is ChannelPanel.Browse -> ui.browseTitle
    }
    val team = (panel as? ChannelPanel.Browse)?.team ?: (panel as? ChannelPanel.Folders)?.team
    val subtitle = team?.let { id -> directory.channels.firstOrNull { it.teamId == id }?.teamName }
    key(panel) {
        AppTheme(active = false) {
            Dialog(onDismissRequest = manager::close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
                Surface(Modifier.safeDrawingPadding().padding(horizontal = 10.dp)
                    .widthIn(max = 580.dp).fillMaxWidth().fillMaxHeight(.86f).testTag("channel-panel"),
                    shape = RoundedCornerShape(20.dp), tonalElevation = 3.dp) {
                    Column {
                        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(title, style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (!subtitle.isNullOrBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            TextButton(onClick = manager::close, modifier = Modifier.testTag("close-channel-panel")) {
                                Text(ui.close)
                            }
                        }
                        if (manager.busy) LinearProgressIndicator(Modifier.fillMaxWidth()) else HorizontalDivider()
                        when (panel) {
                            is ChannelPanel.Browse -> BrowseChannels(panel, manager, directory, onJoin)
                            is ChannelPanel.Folders -> ManageFolders(panel, manager, directory)
                            is ChannelPanel.Info -> {
                                Column(Modifier.weight(1f).fillMaxWidth()) { ChannelDetails(panel, manager, directory) }
                                if (channel != null) {
                                    HorizontalDivider()
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        ChannelAlertButton(channel, directory.selfId, manager, Modifier.weight(1f))
                                        if (channel.canLeave) TextButton(
                                            onClick = { manager.requestLeave(channel) }, enabled = !manager.busy,
                                            modifier = Modifier.weight(1f).testTag("channel-info-leave"),
                                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                        ) {
                                            Text(ui.leaveTitle)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
