package dev.mmalt

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class PostPreviewUiTest {
    @get:Rule val compose = createComposeRule()

    private val id = "p".repeat(26)
    private val url = "$SERVER/team/pl/$id"
    private val channel = ChatChannel("docs", ChannelKind.Private, "Design", 0)
    private val directory = Directory(listOf(channel), "me")
    private val target = ChatPost(id, channel.id, "alex", "Review **the prototype** before release.", 1_700_000_000_000)
    private val source = ChatPost("s".repeat(26), "team", "kate", "[Design review]($url)", 1_700_000_100_000)
    private val tag = "post-preview-$id"

    private fun graph(link: String, title: String) = JSONObject().put("url", link).put("title", title).toString()

    private fun awaitText(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun dayCardOpensTheLinkedPost() = checkNavigation(false)
    @Test fun nightCardOpensTheLinkedReply() = checkNavigation(true)

    private fun checkNavigation(dark: Boolean) {
        val scheme = if (dark) Night else Day
        val ui = if (dark) UiStrings.Russian else UiStrings.English
        val opened = mutableListOf<ChatLink>()
        val nested = "$SERVER/team/pl/${"z".repeat(26)}"
        val linked = target.copy(
            text = "${target.text} [Details]($nested) " + "More information. ".repeat(12),
            rootId = if (dark) "r".repeat(26) else "", reply = dark,
            userId = if (dark) "me" else "alex",
        )
        val reader = PostPreviews { requested ->
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            assertEquals(id, requested)
            flowOf(PostPreview(linked, "Alex"))
        }
        val row = source.copy(linkPreview = graph(url, "Stale title"))
        compose.setContent {
            MaterialTheme(colorScheme = scheme) {
                CompositionLocalProvider(LocalStrings provides ui, LocalBotDirectory provides directory,
                    LocalPostPreviews provides reader, LocalChatLink provides { opened += it }) {
                    Column(Modifier.safeDrawingPadding()) {
                        Column(Modifier.fillMaxWidth().testTag("preview-row").background(scheme.background)
                            .padding(horizontal = 16.dp, vertical = 12.dp)) {
                            PostRowContent(row, "Kate", "10:15", grouped = false, onThread = { error("Wrong target") })
                        }
                    }
                }
            }
        }
        awaitText("Review the prototype before release. Details")
        compose.onNodeWithTag(tag).assertIsDisplayed()
            .assertTextContains(if (dark) ui.you else "Alex")
            .assertTextContains("Design", substring = true)
            .assertTextContains(localTime(target.createdAt).format(clock), substring = true)
        compose.onNodeWithTag("link-preview").assertDoesNotExist()
        compose.onNodeWithText("Stale title").assertDoesNotExist()
        if (InstrumentationRegistry.getArguments().getString("captureCards") == "true") {
            val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
                if (dark) "post-preview-night.png" else "post-preview-day.png")
            val image = compose.onNodeWithTag("preview-row").captureToImage().asAndroidBitmap()
            file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        compose.onNodeWithTag(tag).performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(ChatLink.Post(id)), opened) }
    }

    @Test fun summariesAreTextOnlyAndRevocationClearsContentWithoutResizing() {
        val data = MutableStateFlow<PostPreview?>(null)
        val reader = PostPreviews { data }
        val current = mutableStateOf(directory)
        compose.setContent {
            CompositionLocalProvider(LocalPostPreviews provides reader, LocalBotDirectory provides current.value,
                LocalStrings provides UiStrings.English) {
                Column(Modifier.safeDrawingPadding()) { MessagePreviews(source) }
            }
        }
        awaitText("Original message")
        val height = compose.onNodeWithTag(tag).fetchSemanticsNode().size.height
        val empty = target.copy(text = "")
        data.value = PostPreview(empty.copy(files = listOf(Attachment("f", "notes.pdf"))), "Alex")
        awaitText("notes.pdf")
        data.value = PostPreview(empty.copy(imageIds = listOf("picture")), "Alex")
        awaitText("Image")
        compose.onNodeWithText("notes.pdf").assertDoesNotExist()
        data.value = PostPreview(empty.copy(webhook = true, authorOverride = "Monitor",
            cardsJson = """[{"title":"Build **passed**","image_url":"https://example.org/pic.png"}]"""), "Alex")
        awaitText("Build passed")
        compose.onNodeWithTag(tag).assertTextContains("Monitor")
        compose.onNodeWithTag("bot-card-$id-0").assertDoesNotExist()
        data.value = PostPreview(target.copy(text = "Private message ".repeat(20)), "Alex")
        awaitText("Private message")
        assertEquals(height, compose.onNodeWithTag(tag).fetchSemanticsNode().size.height)
        compose.runOnIdle { current.value = Directory(selfId = "me") }
        awaitText("Original message")
        compose.onNodeWithText("Private message", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Alex").assertDoesNotExist()
        assertEquals(height, compose.onNodeWithTag(tag).fetchSemanticsNode().size.height)
    }

    @Test fun clippedRowsAndHiddenConversationsDoNotWatchOrReuseAnOldPreview() {
        val feed = MutableStateFlow<PostPreview?>(PostPreview(target.copy(text = "Old account"), "Alex"))
        val reader = mutableStateOf(PostPreviews { feed })
        val active = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalPostPreviews provides reader.value, LocalBotDirectory provides directory,
                LocalPreviewsVisible provides active.value, LocalStrings provides UiStrings.English) {
                Column(Modifier.safeDrawingPadding().height(180.dp).verticalScroll(rememberScrollState())) {
                    Spacer(Modifier.height(260.dp))
                    MessagePreviews(source)
                }
            }
        }
        awaitText("Original message")
        compose.onNodeWithTag(tag).assertIsNotDisplayed()
        compose.runOnIdle { assertEquals(0, feed.subscriptionCount.value) }
        compose.onNodeWithTag(tag).performScrollTo()
        awaitText("Old account")
        compose.runOnIdle { active.value = false }
        compose.waitUntil(5_000) { feed.subscriptionCount.value == 0 }
        compose.onNodeWithText("Old account").assertDoesNotExist()
        compose.runOnIdle {
            reader.value = PostPreviews { flowOf(null) }
            active.value = true
        }
        awaitText("Original message")
        compose.onNodeWithText("Old account").assertDoesNotExist()
    }

    @Test fun scrollingBackReusesTheParsedLinksAndDoesNotFetchTheSameMessageTwice() {
        val reads = AtomicInteger()
        val api = object : ChatSource {
            override suspend fun directory(): Directory = error("Not needed")
            override suspend fun posts(channelId: String, before: String?): PostPage = error("Not needed")
            override suspend fun names(userIds: List<String>) = mapOf("alex" to "Alex")
            override suspend fun post(id: String): ChatPost {
                reads.incrementAndGet()
                return target
            }
        }
        compose.setContent {
            val scope = rememberCoroutineScope()
            val reader = remember {
                PostPreviewReader(scope, api, Dispatchers.IO, {}).apply { updateDirectory(this@PostPreviewUiTest.directory) }
            }
            CompositionLocalProvider(LocalPostPreviews provides reader, LocalBotDirectory provides directory) {
                LazyColumn(Modifier.safeDrawingPadding().height(180.dp).testTag("timeline")) {
                    item { MessagePreviews(source) }
                    items(50) { Spacer(Modifier.height(80.dp)) }
                }
            }
        }
        awaitText("Review the prototype")
        val parsed = checkNotNull(cachedMarkdown(source.text))
        assertEquals(listOf(id), parsed.postPreviewIds(source.id))
        assertEquals(emptyList<String>(), parsed.postPreviewIds(id))
        compose.onNodeWithTag("timeline").performScrollToIndex(30)
        compose.onNodeWithTag(tag).assertDoesNotExist()
        compose.onNodeWithTag("timeline").performScrollToIndex(0)
        awaitText("Review the prototype")
        assertEquals(parsed, cachedMarkdown(source.text))
        assertEquals(1, reads.get())
    }

    @Test fun externalOpenGraphSurvivesAlongsideAnInternalPermalink() {
        val reader = PostPreviews { flowOf(PostPreview(target.copy(text = "Local content"), "Alex")) }
        val row = source.copy(text = "$url https://example.org/article",
            linkPreview = graph("https://example.org/article", "Article"))
        compose.setContent {
            CompositionLocalProvider(LocalPostPreviews provides reader, LocalBotDirectory provides directory) {
                Column(Modifier.safeDrawingPadding()) { MessagePreviews(row) }
            }
        }
        awaitText("Local content")
        compose.onNodeWithTag("link-preview").assertIsDisplayed().assertTextContains("Article")
        compose.onNodeWithTag(tag).assertIsDisplayed()
    }
}
