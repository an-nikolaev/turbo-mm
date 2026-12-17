package dev.mmalt

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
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
            compose.setContent { MaterialTheme { MessageLayoutDialog(prefs) {} } }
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

    @Test fun selectingMoreMessagesSuppressesLinksAndWorksInAThread() {
        readMarkdown(second.text)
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
        val actions = PostActions(reader)
        var inThread by mutableStateOf(false)
        var opened = 0
        val chat = ChatState(directory, room, Timeline(listOf(second, first), 100))
        val thread = ThreadState(true, room.id, first.id, first,
            listOf(second.copy(rootId = first.id, reply = true)), fetchedAt = 100)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalPostActions provides actions, LocalChatLink provides { opened++ }) {
                    MaterialTheme {
                        if (inThread) ThreadScreen(thread, directory, {}, {}, { _, _ -> }, { _, _ -> }, {},
                            onVisible = {}, onRead = {})
                        else ChatTimeline(chat, {}, {}, {}, { opened++ }, {}, {}, null, null)
                    }
                }
            }
            repeat(2) {
                compose.onNodeWithText("First", useUnmergedTree = true).performTouchInput { longClick() }
                compose.onNodeWithTag("message-select").performScrollTo().performClick()
                compose.onNodeWithTag("selection-${first.id}").assertIsOn()
                compose.onNodeWithTag("selection-${second.id}").performTouchInput { click() }.assertIsOn()
                compose.onNodeWithTag("selection-cancel").assertTextContains("2", substring = true).performClick()
                compose.onNodeWithTag("selection-copy").assertDoesNotExist()
                compose.runOnIdle {
                    assertEquals(0, opened)
                    inThread = true
                }
            }
        } finally {
            kotlinx.coroutines.runBlocking { reader.stop() }
            scope.cancel()
            db.close()
            context.deleteDatabase(name)
        }
    }
}
