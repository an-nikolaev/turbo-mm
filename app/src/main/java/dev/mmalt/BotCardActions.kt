package dev.mmalt

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private data class ActionChoice(val action: BotAction, val option: BotOption? = null)

@Composable
internal fun BotCardActions(post: ChatPost, card: BotCard) {
    if (card.actions.isEmpty() || post.deleted || post.system || post.caption == PostCaption.Disappearing) return
    val reader = LocalBotActions.current
    val states = reader?.state?.collectAsStateWithLifecycle()
    val status = states?.value?.get(post.id)
    val sending = status != null && status.result == null
    // A refreshed action must never inherit confirmation for an older version of the card.
    var choice by remember(reader, post.id, post.channelId, post.rootId, post.userId, post.authorOverride, post.webhook,
        post.iconUrl, post.text, post.createdAt, post.files, post.imageIds, post.otherFiles, post.cardsJson, card, sending) {
        mutableStateOf<ActionChoice?>(null)
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (action in card.actions) {
            val enabled = reader != null && !sending && !action.disabled && (!action.select ||
                action.options.isNotEmpty() || action.dataSource == "channels" || action.dataSource == "users")
            ActionButton(action, post.id, enabled) {
                if (choice == null && !sending) choice = ActionChoice(action)
            }
        }
    }
    if (status != null && card.actions.any { it.id == status.actionId }) {
        ActionFeedback(post.id, status.result)
    }
    val decision = choice ?: return
    if (reader == null || sending) return
    val directory = LocalBotDirectory.current
    val channel = directory.channels.firstOrNull { it.id == post.channelId }
    val ui = LocalStrings.current
    val action = decision.action
    val options = remember(action, directory.channels, directory.names, directory.selfId, channel, ui) {
        action.optionsFor(directory, channel, ui)
    }
    val dismiss = { choice = null }
    if (action.select && decision.option == null) {
        SelectOption(action.name, options, action.defaultOption, dismiss, action.dataSource.isNotEmpty()) {
            choice = ActionChoice(action, it)
        }
    } else {
        val available = channel != null && (decision.option == null || decision.option in options)
        val name = channel?.let { it.peerId?.let(directory.names::get) ?: it.displayTitle(ui) }
        val destination = listOfNotNull(name, channel?.teamName).filter { it.isNotBlank() }.joinToString(" · ")
        AlertDialog(onDismissRequest = dismiss, title = {
            Text(ui.channelText("Выполнить действие бота?", "Run bot action?"))
        }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(destination, style = MaterialTheme.typography.labelLarge)
                Text(action.name, style = MaterialTheme.typography.titleMedium)
                decision.option?.let { Text(it.text, color = MaterialTheme.colorScheme.primary) }
                Text(when {
                    channel == null -> ui.noChannel
                    !available -> ui.channelText("Вариант больше недоступен", "This option is no longer available")
                    else -> ui.channelText("Бот может изменить данные во внешнем сервисе.",
                        "The bot may change data in an external service.")
                }, style = MaterialTheme.typography.bodyMedium)
            }
        }, dismissButton = { TextButton(onClick = dismiss) { Text(ui.cancel) } }, confirmButton = {
            TextButton(enabled = available, modifier = Modifier.testTag("bot-action-confirm"), onClick = {
                if (choice == decision && available) {
                    // Invalidate immediately, including any second click before the dialog recomposes.
                    choice = null
                    reader.submit(post, action, decision.option?.value)
                }
            }) { Text(ui.channelText("Выполнить", "Run action")) }
        })
    }
}

