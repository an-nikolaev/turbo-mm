package dev.mmalt

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MessageFoldsTest {
    @get:Rule val compose = createComposeRule()

    private val room = ChatChannel("room", ChannelKind.Public, "Канал", 200)
    private val directory = Directory(listOf(room), "me", 100)
    private val text = (1..13).joinToString("\n") { "Строка $it" }
    private val long = ChatPost("long", room.id, "peer", text, 100)

    private fun top() = compose.onNodeWithTag("message-body-long")
        .assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top

    @Test fun largeFoldMeasuresTheTailOnlyOnDemandAndKeepsTheTopInPlace() {
        val message = (1..300).joinToString("\n") { "Synthetic log entry $it" }
        readMarkdown(message)
        val state = ChatState(directory = directory, selected = room,
            timeline = Timeline(listOf(long.copy(text = message)), 100))
        compose.setContent {
            MaterialTheme { ChatTimeline(state, {}, {}, {}, {}, {}, {}, null, null) }
        }
        val fold = compose.onNodeWithTag("fold-long")
        val tail = compose.onNodeWithText("Synthetic log entry 300", substring = true)
        fold.assertIsDisplayed()
        tail.assertDoesNotExist()
        val y = top()
        fold.performClick()
        tail.assertExists()
        assertEquals(y, top(), 1f)
        compose.onNodeWithTag("timeline").performScrollToIndex(0)
        fold.performClick()
        tail.assertDoesNotExist()
    }

    @Test fun foldedQuoteFadesIntoTheActualBackgroundAndExpandsWithoutAMask() {
        val quote = long.copy(text = (1..13).joinToString("\n") { "> Line $it" })
        readMarkdown(quote.text)
        val night = mutableStateOf(false)
        compose.setContent {
            val scheme = if (night.value) darkColorScheme(primary = Color.White) else lightColorScheme(primary = Color.Black)
            MaterialTheme(colorScheme = scheme) {
                val list = rememberLazyListState()
                Box(Modifier.background(if (night.value) Color.Black else Color.White).testTag("sample")) {
                    CollapsibleMessage(quote, remember { MessageFolds(list) })
                }
            }
        }
        val sample = compose.onNodeWithTag("sample")
        val button = compose.onNodeWithTag("fold-long")
        for (dark in listOf(false, true)) {
            compose.runOnIdle { night.value = dark }
            val edge = button.fetchSemanticsNode().boundsInRoot.top - sample.fetchSemanticsNode().boundsInRoot.top
            // The solid left edge of a quote gives a stable sample independent of the font.
            val y = (edge * .98f).toInt()
            val folded = sample.captureToImage().toPixelMap()
            val plain = folded[1, y / 2].red
            val faded = folded[1, y].red
            assertTrue(if (dark) faded < plain - .25f else faded > plain + .25f)
            button.performClick()
            assertEquals(plain, sample.captureToImage().toPixelMap()[1, y].red, .05f)
            button.performClick()
        }
    }

    @Test fun shortConversationReadsTheVisibleFoldAndKeepsUnusedSpaceAbove() {
        readMarkdown(text)
        val badge = ChatBadge(unread = 1, lastViewedAt = 90)
        val state = mutableStateOf(ChatState(directory = directory, selected = room,
            timeline = Timeline(listOf(long), 100), unreadStart = badge))
        val reads = mutableListOf<Pair<String, Boolean>>()
        val threads = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                ChatTimeline(state.value, {}, {}, {}, { threads += it }, {}, {},
                    onRead = { _, id, manual -> reads += id to manual },
                    onProgress = { rows ->
                        val before = state.value
                        before.timeline.advance(badge, before.positions[room.id], rows)?.let {
                            state.value = before.copy(positions = mapOf(room.id to it))
                        }
                    })
            }
        }
        val button = compose.onNodeWithTag("fold-long")
        button.assertIsDisplayed().assertTextContains("Показать полностью")
        compose.waitUntil(3000) { reads.isNotEmpty() }
        compose.runOnIdle { assertEquals(listOf(long.id to false), reads) }
        val y = top()
        assertTrue(y > 0f)
        button.performTouchInput { click() }
        assertEquals(y, top(), 1f)
        compose.onNodeWithTag("timeline").performScrollToIndex(0)
        button.assertIsDisplayed().assertTextContains("Свернуть")
        button.performClick()
        button.assertIsDisplayed().assertTextContains("Показать полностью")
        compose.runOnIdle { assertTrue(threads.isEmpty()) }
    }

    @Test fun partlyVisibleFoldAtTheEndNeedsTheRestOfTheCard() {
        readMarkdown(text)
        val state = ChatState(directory = directory, selected = room, timeline = Timeline(listOf(long), 100))
        val seen = mutableSetOf<String>()
        val small = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                Box(if (small.value) Modifier.height(150.dp) else Modifier) {
                    ChatTimeline(state, {}, {}, {}, {}, {}, {}, null, { seen += it.map { row -> row.id } })
                }
            }
        }
        compose.onNodeWithTag("fold-long").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(650)
        compose.runOnIdle {
            assertTrue(seen.isEmpty())
            small.value = false
        }
        compose.waitUntil(3000) { long.id in seen }
        compose.onNodeWithTag("fold-long").assertTextContains("Показать полностью")
    }

    @Test fun markdownInHistoryExpandsDownAndRetainsItsStateWhileOffscreen() {
        val message = "**Начало**\n\n> Цитата\n\n" + (1..40).joinToString("\n") { "Строка $it" }
        readMarkdown(message)
        val rows = List(90) { index ->
            if (index == 10) long.copy(text = message)
            else long.copy(id = "p$index", text = "Рядом", createdAt = 110L - index)
        }
        val state = ChatState(directory = directory, selected = room, timeline = Timeline(rows, 150))
        compose.setContent {
            MaterialTheme { ChatTimeline(state, {}, {}, {}, {}, {}, {}, null, null) }
        }
        val list = compose.onNodeWithTag("timeline")
        val button = compose.onNodeWithTag("fold-long")
        list.performScrollToIndex(6)
        compose.onNodeWithTag("markdown-quote").assertIsDisplayed()
        val y = top()
        assertTrue(y > 0f)
        button.assertIsDisplayed().performClick()
        assertEquals(y, top(), 1f)
        compose.onNodeWithText("Начало").assertIsDisplayed()
        list.performScrollToIndex(75)
        list.performScrollToIndex(10)
        button.assertTextContains("Свернуть").performClick()
        button.assertTextContains("Показать полностью")
    }

    @Test fun threadReadsAFullyVisibleFoldedReplyAndExpandsDown() {
        readMarkdown(text)
        val root = long.copy(id = "origin", text = "Вопрос", createdAt = 10)
        val reply = long.copy(rootId = root.id, reply = true)
        val view = ThreadState(
            true, room.id, root.id, root, listOf(reply), fetchedAt = 101, firstUnreadId = reply.id,
            readThrough = reply.createdAt,
        )
        val reads = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                ThreadScreen(view, directory, {}, {}, { _, _ -> }, { _, _ -> }, {}, onRead = { reads += it })
            }
        }
        compose.onNodeWithTag("fold-long").assertIsDisplayed().assertTextContains("Показать полностью")
        compose.mainClock.advanceTimeBy(650)
        compose.waitUntil(3000) { root.id in reads }
        val y = top()
        compose.onNodeWithTag("fold-long").performClick()
        assertEquals(y, top(), 1f)
        compose.onNodeWithTag("thread-detail").performScrollToIndex(2)
        compose.mainClock.advanceTimeBy(650)
        compose.waitUntil(3000) { reads.isNotEmpty() }
        compose.runOnIdle { assertTrue(reads.all { it == root.id }) }
    }

    @Test fun shorteningAnExpandedThreadRootReleasesTheAnchor() {
        readMarkdown(text)
        val view = mutableStateOf(ThreadState(true, room.id, long.id, long, fetchedAt = 101))
        compose.setContent {
            MaterialTheme {
                ThreadScreen(view.value, directory, {}, {}, { _, _ -> }, { _, _ -> }, {})
            }
        }
        val y = top()
        compose.onNodeWithTag("fold-long").performClick()
        assertEquals(y, top(), 1f)
        val changed = text.replace("13", "14")
        readMarkdown(changed)
        compose.runOnIdle { view.value = view.value.copy(root = long.copy(text = changed)) }
        assertEquals(y, top(), 1f)
        val replies = List(4) { long.copy(id = "answer$it", text = "Ответ $it", reply = true, rootId = long.id) }
        compose.runOnIdle {
            view.value = view.value.copy(root = long.copy(text = "Короткий вопрос", edited = true), replies = replies)
        }
        compose.onNodeWithText("Ответ 3").assertIsDisplayed()
        compose.onNodeWithText("Короткий вопрос", substring = true).assertIsDisplayed()
        // The fold control is composed for measurement, but only placed for overflowing content.
        compose.onNodeWithTag("fold-long").assertIsNotDisplayed()
        compose.onNodeWithTag("thread-latest").assertDoesNotExist()
        assertTrue(compose.onNodeWithTag("thread-detail").fetchSemanticsNode().boundsInRoot.top < top())
    }

    @Test fun threadReadsTheVisibleRangeIncludingAFold() = checkSplitThread("a", 2)

    @Test fun threadCanStartReadingAtTheFold() = checkSplitThread("long", 1)

    @Test fun previousFoldDoesNotHideTheNextUnreadReply() = checkSplitThread("c", 0)

    private fun checkSplitThread(firstUnread: String, expected: Int) {
        readMarkdown(text)
        val reply = long.copy(rootId = "root", reply = true)
        val replies = listOf(
            reply.copy(id = "a", text = "До", createdAt = 80),
            reply,
            reply.copy(id = "c", text = "После", createdAt = 120),
        )
        val view = ThreadState(
            true, room.id, reply.rootId, replies = replies, fetchedAt = 150,
            firstUnreadId = firstUnread, readThrough = replies.last().createdAt,
        )
        var visible = IntRange.EMPTY
        val reads = mutableListOf<IntRange>()
        compose.setContent {
            MaterialTheme {
                ThreadScreen(view, directory, {}, {}, { _, _ -> }, { _, _ -> }, {},
                    onVisible = { visible = it }, onRead = { reads += visible })
            }
        }
        compose.onNodeWithTag("fold-long").assertIsDisplayed()
        compose.onNodeWithText("До").assertIsDisplayed()
        compose.onNodeWithText("После").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(650)
        compose.waitUntil(3000) { reads.isNotEmpty() }
        compose.runOnIdle {
            assertEquals(0..expected, reads.first())
        }
    }

    @Test fun tappingTextOpensANewThreadButChannelLinkHandlesItsOwnTap() {
        val plain = long.copy(text = "Без ответов")
        val linked = long.copy(id = "link", text = "~another", createdAt = 90)
        readMarkdown(linked.text)
        val state = ChatState(directory = directory, selected = room, timeline = Timeline(listOf(plain, linked), 100))
        val threads = mutableListOf<String>()
        val links = mutableListOf<ChatLink>()
        compose.setContent {
            CompositionLocalProvider(LocalChatLink provides { links += it }) {
                MaterialTheme { ChatTimeline(state, {}, {}, {}, { threads += it }, {}, {}, null, null) }
            }
        }
        compose.onNodeWithText(plain.text).performTouchInput { click() }
        compose.onNodeWithText(linked.text).performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf(plain.id), threads)
            assertEquals(listOf(ChatLink.Channel("another")), links)
        }
    }
}
