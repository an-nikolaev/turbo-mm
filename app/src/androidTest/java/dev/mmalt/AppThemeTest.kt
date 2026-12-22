package dev.mmalt

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class AppThemeTest {
    @get:Rule val compose = createComposeRule()

    @Test fun unreadCountSwitchDefaultsOffAndPersistsBothChoicesWithoutHidingMentions() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "counts-${UUID.randomUUID()}"
        val storage = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val channel = ChatChannel("room", ChannelKind.Public, "Team", 1)
        val state = ChatState(directory = Directory(listOf(channel), "me", 1))
        val sidebar = SidebarState(badges = mapOf("room" to ChatBadge(37, 2)))
        var prefs by mutableStateOf(ThemePreferences(storage))
        try {
            compose.setContent {
                CompositionLocalProvider(LocalThemePreferences provides prefs, LocalStrings provides UiStrings.English) {
                    ChatScreen(state, {}, {}, {}, {}, {}, sidebar = sidebar)
                }
            }
            val row = compose.onNodeWithTag("channel-room")
            row.assertTextContains("@2")
            compose.onNodeWithText("37").assertDoesNotExist()
            for (enabled in listOf(true, false)) {
                compose.onNodeWithTag("menu").performClick()
                compose.onNodeWithTag("settings").performClick()
                val toggle = compose.onNodeWithTag("show-unread-counts").performScrollTo().assertTextContains("Show unread counts")
                    .assertTextContains("Mentions and unread counts in direct and group chats stay visible")
                if (enabled) toggle.assertIsOff().performClick().assertIsOn()
                else toggle.assertIsOn().performClick().assertIsOff()
                compose.onNodeWithTag("settings-back").performClick()
                compose.runOnIdle {
                    prefs = ThemePreferences(storage)
                    assertEquals(enabled, prefs.showUnreadCounts)
                }
                row.assertTextContains("@2")
                if (enabled) row.assertTextContains("37") else compose.onNodeWithText("37").assertDoesNotExist()
            }
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    @Test fun folderCountsPersistIndependentlyOfUnreadAndMentionBadges() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "folder-counts-${UUID.randomUUID()}"
        val storage = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val rooms = List(3) { ChatChannel("r$it", ChannelKind.Public, "Room $it", 1, teamId = "team") }
        val state = ChatState(directory = Directory(rooms, "me", 1))
        val folder = SidebarFolder("team:f", "team", "custom", "Group", "manual", false, rooms.map { it.id })
        val sidebar = SidebarState(listOf(folder), mapOf("r0" to ChatBadge(37, 2)))
        var prefs by mutableStateOf(ThemePreferences(storage).apply { setUnreadCounts(true) })
        try {
            compose.setContent {
                CompositionLocalProvider(LocalThemePreferences provides prefs, LocalStrings provides UiStrings.English) {
                    ChatScreen(state, {}, {}, {}, {}, {}, sidebar = sidebar)
                }
            }
            val header = compose.onNodeWithTag("section-team:f")
            header.assertTextContains("3").performClick()
            header.assertTextContains("3").assertTextContains("37").assertTextContains("@2")
            for (enabled in listOf(false, true)) {
                compose.onNodeWithTag("menu").performClick()
                compose.onNodeWithTag("settings").performClick()
                val toggle = compose.onNodeWithTag("show-folder-counts").performScrollTo()
                    .assertTextContains("Show chat counts in folders")
                if (enabled) toggle.assertIsOff().performClick().assertIsOn()
                else toggle.assertIsOn().performClick().assertIsOff()
                compose.onNodeWithTag("settings-back").performClick()
                compose.runOnIdle {
                    prefs = ThemePreferences(storage)
                    assertEquals(enabled, prefs.showFolderCounts)
                    assertTrue(prefs.showUnreadCounts)
                }
                header.assertTextContains("37").assertTextContains("@2")
                if (enabled) header.assertTextContains("3") else compose.onNodeWithText("3").assertDoesNotExist()
                header.performClick()
                if (enabled) header.assertTextContains("3") else compose.onNodeWithText("3").assertDoesNotExist()
                header.performClick()
            }
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    @Test fun channelTitlesAndIconsHaveThreeReadableContrastLevelsInEveryTheme() {
        for (colors in listOf(Day, Night, Navy)) {
            val background = colors.background.luminance() + .05f
            for (icon in listOf(false, true)) {
                fun contrast(unread: Boolean, muted: Boolean = false): Float {
                    val ink = colors.channelTint(unread, muted, icon).luminance() + .05f
                    return maxOf(ink, background) / minOf(ink, background)
                }
                val unread = contrast(true)
                val read = contrast(false)
                val muted = contrast(false, muted = true)
                assertTrue(unread > read && read > muted && muted >= 4.5f)
                assertEquals(colors.channelTint(false, true, icon), colors.channelTint(true, true, icon))
            }
        }
    }

    @Test fun blueListDoesNotOverrideTheConversationAndSystemModeFollowsAndroid() {
        for (dark in listOf(false, true)) {
            for (mode in ThemeMode.entries) {
                val conversation = when (mode) {
                    ThemeMode.System -> if (dark) Night else Day
                    ThemeMode.Light -> Day
                    ThemeMode.Dark -> Night
                }
                for (navy in listOf(false, true)) {
                    val appearance = Appearance(mode, navy)
                    assertSame(conversation, appearance.colors(channelList = false, systemDark = dark))
                    assertSame(if (navy) Navy else conversation, appearance.colors(channelList = true, systemDark = dark))
                }
            }
        }
        for ((foreground, background) in listOf(
            Navy.onBackground to Navy.background, Navy.onSurfaceVariant to Navy.background,
            Navy.onPrimary to Navy.primary, Navy.onError to Navy.error,
        )) {
            val a = foreground.luminance() + .05f
            val b = background.luminance() + .05f
            assertTrue(maxOf(a, b) / minOf(a, b) >= 4.5f)
        }
    }

    @Test fun menuPersistsBothChoicesAndKeepsTheListFilter() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "theme-${UUID.randomUUID()}"
        val storage = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        var preferences by mutableStateOf(ThemePreferences(storage))
        val channel = ChatChannel("room", ChannelKind.Public, "Новости", 1)
        val state = ChatState(directory = Directory(listOf(channel), "me", 1))
        fun openTheme() {
            compose.onNodeWithTag("menu").performClick()
            compose.onNodeWithTag("settings").performClick()
            compose.onNodeWithTag("theme").performClick()
        }
        try {
            compose.setContent {
                CompositionLocalProvider(LocalThemePreferences provides preferences) {
                    ChatScreen(state, {}, {}, {}, {}, { error("Unexpected logout") })
                }
            }
            compose.onNodeWithTag("filter").performTextInput("Нов")
            openTheme()
            compose.onNode(hasText("Системная") and isSelectable()).assertIsSelected()
            compose.onNodeWithTag("navy-list").assertIsOn().performClick()
            compose.onNode(hasText("Светлая") and isSelectable()).performClick().assertIsSelected()
            compose.onNodeWithText("Готово").performClick()
            val transitions = compose.onNodeWithTag("navigation-animations")
            transitions.performScrollTo().assertTextContains("Анимации переходов").assertIsOn().performClick().assertIsOff()
            compose.onNodeWithTag("animate-emoji").assertIsOn().performClick().assertIsOff()
            compose.onNodeWithTag("settings-back").performClick()
            compose.onNodeWithTag("filter").assertTextContains("Нов")
            compose.runOnIdle {
                preferences = ThemePreferences(storage)
                assertEquals(Appearance(ThemeMode.Light, false, navigationAnimations = false), preferences.appearance)
            }
            openTheme()
            compose.onNode(hasText("Светлая") and isSelectable()).assertIsSelected()
            compose.onNode(hasText("Тёмная") and isSelectable()).performClick().assertIsSelected()
            compose.onNodeWithTag("navy-list").assertIsOff().performClick()
            compose.onNodeWithText("Готово").performClick()
            transitions.performScrollTo().assertIsOff().performClick().assertIsOn()
            compose.onNodeWithTag("animate-emoji").assertIsOff()
            compose.runOnIdle { assertEquals(Appearance(ThemeMode.Dark, true), ThemePreferences(storage).appearance) }
        } finally {
            context.deleteSharedPreferences(name)
        }
    }
}
