package dev.mmalt

import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal val UiStrings.settingsTitle get() = channelText("Настройки", "Settings")

private enum class Setting { Theme, Language, Shortcuts, Messages, Media, Schedule, WhatsNew, Diagnostics, SignOut }

@Composable
internal fun SettingsPage(onSignOut: () -> Unit, dismiss: () -> Unit) {
    val ui = LocalStrings.current
    val prefs = checkNotNull(LocalThemePreferences.current)
    val manager = LocalChannelManager.current
    val feedback = stringResource(R.string.feedback_url)
    val open = rememberExternalLink()
    var selected by rememberSaveable { mutableStateOf<Setting?>(null) }
    val close = { selected = null }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        MaterialTheme(colorScheme = prefs.appearance.colors(channelList = false, systemDark = isSystemInDarkTheme())) {
            val colors = MaterialTheme.colorScheme
            Surface(Modifier.fillMaxSize().testTag("settings-page"), color = colors.background) {
                Column(Modifier.safeDrawingPadding()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Tool(Glyph.Back, ui.back, "settings-back", dismiss)
                        Text(ui.settingsTitle, style = MaterialTheme.typography.titleLarge)
                    }
                    HorizontalDivider()
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        GroupTitle(ui.channelText("Интерфейс", "Appearance"))
                        Option(ui.theme, "theme", prefs.appearance.mode.title(ui)) { selected = Setting.Theme }
                        val language = when (prefs.language) {
                            AppLanguage.System -> ui.systemLanguage
                            AppLanguage.Russian -> "Русский"
                            AppLanguage.English -> "English"
                        }
                        Option(ui.language, "language", language) { selected = Setting.Language }
                        Option(ui.shortcutsTitle, "home-shortcuts") { selected = Setting.Shortcuts }
                        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("animate-emoji")
                            .toggleable(prefs.animatedEmoji, role = Role.Switch, onValueChange = prefs::animateEmoji)
                            .padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(ui.channelText("Анимация эмодзи", "Animate emoji"), Modifier.weight(1f))
                            Switch(prefs.animatedEmoji, onCheckedChange = null)
                        }
                        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("navigation-animations")
                            .toggleable(prefs.appearance.navigationAnimations, role = Role.Switch) {
                                prefs.update(prefs.appearance.copy(navigationAnimations = it))
                            }
                            .padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(ui.channelText("Анимации переходов", "Navigation animations"), Modifier.weight(1f))
                            Switch(prefs.appearance.navigationAnimations, onCheckedChange = null)
                        }
                        GroupTitle(ui.chats)
                        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("show-unread-counts")
                            .toggleable(prefs.showUnreadCounts, role = Role.Switch, onValueChange = prefs::setUnreadCounts)
                            .padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(ui.channelText("Счётчики непрочитанных", "Show unread counts"))
                                Text(ui.channelText("Упоминания видны всегда", "Mention badges stay visible"),
                                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            }
                            Switch(prefs.showUnreadCounts, onCheckedChange = null)
                        }
                        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("show-folder-counts")
                            .toggleable(prefs.showFolderCounts, role = Role.Switch, onValueChange = prefs::setFolderCounts)
                            .padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(ui.channelText("Количество чатов в папках", "Show chat counts in folders"),
                                Modifier.weight(1f).padding(end = 12.dp))
                            Switch(prefs.showFolderCounts, onCheckedChange = null)
                        }
                        Option(ui.channelText("Сообщения и жесты", "Messages & gestures"), "chat-layout") {
                            selected = Setting.Messages
                        }
                        if (LocalMedia.current != null) {
                            Option(ui.mediaSettingsTitle, "media-settings") { selected = Setting.Media }
                        }
                        Option(ui.channelText("Время отложенной отправки", "Scheduled send presets"), "schedule-settings") {
                            selected = Setting.Schedule
                        }
                        if (manager?.team != null) Option(ui.foldersTitle, "manage-folders") {
                            dismiss()
                            manager.folders()
                        }
                        GroupTitle(ui.channelText("Уведомления", "Notifications"))
                        BackgroundSettings()
                        HorizontalDivider(Modifier.padding(vertical = 12.dp))
                        Option(ui.whatsNewTitle, "whats-new", BuildConfig.VERSION_NAME) { selected = Setting.WhatsNew }
                        ReleaseUpdates()
                        LocalUpdates.current?.let { AutomaticUpdateOption(it) }
                        Option(ui.diagnosticsTitle, "diagnostics") { selected = Setting.Diagnostics }
                        Option(ui.feedback, "feedback") { open(feedback) }
                        Option(ui.signOutDevice, "sign-out", destructive = true) { selected = Setting.SignOut }
                    }
                }
            }
            when (selected) {
                Setting.Theme -> ThemeDialog(close)
                Setting.Shortcuts -> ShortcutSettings(prefs, close)
                Setting.Messages -> MessageLayoutDialog(prefs, close)
                Setting.Language -> LanguageDialog(close)
                Setting.Media -> MediaSettingsDialog(close)
                Setting.Schedule -> ScheduleSettings(close)
                Setting.WhatsNew -> WhatsNewDialog(close)
                Setting.Diagnostics -> DiagnosticDialog(close)
                Setting.SignOut -> AlertDialog(
                    onDismissRequest = close, title = { Text(ui.confirmSignOut) }, text = { Text(ui.signOutExplanation) },
                    confirmButton = {
                        TextButton(onClick = { dismiss(); onSignOut() }, modifier = Modifier.testTag("confirm-sign-out")) {
                            Text(ui.signOut, color = colors.error)
                        }
                    },
                    dismissButton = { TextButton(onClick = close) { Text(ui.cancel) } },
                )
                null -> Unit
            }
        }
    }
}

@Composable
private fun GroupTitle(label: String) {
    Text(label, Modifier.padding(start = 20.dp, top = 20.dp, bottom = 6.dp),
        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
}

@Composable
private fun Option(label: String, tag: String, value: String? = null, destructive: Boolean = false, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(tag).clickable(onClick = click)
        .padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        val colors = MaterialTheme.colorScheme
        Text(label, Modifier.weight(1f), color = if (destructive) colors.error else colors.onBackground)
        if (value != null) Text(value, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}
