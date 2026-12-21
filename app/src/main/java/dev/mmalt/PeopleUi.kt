package dev.mmalt

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

internal val LocalPeople = staticCompositionLocalOf<PeopleReader?> { null }

internal fun UiStrings.peopleText(en: String, ru: String) = if (locale.language == "ru") ru else en
internal val UiStrings.newChat get() = peopleText("New conversation", "Новый чат")

internal fun Presence.title(ui: UiStrings) = when (this) {
    Presence.Online -> ui.peopleText("Online", "В сети")
    Presence.Away -> ui.peopleText("Away", "Отошёл")
    Presence.DoNotDisturb -> ui.peopleText("Do not disturb", "Не беспокоить")
    Presence.OutOfOffice -> ui.peopleText("Out of office", "Вне офиса")
    Presence.Offline -> ui.peopleText("Offline", "Не в сети")
}

private val Presence.tint get() = when (this) {
    Presence.Online -> Color(0xFF32AD79)
    Presence.Away -> Color(0xFFECAA40)
    Presence.DoNotDisturb -> Color(0xFFDE4B55)
    Presence.OutOfOffice -> Color(0xFF8669C6)
    Presence.Offline -> Color(0xFF8F96A3)
}

@Composable
internal fun PeopleMenuItem(showProfile: Boolean = true, close: () -> Unit) {
    val people = LocalPeople.current ?: return
    val self = people.directory.selfId
    val ui = LocalStrings.current
    if (showProfile && threadIdPattern.matches(self)) DropdownMenuItem(
        text = { Text(ui.peopleText("My profile", "Мой профиль")) }, modifier = Modifier.testTag("my-profile"),
        onClick = { close(); people.profile(self, ui.you) },
    )
    DropdownMenuItem(
        text = { Text(LocalStrings.current.newChat) }, modifier = Modifier.testTag("new-chat"),
        onClick = { close(); people.dialog = PeopleDialog.Search() },
    )
}

@Composable
internal fun PeopleHost(directory: Directory, workspace: String?, onOpen: suspend (String) -> Boolean) {
    val people = LocalPeople.current ?: return
    SideEffect { people.update(directory, workspace) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(people, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { people.refreshProfiles() }
            people.refreshWhileVisible()
        }
    }
    val dialog = people.dialog ?: return
    key(dialog) {
        AppTheme(active = false) {
            if (dialog is PeopleDialog.Mention) MentionLookup(people, dialog)
            else PeopleDialogContent(people, dialog, onOpen)
        }
    }
}

@Composable
private fun MentionLookup(people: PeopleReader, target: PeopleDialog.Mention) {
    val ui = LocalStrings.current
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(people, target, failed) {
        if (!failed) failed = !people.resolveMention(target)
    }
    AlertDialog(
        onDismissRequest = { people.dialog = null },
        title = { Text("@${target.username}") },
        text = {
            if (failed) Text(ui.peopleText("Profile unavailable", "Профиль недоступен"))
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        },
        confirmButton = {
            if (failed) TextButton(onClick = { failed = false }) { Text(ui.retry) }
        },
        dismissButton = { TextButton(onClick = { people.dialog = null }) { Text(ui.close) } },
    )
}

@Composable
internal fun PresenceAvatar(
    people: PeopleReader, userId: String, name: String, size: Dp,
    clickable: Boolean = true, expandPhoto: Boolean = false,
) {
    val slot = remember(people, userId) { people.slot(userId) }
    // The chat remains composed behind a thread, including the participant faces.
    if (LocalPreviewsVisible.current) DisposableEffect(people, slot) {
        people.observe(userId, slot)
        onDispose { people.release(slot) }
    }
    val ui = LocalStrings.current
    val action = if (!clickable) Modifier else Modifier.testTag("profile-$userId").clickable(
        role = Role.Button, onClickLabel = ui.peopleText("View profile", "Показать профиль"),
    ) { people.profile(userId, name) }
    Box(Modifier.size(size).then(action)) {
        AvatarPhoto(userId, name, size, expandPhoto = expandPhoto)
        slot.presence?.let { status ->
            val label = status.title(ui)
            Box(Modifier.align(Alignment.BottomEnd).size(if (size < 32.dp) 10.dp else 14.dp)
                .background(MaterialTheme.colorScheme.background, CircleShape).padding(1.5.dp)
                .background(status.tint, CircleShape).semantics { contentDescription = label })
        }
    }
}

@Composable
internal fun TypingIndicator(target: MessageTarget) {
    val people = LocalPeople.current ?: return
    DisposableEffect(people, target) {
        people.watch(target)
        onDispose { people.watch(null) }
    }
    val ids = people.typists
    if (ids.isEmpty()) return
    val ui = LocalStrings.current
    val label = when (ids.size) {
        1 -> {
            val user = people.name(ids.first()) ?: ui.peopleText("Someone", "Кто-то")
            ui.peopleText("$user is typing…", "$user печатает…")
        }
        2 -> {
            val a = people.name(ids[0])
            val b = people.name(ids[1])
            if (a != null && b != null) ui.peopleText("$a and $b are typing…", "$a и $b печатают…")
            else ui.peopleText("Several people are typing…", "Несколько человек печатают…")
        }
        else -> ui.peopleText("Several people are typing…", "Несколько человек печатают…")
    }
    Text(label, Modifier.testTag("typing").semantics { liveRegion = LiveRegionMode.Polite }.padding(start = 8.dp, bottom = 4.dp),
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun DirectTypingHint(peer: String) {
    val people = LocalPeople.current ?: return
    if (!people.slot(peer).typingInDirect) return
    val ui = LocalStrings.current
    Text(ui.peopleText("typing…", "печатает…"), Modifier.padding(start = 6.dp).testTag("dm-typing-$peer"),
        color = MaterialTheme.colorScheme.primary, maxLines = 1, style = MaterialTheme.typography.labelMedium)
}
