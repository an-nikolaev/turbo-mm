package dev.mmalt

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SidebarUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun longPressUsesServerBadgeWithoutOpeningChatAndPreservesSearch() {
        val dm = ChatChannel("dm", ChannelKind.Direct, "Бот", 2)
        val state = ChatState(directory = Directory(listOf(dm), "me", 1))
        val opened = mutableListOf<String>()
        val marked = mutableListOf<String>()
        var raw by mutableStateOf(mapOf(dm.id to ChatBadge(3, 3)))
        compose.setContent {
            ChatScreen(state, { opened += it.id }, {}, {}, {}, {},
                sidebar = SidebarState(badges = mapOf(dm.id to ChatBadge())),
                rawBadges = raw, onMarkRead = { marked += it.id; raw = emptyMap() })
        }
        compose.onNodeWithTag("filter").performTextInput("Бот")
        val row = compose.onNodeWithTag("channel-dm")
        row.performTouchInput { longClick() }
        compose.onNodeWithText("Отметить прочитанным").assertIsDisplayed()
        compose.onNodeWithTag("mark-read").assertIsEnabled().performClick()
        compose.onNodeWithTag("mark-read").assertDoesNotExist()
        compose.onNodeWithTag("filter").assertTextContains("Бот")
        compose.runOnIdle {
            assertEquals(emptyList<String>(), opened)
            assertEquals(listOf(dm.id), marked)
        }
        row.performTouchInput { longClick() }
        compose.onNodeWithTag("mark-read").assertIsNotEnabled()
    }

    @Test fun hidingTheListDismissesMenuWithoutActionAndTapStillOpensChat() {
        val room = ChatChannel("room", ChannelKind.Private, "Чат", 1)
        val state = ChatState(directory = Directory(listOf(room), "me", 1))
        val sidebar = SidebarState(badges = mapOf(room.id to ChatBadge(9, 1)))
        var active by mutableStateOf(true)
        var taps = 0
        compose.setContent {
            ChatScreen(state, { taps++ }, {}, {}, {}, {}, sidebar = sidebar, active = active,
                onMarkRead = { error("Unexpected mark") })
        }
        val row = compose.onNodeWithTag("channel-room")
        row.assertTextContains("@1")
        compose.onNodeWithText("9").assertDoesNotExist()
        row.performTouchInput { longClick() }
        compose.onNodeWithTag("mark-read").assertIsEnabled()
        compose.runOnIdle { active = false }
        compose.onNodeWithTag("mark-read").assertDoesNotExist()
        compose.runOnIdle { active = true }
        compose.onNodeWithTag("mark-read").assertDoesNotExist()
        row.performClick()
        compose.runOnIdle { assertEquals(1, taps) }
    }

    @Test fun mixedFolderCountsDirectAndGroupUnreadButOnlyChannelMentions() {
        val room = ChatChannel("room", ChannelKind.Private, "Канал", 1, teamId = "team")
        val dm = ChatChannel("dm", ChannelKind.Direct, "Бот", 2)
        val group = ChatChannel("group", ChannelKind.Group, "Обсуждение", 3)
        val rows = listOf(room, dm, group)
        val state = ChatState(directory = Directory(rows, "me", 1))
        val folder = SidebarFolder("team:f", "team", "favorites", "Избранное", "manual", true, rows.map { it.id })
        val sidebar = SidebarState(listOf(folder), mapOf(
            room.id to ChatBadge(5, 1, muted = true), dm.id to ChatBadge(11, 11), group.id to ChatBadge(7, 7),
        ))
        val preferences = ThemePreferences().apply { setUnreadCounts(true) }
        compose.setContent {
            CompositionLocalProvider(LocalThemePreferences provides preferences) {
                ChatScreen(state, {}, {}, {}, {}, {}, sidebar = sidebar)
            }
        }
        val header = compose.onNodeWithTag("section-team:f")
        header.assertTextContains("18")
        compose.onNodeWithText("@1").assertDoesNotExist()
        compose.onNodeWithTag("channel-dm").assertTextContains("11")
        compose.onNodeWithTag("channel-group").assertTextContains("7")
        compose.onNodeWithText("@11").assertDoesNotExist()
        compose.onNodeWithText("@7").assertDoesNotExist()
        compose.runOnIdle { preferences.setUnreadCounts(false) }
        compose.onNodeWithText("18").assertDoesNotExist()
        compose.onNodeWithTag("channel-dm").assertTextContains("11")
        compose.onNodeWithTag("channel-group").assertTextContains("7")
    }

    @Test fun liveMuteMovesChannelBelowSiblingsWithoutHidingItsBadgesOrReorderingSearch() {
        val rooms = List(3) { ChatChannel("r$it", ChannelKind.Public, "Room $it", 1, teamId = "team") }
        val state = ChatState(directory = Directory(rooms, "me", 1))
        val folder = SidebarFolder("team:f", "team", "channels", "", "manual", false, rooms.map { it.id })
        var muted by mutableStateOf(false)
        val preferences = ThemePreferences().apply { setUnreadCounts(true) }
        compose.setContent {
            CompositionLocalProvider(LocalThemePreferences provides preferences) {
                val sidebar = SidebarState(listOf(folder), mapOf("r1" to ChatBadge(37, 2, muted = muted)))
                ChatScreen(state, {}, {}, {}, {}, {}, sidebar = sidebar)
            }
        }
        val row = compose.onNodeWithTag("channel-r1")
        val sibling = compose.onNodeWithTag("channel-r2")
        fun aboveSibling() = row.fetchSemanticsNode().boundsInRoot.top < sibling.fetchSemanticsNode().boundsInRoot.top
        assertTrue(aboveSibling())
        compose.runOnIdle { muted = true }
        row.assertTextContains("37").assertTextContains("@2")
        assertTrue(!aboveSibling())
        compose.runOnIdle { muted = false }
        assertTrue(aboveSibling())
        compose.runOnIdle { muted = true }
        compose.onNodeWithTag("filter").performTextInput("Room")
        assertTrue(aboveSibling())
    }

    @Test fun mutedDirectAndGroupKeepCountsOnlyWhenVisible() {
        val dm = ChatChannel("dm", ChannelKind.Direct, "Бот", 2)
        val group = ChatChannel("group", ChannelKind.Group, "Обсуждение", 3)
        val state = ChatState(directory = Directory(listOf(dm, group), "me", 1))
        var sidebar by mutableStateOf(SidebarState(badges = mapOf(
            dm.id to ChatBadge(11, 11, muted = true), group.id to ChatBadge(7, muted = true),
        )))
        compose.setContent { ChatScreen(state, {}, {}, {}, {}, {}, sidebar = sidebar) }
        val header = compose.onNodeWithTag("section-Direct")
        header.performClick()
        compose.onNodeWithTag("channel-dm").assertDoesNotExist()
        compose.onNodeWithTag("channel-group").assertDoesNotExist()
        header.performClick()
        val muted = hasStateDescription(UiStrings.Russian.muted)
        compose.onNodeWithTag("channel-dm").assertTextContains("11").assert(muted)
        compose.onNodeWithTag("channel-group").assertTextContains("7").assert(muted)
        compose.runOnIdle {
            sidebar = sidebar.copy(badges = mapOf(dm.id to ChatBadge(0, 11, muted = true)))
        }
        compose.onNodeWithTag("channel-dm").assert(muted)
        compose.onNodeWithTag("chat-counts", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun revealAllAndSearchOutsideRecentDialogs() {
        val rows = List(20) {
            ChatChannel("dm$it", if (it % 2 == 0) ChannelKind.Direct else ChannelKind.Group, "Диалог $it", it.toLong())
        }
        val state = ChatState(directory = Directory(rows, "me", 1))
        compose.setContent { ChatScreen(state, {}, {}, {}, {}, {}) }
        val header = compose.onNodeWithTag("section-Direct")
        header.assertTextContains("15")
        compose.onNodeWithText("Показать все").performClick()
        header.assertTextContains("20")
        compose.onNodeWithText("Недавние").performClick()
        header.assertTextContains("15")
        compose.onNodeWithTag("filter").performTextInput("Диалог 0")
        compose.onNodeWithTag("channel-dm0").assertIsDisplayed()
        compose.onNodeWithTag("directs-toggle").assertDoesNotExist()
    }

    @Test fun foldedFoldersAndVisibleChannelShareRightEdgeAndHideMutedRows() {
        val room = ChatChannel("one", ChannelKind.Public, "Команда", 1, teamId = "team")
        val rows = listOf(room, room.copy(id = "two"), room.copy(id = "three"))
        val state = ChatState(directory = Directory(rows, "me", 1))
        val folder = SidebarFolder("team:f1", "team", "custom", "Короткая", "manual", true, listOf("one", "two"))
        val longer = folder.copy(id = "team:f2", title = "Длинное название папки", channels = listOf("three"))
        var sidebar by mutableStateOf(SidebarState(listOf(folder, longer), mapOf(
            "one" to ChatBadge(17, 3), "two" to ChatBadge(1, 1, muted = true), "three" to ChatBadge(10, muted = true),
        )))
        val preferences = ThemePreferences().apply { setUnreadCounts(true) }
        compose.setContent {
            CompositionLocalProvider(LocalThemePreferences provides preferences) {
                ChatScreen(state, {}, {}, {}, {}, {}, sidebar = sidebar)
            }
        }
        compose.onNodeWithTag("channel-one").assertIsDisplayed()
        compose.onNodeWithTag("channel-one").assertTextContains("@3")
        compose.onNodeWithTag("section-team:f1").assertTextContains("17").assertTextContains("@3")
        compose.onNodeWithText("10").assertDoesNotExist()
        compose.onNodeWithTag("channel-two").assertDoesNotExist()
        compose.onNodeWithTag("channel-three").assertDoesNotExist()
        val counts = compose.onAllNodesWithTag("chat-counts", useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(2, counts.size)
        for (node in counts) assertEquals(counts.first().boundsInRoot.right, node.boundsInRoot.right, 1f)
        compose.runOnIdle { sidebar = sidebar.copy(badges = sidebar.badges - "one") }
        compose.onNodeWithTag("channel-one").assertDoesNotExist()
        assertEquals(0, compose.onAllNodesWithTag("chat-counts", useUnmergedTree = true).fetchSemanticsNodes().size)
        compose.runOnIdle { sidebar = sidebar.copy(folds = mapOf(folder.id to false)) }
        compose.onNodeWithTag("channel-two").assertTextContains("1").assertTextContains("@1")
    }
}
