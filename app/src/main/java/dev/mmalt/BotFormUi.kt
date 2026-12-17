package dev.mmalt

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun BotFormDialog(
    form: BotForm, actionName: String, busy: Boolean, feedback: BotFormResult?,
    send: (Map<String, String>) -> Unit, dismiss: () -> Unit,
) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val supported = form.supported
    val editable = supported && when (feedback?.result) {
        null, BotActionResult.Offline, BotActionResult.Rejected -> true
        else -> false
    }
    // Keep answers only while this prompt is on screen. Do not save to the activity state or drafts.
    var answers by remember(form) { mutableStateOf(form.fields.associate { field ->
        field.name to if (field.type == "bool") field.initial.toBoolean().toString() else field.initial
    }) }
    var errors by remember(form, feedback, busy) { mutableStateOf(feedback?.errors.orEmpty()) }
    var sent by remember(form, feedback, busy) { mutableStateOf(false) }
    val enabled = editable && !busy && !sent
    Dialog(onDismissRequest = { if (!busy) dismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val focus = LocalFocusManager.current
        val scroll = rememberScrollState()
        LaunchedEffect(form, feedback) { if (feedback != null) scroll.scrollTo(0) }
        Surface(Modifier.safeDrawingPadding().imePadding().padding(12.dp).widthIn(max = 560.dp)
            .fillMaxWidth().testTag("bot-form"), shape = MaterialTheme.shapes.extraLarge, tonalElevation = 3.dp) {
            Column {
                Column(Modifier.weight(1f, fill = false).verticalScroll(scroll).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(form.title, style = type.titleLarge)
                    Text(ui.channelText("Действие «$actionName»", "Action “$actionName”"),
                        style = type.labelLarge, color = colors.primary)
                    if (!supported) {
                        Text(ui.channelText("Эта форма пока не поддерживается. Откройте сообщение в веб-клиенте.",
                            "This form is not supported yet. Open the message in the web app."))
                    } else {
                        Text(ui.channelText("Ответы получит интеграция. Не вводите пароли или коды входа.",
                            "Your answers go to the integration. Never enter passwords or sign-in codes."),
                            color = colors.error, style = type.bodyMedium)
                        if (feedback != null) FormFeedback(feedback)
                        if (form.introduction.isNotBlank()) Text(form.introduction, style = type.bodyMedium)
                        form.fields.forEachIndexed { index, field ->
                            FormInput(field, index, answers.getValue(field.name), enabled, errors[field.name]) {
                                answers = answers + (field.name to it)
                                if (field.name in errors) errors = errors - field.name
                            }
                        }
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth()) else HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(dismiss, enabled = !busy, modifier = Modifier.testTag("bot-form-close")) {
                        Text(if (editable) ui.cancel else ui.close)
                    }
                    if (editable) {
                        val valid = form.fields.all { it.validInput(answers.getValue(it.name)) }
                        Button(onClick = {
                            if (!sent && enabled && valid) {
                                sent = true
                                focus.clearFocus()
                                send(answers)
                            }
                        }, enabled = enabled && valid, modifier = Modifier.weight(1f, fill = false).testTag("bot-form-send")) {
                            val label = form.submitLabel.takeUnless { it.isBlank() || it.equals(ui.send, ignoreCase = true) }
                            Text(if (busy) ui.sending else if (label == null) ui.send else "${ui.send} · $label",
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FormFeedback(feedback: BotFormResult) {
    val ui = LocalStrings.current
    val status = when (feedback.result) {
        BotActionResult.Unconfirmed -> ui.channelText("Нет подтверждения. Проверьте результат во внешнем сервисе.",
            "No confirmation. Check the result in the external service.")
        BotActionResult.Offline -> ui.channelText("Нет сети. Форма не отправлена.", "Offline. Form not sent.")
        BotActionResult.Rejected -> ui.channelText("Сервер отклонил форму. Проверьте поля.",
            "Server rejected the form. Check your answers.")
        BotActionResult.Changed -> ui.channelText("Форма изменилась. Откройте её заново.", "The form changed. Reopen it.")
        BotActionResult.Expired -> ui.sessionExpired
        BotActionResult.Success -> ui.channelText("Сервер принял форму", "Server accepted the form")
    }
    Text(listOf(status, feedback.error).filter(String::isNotBlank).joinToString("\n"),
        Modifier.testTag("bot-form-feedback").semantics { liveRegion = LiveRegionMode.Polite },
        color = if (feedback.result == BotActionResult.Success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun FormInput(
    field: BotFormField, index: Int, value: String, enabled: Boolean, serverError: String?, change: (String) -> Unit,
) {
    val ui = LocalStrings.current
    val label = if (field.optional) field.label + ui.channelText(" (необязательно)", " (optional)") else field.label
    val problem = when {
        serverError != null -> serverError
        field.validInput(value) -> null
        value.isBlank() -> ui.channelText("Обязательное поле", "Required")
        else -> ui.channelText("Длина от ${field.min} до ${field.max} символов", "Use ${field.min}–${field.max} characters")
    }
    val input = Modifier.fillMaxWidth().testTag("bot-form-field-$index")
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when (field.type) {
            "text", "textarea" -> OutlinedTextField(value, change, input, enabled = enabled,
                label = { Text(label) }, placeholder = { Text(field.hint) }, isError = problem != null && value.isNotEmpty(),
                singleLine = field.type == "text", minLines = if (field.type == "text") 1 else 3,
                maxLines = if (field.type == "text") 1 else 6)
            "bool" -> Row(input.heightIn(min = 48.dp).toggleable(value.toBoolean(), enabled = enabled,
                role = Role.Checkbox, onValueChange = { change(it.toString()) }),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Checkbox(value.toBoolean(), onCheckedChange = null, enabled = enabled)
                Text(label)
            }
            "select" -> {
                val focus = LocalFocusManager.current
                var open by remember(field, enabled) { mutableStateOf(false) }
                val selection = field.options.firstOrNull { it.value == value }?.text
                val hint = field.hint.ifBlank { ui.channelText("Выбрать", "Choose") }
                OutlinedButton(onClick = { focus.clearFocus(); open = true }, modifier = input, enabled = enabled,
                    shape = MaterialTheme.shapes.small) {
                    Text("$label · ${selection ?: hint}", Modifier.weight(1f))
                    Text(" ▾")
                }
                if (open) {
                    val choices = if (field.optional) listOf(BotOption(ui.channelText("Не выбрано", "None"), "")) +
                        field.options else field.options
                    SelectOption(field.label, choices, value, dismiss = { open = false }) {
                        open = false
                        change(it.value)
                    }
                }
            }
        }
        if (field.help.isNotBlank()) Text(field.help, style = MaterialTheme.typography.bodySmall)
        if (problem != null) Text(problem, style = MaterialTheme.typography.bodySmall,
            color = if (serverError != null || value.isNotEmpty()) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
