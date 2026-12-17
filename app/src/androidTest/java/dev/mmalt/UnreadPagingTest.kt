package dev.mmalt

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class UnreadPagingTest {
    @get:Rule val compose = createComposeRule()
    private val channel = ChatChannel("room", ChannelKind.Direct, "Бот", 310)
    private val posts = (310 downTo 1).map { ChatPost("p$it", channel.id, "bot", "Новость $it", it.toLong()) }
    private val latest = Timeline(posts.take(50), 100, "p261")
    private fun window(head: Int) = Timeline(posts.takeLast(head), 100)
    private var state by mutableStateOf(ChatState(
        selected = channel, timeline = latest, unreadStart = ChatBadge(300, 0, 10), unreadWindow = window(60),
    ))
    private var active by mutableStateOf(true)
    private val requests = mutableListOf<String>()
    private val reads = mutableListOf<Pair<String, Boolean>>()
    private val seen = mutableSetOf<String>()

    private fun open() {
        compose.setContent {
            MaterialTheme {
                ChatTimeline(state, {}, {}, {}, {}, onLatest = {
                    state = state.copy(unreadWindow = null, unreadStart = null, locatingUnread = false)
                }, onContinue = {
                    requests += state.displayed.posts.first().id
                    state = state.copy(locatingUnread = true, unreadIssue = false)
                }, onRead = { _, id, manual -> reads += id to manual },
                    onProgress = { rows -> seen += rows.map { it.id } }, active = active)
            }
        }
        compose.onNodeWithTag("new-messages").assertIsDisplayed()
    }

    @Test fun threeHundredUnreadPrefetchForwardWithoutTapsAndKeepTheVisiblePost() {
        open()
        val list = compose.onNodeWithTag("timeline")
        for ((index, head) in (60..260 step 50).withIndex()) {
            compose.runOnIdle { assertEquals(index, requests.size) }
            list.performScrollToIndex(18)
            compose.runOnIdle {
                assertEquals("p$head", requests.last())
                assertTrue(state.locatingUnread)
            }
            list.performScrollToIndex(9)
            compose.mainClock.advanceTimeBy(200)
            compose.runOnIdle {
                assertTrue("p${head - 10}" in seen)
                assertTrue(reads.isEmpty())
                assertEquals(index + 1, requests.size)
                state = if (head == 260) state.copy(timeline = window(310), unreadWindow = null, locatingUnread = false)
                else state.copy(unreadWindow = window(head + 50), locatingUnread = false)
            }
            compose.onNodeWithTag("post-p${head - 10}").assertIsDisplayed()
        }
        compose.runOnIdle { assertEquals(listOf("p60", "p110", "p160", "p210", "p260"), requests) }
        list.performScrollToIndex(4)
        list.performTouchInput { swipeUp() }
        compose.onNodeWithTag("post-p310").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("p310" to true), reads) }
    }

    @Test fun hiddenReaderDoesNotFetchAndFailedContinuationWaitsForExplicitRetry() {
        active = false
        open()
        val list = compose.onNodeWithTag("timeline")
        list.performScrollToIndex(10)
        compose.runOnIdle {
            assertTrue(requests.isEmpty())
            assertTrue(seen.isEmpty())
            active = true
        }
        compose.runOnIdle {
            assertEquals(listOf("p60"), requests)
            state = state.copy(locatingUnread = false, unreadIssue = true)
        }
        list.performScrollToIndex(0)
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle {
            assertTrue(reads.isEmpty())
            assertEquals(1, requests.size)
        }
        compose.onNodeWithText("Загрузить непрочитанные ещё раз").performClick()
        compose.runOnIdle { assertEquals(listOf("p60", "p60"), requests) }
        compose.onNodeWithTag("latest").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle { assertTrue(reads.isEmpty()) }
    }
}
