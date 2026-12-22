package dev.mmalt

import android.content.SharedPreferences
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.core.view.WindowCompat

internal val NavyReadTitle = Color(0xFFADBCDA)
internal val NavyReadIcon = Color(0xFFA1B3D4)
internal val Navy = darkColorScheme(
    background = Color(0xFF1F325C), onBackground = Color.White,
    surface = Color(0xFF1F325C), onSurface = Color(0xFFE7EFFF),
    surfaceContainer = Color(0xFF293F6B), surfaceContainerHigh = Color(0xFF304773),
    onSurfaceVariant = Color(0xFFB9CBE8), outlineVariant = Color(0xFF4E658C),
    primary = Color(0xFFACCFFF), onPrimary = Color(0xFF092650),
    error = Color(0xFFFF999B), onError = Color(0xFF4D0513),
)

// Opaque muted tints keep even the quietest label readable on its list background.
internal fun ColorScheme.channelTint(unread: Boolean, muted: Boolean = false, icon: Boolean = false): Color = when {
    muted && this === Navy -> Color(0xFF8F9CBA)
    muted && this === Night -> Color(0xFF808CA1)
    muted -> Color(0xFF687284)
    unread -> onBackground
    this === Navy -> if (icon) NavyReadIcon else NavyReadTitle
    else -> onSurfaceVariant
}

internal enum class ThemeMode(val title: (UiStrings) -> String) {
    System(UiStrings::systemTheme), Light(UiStrings::light), Dark(UiStrings::dark),
}

internal data class Appearance(
    val mode: ThemeMode = ThemeMode.System,
    val navyList: Boolean = true,
    val navigationAnimations: Boolean = true,
) {
    fun colors(channelList: Boolean, systemDark: Boolean) = when {
        channelList && navyList -> Navy
        mode == ThemeMode.Dark || mode == ThemeMode.System && systemDark -> Night
        else -> Day
    }
}

// These are phone preferences, independent of login, cached messages and server-side settings.
internal class ThemePreferences(private val store: SharedPreferences? = null) {
    var shortcuts by mutableStateOf(HomeShortcut.decode(store?.getString("homeShortcuts", null)))
        private set

    fun setHomeShortcuts(value: List<HomeShortcut>) {
        shortcuts = value.distinct()
        store?.edit { putString("homeShortcuts", shortcuts.joinToString(",") { it.tag }) }
    }

    var layout by mutableStateOf(MessageLayout(
        store?.getInt("messageScale", 100)?.takeIf { it in fontSizes } ?: 100,
        MessageSpacing.entries.find { it.name == store?.getString("messageSpacing", null) } ?: MessageSpacing.Regular,
        RightSwipe.entries.find { it.name == store?.getString("rightSwipe", null) } ?: RightSwipe.Off,
        store?.getBoolean("expandLongPostFirst", true) ?: true,
    ))
        private set

    fun messages(value: MessageLayout) {
        layout = value
        store?.edit {
            putInt("messageScale", value.scale)
            putString("messageSpacing", value.spacing.name)
            putString("rightSwipe", value.swipe.name)
            putBoolean("expandLongPostFirst", value.expandFirst)
        }
    }

    var animatedEmoji by mutableStateOf(store?.getBoolean("animatedEmoji", true) ?: true)
        private set

    fun animateEmoji(enabled: Boolean) {
        animatedEmoji = enabled
        store?.edit { putBoolean("animatedEmoji", enabled) }
    }

    var showUnreadCounts by mutableStateOf(store?.getBoolean("showUnreadCounts", false) ?: false)
        private set

    fun setUnreadCounts(enabled: Boolean) {
        showUnreadCounts = enabled
        store?.edit { putBoolean("showUnreadCounts", enabled) }
    }

    var showFolderCounts by mutableStateOf(store?.getBoolean("showFolderCounts", true) ?: true)
        private set

    fun setFolderCounts(enabled: Boolean) {
        showFolderCounts = enabled
        store?.edit { putBoolean("showFolderCounts", enabled) }
    }

    var language by mutableStateOf(
        AppLanguage.entries.find { it.name == store?.getString("language", null) } ?: AppLanguage.System
    )
        private set

    fun chooseLanguage(value: AppLanguage) {
        language = value
        store?.edit { putString("language", value.name) }
    }

    var appearance by mutableStateOf(Appearance(
        ThemeMode.entries.find { it.name == store?.getString("mode", null) } ?: ThemeMode.System,
        store?.getBoolean("navyList", true) ?: true,
        store?.getBoolean("navigationAnimations", true) ?: true,
    ))
        private set

    fun update(value: Appearance) {
        appearance = value
        store?.edit {
            putString("mode", value.mode.name)
            putBoolean("navyList", value.navyList)
            putBoolean("navigationAnimations", value.navigationAnimations)
        }
    }
}

internal val LocalThemePreferences = staticCompositionLocalOf<ThemePreferences?> { null }

@Composable
internal fun AppTheme(
    channelList: Boolean = false, active: Boolean = true, bottomTabs: Boolean = false, content: @Composable () -> Unit,
) {
    val preferences = LocalThemePreferences.current ?: remember { ThemePreferences() }
    val colors = preferences.appearance.colors(channelList, isSystemInDarkTheme())
    // A thread overlays a still-composed list. Only the visible screen owns the system bars.
    if (active) {
        val window = LocalActivity.current?.window
        val view = LocalView.current
        val navigation = if (bottomTabs) preferences.appearance.colors(false, isSystemInDarkTheme()) else colors
        LaunchedEffect(window, view, colors.background, navigation.background) {
            if (window != null) {
                val light = colors.background.luminance() > .5f
                val bars = WindowCompat.getInsetsController(window, view)
                bars.isAppearanceLightStatusBars = light
                bars.isAppearanceLightNavigationBars = navigation.background.luminance() > .5f
            }
        }
    }
    CompositionLocalProvider(LocalThemePreferences provides preferences) {
        MaterialTheme(colorScheme = colors, content = content)
    }
}

@Composable
internal fun ThemeDialog(onDismiss: () -> Unit) {
    val ui = LocalStrings.current
    val preferences = checkNotNull(LocalThemePreferences.current)
    val appearance = preferences.appearance
    // Preview the conversation palette even when the list has its own dark background.
    MaterialTheme(colorScheme = appearance.colors(channelList = false, systemDark = isSystemInDarkTheme())) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(ui.theme) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Column(Modifier.selectableGroup()) {
                        ThemeMode.entries.forEach { mode ->
                            val selected = appearance.mode == mode
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .selectable(selected, role = Role.RadioButton) {
                                        preferences.update(appearance.copy(mode = mode))
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected, onClick = null)
                                Text(mode.title(ui), Modifier.padding(start = 12.dp))
                            }
                        }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 12.dp))
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("navy-list")
                            .toggleable(appearance.navyList, role = Role.Switch) {
                                preferences.update(appearance.copy(navyList = it))
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(ui.navy, Modifier.weight(1f).padding(end = 12.dp))
                        Switch(checked = appearance.navyList, onCheckedChange = null)
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text(ui.done) } },
        )
    }
}
