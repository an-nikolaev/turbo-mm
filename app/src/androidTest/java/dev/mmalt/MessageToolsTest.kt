package dev.mmalt

import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.IOException

class MessageToolsTest {
    @get:Rule val compose = createComposeRule()
    private val user = "u".repeat(26)
    private val id = "p".repeat(26)
    private val channel = "c".repeat(26)
    private val post = ChatPost(id, channel, user, "Исходный текст", 10)

    private fun checkFormatting(tag: String, prefix: String) {
        val field = compose.onNodeWithTag(tag)
        val toggle = compose.onNodeWithTag("format-toggle")
        val bar = compose.onNodeWithTag("format-bar")
        val start = prefix.length
        field.performClick().performTextInputSelection(TextRange(start, start + 5))
        bar.assertDoesNotExist()
        toggle.performClick()
        val fieldBounds = field.assertIsFocused().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val barBounds = bar.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val minHeight = with(compose.density) { 48.dp.roundToPx() }
        val dimensions = "field=$fieldBounds bar=$barBounds min=$minHeight offset=$start"
        // BasicTextField exposes the editable line inside 12 dp of padding on each side.
        val inset = if (tag == "message-input") with(compose.density) { 12.dp.roundToPx() } else 0
        assertTrue(dimensions, fieldBounds.height + 2 * inset >= minHeight)
        assertTrue(dimensions, barBounds.height >= minHeight)
        assertTrue(dimensions, barBounds.top >= fieldBounds.bottom + inset)
        fun checkStyle(style: String, marker: String) {
            compose.onNodeWithTag("format-$style").assertIsDisplayed().performClick()
            field.assertIsFocused().assertTextContains("$prefix${marker}слово$marker!")
            val offset = start + marker.length
            assertEquals(TextRange(offset, offset + 5),
                field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        }
        checkStyle("Bold", "**")
        checkStyle("Italic", "***")
        checkStyle("Italic", "**")
        toggle.performClick()
        bar.assertDoesNotExist()
        field.assertIsFocused()
    }

    @Test fun formattingStaysBelowTheSelectionInChannelsAndThreads() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("No send expected") }, {})
        var root by mutableStateOf("")
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalComposer provides composer) {
                        // On a short landscape screen the header can leave only 90 dp above the IME.
                        Box(Modifier.height(if (root.isEmpty()) 90.dp else 220.dp).consumeWindowInsets(WindowInsets.ime)) {
                            MessageInput(channel, root)
                        }
                    }
                }
            }
            for (thread in listOf("", id)) {
                val draft = compose.runOnIdle { root = thread; composer.open(MessageTarget(channel, thread)) }
                compose.waitUntil(5000) { !draft.value.loading }
                val prefix = if (thread.isEmpty()) "Это " else "Строка\n".repeat(7)
                compose.onNodeWithTag("message-input").performTextInput(prefix + "слово!")
                checkFormatting("message-input", prefix)
                assertEquals(prefix + "**слово**!", draft.value.text)
            }
        } finally {
            scope.cancel()
        }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun editRequestsSentenceCapitalizationFromTheKeyboard() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Direct, "Test", 10)), user)
        val editor = PostEditor(scope, MattermostEdits("fake") {
            JSONObject().put("id", id).put("user_id", user).put("channel_id", channel)
                .put("message", "One. ").toString()
        }, Dispatchers.IO, {}) { _, _ -> error("No save expected") }
        val flags = java.util.concurrent.atomic.AtomicInteger(-1)
        try {
            compose.setContent {
                InterceptPlatformTextInput(interceptor = { request, _ ->
                    val info = EditorInfo()
                    request.createInputConnection(info)
                    flags.set(info.inputType)
                    awaitCancellation()
                }) { MaterialTheme { EditPostDialog(editor, directory) } }
            }
            compose.runOnIdle { editor.open(post, user) }
            compose.waitUntil(5000) { editor.state.value?.original != null }
            compose.onNodeWithTag("edit-text").performClick().assertIsFocused()
            compose.waitUntil(5000) { flags.get() >= 0 }
            assertTrue(flags.get() and InputType.TYPE_TEXT_FLAG_CAP_SENTENCES != 0)
            assertEquals("One. ", editor.state.value?.text)
        } finally {
            scope.cancel()
        }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun fullScreenEditorKeepsSaveAboveTheFieldAndCancelsWithoutWriting() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Direct, "Test", 10)), user)
        val api = MattermostEdits("fake") { request ->
            assertEquals("GET", request.method)
            JSONObject().put("id", id).put("channel_id", channel).put("user_id", user)
                .put("message", "Short").toString()
        }
        val editor = PostEditor(scope, api, Dispatchers.IO, {}) { _, _ -> fail("Unexpected save") }
        try {
            compose.setContent {
                Box(Modifier.fillMaxSize().testTag("edit-host"))
                // Compare against the host window without a device-specific keyboard height.
                InterceptPlatformTextInput(interceptor = { _, _ -> awaitCancellation() }) {
                    MaterialTheme { EditPostDialog(editor, directory) }
                }
            }
            compose.runOnIdle { editor.open(post, user) }
            compose.waitUntil(5000) { editor.state.value?.original != null }
            fun bounds(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val host = bounds("edit-host")
            val screen = bounds("edit-screen")
            val field = bounds("edit-text")
            assertTrue("screen=$screen host=$host", screen.width >= host.width && screen.height >= host.height)
            assertTrue("field=$field screen=$screen", field.width > screen.width * .8f && field.height > screen.height * .5f)
            assertTrue(bounds("edit-save").bottom <= field.top)
            assertTrue(bounds("edit-actions").top >= field.bottom)
            compose.onNodeWithTag("edit-text").assertIsFocused().performTextReplacement("Not saved")
            compose.onNodeWithTag("edit-save").assertIsEnabled()
            compose.onNodeWithTag("edit-cancel").performClick()
            compose.onNodeWithTag("edit-screen").assertDoesNotExist()
            assertNull(editor.state.value)
        } finally {
            scope.cancel()
        }
    }

    @Test fun longEditKeepsFormattingVisibleBelowTheField() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Direct, "Тест", 10)), user)
        val prefix = "Длинный текст\n".repeat(30)
        val editor = PostEditor(scope, MattermostEdits("fake") {
            JSONObject().put("id", id).put("user_id", user).put("channel_id", channel)
                .put("message", prefix + "слово!").toString()
        }, Dispatchers.IO, {}) { _, _ -> error("No save expected") }
        try {
            compose.setContent { MaterialTheme { EditPostDialog(editor, directory) } }
            compose.runOnIdle { editor.open(post, user) }
            compose.waitUntil(5000) { editor.state.value?.original != null }
            checkFormatting("edit-text", prefix)
            assertEquals(prefix + "**слово**!", editor.state.value?.text)
            compose.onNodeWithTag("edit-save").assertIsDisplayed().assertIsEnabled()
        } finally {
            scope.cancel()
        }
    }

    @Test fun quickBarSupportsDirectReactionAndTheFullPicker() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val api = MattermostReactions("fake") { req ->
            Buffer().also { req.body!!.writeTo(it) }.readUtf8()
        }
        val reader = ReactionReader(scope, api, {})
        var picker by mutableStateOf(false)
        var dismissed = 0
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalReactions provides reader, LocalReactionUser provides user) {
                        QuickReactionBar(post, { picker = true }, { dismissed++ })
                        if (picker) ReactionPicker(post) { picker = false }
                    }
                }
            }
            compose.onNodeWithTag("frequent-fire").assertIsNotSelected().performClick()
            compose.waitUntil(5000) { reader.frequent.names.value.first() == "fire" }
            compose.runOnIdle { assertEquals(1, dismissed) }
            compose.onNodeWithTag("frequent-fire").assertIsSelected()
            compose.onNodeWithTag("message-react").performClick()
            compose.onNodeWithText("Выберите реакцию").assertIsDisplayed()
            compose.onNodeWithTag("quick-heart").performClick()
            compose.waitUntil(5000) { reader.frequent.names.value.first() == "heart" }
            compose.onNodeWithTag("frequent-heart").assertIsSelected()
        } finally {
            scope.cancel()
        }
    }

    @Test fun editDialogKeepsInputUntilServerConfirmation() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Direct, "Тест", 10)), user)
        var attempts = 0
        var saved: String? = null
        val api = MattermostEdits("fake") { request ->
            val text = if (request.method == "GET") post.text else {
                if (++attempts == 1) throw IOException()
                JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).getString("message")
            }
            JSONObject().put("id", id).put("user_id", user).put("channel_id", channel)
                .put("create_at", post.createdAt).put("message", text).toString()
        }
        val editor = PostEditor(scope, api, Dispatchers.IO, {}) { _, text -> saved = text }
        try {
            compose.setContent { MaterialTheme { EditPostDialog(editor, directory) } }
            compose.runOnIdle { editor.open(post, user) }
            compose.waitUntil(5000) { editor.state.value?.original != null }
            val field = compose.onNodeWithTag("edit-text")
            val save = compose.onNodeWithTag("edit-save")
            save.assertIsNotEnabled()
            field.assertTextContains(post.text).performTextReplacement("Исправление")
            save.assertIsEnabled().performClick()
            compose.waitUntil(5000) { editor.state.value?.error != null }
            field.assertTextContains("Исправление")
            save.performClick()
            compose.waitUntil(5000) { editor.state.value == null }
            compose.runOnIdle { assertEquals("Исправление", saved) }
            field.assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }

    @Test fun keyboardKeepsVisibleRepliesJustAboveTheComposer() {
        var height by mutableStateOf(320.dp)
        compose.setContent {
            val list = rememberLazyListState()
            FollowThreadKeyboard(list, WindowInsets(bottom = 300))
            LazyColumn(Modifier.height(height), state = list) {
                items(30) { i -> Box(Modifier.size(40.dp).testTag("reply-$i")) }
            }
        }
        val last = compose.onNodeWithTag("reply-7")
        last.assertIsDisplayed()
        compose.runOnIdle { height = 160.dp }
        compose.waitForIdle()
        last.assertIsDisplayed()
        compose.onNodeWithTag("reply-4").assertIsDisplayed()
        compose.onNodeWithTag("reply-0").assertIsNotDisplayed()
    }
}
