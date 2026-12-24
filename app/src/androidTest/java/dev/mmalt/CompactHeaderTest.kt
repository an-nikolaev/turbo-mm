package dev.mmalt

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CompactHeaderTest {
    @get:Rule val compose = createComposeRule()

    @Test fun narrowHeaderKeepsTimeNextToRefreshAndBackAvailableWhileUpdating() {
        val fetched = System.currentTimeMillis()
        val title = "A very long channel name that would push the refresh button away"
        var sync by mutableStateOf(SyncState())
        var back = false
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                Column {
                    Box(Modifier.width(300.dp).testTag("header")) {
                        CompactHeader(title, sync, fetched, onBack = { back = true },
                            onRefresh = { sync = SyncState(refreshing = true) },
                            backTag = "back", refreshTag = "refresh")
                    }
                }
            }
        }
        compose.onNodeWithTag("header").assertHeightIsEqualTo(48.dp)
        val status = compose.onNodeWithTag("sync-status")
        status.assertTextEquals(localTime(fetched).format(clock))
        val time = status.fetchSemanticsNode().boundsInRoot
        val refresh = compose.onNodeWithTag("refresh").fetchSemanticsNode().boundsInRoot
        val name = compose.onNodeWithText(title).fetchSemanticsNode().boundsInRoot
        assertTrue(name.width > 0 && name.right < time.left && time.right <= refresh.left)
        assertEquals(refresh.center.y, time.center.y, 2f)
        assertEquals(refresh.center.y, name.center.y, 2f)
        compose.onNodeWithTag("refresh").performClick()
        status.assertTextContains("Updating", substring = true)
        compose.onNodeWithTag("refresh").assertDoesNotExist()
        compose.onNodeWithTag("back").performClick()
        compose.runOnIdle { assertTrue(back) }
    }

    @Test fun largeTypeGivesTheTitleAndSyncErrorSeparateLinesWithoutHidingButtons() {
        val ui = UiStrings.English
        var clicks = 0
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides ui,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Box(Modifier.width(300.dp)) {
                    CompactHeader("Important updates", SyncState(issue = SyncIssue.Offline), 100,
                        onBack = { clicks++ }, onRefresh = { clicks++ }, backTag = "back", refreshTag = "refresh",
                        onTitle = { clicks++ })
                }
            }
        }
        val title = compose.onNodeWithText("Important updates").assertIsDisplayed()
        val error = compose.onNodeWithTag("sync-status").assertTextContains(ui.offline, substring = true)
        val name = title.fetchSemanticsNode().boundsInRoot
        val label = error.fetchSemanticsNode().boundsInRoot
        assertTrue(name.bottom <= label.top && name.width > label.width)
        assertTrue(label.right <= compose.onNodeWithTag("refresh").fetchSemanticsNode().boundsInRoot.left)
        title.performClick()
        compose.onNodeWithTag("refresh").performClick()
        compose.onNodeWithTag("back").performClick()
        compose.runOnIdle { assertEquals(3, clicks) }
    }

    @Test fun threadErrorsAndReadNoticesKeepTheirPriorityBesideRefresh() {
        var state by mutableStateOf(ThreadState(visible = true, channelId = "room", rootId = "root",
            fetchedAt = 100, issue = SyncIssue.Missing, focusReply = "gone"))
        val ui = UiStrings.Russian
        compose.setContent {
            MaterialTheme {
                Column {
                    Box(Modifier.width(300.dp)) {
                        ThreadScreen(state, Directory(), {}, {}, { _, _ -> }, { _, _ -> }, {})
                    }
                }
            }
        }
        compose.onNodeWithText(ui.replyUnavailable).assertIsDisplayed()
        compose.runOnIdle { state = state.copy(focusReply = null, issue = null, readFailed = true) }
        val notice = compose.onNodeWithText(ui.markReadFailed).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val refresh = compose.onNodeWithTag("thread-refresh").fetchSemanticsNode().boundsInRoot
        assertEquals(refresh.center.y, notice.center.y, 2f)
        assertTrue(notice.right <= refresh.left)
        compose.runOnIdle { state = state.copy(readFailed = false, issue = SyncIssue.Offline) }
        compose.onNodeWithTag("sync-status").assertTextContains(ui.offline, substring = true)
        compose.onNodeWithText(ui.markReadFailed).assertDoesNotExist()
    }
}
