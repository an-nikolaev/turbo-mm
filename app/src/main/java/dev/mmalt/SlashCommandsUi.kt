package dev.mmalt

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal fun MessageDraft.commandError(ui: UiStrings): String? = when {
    files.isNotEmpty() -> ui.channelText("Уберите вложения перед выполнением команды",
        "Remove attachments before running a command")
    text.length > 1 && !canRunCommand() -> ui.channelText("Проверьте имя команды", "Check the command name")
    issue == SendIssue.Unconfirmed -> ui.channelText("Ответ не получен. Команда могла выполниться.",
        "No response. The command may already have run.")
    issue == SendIssue.NoAccess -> ui.channelText("Нет прав на выполнение команды", "No permission to run this command")
    issue == SendIssue.TooLong -> ui.tooLong
    issue != null -> ui.channelText("Команда отклонена. Проверьте имя и аргументы.",
        "Command rejected. Check the name and arguments.")
    storageError -> ui.draftFailed
    else -> null
}

internal fun SlashSuggestion.insert(text: String): TextFieldValue {
    val token = "/" + trigger
    val suffix = text.drop(1 + text.slashTrigger().length).ifEmpty { " " }
    return TextFieldValue(token + suffix, TextRange(token.length + 1))
}

@Composable
internal fun CommandSuggestions(
    commands: SlashCommands,
    target: MessageTarget,
    value: TextFieldValue,
    onChange: (TextFieldValue) -> Unit,
) {
    if (!value.selection.collapsed || value.selection.start == 0) return
    val trigger = value.text.slashTrigger()
    val prefix = value.text.take(value.selection.start).drop(1)
    val typingArgs = prefix.length > trigger.length
    if (typingArgs && prefix.length > trigger.length + 1) return
    val ui = LocalStrings.current
    val team = commands.team(target.channelId)
    var catalog by remember(team, commands) { mutableStateOf<SlashCatalog?>(null) }
    LaunchedEffect(team, commands) {
        catalog = if (team == null) SlashCatalog(failed = true) else commands.catalog(team)
    }
    val page = catalog
    val style = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    val matches = remember(page, prefix) {
        page?.commands.orEmpty().filter { it.trigger.startsWith(prefix.trimEnd(), ignoreCase = true) }
    }
    val info = when {
        page == null -> ui.loading
        team == null -> ui.channelText("Выберите пространство для команд", "Select a workspace for commands")
        page.failed -> ui.channelText("Подсказки команд недоступны", "Command suggestions unavailable")
        typingArgs -> matches.firstOrNull { it.trigger.equals(trigger, true) }?.hint.orEmpty()
        matches.isEmpty() -> ui.channelText("Нет подсказок. Можно ввести команду вручную.",
            "No suggestions. You can still enter a command.")
        else -> null
    }
    if (info != null) {
        if (info.isNotBlank()) Text(info, Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = style.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        return
    }
    key(prefix) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val limit = (maxHeight - 80.dp).coerceIn(0.dp, 168.dp)
            if (limit < 36.dp) return@BoxWithConstraints
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = limit).testTag("slash-suggestions")) {
                items(matches, key = { it.trigger }) { entry ->
                    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("slash-${entry.trigger}")
                        .clickable { onChange(entry.insert(value.text)) }.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.Center) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("/${entry.trigger}", style = style.titleSmall, color = colors.primary,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (entry.hint.isNotBlank()) Text(entry.hint, Modifier.padding(start = 8.dp),
                                style = style.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (entry.description.isNotBlank()) Text(entry.description, style = style.bodySmall,
                            color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
internal fun CommandReply(commands: SlashCommands, target: MessageTarget) {
    val reply = commands.reply(target) ?: return
    val ui = LocalStrings.current
    if (reply.text.isEmpty()) {
        LaunchedEffect(reply) {
            delay(3_000)
            if (commands.reply(target) === reply) commands.dismiss(target)
        }
        Text(ui.channelText("Команда принята", "Command accepted"), Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        return
    }
    val title = ui.channelText("Видно только вам", "Only visible to you")
    var open by remember(reply) { mutableStateOf(false) }
    Surface(Modifier.fillMaxWidth().padding(bottom = 4.dp),
        shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).testTag("command-reply").clickable { open = true }
                .padding(horizontal = 12.dp, vertical = 6.dp)) {
                Text(title, style = MaterialTheme.typography.labelSmall)
                Text(reply.text, style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { commands.dismiss(target) }, modifier = Modifier.testTag("dismiss-command-reply")
                .semantics { contentDescription = ui.close }) { Text("×", style = MaterialTheme.typography.titleLarge) }
        }
    }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text(title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { MarkdownMessage(reply.text) } },
        confirmButton = { TextButton(onClick = { open = false }) { Text(ui.done) } })
}
