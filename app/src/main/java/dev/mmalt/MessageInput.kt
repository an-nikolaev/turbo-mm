package dev.mmalt

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalComposer = staticCompositionLocalOf<MessageComposer?> { null }
internal val LocalPrioritySupport = staticCompositionLocalOf<(suspend () -> Boolean)?> { null }
internal val messageKeyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)

@Composable
internal fun MessageInput(channelId: String, rootId: String = "") {
    val composer = LocalComposer.current ?: return
    val target = MessageTarget(channelId, rootId)
    key(composer, target) {
        val flow = remember { composer.open(target) }
        val draft by flow.collectAsStateWithLifecycle()
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) composer.flush(target)
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                composer.flush(target)
            }
        }
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
            MessageScale { MessageEditor(draft, target, composer) }
        }
    }
}

@Composable
private fun MessageEditor(draft: MessageDraft, target: MessageTarget, composer: MessageComposer) {
    val colors = MaterialTheme.colorScheme
    val ui = LocalStrings.current
    val hint = if (target.rootId.isNotEmpty()) ui.replyInThread else ui.message
    val scheduled = LocalScheduled.current
    val command = draft.scheduledAt == null && draft.text.isSlashCommand()
    val reader = LocalAttachments.current
    val uploading = reader?.pending?.collectAsStateWithLifecycle()?.value.orEmpty()
        .count { it.target == target && it.editId == null }
    // Keep the selection above both toolbar layouts, including across rotation with Aa open.
    val remaining = MAX_ATTACHMENTS - draft.files.size - uploading
    val allowPhotos = reader != null && !draft.locked && !draft.loading
    val preview = rememberPhotoPreview(allowPhotos, remaining) { reader?.add(target, it, composer) == true }
    val enabled = uploading == 0 && draft.canSend && (!command || draft.canRunCommand())
    var schedule by remember { mutableStateOf(false) }
    var formatting by remember { mutableStateOf(false) }
    var showEmoji by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val requestFocus = remember { FocusRequester() }
    val prioritySupport = LocalPrioritySupport.current
    val priorityEnabled by produceState(false, prioritySupport, target.rootId) {
        if (target.rootId.isEmpty() && prioritySupport != null) {
            kotlinx.coroutines.delay(350)
            value = prioritySupport()
        }
    }
    fun send(confirmed: Boolean) {
        focus.clearFocus(force = true)
        keyboard?.hide()
        if (enabled) composer.send(target, confirmed)
    }
    // Keep IME composition and selection local. Only the plain text goes into Room.
    var field by remember { mutableStateOf(TextFieldValue()) }
    var focused by remember { mutableStateOf(false) }
    val value = if (field.text == draft.text) field else TextFieldValue(draft.text, TextRange(draft.text.length))
    val people = LocalPeople.current
    fun change(newValue: TextFieldValue) {
        if (focused && !draft.locked && value.text != newValue.text && newValue.text.isNotBlank()) {
            people?.typing(target)
        }
        field = newValue
        composer.edit(target, newValue.text)
    }
    fun insert(newValue: TextFieldValue) {
        change(newValue)
        requestFocus.requestFocus()
        keyboard?.show()
    }
    val canSchedule = scheduled != null && draft.pendingId == null && !command && draft.priority == null
    fun planSend() {
        focus.clearFocus(force = true)
        keyboard?.hide()
        schedule = true
    }
    val error = if (command) draft.commandError(ui) else when (draft.issue) {
        SendIssue.Unconfirmed -> ui.unconfirmed
        SendIssue.NoAccess -> ui.cannotSend
        SendIssue.Rejected -> ui.rejected
        SendIssue.TooLong -> ui.tooLong
        SendIssue.ScheduleUnknown -> ui.scheduleUnknown
        SendIssue.ScheduleRejected -> ui.scheduleRejected
        null -> if (draft.storageError) ui.draftFailed else null
    }
    Column(Modifier.fillMaxWidth().imePadding()) {
        HorizontalDivider(color = colors.onSurface.copy(alpha = .10f))
        // Keep the actions reachable even with attachments and a tall keyboard in landscape.
        Column(Modifier.fillMaxWidth().weight(1f, fill = false)
            .verticalScroll(rememberScrollState(), reverseScrolling = true).padding(horizontal = 8.dp)) {
            TypingIndicator(target)
            composer.outbox?.let { OutgoingStatus(target, it) }
            val commands = composer.commands
            if (commands != null) CommandReply(commands, target)
            if (focused && !draft.locked && !showEmoji && !retry) {
                if (command && commands != null && draft.files.isEmpty() && draft.priority == null)
                    CommandSuggestions(commands, target, value, ::change)
                EmojiSuggestions(value, ::change)
                PeopleSuggestions(target.channelId, value, ::change)
            }
            draft.priority?.let { priority ->
                Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    PriorityLabel(priority)
                    Text(ui.channelText("Без команд, планирования и синхронизации черновика",
                        "No commands, scheduled send or draft sync"), Modifier.weight(1f).padding(start = 6.dp),
                        style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    IconButton({ composer.setPriority(target, null) }, enabled = !draft.locked && draft.pendingId == null,
                        modifier = Modifier.testTag("clear-priority").semantics {
                            contentDescription = ui.channelText("Сбросить приоритет", "Clear priority")
                        }) { ComposerGlyph("×", style = MaterialTheme.typography.titleLarge) }
                }
            }
            if (error != null && !(command && draft.priority != null)) Text(error, Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall, color = colors.error)
            AttachmentStrip(target, draft, composer)
            PhotoInput(allowPhotos, remaining, preview) { paste ->
                BasicTextField(
                    value = value, onValueChange = ::change,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("message-input")
                        .focusRequester(requestFocus)
                        .then(paste)
                        .onFocusChanged { focused = it.isFocused }
                        .semantics { contentDescription = hint }.padding(horizontal = 8.dp, vertical = 12.dp),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = messageKeyboardOptions,
                    maxLines = 5, enabled = !draft.loading, readOnly = draft.locked,
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (value.text.isEmpty()) Text(hint, color = colors.onSurfaceVariant,
                                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            inner()
                        }
                    },
                )
            }
        }
        val formats: @Composable () -> Unit = { FormattingBar(value, ::change) }
        ComposerTools(formatting && !draft.locked && !draft.loading, formats) { inline ->
            if (inline) {
                FormatToggle(formatting, !draft.locked) { formatting = it }
                Box(Modifier.weight(1f)) { formats() }
            } else BoxWithConstraints(Modifier.weight(1f)) {
                val width = (maxWidth / 7f).coerceIn(40.dp, 48.dp)
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides width) {
                    ComposerStrip("message-tools") {
                        AttachmentButton(target, draft, composer, preview)
                        FormatToggle(formatting, !draft.locked) { formatting = it }
                        if (people != null) IconButton({ insert(value.insertMention()) }, enabled = !draft.locked,
                            modifier = Modifier.testTag("message-mention").semantics {
                                contentDescription = ui.channelText("Упомянуть", "Mention someone")
                            }) { ComposerGlyph("@", style = MaterialTheme.typography.titleLarge) }
                        if (composer.commands != null) IconButton(
                            { insert(TextFieldValue("/", TextRange(1))) },
                            enabled = !draft.locked && draft.files.isEmpty() && draft.priority == null && value.text.isBlank(),
                            modifier = Modifier.testTag("message-command").semantics {
                                contentDescription = ui.channelText("Команды", "Slash commands")
                            }) {
                            val tint = LocalContentColor.current
                            Canvas(Modifier.size(22.dp)) {
                                drawRoundRect(tint, Offset(2.dp.toPx(), 2.dp.toPx()), Size(18.dp.toPx(), 18.dp.toPx()),
                                    androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()), style = Stroke(2.dp.toPx()))
                                drawLine(tint, Offset(8.dp.toPx(), 17.dp.toPx()), Offset(14.dp.toPx(), 5.dp.toPx()), 2.5.dp.toPx())
                            }
                        }
                        IconButton(onClick = { showEmoji = true }, enabled = !draft.locked,
                            modifier = Modifier.testTag("message-emoji").semantics { contentDescription = ui.addEmoji }) {
                            val tint = LocalContentColor.current
                            Canvas(Modifier.size(24.dp)) {
                                val line = Stroke(1.8.dp.toPx())
                                drawCircle(tint, 10.dp.toPx(), style = line)
                                for (x in listOf(8.5f, 15.5f)) drawCircle(tint, 1.3.dp.toPx(), Offset(x.dp.toPx(), 9.dp.toPx()))
                                drawArc(tint, 20f, 140f, false, Offset(7.dp.toPx(), 7.dp.toPx()),
                                    Size(10.dp.toPx(), 10.dp.toPx()), style = line)
                            }
                        }
                        if (scheduled != null) ScheduleButton(enabled && canSchedule, ::planSend)
                        if (priorityEnabled || draft.priority != null) PriorityButton(draft.priority,
                            !draft.locked && draft.pendingId == null && (!command || draft.priority != null),
                            priorityEnabled && !command) { composer.setPriority(target, it) }
                    }
                }
            }
            Box(
                Modifier.size(48.dp).clip(CircleShape)
                    .testTag("send-message").semantics {
                        contentDescription = when {
                            draft.sending -> ui.sending
                            draft.scheduledAt != null -> ui.checkSchedule
                            command -> ui.channelText("Выполнить команду", "Run command")
                            else -> ui.send
                        }
                    }.combinedClickable(
                        enabled = enabled, role = Role.Button,
                        onClick = { if (draft.pendingId != null) retry = true else send(false) },
                        onLongClickLabel = if (canSchedule) ui.scheduleTitle else null,
                        onLongClick = if (canSchedule) ::planSend else null,
                    ).padding(4.dp)
                    .background(if (enabled || draft.sending) colors.primary else colors.onSurface.copy(alpha = .12f),
                        CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                val tint = if (enabled || draft.sending) colors.onPrimary else colors.onSurface.copy(alpha = .38f)
                if (draft.sending) CircularProgressIndicator(Modifier.size(20.dp), color = tint, strokeWidth = 2.dp)
                else if (draft.scheduledAt != null) ComposerGlyph("?", color = tint, style = MaterialTheme.typography.titleLarge)
                else Canvas(Modifier.size(22.dp)) {
                    drawPath(Path().apply {
                        moveTo(2.dp.toPx(), 2.dp.toPx())
                        lineTo(21.dp.toPx(), 11.dp.toPx())
                        lineTo(2.dp.toPx(), 20.dp.toPx())
                        lineTo(2.dp.toPx(), 12.dp.toPx())
                        lineTo(14.dp.toPx(), 11.dp.toPx())
                        lineTo(2.dp.toPx(), 10.dp.toPx())
                        close()
                    }, tint)
                }
            }
        }
    }
    if (showEmoji) EmojiPicker(onDismiss = { showEmoji = false }, onPick = { emoji ->
        val prefix = emojiPrefix(value) ?: EmojiPrefix("", value.selection.min, value.selection.max)
        change(prefix.replace(value.text, emoji))
        showEmoji = false
    })
    if (schedule && scheduled != null) ScheduleDialog(onDismiss = { schedule = false }) { at ->
        schedule = false
        if (enabled) composer.schedule(target, scheduled, at)
    }
    if (retry && draft.scheduledAt != null) ScheduleCheckDialog(
        onDismiss = { retry = false },
        onKeep = { retry = false; composer.keepUnconfirmedDraft(target) },
        onCheck = {
            retry = false
            if (enabled && scheduled != null) composer.schedule(target, scheduled, draft.scheduledAt)
        },
    ) else if (retry) AlertDialog(
        onDismissRequest = { retry = false },
        title = { Text(if (command) ui.channelText("Повторить команду?", "Run command again?") else ui.sendAgain) },
        text = { Text(if (command) ui.channelText("Команда могла уже выполниться. Повторить действие?",
            "The command may already have run. Repeat the action?") else ui.duplicateWarning) },
        confirmButton = { TextButton(onClick = { retry = false; send(true) }) { Text(ui.retry) } },
        dismissButton = { TextButton(onClick = { retry = false }) { Text(ui.cancel) } },
    )
}

@Composable
private fun ComposerTools(
    formatting: Boolean,
    formats: @Composable () -> Unit,
    actions: @Composable RowScope.(Boolean) -> Unit,
) {
    val row = Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("message-actions")
    if (!formatting) {
        Row(row, verticalAlignment = Alignment.CenterVertically) { actions(false) }
        return
    }
    // A second toolbar must leave enough room for at least one line of editable text.
    BoxWithConstraints {
        val lineHeight = MaterialTheme.typography.bodyLarge.lineHeight
        val line = with(LocalDensity.current) { lineHeight.toDp() }
        val inline = maxHeight < 48.dp * 2 + maxOf(48.dp, 24.dp + line)
        Column {
            Row(row, verticalAlignment = Alignment.CenterVertically) { actions(inline) }
            if (!inline) formats()
        }
    }
}
