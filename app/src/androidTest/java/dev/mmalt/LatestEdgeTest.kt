package dev.mmalt

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Rule
import org.junit.Test

class LatestEdgeTest {
    @get:Rule val compose = createComposeRule()
    private val room = ChatChannel("room", ChannelKind.Public, "Chat", 1)
    private val directory = Directory(listOf(room), "me", 1)
    private fun post(n: Int) = ChatPost("post-$n", room.id, "other", "Line $n", 1000L + n)
    private val root = post(0)
    private fun reply(n: Int) = post(n).copy(reply = true, rootId = root.id)

    private fun threads(state: () -> ThreadState) = compose.setContent {
        MaterialTheme {
            ThreadScreen(state(), directory, {}, {}, { _, _ -> }, { _, _ -> }, {}, onRead = {})
        }
    }

    @Test fun threadFollowsIncomingRepliesOnlyAtBottom() {
        var view by mutableStateOf(ThreadState(true, room.id, root.id, root,
            (1..64).map(::reply), fetchedAt = 2000))
        threads { view }
        val list = compose.onNodeWithTag("thread-detail")
        list.performScrollToIndex(65)
        compose.onNodeWithText("Line 64").assertIsDisplayed()
        compose.runOnIdle { view = view.copy(replies = view.replies + (65..69).map(::reply)) }
        compose.onNodeWithText("Line 69").assertIsDisplayed()
        list.performScrollToIndex(14)
        compose.onNodeWithText("Line 13").assertIsDisplayed()
        compose.runOnIdle { view = view.copy(replies = view.replies + reply(70)) }
        compose.runOnIdle { view = view.copy(replies = view.replies + reply(71)) }
        compose.onNodeWithText("Line 13").assertIsDisplayed()
        compose.onNodeWithTag("thread-latest").assertTextContains("+2", substring = true).performClick()
        compose.onNodeWithText("Line 71").assertIsDisplayed()
        compose.onNodeWithTag("thread-latest").assertDoesNotExist()
    }

    @Test fun newThreadsAtTopAndReorderingWhileReading() {
        fun entries(start: Int, end: Int) = (start downTo end).map { ThreadEntry(post(it)) }
        var view by mutableStateOf(ThreadState(visible = true, entries = entries(60, 1), fetchedAt = 2000))
        threads { view }
        compose.onNodeWithTag("thread-post-60").assertIsDisplayed()
        compose.runOnIdle { view = view.copy(entries = entries(63, 1)) }
        compose.onNodeWithTag("thread-post-63").assertIsDisplayed()
        compose.onNodeWithTag("thread-list").performScrollToIndex(24)
        compose.onNodeWithTag("thread-post-39").assertIsDisplayed()
        compose.runOnIdle { view = view.copy(entries = entries(66, 1)) }
        compose.onNodeWithTag("thread-post-39").assertIsDisplayed()
        compose.onNodeWithTag("thread-list-new").assertTextContains("3", substring = true).performClick()
        compose.onNodeWithTag("thread-post-66").assertIsDisplayed()
        compose.onNodeWithTag("thread-list-new").assertDoesNotExist()
    }

    @Test fun channelFollowsBurstsButKeepsHistoryInPlace() {
        var posts by mutableStateOf((70 downTo 1).map(::post))
        compose.setContent {
            MaterialTheme {
                ChatScreen(ChatState(directory, room, Timeline(posts, 2000)), onOpen = {}, onBack = {},
                    onRefresh = {}, onOlder = {}, onSignOut = {})
            }
        }
        compose.onNodeWithTag("post-post-70").assertIsDisplayed()
        compose.runOnIdle { posts = (76 downTo 1).map(::post) }
        compose.onNodeWithTag("post-post-76").assertIsDisplayed()
        compose.onNodeWithTag("timeline").performScrollToIndex(34)
        compose.runOnIdle { posts = (79 downTo 1).map(::post) }
        compose.onNodeWithTag("post-post-42").assertIsDisplayed()
        compose.onNodeWithTag("latest").assertTextContains("+3", substring = true).performClick()
        compose.onNodeWithTag("post-post-79").assertIsDisplayed()
    }
}
