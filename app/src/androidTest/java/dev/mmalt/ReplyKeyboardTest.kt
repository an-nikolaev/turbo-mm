package dev.mmalt

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ReplyKeyboardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val cache = object : FeatureCache {
        override suspend fun read(key: String): String? = null
        override suspend fun write(key: String, data: String) {}
        override suspend fun remove(key: String) {}
    }

    @Test fun multilineDraftKeepsLastPostAboveComposer() = resizeDraft(inThread = false)

    @Test fun multilineDraftKeepsLastReplyAboveComposer() = resizeDraft(inThread = true)

    @Test fun multilineDraftKeepsLinkedLastReplyAboveComposer() = resizeDraft(inThread = true, linkToLast = true)

    @Test fun shortThreadGrowsAsOneBlockAboveInputFromTheFirstReply() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("Unexpected send") }, {})
        val room = ChatChannel("room", ChannelKind.Public, "Chat", 1)
        val root = ChatPost("root", room.id, "peer", "Question", 1)
        val target = MessageTarget(room.id, root.id)
        val thread = mutableStateOf(ThreadState(true, room.id, root.id, root, fetchedAt = 100))
        fun bounds(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        fun answer(index: Int) = ChatPost("a$index", room.id, "peer", "Answer $index", index + 1L,
            reply = true, rootId = root.id)
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalComposer provides composer, LocalStrings provides UiStrings.English) {
                        Box(Modifier.safeDrawingPadding()) {
                            ThreadScreen(thread.value, Directory(listOf(room), "me"), {}, {}, { _, _ -> }, { _, _ -> }, {})
                        }
                    }
                }
            }
            val draft = compose.runOnIdle { composer.open(target) }
            compose.waitUntil(5000) { !draft.value.loading }
            compose.onNodeWithText("No replies yet").assertDoesNotExist()
            val initial = bounds("thread-original")
            // Use the centre of the 48 dp touch target. The visible button is shorter.
            assertEquals(with(compose.density) { (8.dp + 24.dp).toPx() },
                bounds("thread-detail").bottom - initial.center.y, 2f)
            compose.runOnIdle { thread.value = thread.value.copy(replies = listOf(answer(1))) }
            val first = bounds("message-body-a1")
            assertTrue(bounds("thread-original").top < initial.top)
            assertTrue(bounds("thread-original").bottom < first.top)
            compose.runOnIdle { thread.value = thread.value.copy(replies = listOf(answer(1), answer(2))) }
            val second = bounds("message-body-a2")
            assertEquals(first.bottom, second.bottom, 2f)
            // Both message rows include their own vertical padding.
            assertEquals(second.top, bounds("message-body-a1").bottom, 1f)
            val before = bounds("message-input").top
            compose.runOnIdle { composer.edit(target, "First\nSecond\nThird") }
            compose.onNodeWithTag("message-input").assertTextContains("First\nSecond\nThird")
            val delta = before - bounds("message-input").top
            assertTrue(delta > 0)
            assertEquals(delta, second.bottom - bounds("message-body-a2").bottom, 3f)
            compose.onNodeWithTag("thread-latest").assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }

    private fun resizeDraft(inThread: Boolean, linkToLast: Boolean = false) {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("Unexpected send") }, {})
        val room = ChatChannel("room", ChannelKind.Public, "Chat", 1)
        val directory = Directory(listOf(room), "me", 1)
        val root = ChatPost("root", room.id, "peer", "Topic", 1)
        val target = MessageTarget(room.id, if (inThread) root.id else "")
        val posts = List(40) {
            ChatPost("p$it", room.id, "peer", "Line $it", 2L + it, reply = inThread, rootId = target.rootId)
        }
        val input = compose.onNodeWithTag("message-input")
        val last = compose.onNodeWithText("Line 39")
        fun top(node: SemanticsNodeInteraction) = node.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        fun edit(text: String) {
            compose.runOnIdle { composer.edit(target, text) }
            input.assertTextContains(text)
        }
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalComposer provides composer) {
                        if (inThread) ThreadScreen(
                            ThreadState(true, room.id, root.id, root, posts, fetchedAt = 100,
                                focusReply = if (linkToLast) posts.last().id else null),
                            directory, {}, {}, { _, _ -> }, { _, _ -> }, {},
                        ) else ChatScreen(
                            ChatState(directory, room, Timeline(posts.asReversed(), 100)),
                            {}, {}, {}, {}, {},
                        )
                    }
                }
            }
            val draft = compose.runOnIdle { composer.open(target) }
            compose.waitUntil(5000) { !draft.value.loading }
            val list = compose.onNodeWithTag(if (inThread) "thread-detail" else "timeline")
            if (linkToLast) compose.onNodeWithTag("focused-reply").assertIsDisplayed()
            else if (inThread) list.performScrollToIndex(posts.size + 1)
            // Grow a draft without focusing the field, e.g. with a hardware keyboard.
            edit("One")
            val inputY = top(input)
            val messageY = top(last)
            edit("One\nTwo\nThree\nFour")
            assertTrue(top(input) < inputY)
            assertEquals(inputY - top(input), messageY - top(last), 3f)
            compose.onNodeWithTag(if (inThread) "thread-latest" else "latest").assertDoesNotExist()
            edit("One")
            assertEquals(messageY, top(last), 3f)

            list.performScrollToIndex(if (inThread) 14 else posts.lastIndex - 12)
            val history = compose.onNodeWithText("Line 12")
            val historyY = top(history)
            edit("One\nTwo\nThree")
            // History stays anchored to the top in a thread, to the bottom in a channel.
            assertEquals(if (inThread) 0f else inputY - top(input), historyY - top(history), 3f)
        } finally {
            scope.cancel()
        }
    }

    @Test fun lastReplyFollowsRealSoftKeyboardAndSendDismissesItBeforeServerAck() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val ack = CompletableDeferred<String>()
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> ack.await() }, {})
        val room = ChatChannel("room", ChannelKind.Public, "Тест", 1)
        val root = ChatPost("root", room.id, "peer", "Вопрос", 1)
        val replies = List(30) { ChatPost("r$it", room.id, "peer", "Ответ $it", it + 2L, reply = true, rootId = root.id) }
        val thread = ThreadState(true, room.id, root.id, root, replies, fetchedAt = 100)
        val input = compose.onNodeWithTag("message-input")
        val last = compose.onNodeWithText("Ответ 29")
        val activity = compose.activity
        fun keyboardVisible() = compose.runOnUiThread {
            ViewCompat.getRootWindowInsets(activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        fun top(node: SemanticsNodeInteraction) = node.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        try {
            compose.runOnUiThread {
                activity.enableEdgeToEdge()
                @Suppress("DEPRECATION")
                activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalComposer provides composer) {
                        Box(Modifier.safeDrawingPadding()) {
                            ThreadScreen(thread, Directory(listOf(room), "me"), {}, {}, { _, _ -> }, { _, _ -> }, {})
                        }
                    }
                }
            }
            val draft = compose.runOnIdle { composer.open(MessageTarget(room.id, root.id)) }
            compose.waitUntil(5000) { !draft.value.loading }
            compose.onNodeWithTag("thread-detail").performScrollToIndex(31)
            val messageY = top(last)
            val inputY = top(input)
            input.performTouchInput { click() }
            compose.waitUntil(5000) { keyboardVisible() && top(input) < inputY - 40 }
            input.performTextInput("Тест")
            compose.waitForIdle()
            assertEquals(inputY - top(input), messageY - top(last), 4f)
            input.performTextInput("\nМногострочный\nответ")
            assertEquals(inputY - top(input), messageY - top(last), 4f)
            compose.onNodeWithTag("send-message").performTouchInput { click() }
            compose.waitUntil(5000) { !keyboardVisible() }
            input.assertIsNotFocused()
            assertTrue(draft.value.sending)
        } finally {
            ack.cancel()
            scope.cancel()
        }
    }
}