@Composable
private fun ActionButton(action: BotAction, postId: String, enabled: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val custom = remember(action.style) {
        action.style.takeIf { it.startsWith('#') && it.length == 7 }?.drop(1)?.toIntOrNull(16)
            ?.let { Color(0xff000000.toInt() or it) }
    }
    val dark = colors.surface.luminance() < .5f
    val tint = when (action.style) {
        "danger" -> colors.errorContainer
        "good", "success" -> if (dark) Color(0xff125232) else Color(0xffcef4df)
        "warning" -> if (dark) Color(0xff63450d) else Color(0xffffe6a6)
        "primary" -> colors.primary
        else -> custom ?: colors.surfaceContainerHighest
    }
    val ink = when (action.style) {
        "danger" -> colors.onErrorContainer
        "primary" -> colors.onPrimary
        else -> if (custom == null) colors.onSurface else if (tint.luminance() > .18f) Color.Black else Color.White
    }
    val default = action.options.firstOrNull { it.value == action.defaultOption }
    FilledTonalButton(open, enabled = enabled, shape = MaterialTheme.shapes.small,
        colors = ButtonDefaults.filledTonalButtonColors(containerColor = tint, contentColor = ink),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        modifier = Modifier.testTag("bot-action-$postId-${action.id}")) {
        Text(if (default == null) action.name else "${action.name} · ${default.text}",
            Modifier.weight(1f, fill = false), maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (action.select) Text(" ▾")
    }
}

// Opening a dynamic list is the only time we walk the directory. No network lookup while scrolling.
private fun BotAction.optionsFor(directory: Directory, channel: ChatChannel?, ui: UiStrings): List<BotOption> =
    when (dataSource) {
        "users" -> buildMap {
            if (threadIdPattern.matches(directory.selfId)) put(directory.selfId, ui.you)
            for (chat in directory.channels) {
                val id = chat.peerId ?: continue
                if (chat.kind != ChannelKind.Direct || id == directory.selfId || !threadIdPattern.matches(id)) continue
                val name = directory.names[id] ?: chat.title.takeIf { chat.generatedTitle == null }
                if (!name.isNullOrBlank()) put(id, name)
            }
            for ((id, name) in directory.names) {
                if (id != directory.selfId && threadIdPattern.matches(id) && name.isNotBlank()) put(id, name)
            }
        }.map { (id, name) -> BotOption(name, id) }
        "channels" -> directory.channels.asSequence()
            .filter { it.kind == ChannelKind.Public || it.kind == ChannelKind.Private }
            .filter { channel?.teamId.isNullOrBlank() || it.teamId == channel.teamId }
            .filter { threadIdPattern.matches(it.id) }
            .map { item ->
                val label = listOf(item.displayTitle(ui), item.teamName).filter { it.isNotBlank() }.joinToString(" · ")
                BotOption(label, item.id)
            }.toList()
        else -> options
    }

@Composable
internal fun SelectOption(
    title: String, options: List<BotOption>, selected: String, dismiss: () -> Unit,
    alwaysFilter: Boolean = false, choose: (BotOption) -> Unit,
) {
    val ui = LocalStrings.current
    var query by remember(title) { mutableStateOf("") }
    val filtered = remember(options, query) {
        val term = query.trim()
        if (term.isEmpty()) options else options.filter { it.text.contains(term, ignoreCase = true) }
    }
    AlertDialog(onDismissRequest = dismiss, title = {
        Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }, text = {
        Column {
            if (options.size > 6 || alwaysFilter) OutlinedTextField(
                query, { query = it }, Modifier.fillMaxWidth().testTag("bot-action-filter"),
                singleLine = true, placeholder = { Text(ui.search) },
            )
            if (filtered.isEmpty()) Text(ui.channelText("Нет доступных вариантов", "No options available"),
                Modifier.padding(top = 12.dp))
            key(query) {
                LazyColumn(Modifier.heightIn(max = 340.dp).testTag("bot-action-options")) {
                    items(filtered, key = { it.value }) { option ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(option.value == selected, role = Role.RadioButton) { choose(option) }
                            .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(option.text, Modifier.weight(1f))
                            if (option.value == selected) Text("✓", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = dismiss) { Text(ui.cancel) } })
}

@Composable
private fun ActionFeedback(post: String, result: BotActionResult?) {
    val ui = LocalStrings.current
    val message = when (result) {
        null -> ui.sending + "…"
        BotActionResult.Success -> ui.channelText("Сервер принял действие", "Server accepted the action")
        BotActionResult.Changed -> ui.channelText("Карточка изменилась. Обновите чат.", "The card changed. Refresh the chat.")
        BotActionResult.Rejected -> ui.channelText("Сервер отклонил действие", "Server rejected the action")
        BotActionResult.Unconfirmed -> ui.channelText("Нет подтверждения. Проверьте результат перед повтором.",
            "No confirmation. Check the result before trying again.")
        BotActionResult.Offline -> ui.channelText("Нет сети. Действие не отправлено.", "Offline. Action not sent.")
        BotActionResult.Expired -> ui.sessionExpired
    }
    val colors = MaterialTheme.colorScheme
    Text(message, Modifier.testTag("bot-action-status-$post").semantics { liveRegion = LiveRegionMode.Polite },
        color = if (result == null || result == BotActionResult.Success) colors.primary else colors.error,
        style = MaterialTheme.typography.bodySmall)
}
