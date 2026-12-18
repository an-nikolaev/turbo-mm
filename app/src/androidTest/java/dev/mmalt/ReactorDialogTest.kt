package dev.mmalt

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class ReactorDialogTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val database = "reactors-${UUID.randomUUID()}.db"
    private val storage = ChatDatabase.open(context, database)
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val chat = ChatController(scope, ChatApi(ChatHttp { _, _ -> error("Unexpected request") }),
        RoomChatCache(storage), {})
    private val requests = CopyOnWriteArrayList<String>()
    private val reactions = ReactionReader(scope, MattermostReactions("fake") { request ->
        requests += request.method
        Buffer().also { request.body!!.writeTo(it) }.readUtf8()
    }, {})
    private val self = "s".repeat(26)
    private val alice = "a".repeat(26)
    private val bob = "b".repeat(26)
    private val cara = "c".repeat(26)
    private val missing = "m".repeat(26)
    private val postId = "p".repeat(26)
    private var post by mutableStateOf(ChatPost(postId, "d".repeat(26), alice, "Hello", 1))
    private var opened = 0

    @After fun finish() {
        scope.cancel()
        storage.close()
        context.deleteDatabase(database)
    }

    private fun show(keys: List<String>, reply: Boolean = false) {
        post = post.copy(reactions = keys, reply = reply, rootId = if (reply) "r".repeat(26) else "")
        val actions = PostActions(chat)
        val names = mapOf(alice to "Alice Harper", bob to "Ben Lopez", cara to "Clara Lin", self to "My name")
        compose.setContent {
            MaterialTheme(colorScheme = if (reply) Day else Night) {
                CompositionLocalProvider(LocalReactions provides reactions, LocalReactionUser provides self,
                    LocalPostActions provides actions, LocalReactorNames provides names,
                    LocalCustomEmoji provides CustomEmojiIndex(mapOf("custom_wave" to "e".repeat(26))),
                    LocalStrings provides if (reply) UiStrings.Russian else UiStrings.English) {
                    Column(Modifier.safeDrawingPadding()) {
                        PostRowContent(post, "Author", "10:15", false, onThread = { opened++ })
                    }
                }
            }
        }
    }

    private fun pill(name: String) = compose.onNodeWithTag("reaction-$postId-$name")

    @Test fun holdOpensChosenTabWithoutTogglingOrOpeningParentThenClickStillToggles() {
        show(listOf("heart:$alice", "heart:$self", "fire:$bob", "fire:$alice",
            "fire:$self", "fire:$cara", "rocket:$cara"))
        pill("fire").performTouchInput { longClick() }
        compose.onNodeWithTag("reactor-tab-fire").assertIsDisplayed().assertIsSelected()
            .assertTextContains("4")
        compose.onNodeWithTag("reactor-emoji-name").assertIsDisplayed().assertTextEquals(":fire:")
        compose.onNodeWithTag("reactor-tab-heart").assertIsNotSelected()
        compose.onNodeWithText("Ben Lopez").assertIsDisplayed()
        compose.onNodeWithText("You").assertIsDisplayed()
        compose.onNodeWithText("My name").assertDoesNotExist()
        compose.onNodeWithTag("message-unread").assertDoesNotExist()
        if (InstrumentationRegistry.getArguments().getString("captureCards") == "true") {
            compose.waitUntil(5000) { compose.onAllNodesWithText("🚀", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            val image = compose.onNodeWithTag("reactor-dialog").captureToImage().asAndroidBitmap()
            File(context.cacheDir, "reactors.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        compose.onNodeWithTag("reactor-tab-heart").performClick().assertIsSelected()
        compose.onNodeWithTag("reactor-emoji-name").assertTextEquals(":heart:")
        compose.onNodeWithText("Ben Lopez").assertDoesNotExist()
        compose.onNodeWithText("Alice Harper").assertIsDisplayed()
        compose.onNodeWithTag("reactor-close").performClick()
        compose.onNodeWithTag("reactor-dialog").assertDoesNotExist()
        assertEquals(0, opened)
        assertTrue(requests.isEmpty())
        pill("rocket").performTouchInput { click() }
        compose.waitUntil(5000) { requests.isNotEmpty() }
        assertEquals(listOf("POST"), requests.toList())
        pill("rocket").assertIsSelected()
        assertEquals(0, opened)
    }

    @Test fun singleCustomReactionInReplyHasNoTabsAndReactsToLiveChanges() {
        show(listOf("custom_wave:$self", "custom_wave:$missing"), reply = true)
        pill("custom_wave").performTouchInput { longClick() }
        compose.onNodeWithTag("reactor-dialog").assertIsDisplayed()
        compose.onNodeWithTag("reactor-tabs").assertDoesNotExist()
        compose.onNodeWithTag("reactor-emoji-name").assertIsDisplayed().assertTextEquals(":custom_wave:")
        compose.onNodeWithText("Вы").assertIsDisplayed()
        compose.onNodeWithText("@mmmmmm").assertIsDisplayed()
        compose.onNodeWithTag("message-unread").assertDoesNotExist()
        compose.runOnIdle { post = post.copy(reactions = listOf("fire:$alice", "rocket:$bob")) }
        compose.onNodeWithTag("reactor-tab-fire").assertIsSelected()
        compose.onNodeWithTag("reactor-emoji-name").assertTextEquals(":fire:")
        compose.onNodeWithText("Alice Harper").assertIsDisplayed()
        compose.onNodeWithText("Вы").assertDoesNotExist()
        compose.runOnIdle { post = post.copy(reactions = emptyList()) }
        compose.onNodeWithTag("reactor-dialog").assertDoesNotExist()
        assertTrue(requests.isEmpty())
        assertEquals(0, opened)
    }

    @Test fun lastReactionOpensInViewEvenWhenTabsOverflow() {
        show(List(12) { "custom$it:$bob" })
        pill("custom11").performTouchInput { longClick() }
        compose.onNodeWithTag("reactor-tab-custom11").assertIsSelected().assertIsDisplayed()
        compose.onNodeWithTag("reactor-tabs").performScrollToIndex(0)
        compose.onNodeWithTag("reactor-tab-custom0").performClick().assertIsSelected()
        compose.onNodeWithText("Ben Lopez").assertIsDisplayed()
        assertTrue(requests.isEmpty())
    }
}
