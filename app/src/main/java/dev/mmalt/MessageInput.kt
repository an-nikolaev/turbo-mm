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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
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
        MessageScale { MessageEditor(draft, target, composer) }
    }
}

@Composable
private fun MessageEditor(draft: MessageDraft, target: MessageTarget, composer: MessageComposer) {
    val colors = MaterialTheme.colorScheme
    val ui = LocalStrings.current
    val hint = if (target.rootId.isNotEmpty()) ui.replyInThread else ui.message
    val scheduled = LocalScheduled.current
    val command = draft.scheduledAt == null && draft.text.isSlashCommand()
    val enabled = !uploadsPending(target) && draft.canSend && (!command || draft.canRunCommand())
    var schedule by remember { mutableStateOf(false) }
    var formatting by remember { mutableStateOf(false) }
    var showEmoji by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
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
                if (command && commands != null && draft.files.isEmpty())
                    CommandSuggestions(commands, target, value, ::change)
                EmojiSuggestions(value, ::change)
                PeopleSuggestions(target.channelId, value, ::change)
            }
            if (error != null) Text(error, Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall, color = colors.error)
            AttachmentStrip(target, draft, composer)
            BasicTextField(
                value = value, onValueChange = ::change,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("message-input")
                    .acceptMedia(target, composer)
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
        val formats: @Composable () -> Unit = { FormattingBar(value, ::change) }
        ComposerTools(formatting && !draft.locked && !draft.loading, formats) { inline ->
            if (!inline) AttachmentButton(target, draft, composer)
            FormatToggle(formatting, !draft.locked && !draft.loading) { formatting = it }
            if (inline) {
                Box(Modifier.weight(1f)) { formats() }
            } else IconButton(onClick = { showEmoji = true }, enabled = !draft.locked,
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
            if (!inline) Spacer(Modifier.weight(1f))
            val canSchedule = scheduled != null && draft.pendingId == null && !command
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
                        onLongClick = if (!canSchedule) null else ({
                            focus.clearFocus(force = true)
                            keyboard?.hide()
                            schedule = true
                        }),
                    ).padding(4.dp)
                    .background(if (enabled || draft.sending) colors.primary else colors.onSurface.copy(alpha = .12f),
                        CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                val tint = if (enabled || draft.sending) colors.onPrimary else colors.onSurface.copy(alpha = .38f)
                if (draft.sending) CircularProgressIndicator(Modifier.size(20.dp), color = tint, strokeWidth = 2.dp)
                else if (draft.scheduledAt != null) Text("?", color = tint, style = MaterialTheme.typography.titleLarge)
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
        val inline = maxHeight < 144.dp
        Column {
            Row(row, verticalAlignment = Alignment.CenterVertically) { actions(inline) }
            if (!inline) formats()
        }
    }
}
