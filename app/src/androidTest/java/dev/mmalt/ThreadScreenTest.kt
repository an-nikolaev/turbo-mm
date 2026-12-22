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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ThreadScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun startsAtFirstUnreadAndReportsFullyVisibleRepliesBeforeTheEnd() {
        val room = ChatChannel("room", ChannelKind.Public, "Чат", 1)
        val directory = Directory(listOf(room), "me", 1)
        val root = ChatPost("root", room.id, "me", "Тема", 10)
        val replies = List(60) {
            ChatPost("reply-$it", room.id, "me", "Реплика $it", it + 20L, reply = true, rootId = root.id)
        }
        val view = ThreadState(
            true, room.id, root.id, root, replies, fetchedAt = 100,
            firstUnreadId = replies[25].id, readThrough = replies.last().createdAt,
        )
        var visible = IntRange.EMPTY
        val reads = mutableListOf<IntRange>()
        compose.setContent {
            MaterialTheme {
                ThreadScreen(view, directory, {}, {}, { _, _ -> }, { _, _ -> }, {},
                    onVisible = { visible = it }, onRead = { reads += visible })
            }
        }
        compose.onNodeWithText("Реплика 25").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(500)
        compose.waitUntil(timeoutMillis = 3_000) { reads.isNotEmpty() }
        compose.runOnIdle { assertTrue(34 in reads.first() && 0 !in reads.first()) }
        compose.onNodeWithTag("thread-detail").performScrollToIndex(61)
        compose.onNodeWithText("Реплика 59").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(500)
        compose.waitUntil(timeoutMillis = 3_000) { reads.any { 0 in it } }
    }

    @Test fun linkedReplyScrollsHighlightsAndNeverSendsRead() {
        val room = ChatChannel("room", ChannelKind.Public, "Чат", 1)
        val directory = Directory(listOf(room), "me", 1)
        val root = ChatPost("root", room.id, "me", "Тема", 10)
        val replies = List(60) {
            ChatPost("reply-$it", room.id, "me", "Реплика $it", it + 20L, reply = true, rootId = root.id)
        }
        val view = ThreadState(true, room.id, root.id, root, replies, fetchedAt = 100,
            focusReply = replies[35].id, readThrough = replies.last().createdAt)
        compose.setContent {
            MaterialTheme {
                ThreadScreen(view, directory, {}, {}, { _, _ -> }, { _, _ -> }, {},
                    onRead = { error("A linked reply is a context view") })
            }
        }
        compose.onNodeWithTag("focused-reply").assertIsDisplayed()
        compose.onNodeWithText("Реплика 35").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(500)
    }

    @Test fun openingASearchPreviewPositionsTheFocusedReplyWhenItsThreadArrives() {
        val room = ChatChannel("room", ChannelKind.Public, "Chat", 1)
        val directory = Directory(listOf(room), "me", 1)
        val root = ChatPost("root", room.id, "me", "Topic", 10)
        val replies = List(60) {
            ChatPost("reply-$it", room.id, "me", "Reply $it", it + 20L, reply = true, rootId = root.id)
        }
        val hit = replies[35]
        var view by mutableStateOf(ThreadState(
            true, room.id, root.id, replies = listOf(hit), fetchedAt = 100, refreshing = true, focusReply = hit.id,
        ))
        compose.setContent {
            MaterialTheme {
                ThreadScreen(view, directory, {}, {}, { _, _ -> }, { _, _ -> }, {},
                    onRead = { error("A linked reply is a context view") })
            }
        }
        compose.onNodeWithTag("focused-reply").assertIsDisplayed()
        compose.runOnIdle { view = view.copy(root = root, replies = replies, refreshing = false) }
        compose.onNodeWithTag("focused-reply").assertIsDisplayed()
        compose.onNodeWithText(hit.text).assertIsDisplayed()
    }

    @Test fun deepListRestoresScrollAndReportsVisibleRowsAfterBack() {
        val room = ChatChannel("room", ChannelKind.Public, "Чат", 1)
        val directory = Directory(listOf(room), "me", 1)
        val roots = List(250) { ThreadEntry(ChatPost("root-$it", room.id, "me", "Сообщение $it", 10)) }
        val first = ThreadState(visible = true, entries = roots, fetchedAt = 100)
        var state by mutableStateOf(first)
        var visible = IntRange.EMPTY
        compose.setContent {
            MaterialTheme {
                ThreadScreen(state, directory, onBack = { state = first }, onRefresh = {},
                    onOpen = { channel, id -> state = ThreadState(true, channel, id, roots[225].post) },
                    onOriginal = { _, _ -> }, onMore = {}, onVisible = { visible = it })
            }
        }
        compose.onNodeWithTag("thread-list").performScrollToIndex(225)
        compose.runOnIdle { assertTrue(225 in visible) }
        compose.onNodeWithTag("thread-root-225").performClick()
        compose.onNodeWithTag("thread-back").performClick()
        compose.onNodeWithTag("thread-root-225").assertIsDisplayed()
    }

    @Test fun openingThreadFromChannelHidesTheReplyMarker() {
        val room = ChatChannel("room", ChannelKind.Public, "Чат", 1)
        val directory = Directory(listOf(room), "me", 1)
        val root = ChatPost("root", room.id, "me", "Тема", 10, replyCount = 1)
        val reply = ChatPost("response", room.id, "me", "Реплика", 20, reply = true, rootId = root.id)
        val chat = ChatState(directory, room, Timeline(listOf(reply), 100))
        val thread = ThreadState(true, room.id, root.id, root, listOf(reply), fetchedAt = 100)
        var opened by mutableStateOf<String?>(null)
        compose.setContent {
            MaterialTheme {
                if (opened == root.id) ThreadScreen(thread, directory, {}, {}, { _, _ -> }, { _, _ -> }, {})
                else ChatTimeline(chat, {}, {}, {}, { opened = it }, {}, {}, null, null)
            }
        }
        val marker = compose.onNodeWithText("↳ Ответ", useUnmergedTree = true)
        marker.assertIsDisplayed()
        compose.onNodeWithTag("replies-${reply.id}").performClick()
        compose.onNodeWithTag("thread-detail").assertIsDisplayed()
        compose.onNodeWithText(reply.text).assertIsDisplayed()
        marker.assertDoesNotExist()
    }

    @Test fun imageOnlyPreviewOpensThreadAndJumpUsesRootRatherThanReply() {
        val room = ChatChannel("room", ChannelKind.Public, "Чат", 1)
        val directory = Directory(listOf(room), "me", 1)
        val root = ChatPost("root", room.id, "me", "", 10, imageIds = listOf("file"), replyCount = 1)
        val reply = ChatPost("response", room.id, "me", "Ответ в треде", 20, reply = true, rootId = root.id)
        val first = ThreadState(visible = true, entries = listOf(ThreadEntry(root)), fetchedAt = 100)
        var state by mutableStateOf(first)
        var jumped: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme {
                ThreadScreen(state, directory, onBack = { state = first }, onRefresh = {},
                    onOpen = { channel, id ->
                        state = ThreadState(true, channel, id, root, listOf(reply), refreshing = true)
                    },
                    onOriginal = { channel, id -> jumped = channel to id }, onMore = {})
            }
        }
        compose.onNodeWithText("Вы · Изображение").assertIsDisplayed()
        compose.onNodeWithTag("thread-root").performClick()
        compose.onNodeWithText("Ответ в треде").assertIsDisplayed()
        compose.onNodeWithTag("thread-original").performClick()
        compose.runOnIdle { assertEquals(room.id to root.id, jumped) }
        compose.onNodeWithTag("thread-back").performClick()
        compose.onNodeWithTag("thread-list").assertIsDisplayed()
    }
}
