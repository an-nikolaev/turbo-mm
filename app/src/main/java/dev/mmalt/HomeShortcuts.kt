package dev.mmalt

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal enum class HomeShortcut(val tag: String, val icon: Glyph) {
    Threads("threads", Glyph.Threads), Reactions("reactions", Glyph.Reactions),
    Drafts("drafts", Glyph.Drafts), CatchUp("catch-up", Glyph.CatchUp),
    Activity("activity", Glyph.Activity), Todos("todos", Glyph.Todos);

    fun title(ui: UiStrings) = when (this) {
        Threads -> ui.threads
        Reactions -> ui.reactionFeed
        Drafts -> ui.drafts
        CatchUp -> ui.channelText("Разбор непрочитанных", "Catch up")
        Activity -> ui.channelText("Активность", "Activity")
        Todos -> ui.channelText("Задачи", "To-dos")
    }

    companion object {
        val defaults = listOf(Threads, Reactions, Drafts, CatchUp)
        fun decode(saved: String?): List<HomeShortcut> = saved?.split(',')
            ?.mapNotNull { key -> entries.find { it.tag == key } }?.distinct() ?: defaults
    }
}

internal val UiStrings.shortcutsTitle get() = channelText("Быстрые переходы", "Home shortcuts")

@Composable
internal fun ShortcutSettings(prefs: ThemePreferences, close: () -> Unit) {
    val ui = LocalStrings.current
    val visible = prefs.shortcuts
    fun move(index: Int, by: Int) {
        prefs.setHomeShortcuts(visible.toMutableList().apply { add(index + by, removeAt(index)) })
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(ui.shortcutsTitle) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(ui.channelText("Выберите разделы над избранным. Остальные доступны в «Ещё».",
                    "Choose shortcuts above Favorites. Find the rest in More."), style = MaterialTheme.typography.bodyMedium)
                for (item in visible + HomeShortcut.entries.filterNot { it in visible }) key(item) {
                    val index = visible.indexOf(item)
                    val title = item.title(ui)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(index >= 0, { show -> prefs.setHomeShortcuts(if (show) visible + item else visible - item) },
                            Modifier.testTag("home-toggle-${item.tag}").semantics { contentDescription = title })
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        if (index >= 0) {
                            IconButton({ move(index, -1) }, enabled = index > 0,
                                modifier = Modifier.testTag("home-up-${item.tag}").semantics {
                                    contentDescription = ui.channelText("Выше · $title", "Move up · $title")
                                }) { Text("↑", style = MaterialTheme.typography.titleLarge) }
                            IconButton({ move(index, 1) }, enabled = index < visible.lastIndex,
                                modifier = Modifier.testTag("home-down-${item.tag}").semantics {
                                    contentDescription = ui.channelText("Ниже · $title", "Move down · $title")
                                }) { Text("↓", style = MaterialTheme.typography.titleLarge) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(close, Modifier.testTag("home-done")) { Text(ui.channelText("Готово", "Done")) } },
        dismissButton = { TextButton({ prefs.setHomeShortcuts(HomeShortcut.defaults) }) {
            Text(ui.channelText("Сбросить", "Reset"))
        } },
    )
}
