package dev.mmalt

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

class MessageInteractionTest {
    @get:Rule val compose = createComposeRule()

    private val room = ChatChannel("c".repeat(26), ChannelKind.Public, "Room", 200)
    private val directory = Directory(listOf(room), "u".repeat(26), 100)
    private val first = ChatPost("p".repeat(26), room.id, "user", "First", 100)
    private val second = first.copy(id = "a".repeat(26), text = "~another", createdAt = 200)
    private val long = first.copy(text = (1..16).joinToString("\n") { "Text $it" })

    @Test fun firstTapExpandsSecondOpensAndSwipingBypassesTheFold() {
        readMarkdown(long.text)
        val state = ChatState(directory, room, Timeline(listOf(long), 100))
        val prefs = ThemePreferences()
        val threads = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(LocalThemePreferences provides prefs) {
                MaterialTheme { ChatTimeline(state, {}, {}, {}, { threads += it }, {}, {}, null, null) }
            }
        }
        val body = compose.onNodeWithTag("message-body-${long.id}")
        val fold = compose.onNodeWithTag("fold-${long.id}")
        fold.assertTextContains("Показать полностью")
        val y = body.fetchSemanticsNode().boundsInRoot.top
        body.performTouchInput { click() }
        assertEquals(y, body.fetchSemanticsNode().boundsInRoot.top, 1f)
        fold.assertTextContains("Свернуть")
        compose.runOnIdle { assertTrue(threads.isEmpty()) }
        body.performClick()
        compose.runOnIdle { assertEquals(listOf(long.id), threads) }
        compose.onNodeWithTag("timeline").performScrollToIndex(0)
        fold.performClick()
        compose.runOnIdle { prefs.messages(MessageLayout(swipe = RightSwipe.Thread)) }
        body.performTouchInput { swipeRight() }
        fold.assertTextContains("Показать полностью")
        compose.runOnIdle {
            assertEquals(2, threads.size)
            prefs.messages(prefs.layout.copy(expandFirst = false))
        }
        body.performTouchInput { click() }
        fold.assertTextContains("Показать полностью")
        compose.runOnIdle { assertEquals(3, threads.size) }
    }

    @Test fun firstTapPreferenceAndThreadSwipeSurviveRestart() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "gestures-${UUID.randomUUID()}"
        val storage = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val prefs = ThemePreferences(storage)
        try {
            compose.setContent { MaterialTheme { ChatGesturesDialog(prefs) {} } }
            compose.onNodeWithTag("layout-expand-first").performScrollTo().assertIsOn().performClick().assertIsOff()
            compose.onNodeWithTag("layout-swipe-3").performScrollTo().performClick().assertIsSelected()
            compose.runOnIdle {
                val persisted = ThemePreferences(storage).layout
                assertEquals(RightSwipe.Thread, persisted.swipe)
                assertFalse(persisted.expandFirst)
            }
        } finally { context.deleteSharedPreferences(name) }
    }

    @Test fun fragmentCopiesOnlyTheSelectedRange() {
        var result = ""
        compose.setContent { MaterialTheme { MessageFragment("One two three", { result = it }, {}) } }
        val copy = compose.onNodeWithTag("fragment-copy")
        copy.assertIsNotEnabled()
        compose.onNodeWithTag("fragment-text").performClick().performSemanticsAction(SemanticsActions.SetSelection) {
            it(4, 7, false)
        }
        copy.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("two", result) }
    }

    private fun withPostActions(test: (PostActions) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "selection-${UUID.randomUUID()}.db"
        val db = ChatDatabase.open(context, name)
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val source = object : ChatSource {
            override suspend fun directory() = directory
            override suspend fun names(userIds: List<String>) = emptyMap<String, String>()
            override suspend fun posts(channelId: String, before: String?) = PostPage(emptyList(), null)
        }
        val reader = ChatController(scope, source, RoomChatCache(db), {})
        try {
            test(PostActions(reader))
        } finally {
            kotlinx.coroutines.runBlocking { reader.stop() }
            scope.cancel()
            db.close()
            context.deleteDatabase(name)
        }
    }

    // Sample the top padding, clear of text, avatars and rounded corners.
    private fun SemanticsNodeInteraction.rowColor() = captureToImage().toPixelMap().let { it[it.width / 2, 2] }

    @Test fun pressHighlightsOnlyTouchedMessageAndTapOpensWithoutWaiting() = withPostActions { actions ->
        val chat = ChatState(directory, room, Timeline(listOf(second, first), 100))
        val thread = ThreadState(true, room.id, first.id, first,
            listOf(second.copy(rootId = first.id, reply = true)), fetchedAt = 100)
        var inThread by mutableStateOf(false)
        val opened = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(LocalPostActions provides actions) {
                MaterialTheme {
                    Surface {
                        if (inThread) ThreadScreen(thread, directory, {}, {}, { _, _ -> }, { _, _ -> }, {})
                        else ChatTimeline(chat, {}, {}, {}, { opened += it }, {}, {}, null, null)
                    }
                }
            }
        }
        val body = compose.onNodeWithTag("message-body-${first.id}", useUnmergedTree = true)
        val neighbor = compose.onNodeWithTag("message-body-${second.id}", useUnmergedTree = true)
        for (threadOpen in listOf(false, true)) {
            compose.runOnIdle { inThread = threadOpen }
            val before = body.rowColor()
            val untouched = neighbor.rowColor()
            compose.mainClock.autoAdvance = false
            try {
                body.performTouchInput { down(center) }
                compose.mainClock.advanceTimeByFrame()
                compose.waitUntil(1500) { body.rowColor() != before }
                assertEquals(untouched, neighbor.rowColor())
                body.assert(!isSelected())
                compose.onNodeWithTag("message-copy").assertDoesNotExist()
                body.performTouchInput { up() }
                compose.mainClock.advanceTimeByFrame()
                assertEquals(listOf(first.id), opened)
                assertNotEquals(before, body.rowColor())
                compose.mainClock.advanceTimeBy(160)
                compose.waitUntil(1500) { body.rowColor() == before }
                body.assert(!isSelected())
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test fun cancelSwipeAndScrollClearTheMessagePress() {
        val prefs = ThemePreferences().apply { messages(MessageLayout(swipe = RightSwipe.Thread)) }
        var opened = 0
        compose.setContent {
            CompositionLocalProvider(LocalThemePreferences provides prefs) {
                MaterialTheme {
                    Surface {
                        Column(Modifier.height(200.dp).verticalScroll(rememberScrollState())) {
                            Spacer(Modifier.height(56.dp))
                            PostRowContent(first, "Author", "12:00", grouped = false) { opened++ }
                            Spacer(Modifier.height(240.dp))
                        }
                    }
                }
            }
        }
        val body = compose.onNodeWithTag("message-body-${first.id}", useUnmergedTree = true)
        val before = body.rowColor()
        fun press() {
            body.performTouchInput { down(center) }
            compose.mainClock.advanceTimeByFrame()
            compose.waitUntil(1500) { body.rowColor() != before }
        }
        fun assertCleared() {
            compose.mainClock.advanceTimeBy(32)
            compose.waitUntil(1500) { body.rowColor() == before }
        }
        compose.mainClock.autoAdvance = false
        try {
            press()
            body.performTouchInput { cancel() }
            assertCleared()
            assertEquals(0, opened)
            press()
            body.performTouchInput { moveBy(Offset(76.dp.toPx(), 0f)) }
            assertCleared()
            body.performTouchInput { up() }
            assertEquals(1, opened)
            val top = body.fetchSemanticsNode().boundsInRoot.top
            press()
            body.performTouchInput { repeat(2) { moveBy(Offset(0f, -14.dp.toPx())) } }
            assertCleared()
            assertTrue(body.fetchSemanticsNode().boundsInRoot.top < top)
            body.performTouchInput { up() }
            assertEquals(1, opened)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun fastSwipeDoesNotThrowTheMenuUpAndSwipeDownStillClosesIt() = withPostActions { actions ->
        var open by mutableStateOf(true)
        val time = LocalDateTime.of(2025, 1, 7, 17, 4, 31).atZone(ZoneId.systemDefault()).toInstant()
        val post = first.copy(createdAt = time.toEpochMilli())
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                if (open) MaterialTheme { MessageActions(actions, post, "Alex", null) { open = false } }
            }
        }
        val menu = compose.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag("message-copy")))
        val top = menu.fetchSemanticsNode().boundsInRoot.top
        compose.mainClock.autoAdvance = false
        try {
            for (handle in listOf(false, true)) {
                menu.performTouchInput {
                    val start = if (handle) center.copy(y = -24.dp.toPx()) else percentOffset(.5f, .9f)
                    swipe(start, start.copy(y = start.y - height * .8f), 60L)
                }
                repeat(24) {
                    compose.mainClock.advanceTimeByFrame()
                    assertEquals("handle=$handle", top, menu.fetchSemanticsNode().boundsInRoot.top, 2f)
                }
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag("message-timestamp").assertTextEquals("7 Jan 2025 · 17:04:31")
        menu.performTouchInput { swipeDown(durationMillis = 120L) }
        compose.runOnIdle { assertFalse(open) }
    }

    @Test fun fastSwipeStillReachesTheLastActionInATallMenu() {
        compose.setContent {
            MaterialTheme {
                MessageMenuSheet({}) {
                    Text("First action")
                    Spacer(Modifier.height(1100.dp))
                    Text("Last action")
                }
            }
        }
        val menu = compose.onNode(hasScrollAction() and hasAnyDescendant(hasText("First action")))
        val last = compose.onNodeWithText("Last action")
        last.assertIsNotDisplayed()
        menu.performTouchInput { swipeUp(durationMillis = 80L) }
        last.assertIsDisplayed()
    }

    @Test fun holdingAnExternalLinkShowsItsAddressWithoutOpeningThePostOrBrowser() = withPostActions { actions ->
        val post = first.copy(text = "[Documentation](https://example.org/help)")
        readMarkdown(post.text)
        val browser = object : UriHandler {
            override fun openUri(uri: String) = error("Navigation on link hold")
        }
        compose.setContent {
            CompositionLocalProvider(LocalPostActions provides actions, LocalUriHandler provides browser) {
                MaterialTheme {
                    Column(Modifier.height(200.dp)) {
                        Spacer(Modifier.height(48.dp))
                        PostRowContent(post, "Author", "12:00", grouped = false) { error("Thread on link hold") }
                    }
                }
            }
        }
        compose.onNodeWithText("Documentation", useUnmergedTree = true).performTouchInput { longClick() }
        compose.onNodeWithTag("link-address").assertTextEquals("https://example.org/help")
        compose.onNodeWithTag("link-copy").assertIsDisplayed()
        compose.onNodeWithTag("link-cancel").performClick()
        compose.onNodeWithTag("message-copy").assertDoesNotExist()
    }

    @Test fun selectingMoreMessagesSuppressesLinksAndWorksInAThread() = withPostActions { actions ->
        readMarkdown(second.text)
        var inThread by mutableStateOf(false)
        var opened = 0
        val chat = ChatState(directory, room, Timeline(listOf(second, first), 100))
        val thread = ThreadState(true, room.id, first.id, first,
            listOf(second.copy(rootId = first.id, reply = true)), fetchedAt = 100)
        compose.setContent {
            CompositionLocalProvider(LocalPostActions provides actions, LocalChatLink provides { opened++ }) {
                MaterialTheme {
                    if (inThread) ThreadScreen(thread, directory, {}, {}, { _, _ -> }, { _, _ -> }, {},
                        onVisible = {}, onRead = {})
                    else ChatTimeline(chat, {}, {}, {}, { opened++ }, {}, {}, null, null)
                }
            }
        }
        val target = compose.onNodeWithTag("message-body-${first.id}", useUnmergedTree = true)
        val neighbor = compose.onNodeWithTag("message-body-${second.id}", useUnmergedTree = true)
        repeat(2) {
            compose.onNodeWithText("First", useUnmergedTree = true).performTouchInput { longClick() }
            target.assertIsSelected()
            neighbor.assert(!isSelected())
            compose.onNodeWithTag("message-select").performScrollTo().performClick()
            compose.onNodeWithTag("selection-${first.id}").assertIsOn()
            compose.onNodeWithTag("selection-${second.id}").performTouchInput { click() }.assertIsOn()
            compose.onNodeWithTag("selection-cancel").assertTextContains("2", substring = true).performClick()
            compose.onNodeWithTag("selection-copy").assertDoesNotExist()
            target.assert(!isSelected())
            compose.runOnIdle {
                assertEquals(0, opened)
                inThread = true
            }
        }
    }
}
