package dev.mmalt

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class UnreadHistoryTest {
    @get:Rule val compose = createComposeRule()

    @Test fun scrollingUpInDetachedUnreadWindowLoadsHistoryWithoutMovingTheVisiblePost() {
        val channel = ChatChannel("room", ChannelKind.Direct, "Чат", 194)
        fun posts(newest: Int, oldest: Int) = (newest downTo oldest).map {
            ChatPost("p$it", channel.id, "author", "Сообщение $it", it.toLong())
        }
        val window = Timeline(posts(140, 71), 100, "p71")
        var state by mutableStateOf(ChatState(
            selected = channel, timeline = Timeline(posts(194, 145), 100, "p145"),
            unreadStart = ChatBadge(94, 0, 100), unreadWindow = window,
        ))
        val requests = mutableListOf<String?>()
        compose.setContent {
            MaterialTheme {
                ChatTimeline(state, onOlder = {
                    requests += state.displayed.before
                    state = state.copy(loadingOlder = true)
                }, onRefresh = {}, onVisibleHistory = {}, onThread = {}, onLatest = {},
                    onContinue = { error("Unexpected forward request") },
                    onRead = { _, _, _ -> error("Unread window acknowledged") }, onProgress = null)
            }
        }
        val list = compose.onNodeWithTag("timeline")
        compose.onNodeWithTag("new-messages").assertIsDisplayed()
        compose.runOnIdle { state = state.copy(locatingUnread = true) }
        list.performScrollToIndex(window.posts.lastIndex)
        compose.runOnIdle {
            assertTrue(requests.isEmpty())
            state = state.copy(locatingUnread = false)
        }
        val anchor = compose.onNodeWithTag("post-p74").assertIsDisplayed()
        val top = anchor.fetchSemanticsNode().boundsInRoot.top
        compose.runOnIdle {
            assertEquals(listOf("p71"), requests)
            assertTrue(state.loadingOlder)
            state = state.copy(loadingOlder = false, unreadWindow = Timeline(posts(140, 21), 101, "p21"))
        }
        assertEquals(top, anchor.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        list.performScrollToIndex(75)
        compose.onNodeWithTag("post-p65").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("p71"), requests) }
    }
}
