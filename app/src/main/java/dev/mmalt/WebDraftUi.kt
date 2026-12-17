package dev.mmalt

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalWebDrafts = staticCompositionLocalOf<WebDrafts?> { null }

internal fun DraftProblem.label(ui: UiStrings): String {
    val message = when (issue) {
        WebIssue.Unsupported -> ui.scheduleText("Сверка недоступна на сервере", "Draft sync is unavailable on this server")
        WebIssue.Changed -> ui.scheduleText("Черновик изменился. Сверьте ещё раз.", "Draft changed. Review again.")
        WebIssue.Access -> ui.scheduleText("Нет доступа к черновикам", "Access to drafts denied")
        WebIssue.Network -> ui.scheduleText("Не удалось подключиться к серверу", "Could not connect to the server")
        WebIssue.Storage -> ui.scheduleText("Не удалось прочитать локальные черновики", "Could not read device drafts")
        WebIssue.NoTeam -> ui.scheduleText("Обновите список пространств", "Refresh your team list")
        WebIssue.InvalidResponse -> ui.scheduleText("Не удалось прочитать ответ сервера", "Could not read draft data")
        WebIssue.Failed -> ui.scheduleText("Не удалось сверить черновики", "Could not sync drafts")
    }
    return listOfNotNull(message, httpStatus?.let { "HTTP $it" }, field).joinToString(" · ")
}

@Composable
internal fun WebDraftControls(sync: WebDrafts, directory: Directory, enabled: Boolean) {
    val ui = LocalStrings.current
    // Changing membership cancels the comparison. Don't display its reset state as "No differences".
    val channels = remember(directory.channels) { directory.channels.mapTo(hashSetOf()) { it.id } }
    var show by remember(sync, directory.selfId, channels) { mutableStateOf(false) }
    val title = ui.scheduleText("Сверить с веб-версией", "Sync with web")
    FilledTonalButton(onClick = { show = true; sync.refresh() }, enabled = enabled,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), modifier = Modifier.testTag("web-drafts")) {
        Text(ui.scheduleText("Сверить с веб", "Sync with web"), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    if (!show) return
    val state by sync.state.collectAsStateWithLifecycle()
    var chosen by remember(sync, directory.selfId, state.differences) { mutableStateOf<Pair<DraftDifference, Boolean>?>(null) }
    val device = ui.scheduleText("На телефоне", "Device")
    val web = ui.scheduleText("В веб-версии", "Web")
    val upload = ui.scheduleText("В веб-версию", "Upload")
    val download = ui.scheduleText("На телефон", "Download")
    fun label(item: DraftDifference): String {
        val channel = directory.channels.firstOrNull { it.id == item.target.channelId } ?: return ""
        val name = directory.names[channel.peerId] ?: channel.displayTitle(ui)
        return listOf(name, channel.teamName, ui.threadReply.takeIf { item.target.rootId.isNotEmpty() }.orEmpty())
            .filter(String::isNotBlank).joinToString(" · ")
    }
    val decision = chosen
    if (decision != null) {
        val (item, push) = decision
        AlertDialog(onDismissRequest = { chosen = null }, title = {
            Text(when {
                !push -> ui.scheduleText("Заменить черновик на телефоне?", "Replace the device draft?")
                item.web == null -> ui.scheduleText("Создать черновик в веб-версии?", "Upload this draft to the web?")
                else -> ui.scheduleText("Заменить черновик в веб-версии?", "Replace the web draft?")
            })
        }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(label(item), style = MaterialTheme.typography.titleSmall)
                if (push) Text(ui.scheduleText(
                    "Если одновременно изменить этот черновик в веб-версии, изменения могут потеряться.",
                    "Edits made on the web during this upload may be overwritten.",
                ), style = MaterialTheme.typography.bodySmall)
                item.local?.let { Contents(device, it, Int.MAX_VALUE) }
                item.web?.let { Contents(web, it.contents, Int.MAX_VALUE) }
            }
        }, confirmButton = { TextButton(modifier = Modifier.testTag("web-confirm"),
            onClick = { chosen = null; sync.process(listOf(decision)) }) {
            Text(if (push) upload else download)
        } }, dismissButton = { TextButton(onClick = { chosen = null }) { Text(ui.cancel) } })
        return
    }
    fun select(item: DraftDifference, push: Boolean) {
        if (push || item.local != null) chosen = item to push else sync.process(listOf(item to false))
    }
    val missing = state.differences.filter { it.local == null && it.web != null }
    AlertDialog(onDismissRequest = { show = false }, title = { Text(title) }, text = {
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        else LazyColumn(Modifier.heightIn(max = 380.dp)) {
            val issue = state.issue
            if (issue != null) item {
                val problems = state.problems.ifEmpty { listOf(DraftProblem(issue)) }
                if (state.teamsChecked > 0) Text(ui.scheduleText("Проверено пространств", "Teams checked") +
                    " · ${state.teamsChecked}/${state.teamsChecked + problems.size}")
                Text(problems.distinct().joinToString("\n") { it.label(ui) },
                    color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("web-draft-diagnostic"))
                TextButton(onClick = sync::refresh) { Text(ui.retry) }
            }
            if (state.skipped > 0) item {
                Text(ui.scheduleText("Пропущены неподдерживаемые черновики, файлы без текста или сообщения в очереди",
                    "Skipped unsupported drafts, files without text or pending deliveries") + " · " + state.skipped)
            }
            if (state.differences.isEmpty() && state.skipped == 0 && issue == null) item {
                Text(ui.scheduleText("Нет различий", "No differences"))
            }
            if (missing.size > 1) item {
                TextButton(onClick = { sync.process(missing.map { it to false }) }) {
                    Text(ui.scheduleText("Скачать недостающие", "Download missing drafts") + " · " + missing.size)
                }
            }
            items(state.differences, key = { it.target.key }) { item ->
                Column {
                    Text(label(item), style = MaterialTheme.typography.titleSmall)
                    item.local?.let { Contents(device, it, 3) }
                    item.web?.let { Contents(web, it.contents, 3) }
                    Row {
                        if (!item.local?.text.isNullOrBlank()) TextButton(onClick = { select(item, true) },
                            modifier = Modifier.testTag("web-upload-${item.target.key}")) { Text(upload) }
                        if (item.web != null) TextButton(onClick = { select(item, false) }) { Text(download) }
                    }
                    HorizontalDivider()
                }
            }
        }
    }, confirmButton = { TextButton(onClick = { show = false }) { Text(ui.close) } })
}

@Composable
private fun Contents(title: String, value: DraftContents, lines: Int) {
    Text(title, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
    Text(value.text, maxLines = lines, overflow = TextOverflow.Ellipsis)
    if (value.files.isNotEmpty()) {
        val ui = LocalStrings.current
        Text(value.files.joinToString(", ") { it.name.ifBlank { ui.attachment } },
            maxLines = lines, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
}
