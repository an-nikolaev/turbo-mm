package dev.mmalt

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class WorkspaceUiTest {
    @get:Rule val compose = createComposeRule()
    private val a = ChatChannel("a", ChannelKind.Private, "Channel A", 1, teamId = "a", teamName = "Alpha")
    private val b = a.copy(id = "b", title = "Channel B", teamName = "Other", teamId = "b")
    private val dm = ChatChannel("dm", ChannelKind.Direct, "Friendly DM", 1)
    private val teams = listOf(Workspace("a", "Alpha"), Workspace("b", "Other"))

    @Test fun compactHeaderShortcutsAndWorkspaceSelection() {
        var workspace by mutableStateOf(WorkspaceState(teams, "a", mapOf("a" to ChatBadge(12, 3))))
        val directory = Directory(listOf(a, b, dm), "me", 123)
        var opened = ""
        val folders = listOf(SidebarFolder("favorite", "a", "favorites", "", "", false, listOf(a.id)))
        val preferences = ThemePreferences().apply { setUnreadCounts(true) }
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalThemePreferences provides preferences) {
                ChatScreen(ChatState(directory, directorySync = SyncState()), {}, {}, {}, {}, {},
                    sidebar = SidebarState(folders, badges = mapOf("b" to ChatBadge(7), dm.id to ChatBadge(9, 9))),
                    workspace = workspace, onWorkspace = { workspace = workspace.copy(selected = it) },
                    onThreads = { opened = "threads" }, onReactions = { opened = "reactions" }, reactionCount = 5)
            }
        }
        fun bounds(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        assertEquals(bounds("refresh").center.y, bounds("sync-status").center.y, 2f)
        assertTrue(bounds("sync-status").right <= bounds("refresh").left)
        compose.onNodeWithText("Find channels/DM").assertIsDisplayed()
        val threads = compose.onNodeWithTag("threads")
        threads.assertTextContains("12").assertTextContains("@3").performClick()
        assertEquals("threads", opened)
        compose.onNodeWithTag("reactions").assertTextContains("5").performClick()
        assertEquals("reactions", opened)
        assertTrue(bounds("threads").bottom <= bounds("reactions").top)
        assertTrue(bounds("reactions").bottom <= bounds("section-favorite").top)
        compose.onNodeWithTag("channel-a").assertHeightIsEqualTo(32.dp)
        compose.onNodeWithTag("channel-dm").assertIsDisplayed().assertTextContains("9")
        compose.onNodeWithTag("channel-b").assertDoesNotExist()
        compose.onNodeWithTag("workspace-switch").performClick()
        compose.onNodeWithTag("workspace-b").assertTextContains("7").performClick()
        compose.onNodeWithTag("channel-a").assertDoesNotExist()
        compose.onNodeWithTag("channel-b").assertIsDisplayed()
        compose.runOnIdle { preferences.setUnreadCounts(false) }
        compose.onNodeWithText("7").assertDoesNotExist()
        compose.onNodeWithTag("channel-dm").assertIsDisplayed().assertTextContains("9")
        compose.onNodeWithText("@3").assertDoesNotExist()
        compose.onNodeWithTag("filter").performTextInput("Friendly")
        compose.onNodeWithTag("threads").assertDoesNotExist()
        compose.onNodeWithTag("channel-dm").assertIsDisplayed().assertTextContains("9")
        compose.onNodeWithText("@9").assertDoesNotExist()
    }

    @Test fun longPressOnPinnedAndHiddenReactionsWaitsForTheMenuAction() {
        val preferences = ThemePreferences()
        val directory = Directory(listOf(a, b, dm), "me", 123)
        var workspace by mutableStateOf(WorkspaceState(teams, "a"))
        val counts = mutableStateMapOf("a" to 2, "b" to 1)
        var opens = 0
        compose.setContent {
            val team = checkNotNull(workspace.selected)
            CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalThemePreferences provides preferences) {
                ChatScreen(ChatState(directory), {}, {}, {}, {}, {}, workspace = workspace,
                    onWorkspace = { workspace = workspace.copy(selected = it) },
                    onReactions = { opens++ }, reactionCount = counts.getValue(team),
                    onMarkReactionsRead = { counts[team] = 0 })
            }
        }
        val reactions = compose.onNodeWithTag("reactions")
        val mark = compose.onNodeWithTag("home-read-reactions")
        reactions.assertTextContains("2").performTouchInput { longClick() }
        mark.assertIsDisplayed().assertTextContains("Mark all as read")
        compose.runOnIdle { assertEquals(2, counts["a"]); assertEquals(0, opens) }
        mark.performClick()
        mark.assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, counts["a"]); assertEquals(0, opens) }
        reactions.performClick()
        compose.runOnIdle {
            assertEquals(1, opens)
            preferences.setHomeShortcuts(emptyList())
        }
        compose.onNodeWithTag("workspace-switch").performClick()
        compose.onNodeWithTag("workspace-b").performClick()
        reactions.assertDoesNotExist()
        compose.onNodeWithTag("home-more").performClick()
        reactions.assertTextContains("1").performTouchInput { longClick() }
        mark.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(0, counts["b"]); assertEquals(1, opens) }
        reactions.performTouchInput { longClick() }
        mark.assertIsNotEnabled()
    }

    @Test fun unreadCountsToggleKeepsMentionsShortcutsAndUnreadRowsInCollapsedFolders() {
        val preferences = ThemePreferences()
        val plain = a.copy(id = "plain", title = "No mentions")
        val directory = Directory(listOf(a, plain, b), "me", 123)
        val folder = SidebarFolder("favorite", "a", "favorites", "", "", true, listOf(a.id, plain.id))
        val sidebar = SidebarState(listOf(folder), mapOf(
            a.id to ChatBadge(17, 2), plain.id to ChatBadge(13), b.id to ChatBadge(7, 1),
        ))
        val workspace = WorkspaceState(teams, "a", mapOf("a" to ChatBadge(12, 3)))
        compose.setContent {
            CompositionLocalProvider(LocalThemePreferences provides preferences) {
                ChatScreen(ChatState(directory), {}, {}, {}, {}, {}, sidebar = sidebar, workspace = workspace,
                    onThreads = {}, onReactions = {}, reactionCount = 5, onDrafts = {}, draftCount = 4)
            }
        }
        fun assertHidden() {
            compose.onNodeWithTag("channel-plain").assertIsDisplayed()
            compose.onNodeWithTag("channel-a").assertTextContains("@2")
            compose.onNodeWithTag("section-favorite").assertTextContains("@2")
            compose.onNodeWithTag("threads").assertTextContains("@3")
            compose.onNodeWithTag("reactions").assertTextContains("5")
            compose.onNodeWithTag("drafts").assertTextContains("4")
            for (count in listOf("13", "17", "30", "12")) compose.onNodeWithText(count).assertDoesNotExist()
        }
        assertHidden()
        compose.onNodeWithTag("workspace-switch").performClick()
        compose.onNodeWithTag("workspace-b").assertTextContains("@1")
        compose.onNodeWithText("7").assertDoesNotExist()
        compose.runOnIdle { preferences.setUnreadCounts(true) }
        compose.onNodeWithTag("workspace-b").assertTextContains("7").assertTextContains("@1")
        compose.onNodeWithTag("workspace-a").performClick()
        compose.onNodeWithTag("channel-plain").assertTextContains("13")
        compose.onNodeWithTag("channel-a").assertTextContains("17").assertTextContains("@2")
        compose.onNodeWithTag("section-favorite").assertTextContains("30").assertTextContains("@2")
        compose.onNodeWithTag("threads").assertTextContains("12").assertTextContains("@3")
        compose.runOnIdle { preferences.setUnreadCounts(false) }
        assertHidden()
    }

    @Test fun eachTeamKeepsItsOwnScrollPosition() {
        var workspace by mutableStateOf(WorkspaceState(teams, "a"))
        val directory = Directory(List(60) { a.copy(id = "a$it", title = "Channel $it") } + b, "me", 123)
        compose.setContent {
            ChatScreen(ChatState(directory), {}, {}, {}, {}, {}, workspace = workspace,
                onWorkspace = { workspace = workspace.copy(selected = it) })
        }
        compose.onNodeWithTag("channels").performScrollToIndex(34)
        val before = compose.onNodeWithTag("channel-a33").fetchSemanticsNode().boundsInRoot.top
        for (id in listOf("b", "a")) {
            compose.onNodeWithTag("workspace-switch").performClick()
            compose.onNodeWithTag("workspace-$id").performClick()
            compose.waitForIdle()
            if (id == "b") compose.onNodeWithTag("channel-b").assertIsDisplayed()
        }
        assertEquals(before, compose.onNodeWithTag("channel-a33").fetchSemanticsNode().boundsInRoot.top, 1f)
    }

    @Test fun facesAndOverflowOpenTheSameThreadAndRetainFollowing() {
        val post = ChatPost("root", "channel", "author", "Body", 1, replyCount = 18, following = true,
            participantIds = listOf("one", "two", "three"), participantCount = 4)
        var opened = 0
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                    PostRowContent(post, "Author", "12:30", false) { opened++ }
                }
            }
        }
        compose.onNodeWithTag("participants-root", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("thread-following-root", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("replies-root").assertTextContains("+1").assertTextContains("18 replies").performClick()
        assertEquals(1, opened)
    }
}
