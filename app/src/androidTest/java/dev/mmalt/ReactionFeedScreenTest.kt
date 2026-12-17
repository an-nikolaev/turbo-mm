package dev.mmalt

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ReactionFeedScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun cachedFeed(scope: CoroutineScope, saved: String): ReactionFeed {
        val cache = object : FeatureCache {
            override suspend fun read(key: String) = saved
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        return ReactionFeed(scope, ChatHttp { _, _ -> error("No network") }, cache, {})
    }

    @Test fun receivedGifPlaysAndReturnsToItsStillFrameWithoutRefetching() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val me = "m".repeat(26)
        val actor = "a".repeat(26)
        val channel = "c".repeat(26)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Private, "Test", 10)),
            me, names = mapOf(actor to "Alex"))
        val key = "custom_wave:$actor"
        val post = ChatPost("p".repeat(26), channel, me, "Test", 11, reactions = listOf(key))
        val reader = cachedFeed(scope, ReactionFeedState(listOf(ReceivedReaction(post, key, 20, false, 25)),
            fetchedAt = 25).encodeFeed(me))
        val enabled = mutableStateOf(false)
        val fixture = AnimatedReactionFixture()
        val catalog = CustomEmojiIndex(mapOf("custom_wave" to fixture.id))
        val glyph = compose.onNodeWithTag("custom-emoji-custom_wave", useUnmergedTree = true)
        val animated = compose.onAllNodesWithTag("animated-emoji", useUnmergedTree = true)
        fun frame() = glyph.captureToImage().asAndroidBitmap()
        try {
            compose.setContent {
                CompositionLocalProvider(LocalMedia provides fixture.media, LocalCustomEmoji provides catalog,
                    LocalAnimatedEmoji provides enabled.value) {
                    ReactionFeedScreen(reader, directory, {}, {})
                }
            }
            compose.runOnIdle { reader.updateDirectory(directory); reader.resume() }
            compose.waitUntil(5000) {
                compose.onAllNodesWithTag("custom-emoji-custom_wave", useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            animated.assertCountEquals(0)
            val still = frame()
            compose.runOnIdle { enabled.value = true }
            compose.waitUntil(5000) { animated.fetchSemanticsNodes().size == 1 }
            val first = frame()
            compose.waitUntil(5000) { !first.sameAs(frame()) }
            compose.runOnIdle { enabled.value = false }
            animated.assertCountEquals(0)
            assertTrue(still.sameAs(frame()))
            assertEquals(listOf(fixture.path), fixture.requests)
        } finally {
            scope.cancel()
            fixture.close()
        }
    }

    @Test fun cachedReplyOpensCorrectThreadAndOtherWorkspaceStaysUnread() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val me = "m".repeat(26)
        val actor = "a".repeat(26)
        val channel = "c".repeat(26)
        val other = "o".repeat(26)
        val reply = "p".repeat(26)
        val root = "r".repeat(26)
        val directory = Directory(listOf(
            ChatChannel(channel, ChannelKind.Private, "Test", 10, teamId = "one"),
            ChatChannel(other, ChannelKind.Public, "Hidden", 10, teamId = "two"),
        ), me, names = mapOf(actor to "Alex"))
        val key = "heart:$actor"
        val post = ChatPost(reply, channel, me, "Synthetic reply", 11, reply = true, rootId = root,
            reactions = listOf(key))
        val saved = ReactionFeedState(listOf(
            ReceivedReaction(post, key, 20, true, 25),
            ReceivedReaction(post.copy(id = "z".repeat(26), channelId = other, text = "Invisible"), key, 16, true, 25),
        ), fetchedAt = 25).encodeFeed(me)
        val reader = cachedFeed(scope, saved)
        var opened: ChatPost? = null
        try {
            compose.setContent {
                CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                    ReactionFeedScreen(reader, directory, {}, { opened = it }, teamId = "one")
                }
            }
            compose.runOnIdle { reader.updateDirectory(directory); reader.resume() }
            compose.waitUntil(5000) { reader.state.value.unread == 1 }
            compose.onNodeWithText("Reactions").assertIsDisplayed()
            compose.onNodeWithText("Alex").assertIsDisplayed()
            compose.onNodeWithText("Invisible").assertDoesNotExist()
            compose.onNodeWithTag("received-$reply:$key").performClick()
            compose.runOnIdle {
                assertEquals(post, opened)
                assertEquals(1, reader.state.value.unread(directory, "two"))
                assertEquals(0, reader.state.value.unread(directory, "one"))
            }
        } finally {
            scope.cancel()
        }
    }
}
