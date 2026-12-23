package dev.mmalt

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun ProfileScreen(directory: Directory, onSignOut: () -> Unit) {
    val ui = LocalStrings.current
    var settings by rememberSaveable { mutableStateOf(false) }
    AppTheme {
        Surface(Modifier.fillMaxSize().testTag("profile-screen"), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
                Text(ui.peopleText("My profile", "Мой профиль"),
                    Modifier.padding(horizontal = 20.dp, vertical = 12.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge)
                HorizontalDivider()
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
                    val people = LocalPeople.current
                    val id = directory.selfId
                    if (people != null && threadIdPattern.matches(id) && people.directory.selfId == id) {
                        key(people, id) { ProfileDetails(people, directory) }
                    } else {
                        ProfileIdentity(directory, null, null)
                    }
                    HorizontalDivider()
                    AccountOption()
                    val update = LocalUpdates.current?.available
                    val label = if (update == null) ui.settingsTitle else
                        ui.settingsTitle + " · " + ui.channelText("обновление $update", "update $update")
                    ProfileOption(label, "settings", onClick = { settings = true })
                }
            }
        }
        if (settings) SettingsPage(onSignOut) { settings = false }
    }
}

@Composable
private fun ProfileDetails(people: PeopleReader, directory: Directory) {
    val id = directory.selfId
    val ui = LocalStrings.current
    val slot = remember { people.slot(id) }
    var person by remember { mutableStateOf(people.cached(id)) }
    var failed by remember { mutableStateOf(false) }
    ProfileIdentity(directory, people, person)
    val profile = person
    if (profile == null) {
        if (failed) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(ui.loadFailed, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { failed = false }, modifier = Modifier.testTag("profile-retry")) { Text(ui.retry) }
            }
        } else {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            LaunchedEffect(Unit) {
                person = people.load(id)
                failed = person == null
            }
        }
    } else if (!profile.bot) {
        // The visible-profile refresher shares the same slot with chat avatars and socket events.
        DisposableEffect(slot) {
            people.observe(id, slot, custom = true)
            onDispose { people.release(slot, custom = true) }
        }
        HorizontalDivider()
        OwnProfileActions(people, id, slot, asRows = true) { person = people.cached(id) ?: person }
    }
}

@Composable
private fun ProfileIdentity(directory: Directory, people: PeopleReader?, profile: Person?) {
    val ui = LocalStrings.current
    val id = directory.selfId
    val name = profile?.name ?: directory.names[id] ?: ui.you
    val username = profile?.username ?: directory.username
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        if (people == null) Initials(name, id, 64.dp) else PresenceAvatar(people, id, name, 64.dp, clickable = false)
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(name, style = MaterialTheme.typography.titleMedium)
                if (username.isNotBlank() && name != "@$username") Text("@$username", color = secondary)
                if (profile != null) {
                    if (profile.nickname.isNotBlank() && profile.nickname != name) Text(profile.nickname)
                    if (profile.position.isNotBlank()) Text(profile.position)
                    if (profile.email.isNotBlank()) Text(profile.email, color = secondary, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
internal fun ProfileOption(
    title: String, tag: String, enabled: Boolean = true, onClick: () -> Unit, details: @Composable () -> Unit = {},
) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(tag)
        .clickable(enabled, role = Role.Button, onClick = onClick)
        .alpha(if (enabled) 1f else .5f).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            CompositionLocalProvider(LocalContentColor provides secondary) {
                ProvideTextStyle(MaterialTheme.typography.bodyMedium) { details() }
            }
        }
        if (tag == "settings") UpdateDot("settings-update-dot", Modifier.padding(end = 8.dp))
        Text("›", Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.headlineSmall, color = secondary)
    }
}
