package dev.mmalt

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.time.Instant

private enum class EditPanel { Availability, Status, Clear, Profile }

private fun EditPanel.title(ui: UiStrings) = when (this) {
    EditPanel.Availability -> ui.peopleText("Availability", "Сетевой статус")
    EditPanel.Status -> ui.peopleText("Custom status", "Свой статус")
    EditPanel.Clear -> ui.peopleText("Clear status", "Сбросить статус")
    EditPanel.Profile -> ui.peopleText("Edit profile", "Изменить профиль")
}

private fun StatusExpiry.title(ui: UiStrings) = when (this) {
    StatusExpiry.Keep -> ui.peopleText("Keep current expiry", "Сохранить срок")
    StatusExpiry.HalfHour -> ui.peopleText("30 minutes", "30 минут")
    StatusExpiry.Hour -> ui.peopleText("1 hour", "1 час")
    StatusExpiry.FourHours -> ui.peopleText("4 hours", "4 часа")
    StatusExpiry.Today -> ui.peopleText("End of today", "До конца дня")
    StatusExpiry.ThisWeek -> ui.peopleText("End of this week", "До конца недели")
    StatusExpiry.Never -> ui.peopleText("Don't clear", "Бессрочно")
}

@Composable
internal fun OwnProfileActions(
    people: PeopleReader, id: String, slot: PresenceSlot, asRows: Boolean = false, updated: () -> Unit,
) {
    val ui = LocalStrings.current
    var panel by remember(id) { mutableStateOf<EditPanel?>(null) }
    val saving = people.savingProfile
    for (item in listOf(EditPanel.Availability, EditPanel.Status, EditPanel.Profile)) {
        val tag = "edit-${item.name.lowercase()}"
        if (asRows) {
            ProfileOption(item.title(ui), tag, enabled = !saving, onClick = { panel = item }) {
                when (item) {
                    EditPanel.Availability -> slot.presence?.let { Text(it.title(ui)) }
                    EditPanel.Status -> ProfileStatus(slot.custom)
                    else -> Unit
                }
            }
        } else {
            OutlinedButton(onClick = { panel = item }, enabled = !saving,
                modifier = Modifier.fillMaxWidth().testTag(tag)) {
                Text(item.title(ui))
            }
        }
    }
    val active = panel ?: return
    HoldNoticeWhileEditing()
    var result by remember(active) { mutableStateOf<ProfileWrite?>(null) }
    var selected by remember { mutableStateOf(slot.presence) }
    val status = remember { slot.custom?.takeIf { it.active(Instant.now()) } }
    var emoji by remember { mutableStateOf(status?.emoji ?: "speech_balloon") }
    var text by remember { mutableStateOf(status?.text.orEmpty()) }
    var expiry by remember { mutableStateOf(when {
        status == null -> StatusExpiry.Today
        status.until != null -> StatusExpiry.Keep
        else -> StatusExpiry.Never
    }) }
    var fields by remember { mutableStateOf<ProfileChange.Fields?>(null) }
    var unavailable by remember { mutableStateOf(false) }
    if (active == EditPanel.Profile) LaunchedEffect(id) {
        val settings = people.settings(id)
        if (settings == null) unavailable = true
        else fields = ProfileChange.Fields(settings, settings.person.nickname, settings.person.position)
    }

    fun change(): ProfileChange? = when (active) {
        EditPanel.Availability -> selected?.takeUnless { it == Presence.OutOfOffice || it == slot.presence }
            ?.let { ProfileChange.Availability(it) }
        EditPanel.Profile -> fields?.takeIf { it.valid() }?.let {
            it.copy(nickname = it.nickname.trim(), position = it.position.trim()).takeIf { trimmed -> trimmed.valid() }
        }
        EditPanel.Clear -> ProfileChange.Custom(null)
        EditPanel.Status -> {
            val value = UserStatus(emoji, text.trim(), expiry.until(status?.until))
            ProfileChange.Custom(value, expiry).takeIf {
                it.valid() && value != status && text.length <= 100 &&
                    (status != null || emoji != "speech_balloon" || value.text.isNotEmpty())
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!saving) panel = null },
        title = { Text(active.title(ui)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (active) {
                    EditPanel.Availability -> for (value in Presence.entries.filterNot { it == Presence.OutOfOffice }) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("presence-${value.wire}")
                            .selectable(selected == value, !saving, Role.RadioButton) { selected = value },
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected == value, onClick = null, enabled = !saving)
                            Text(value.title(ui), Modifier.padding(start = 10.dp))
                        }
                    }
                    EditPanel.Status -> {
                        var picking by remember { mutableStateOf(false) }
                        var menu by remember { mutableStateOf(false) }
                        if (picking) EmojiSelection(ui.emoji, { picking = false }) { emoji = it.name; picking = false }
                        TextButton(enabled = !saving, onClick = { picking = true }, modifier = Modifier.testTag("status-emoji")) {
                            StatusEmoji(emoji, 26.dp)
                            Text(ui.emoji, Modifier.padding(start = 10.dp))
                        }
                        OutlinedTextField(text, { text = it }, enabled = !saving, singleLine = true,
                            label = { Text(active.title(ui)) }, modifier = Modifier.fillMaxWidth().testTag("status-text"),
                            isError = text.length > 100, supportingText = { Text("${text.length}/100") })
                        Text(ui.peopleText("Clear after", "Срок действия"), style = MaterialTheme.typography.labelLarge)
                        Box {
                            OutlinedButton(enabled = !saving, onClick = { menu = true }, modifier = Modifier.testTag("status-expiry")) {
                                Text(expiry.title(ui))
                            }
                            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                                for (option in StatusExpiry.entries) {
                                    if (option == StatusExpiry.Keep && status?.until == null) continue
                                    DropdownMenuItem(text = { Text(option.title(ui)) },
                                        onClick = { expiry = option; menu = false },
                                        modifier = Modifier.testTag("expiry-${option.name.lowercase()}"))
                                }
                            }
                        }
                        if (status != null) TextButton(enabled = !saving, modifier = Modifier.testTag("status-clear"),
                            onClick = { panel = EditPanel.Clear }) { Text(EditPanel.Clear.title(ui)) }
                    }
                    EditPanel.Clear -> {
                        Text(ui.peopleText("Clear your custom status on all devices?", "Сбросить ваш статус на всех устройствах?"))
                        ProfileStatus(status)
                    }
                    EditPanel.Profile -> {
                        val draft = fields
                        if (unavailable) Text(ui.loadFailed)
                        else if (draft == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else {
                            OutlinedTextField(draft.nickname, { fields = draft.copy(nickname = it) },
                                modifier = Modifier.fillMaxWidth().testTag("profile-nickname"),
                                enabled = !saving && draft.before.canChangeNickname, singleLine = true,
                                label = { Text(ui.peopleText("Nickname", "Псевдоним")) }, isError = draft.nickname.length > 64,
                                supportingText = { Text("${draft.nickname.length}/64") })
                            OutlinedTextField(draft.position, { fields = draft.copy(position = it) },
                                modifier = Modifier.fillMaxWidth().testTag("profile-position"),
                                enabled = !saving && draft.before.canChangePosition, singleLine = true,
                                label = { Text(ui.peopleText("Position", "Должность")) }, isError = draft.position.length > 128,
                                supportingText = { Text("${draft.position.length}/128") })
                            if (!draft.before.canChangeNickname || !draft.before.canChangePosition)
                                Text(ui.peopleText("Your organization manages the locked fields.",
                                    "Недоступные поля управляются вашей организацией."))
                        }
                    }
                }
                if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                val error = when (result) {
                    ProfileWrite.Denied -> ui.peopleText("Permission denied", "Нет прав на изменение")
                    ProfileWrite.Conflict -> ui.peopleText("Profile changed. Reopen the editor.",
                        "Профиль изменился. Откройте редактор заново.")
                    ProfileWrite.Failed -> ui.peopleText("Change not confirmed. Reopen your profile.",
                        "Изменение не подтверждено. Откройте профиль заново.")
                    else -> null
                }
                if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !saving && change() != null, modifier = Modifier.testTag("profile-confirm"), onClick = {
                val edit = change() ?: return@TextButton
                if (edit is ProfileChange.Custom && slot.custom?.takeIf { it.active(Instant.now()) } != status) {
                    result = ProfileWrite.Conflict
                    return@TextButton
                }
                result = null
                people.saveProfile(id, edit) {
                    result = it
                    if (it == ProfileWrite.Saved) { updated(); panel = null }
                }
            }) { Text(if (active == EditPanel.Clear) active.title(ui) else ui.save) }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = { panel = if (active == EditPanel.Clear) EditPanel.Status else null }) {
                Text(ui.cancel)
            }
        },
    )
}
