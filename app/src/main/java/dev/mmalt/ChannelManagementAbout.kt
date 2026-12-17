package dev.mmalt

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private fun Context.copyChannelText(text: String, ui: UiStrings) {
    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, ui.copied, Toast.LENGTH_SHORT).show()
}

@Composable
internal fun CopyMemberName(member: ChannelPerson) {
    if (member.username.isBlank() || member.username.any { it.isWhitespace() || it.isISOControl() }) return
    val ui = LocalStrings.current
    val context = LocalContext.current
    val handle = "@${member.username}"
    val description = ui.channelText("Скопировать $handle", "Copy $handle")
    IconButton(onClick = { context.copyChannelText(handle, ui) },
        modifier = Modifier.testTag("copy-member-${member.id}").semantics { contentDescription = description }) {
        val color = MaterialTheme.colorScheme.onSurfaceVariant
        Canvas(Modifier.size(22.dp)) {
            val unit = size.width / 24
            val width = unit * 1.8f
            drawRoundRect(color, Offset(8 * unit, 7 * unit), Size(12 * unit, 14 * unit),
                CornerRadius(2 * unit), style = Stroke(width))
            drawLine(color, Offset(4 * unit, 16 * unit), Offset(4 * unit, 3 * unit), width, StrokeCap.Round)
            drawLine(color, Offset(4 * unit, 3 * unit), Offset(16 * unit, 3 * unit), width, StrokeCap.Round)
        }
    }
}

@Composable
internal fun ChannelAbout(channel: ChatChannel, manager: ChannelManager) {
    val ui = LocalStrings.current
    val context = LocalContext.current
    val follow = LocalChatLink.current
    var saved by remember { mutableStateOf<ChannelDescription?>(null) }
    var draft by remember { mutableStateOf<ChannelDescription?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var failure by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(channel.id, attempt) {
        failure = null
        try {
            saved = manager.load { description(channel) }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            failure = if (error is ChatHttpException && error.status in listOf(403, 404)) ui.noAccess else ui.loadFailed
        }
    }
    val header = ui.channelText("Заголовок", "Header")
    val purpose = ui.channelText("Назначение", "Purpose")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        channel.channelUrl()?.let { url ->
            TextButton(modifier = Modifier.testTag("channel-copy-link"), onClick = {
                context.copyChannelText(url, ui)
            }) { Text(ui.channelText("Копировать ссылку на канал", "Copy channel link")) }
        }
        val original = saved
        if (original == null) {
            if (failure == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else {
                Text(failure.orEmpty(), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { attempt++ }) { Text(ui.retry) }
            }
            return@Column
        }
        OutlinedButton(enabled = !manager.busy, modifier = Modifier.testTag("channel-edit-details"),
            onClick = { draft = original }) { Text(ui.channelText("Изменить сведения", "Edit channel details")) }
        CompositionLocalProvider(LocalChatLink provides { manager.close(); follow(it) }) {
            Text(header, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            MarkdownMessage(original.header.ifBlank { "—" })
            Text(purpose, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            MarkdownMessage(original.purpose.ifBlank { "—" })
        }
        val edit = draft ?: return@Column
        HoldNoticeWhileEditing()
        AlertDialog(
            onDismissRequest = { if (!manager.busy) draft = null },
            title = { Text(channel.title, maxLines = 1) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(ui.channelText("Изменения увидят все участники канала.", "All members will see these changes."))
                    OutlinedTextField(edit.header, { draft = edit.copy(header = it) },
                        modifier = Modifier.fillMaxWidth().testTag("channel-edit-header"),
                        label = { Text(header) }, enabled = !manager.busy, minLines = 2, maxLines = 5,
                        isError = edit.header.length > 1024, supportingText = { Text("${edit.header.length}/1024") })
                    OutlinedTextField(edit.purpose, { draft = edit.copy(purpose = it) },
                        modifier = Modifier.fillMaxWidth().testTag("channel-edit-purpose"),
                        label = { Text(purpose) }, enabled = !manager.busy, minLines = 2, maxLines = 4,
                        isError = edit.purpose.length > 250, supportingText = { Text("${edit.purpose.length}/250") })
                    if (manager.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(enabled = !manager.busy && edit != original && edit.valid(),
                    modifier = Modifier.testTag("channel-save-details"),
                    onClick = { manager.saveDescription(original, edit) { saved = it; draft = null } }) { Text(ui.save) }
            },
            dismissButton = { TextButton(enabled = !manager.busy, onClick = { draft = null }) { Text(ui.cancel) } },
        )
    }
}
