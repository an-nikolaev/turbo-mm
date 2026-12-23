package dev.mmalt

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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

    private fun layout(tag: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag(tag, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    @Test fun formattedPreviewHasOneTapTargetEvenOnALinkLabel() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val me = "m".repeat(26)
        val channel = "c".repeat(26)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Private, "Test", 10)), me)
        val key = "heart:" + "a".repeat(26)
        val message = "[**Label**](https://example.org) `:D` :D"
        readMarkdown(message)
        val post = ChatPost("p".repeat(26), channel, me, message, 11, reactions = listOf(key))
        val reader = cachedFeed(scope, ReactionFeedState(listOf(ReceivedReaction(post, key, 20, false, 25)),
            fetchedAt = 25).encodeFeed(me))
        val opened = mutableListOf<ChatPost>()
        try {
            compose.setContent { ReactionFeedScreen(reader, directory, {}, { opened += it }) }
            compose.runOnIdle { reader.updateDirectory(directory); reader.resume() }
            compose.waitUntil(5000) { reader.state.value.entries.isNotEmpty() }
            val tag = "received-preview-${post.id}"
            val result = layout(tag)
            val text = result.layoutInput.text
            assertEquals("Label :D 😄", text.text)
            assertTrue(text.getLinkAnnotations(0, text.length).isEmpty())
            assertTrue(text.spanStyles.any { it.start == 0 && it.item.fontWeight == FontWeight.Bold })
            assertTrue(text.spanStyles.any { it.start == 6 && it.item.fontFamily == FontFamily.Monospace })
            assertTrue(!result.isLineEllipsized(0))
            compose.onNodeWithTag(tag, useUnmergedTree = true).performTouchInput {
                click(result.getBoundingBox(1).center)
            }
            compose.runOnIdle { assertEquals(listOf(post), opened) }
        } finally {
            scope.cancel()
        }
    }

    @Test fun cachedPhotosShowLocalizedLabelsOnlyWithoutAnAuthoredCaption() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val me = "m".repeat(26)
        val actor = "a".repeat(26)
        val channel = "c".repeat(26)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Private, "Test", 10)),
            me, names = mapOf(actor to "Alex"))
        val key = "heart:$actor"
        val images = listOf("i".repeat(26), "j".repeat(26), "k".repeat(26))
        val single = ChatPost("p".repeat(26), channel, me, "", 11, imageIds = images.take(1), reactions = listOf(key))
        val album = single.copy(id = "q".repeat(26), text = "  ", imageIds = images)
        val mixed = album.copy(id = "r".repeat(26), otherFiles = 1, files = listOf(Attachment("d".repeat(26), "a.pdf")))
        val reader = cachedFeed(scope, ReactionFeedState(listOf(
            ReceivedReaction(single, key, 20, false, 25),
            ReceivedReaction(album, key, 19, false, 25),
            ReceivedReaction(mixed, key, 18, false, 25),
        ), fetchedAt = 25).encodeFeed(me))
        val ui = mutableStateOf(UiStrings.Russian)
        val opened = mutableListOf<ChatPost>()
        fun preview(post: ChatPost) = layout("received-preview-${post.id}").layoutInput.text.text
        try {
            compose.setContent {
                CompositionLocalProvider(LocalStrings provides ui.value) {
                    ReactionFeedScreen(reader, directory, {}, { opened += it })
                }
            }
            compose.runOnIdle { reader.updateDirectory(directory); reader.resume() }
            compose.waitUntil(5000) { reader.state.value.entries.size == 3 }
            assertEquals("[Изображение]", preview(single))
            assertEquals("[Фото · 3]", preview(album))
            assertEquals("[Фото · 3] [Вложения · 1]", preview(mixed))
            compose.onNodeWithTag("received-preview-${single.id}", useUnmergedTree = true).performTouchInput { click() }
            compose.runOnIdle {
                assertEquals(listOf(single), opened)
                ui.value = UiStrings.English
            }
            assertEquals("[Image]", preview(single))
            assertEquals("[Photos · 3]", preview(album))
            assertEquals("[Photos · 3] [Attachments · 1]", preview(mixed))
            compose.runOnIdle {
                reader.updateText(channel, single.id, "Image")
                reader.updateText(channel, album.id, "Изображение")
            }
            assertEquals("Image", preview(single))
            compose.runOnIdle { ui.value = UiStrings.Russian }
            assertEquals("Image", preview(single))
            assertEquals("Изображение", preview(album))
        } finally {
            scope.cancel()
        }
    }

    @Test fun threeLinePreviewOnlyLoadsCustomEmojiThatFit() {
        val fixture = AnimatedReactionFixture()
        val catalog = CustomEmojiIndex(mapOf("custom_wave" to fixture.id))
        val long = "word ".repeat(60) + ":custom_wave:"
        val short = "**Here** :custom_wave:"
        readMarkdown(long)
        readMarkdown(short)
        val text = mutableStateOf(long)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalMedia provides fixture.media, LocalCustomEmoji provides catalog,
                    LocalAnimatedEmoji provides true) {
                    ReactionPreview(text.value, "File", Modifier.width(172.dp).testTag("excerpt"))
                }
            }
            val result = layout("excerpt")
            assertEquals(3, result.lineCount)
            assertTrue(result.isLineEllipsized(2))
            compose.mainClock.advanceTimeBy(300)
            compose.runOnIdle {
                assertTrue(fixture.requests.isEmpty())
                text.value = short
            }
            compose.waitUntil(5000) {
                compose.onAllNodesWithTag("animated-emoji", useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            assertEquals(listOf(fixture.path), fixture.requests)
            compose.runOnIdle { text.value = "" }
            compose.onNodeWithText("File").assertIsDisplayed()
        } finally {
            fixture.close()
        }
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

    @Test fun unicodeAndGifHaveMatchingFramesInChatAndFeedEvenBeforeLoading() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val me = "m".repeat(26)
        val actor = "a".repeat(26)
        val channel = "c".repeat(26)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Private, "Test", 10)), me)
        val keys = listOf("heart:$actor", "wave_demo:$actor")
        val post = ChatPost("p".repeat(26), channel, me, "Test", 11, reactions = keys)
        val feed = cachedFeed(scope, ReactionFeedState(keys.map { ReceivedReaction(post, it, 20, false, 25) },
            fetchedAt = 25).encodeFeed(me))
        val reader = ReactionReader(scope, MattermostReactions("fake") { error("Unexpected toggle") }, {})
        val fixture = AnimatedReactionFixture()
        val catalog = CustomEmojiIndex(mapOf("wave_demo" to fixture.id))
        val loaded = mutableStateOf(false)
        val inFeed = mutableStateOf(false)
        fun size(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().size
        fun geometry(name: String) = size("reaction-frame-$name") to size("reaction-glyph-$name")
        fun awaitGif() = compose.waitUntil(5000) {
            compose.onAllNodesWithTag("animated-emoji", useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        try {
            compose.setContent {
                CompositionLocalProvider(LocalMedia provides if (loaded.value) fixture.media else null,
                    LocalCustomEmoji provides catalog, LocalAnimatedEmoji provides true,
                    LocalReactions provides reader, LocalReactionUser provides me) {
                    if (inFeed.value) ReactionFeedScreen(feed, directory, {}, {})
                    else MaterialTheme { PostReactions(post.copy(reactions = listOf("heart:$me", keys.last()))) }
                }
            }
            compose.onNodeWithTag("reaction-${post.id}-heart").assertIsSelected()
            val expected = geometry("heart")
            assertEquals(expected, geometry("wave_demo"))
            val touch = with(compose.density) { 48.dp.roundToPx() }
            assertTrue(size("reaction-${post.id}-heart").height >= touch)
            assertTrue(size("add-reaction-${post.id}").height >= touch)
            compose.runOnIdle { loaded.value = true }
            awaitGif()
            assertEquals(expected, geometry("wave_demo"))
            assertEquals(expected.second, size("custom-emoji-wave_demo"))
            compose.runOnIdle { inFeed.value = true; feed.updateDirectory(directory); feed.resume() }
            compose.waitUntil(5000) { feed.state.value.entries.size == 2 }
            compose.onNodeWithTag("received-emoji-${post.id}-heart").assertIsDisplayed()
            awaitGif()
            assertTrue(size("received-emoji-${post.id}-heart").height >= touch)
            assertEquals(expected, geometry("heart"))
            assertEquals(expected, geometry("wave_demo"))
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
            compose.onNodeWithTag("received-$reply").performClick()
            compose.runOnIdle {
                assertEquals(post, opened)
                assertEquals(1, reader.state.value.unread(directory, "two"))
                assertEquals(0, reader.state.value.unread(directory, "one"))
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun cardOpensPostButEmojiOpensOnlyItsReactors() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val me = "m".repeat(26)
        val alex = "a".repeat(26)
        val jules = "j".repeat(26)
        val channel = "c".repeat(26)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Private, "Test", 10)),
            me, names = mapOf(alex to "Alex"))
        val id = "p".repeat(26)
        val keys = listOf("heart:$alex", "fire:$alex", "heart:$jules")
        val post = ChatPost(id, channel, me, "Original", 1, reactions = keys)
        val other = post.copy(id = "b".repeat(26), text = "Other", reactions = listOf(keys.first()))
        val saved = ReactionFeedState(listOf(
            ReceivedReaction(post, keys[0], 20, true, 25),
            ReceivedReaction(other, keys[0], 19, false, 25),
            ReceivedReaction(post, keys[1], 18, true, 25),
            ReceivedReaction(post, keys[2], 17, false, 25),
        ), names = mapOf(jules to "Jules"), fetchedAt = 25).encodeFeed(me)
        val reader = cachedFeed(scope, saved)
        var opened: ChatPost? = null
        try {
            compose.setContent { ReactionFeedScreen(reader, directory, {}, { opened = it }) }
            compose.runOnIdle { reader.updateDirectory(directory); reader.resume() }
            compose.waitUntil(5000) { reader.state.value.entries.size == 4 && reader.state.value.unread == 0 }
            compose.onNodeWithText("Original").assertIsDisplayed()
            compose.onNodeWithText("Alex, Jules").assertIsDisplayed()
            compose.onNodeWithTag("received-emoji-$id-heart").performClick()
            compose.onNodeWithTag("reactor-tab-heart").assertIsSelected()
            compose.onNodeWithTag("reactor-$alex").assertIsDisplayed()
            compose.onNodeWithText("Jules").assertIsDisplayed()
            compose.onNodeWithTag("reactor-tab-fire").performClick().assertIsSelected()
            compose.onNodeWithTag("reactor-$jules").assertDoesNotExist()
            compose.onNodeWithTag("reactor-emoji-name").assertTextContains(":fire:")
            compose.onNodeWithTag("reactor-close").performClick()
            compose.runOnIdle { assertEquals(null, opened) }
            compose.onNodeWithTag("received-$id").performClick()
            compose.runOnIdle { assertEquals(post.id, opened?.id) }
        } finally {
            scope.cancel()
        }
    }

    @Test fun readAllIncludesOffscreenCardsAndNewReactionOnTopCardSignalsWhileScrolled() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val me = "m".repeat(26)
        val actor = "a".repeat(26)
        val channel = "c".repeat(26)
        val other = "o".repeat(26)
        val directory = Directory(listOf(
            ChatChannel(channel, ChannelKind.Private, "Test", 10, teamId = "one"),
            ChatChannel(other, ChannelKind.Public, "Hidden", 10, teamId = "two"),
        ), me, names = mapOf(actor to "Alex"))
        val key = "heart:$actor"
        val rows = (20 downTo 0).map { i ->
            val post = ChatPost(i.toString().padStart(26, 'p'), if (i > 0) channel else other, me,
                "Post $i", 1, reactions = listOf(key))
            ReceivedReaction(post, key, 10L + i, true, 40)
        }
        val reader = cachedFeed(scope, ReactionFeedState(rows, fetchedAt = 40).encodeFeed(me))
        try {
            compose.setContent {
                Box(Modifier.height(340.dp)) {
                    ReactionFeedScreen(reader, directory, {}, { error("Unexpected navigation") }, teamId = "one")
                }
            }
            compose.runOnIdle { reader.updateDirectory(directory); reader.resume() }
            compose.waitUntil(5000) { reader.state.value.unread in 2 until rows.size }
            compose.onNodeWithTag("reaction-feed-read-all").performClick().assertDoesNotExist()
            compose.runOnIdle {
                val state = reader.state.value
                assertEquals(rows.size, state.entries.size)
                assertEquals(other, state.entries.single { it.unread }.post.channelId)
            }
            compose.onNodeWithTag("reaction-feed-list").performScrollToIndex(10)
            compose.runOnIdle {
                reader.onChange(LiveEvent.Change(channel, reaction = FeedReaction(rows.first().post.id, "fire:$actor", 41, true)))
            }
            compose.onNodeWithText("Post 10").assertIsDisplayed()
            compose.onNodeWithTag("reaction-feed-list-new").assertTextContains("1", substring = true)
            compose.onNodeWithTag("reaction-feed-read-all").performClick()
            compose.onNodeWithTag("reaction-feed-list-new").assertDoesNotExist()
            compose.onNodeWithText("Post 10").assertIsDisplayed()
            compose.runOnIdle {
                reader.onChange(LiveEvent.Change(channel, reaction = FeedReaction(rows.first().post.id, "wave:$actor", 42, true)))
            }
            compose.onNodeWithTag("reaction-feed-list-new").assertTextContains("1", substring = true).performClick()
            compose.onNodeWithText("Post 20").assertIsDisplayed()
            compose.waitUntil(5000) { reader.state.value.unread == 1 }
        } finally {
            scope.cancel()
        }
    }
}
