package dev.mmalt

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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

    @Test fun lastReplyFollowsRealSoftKeyboardAndSendDismissesItBeforeServerAck() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val ack = CompletableDeferred<String>()
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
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
