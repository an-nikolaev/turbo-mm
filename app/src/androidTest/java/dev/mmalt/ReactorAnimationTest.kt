package dev.mmalt

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

internal class AnimatedReactionFixture : AutoCloseable {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    val id = "e".repeat(26)
    val path = "/api/v4/emoji/$id/image"
    val requests = CopyOnWriteArrayList<String>()
    val media: ChatMedia

    init {
        val gif = instrumentation.context.assets.open("preview.gif").use { it.readBytes() }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val emoji = chain.request().url.encodedPath == path
            if (emoji) requests += path
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (emoji) 200 else 404).message("Synthetic")
                .body((if (emoji) gif else byteArrayOf()).toResponseBody()).build()
        }.build()
        ChatMedia.clear(context)
        media = ChatMedia(context, client, "fake") {}
    }

    override fun close() {
        media.close()
        ChatMedia.clear(context)
    }
}

class ReactorAnimationTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val self = "s".repeat(26)
    private val post = ChatPost("p".repeat(26), "c".repeat(26), self, "Synthetic", 1)
    private val reader = ReactionReader(scope, MattermostReactions("fake") { error("Unexpected toggle") }, {})
    private lateinit var fixture: AnimatedReactionFixture
    private var enabled by mutableStateOf(true)
    private val dialog = hasAnyAncestor(hasTestTag("reactor-dialog"))
    private val playing = hasTestTag("animated-emoji")

    @Before fun start() { fixture = AnimatedReactionFixture() }

    @After fun finish() {
        scope.cancel()
        fixture.close()
    }

    private fun show(tabs: List<String>, background: Int = 0, quickBar: Boolean = false) {
        val others = (1..background).map { "extra$it" }
        val catalog = CustomEmojiIndex((others + tabs).associateWith { fixture.id })
        val target = post.copy(reactions = tabs.map { "$it:$self" })
        val previous = post.copy(id = "r".repeat(26), reactions = others.map { "$it:$self" })
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMedia provides fixture.media, LocalReactions provides reader,
                    LocalReactionUser provides self, LocalCustomEmoji provides catalog,
                    LocalAnimatedEmoji provides enabled) {
                    Column(Modifier.safeDrawingPadding()) {
                        if (others.isNotEmpty()) PostReactions(previous)
                        PostReactions(target)
                        if (quickBar) QuickReactionBar(target, {}, {})
                    }
                }
            }
        }
    }

    private fun awaitCount(matcher: SemanticsMatcher, count: Int) {
        compose.waitUntil(5000) {
            compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == count
        }
    }

    private fun hold(name: String) {
        compose.onNodeWithTag("reaction-${post.id}-$name").performTouchInput { longClick() }
        compose.onNodeWithTag("reactor-dialog").assertIsDisplayed()
    }

    @Test fun frequentReactionAnimatesWithAllChatPlayersBusyAndStopsWhenDisabled() {
        show(listOf("wave_demo"), background = 7, quickBar = true)
        awaitCount(playing, 8)
        compose.runOnIdle { reader.frequent.record("wave_demo") }
        val quick = hasAnyAncestor(hasTestTag("frequent-wave_demo"))
        awaitCount(playing and quick, 1)
        compose.runOnIdle { enabled = false }
        awaitCount(playing, 0)
        awaitCount(hasTestTag("custom-emoji-wave_demo") and quick, 1)
        assertEquals(listOf(fixture.path), fixture.requests.toList())
    }

    @Test fun addReactionAnimatesGridAndSearchResultsIndependentlyOfChatPlayers() {
        show(listOf("wave_demo"), background = 7)
        awaitCount(playing, 8)
        compose.onNodeWithTag("add-reaction-${post.id}").performClick()
        val first = hasAnyAncestor(hasTestTag("emoji-extra1"))
        awaitCount(playing and first, 1)
        compose.onNodeWithTag("emoji-search").performTextInput("wave_d")
        val result = hasAnyAncestor(hasTestTag("emoji-wave_demo"))
        awaitCount(playing and first, 0)
        awaitCount(playing and result, 1)
        compose.runOnIdle { enabled = false }
        awaitCount(playing and result, 0)
        awaitCount(hasTestTag("custom-emoji-wave_demo") and result, 1)
        compose.runOnIdle { enabled = true }
        awaitCount(playing and result, 1)
        assertEquals(listOf(fixture.path), fixture.requests.toList())
    }

    @Test fun singleHeaderUsesSharedGifAndRespectsSettingWhileOpen() {
        enabled = false
        show(listOf("wave_demo"))
        awaitCount(hasTestTag("custom-emoji-wave_demo"), 1)
        hold("wave_demo")
        compose.onNodeWithTag("reactor-tabs").assertDoesNotExist()
        awaitCount(hasTestTag("custom-emoji-wave_demo") and dialog, 1)
        compose.mainClock.advanceTimeBy(500)
        compose.onAllNodes(playing, useUnmergedTree = true).assertCountEquals(0)
        compose.runOnIdle { enabled = true }
        awaitCount(playing and dialog, 1)
        compose.runOnIdle { enabled = false }
        awaitCount(playing and dialog, 0)
        awaitCount(hasTestTag("custom-emoji-wave_demo") and dialog, 1)
        assertEquals(listOf(fixture.path), fixture.requests.toList())
    }

    @Test fun visibleTabsAnimateEvenWhenUnderlyingMessagesUseAllEightPlayers() {
        show(listOf("wave_demo", "dance_demo"), background = 6)
        awaitCount(playing, 8)
        hold("dance_demo")
        compose.onNodeWithTag("reactor-tab-dance_demo").assertIsSelected()
        awaitCount(playing and dialog, 2)
        compose.onNodeWithTag("reactor-tab-wave_demo").performClick().assertIsSelected()
        awaitCount(playing and dialog, 2)
        compose.onNodeWithTag("reactor-close").performClick()
        compose.onNodeWithTag("reactor-dialog").assertDoesNotExist()
        awaitCount(playing, 8)
        assertEquals(listOf(fixture.path), fixture.requests.toList())
    }
}
