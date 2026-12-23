package dev.mmalt

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

class CustomEmojiUiTest {
    @get:Rule val compose = createComposeRule()
    private val id = "e".repeat(26)
    private val catalog = CustomEmojiIndex(mapOf("vzhuh" to id))
    private val me = "u".repeat(26)
    private val channel = "c".repeat(26)
    private val post = ChatPost("p".repeat(26), channel, me, "Test", 30)

    private fun awaitTag(tag: String) = compose.waitUntil(5000) {
        compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun builtInBitmapAndUnicodeRenderWithoutServerOrMediaCache() {
        compose.setContent {
            MaterialTheme { MarkdownMessage(":smiling_face_with_tear: :ninja: :mattermost:") }
        }
        awaitTag("custom-emoji-mattermost")
        compose.onNodeWithTag("custom-emoji-mattermost", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("🥲 🥷", substring = true).assertIsDisplayed()
    }

    @Test fun missingServerImageFallsBackToTheNameAfterLoading() {
        val fixture = AnimatedReactionFixture()
        try {
            val names = CustomEmojiIndex(mapOf("lost" to "z".repeat(26)))
            compose.setContent {
                CompositionLocalProvider(LocalCustomEmoji provides names, LocalMedia provides fixture.media) {
                    ReactionLabel("lost", 1, EmojiCatalog, null)
                }
            }
            compose.waitUntil(5000) { compose.onAllNodesWithText(":lost:").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(":lost:").assertIsDisplayed()
        } finally {
            fixture.close()
        }
    }

    @Test fun onlyVisibleMessageAndReactionGifAnimateAndTogglingDoesNotRefetch() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val bytes = instrumentation.context.assets.open("preview.gif").use { it.readBytes() }
        val paths = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            paths += chain.request().url.encodedPath
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("Synthetic").body(bytes.toResponseBody()).build()
        }.build()
        ChatMedia.clear(context)
        val media = ChatMedia(context, client, "fake") {}
        val reader = ReactionReader(scope, MattermostReactions("fake") { error("Unexpected reaction") }, {})
        var enabled by mutableStateOf(false)
        val animated = compose.onAllNodesWithTag("animated-emoji", useUnmergedTree = true)
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalCustomEmoji provides catalog, LocalMedia provides media,
                        LocalAnimatedEmoji provides enabled, LocalReactions provides reader, LocalReactionUser provides me) {
                        Column(Modifier.height(180.dp).verticalScroll(rememberScrollState())) {
                            MarkdownMessage("Test :vzhuh:")
                            PostReactions(post.copy(reactions = listOf("vzhuh:$me")))
                            Spacer(Modifier.height(360.dp))
                            Spacer(Modifier.height(160.dp).testTag("end-of-test"))
                        }
                    }
                }
            }
            awaitTag("custom-emoji-vzhuh")
            animated.assertCountEquals(0)
            compose.runOnIdle { enabled = true }
            compose.waitUntil(5000) { animated.fetchSemanticsNodes().size == 2 }
            compose.runOnIdle { enabled = false }
            animated.assertCountEquals(0)
            compose.runOnIdle { enabled = true }
            compose.waitUntil(5000) { animated.fetchSemanticsNodes().size == 2 }
            compose.onNodeWithTag("end-of-test").performScrollTo()
            compose.waitUntil(5000) { animated.fetchSemanticsNodes().isEmpty() }
            assertEquals(listOf("/api/v4/emoji/$id/image"), paths.toList())
        } finally {
            scope.cancel()
            media.close()
            ChatMedia.clear(context)
        }
    }

    @Test fun cachedMarkdownPickerReactionsAndFrequentBarUseTheSameImage() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val paths = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            val bytes = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)
            bitmap.recycle()
            paths += chain.request().url.encodedPath
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("Synthetic").body(bytes.toByteArray().toResponseBody()).build()
        }.build()
        ChatMedia.clear(context)
        val media = ChatMedia(context, client, "fake") {}
        val reader = ReactionReader(scope, MattermostReactions("fake") { request ->
            Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        }, {})
        val message = "Text **:vzhuh:**"
        readMarkdown(message)
        var index by mutableStateOf(CustomEmojiIndex.Empty)
        val images = compose.onAllNodesWithTag("custom-emoji-vzhuh", useUnmergedTree = true)
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalCustomEmoji provides index, LocalMedia provides media,
                        LocalReactions provides reader, LocalReactionUser provides me) {
                        Column {
                            MarkdownMessage(message)
                            PostReactions(post.copy(reactions = listOf("heart:${"o".repeat(26)}")))
                            QuickReactionBar(post, {}, {})
                        }
                    }
                }
            }
            compose.onNodeWithText("Text :vzhuh:").assertIsDisplayed()
            images.assertCountEquals(0)
            compose.runOnIdle { index = catalog }
            awaitTag("custom-emoji-vzhuh")
            images.assertCountEquals(1)
            compose.onNodeWithTag("add-reaction-${post.id}").performClick()
            compose.onNodeWithTag("emoji-search").performTextInput("взху")
            compose.waitUntil(5000) {
                compose.onAllNodes(hasTestTag("emoji-vzhuh") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("emoji-vzhuh").performClick()
            compose.waitUntil(5000) { reader.frequent.names.value.first() == "vzhuh" }
            compose.onNodeWithTag("reaction-${post.id}-vzhuh").assertIsSelected()
            compose.onNodeWithTag("frequent-vzhuh").assertIsSelected()
            images.assertCountEquals(3)
            assertEquals(listOf("/api/v4/emoji/$id/image"), paths.toList())
        } finally {
            scope.cancel()
            media.close()
            ChatMedia.clear(context)
        }
    }

    @Test fun suggestionsReplaceTypedLatinAndCyrillicPrefixesInIndependentDrafts() {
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
                    CompositionLocalProvider(LocalCustomEmoji provides catalog, LocalComposer provides composer) {
                        MessageInput(channel, root)
                    }
                }
            }
            val input = compose.onNodeWithTag("message-input")
            for ((thread, prefix) in listOf("" to "vzhu", post.id to "взху")) {
                val draft = compose.runOnIdle { root = thread; composer.open(MessageTarget(channel, thread)) }
                compose.waitUntil(5000) { !draft.value.loading }
                input.performTextInput("Test :$prefix")
                awaitTag("suggest-vzhuh")
                compose.onNodeWithTag("suggest-vzhuh").performClick()
                input.assertIsFocused().assertTextContains("Test :vzhuh:")
                compose.onNodeWithTag("emoji-suggestions").assertDoesNotExist()
                input.performTextInput("!")
                assertEquals("Test :vzhuh:!", draft.value.text)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun suggestionsInTheEditDialogUpdateRawText() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Test", 20)), me)
        val editor = PostEditor(scope, MattermostEdits("fake") {
            assertEquals("GET", it.method)
            JSONObject().put("user_id", me).put("id", post.id).put("channel_id", channel)
                .put("message", post.text).toString()
        }, Dispatchers.IO, {}) { _, _ -> error("No save expected") }
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalCustomEmoji provides catalog) { EditPostDialog(editor, directory) }
                }
            }
            compose.runOnIdle { editor.open(post, me) }
            awaitTag("edit-text")
            val field = compose.onNodeWithTag("edit-text")
            field.performClick().performTextReplacement("Edited :взху")
            awaitTag("suggest-vzhuh")
            compose.onNodeWithTag("suggest-vzhuh").performClick()
            field.assertTextContains("Edited :vzhuh:")
            assertEquals("Edited :vzhuh:", editor.state.value?.text)
        } finally {
            scope.cancel()
        }
    }
}
