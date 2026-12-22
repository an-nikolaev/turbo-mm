package dev.mmalt

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class MediaExtraViewerTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val photo = "x".repeat(26)
    private val next = "y".repeat(26)
    private val clip = "v".repeat(26)
    private val firstPost = ChatPost("p".repeat(26), "c".repeat(26), "u".repeat(26), "", 1, imageIds = listOf(photo))
    private val secondPost = firstPost.copy(id = "q".repeat(26), createdAt = 2, imageIds = listOf(next))
    private val requests = CopyOnWriteArrayList<String>()
    private val gif by lazy { instrumentation.context.assets.open("preview.gif").use { it.readBytes() } }
    private val video by lazy { instrumentation.context.assets.open("preview.mp4").use { it.readBytes() } }
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        requests += path
        check(request.url.toString() == SERVER + path && request.header("Authorization") == "Bearer fake")
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(200).message("Synthetic").body((if (path.endsWith(clip)) video else gif).toResponseBody()).build()
    }.build()
    private val media = ChatMedia(context, client, "fake") { error("No session expected") }

    @Before fun before() = runBlocking<Unit> { media.configure(MediaPolicy(), clear = true) }
    @After fun after() {
        runBlocking { media.configure(MediaPolicy(), clear = true) }
        media.close()
    }

    @Test fun aTapStartsTheCurrentGifOnlyAndSwipeSelectsAnotherMessage() {
        compose.setContent {
            CompositionLocalProvider(LocalMedia provides media, LocalStrings provides UiStrings.English,
                LocalGallery provides { listOf(firstPost, secondPost) }) {
                Column(Modifier.safeDrawingPadding()) { PostImages(listOf(photo)) }
            }
        }
        compose.waitUntil(5000) { media.cached(photo, MediaSize.Preview) != null }
        assertEquals(listOf("/api/v4/files/$photo/preview"), requests.toList())
        compose.onNodeWithTag("playing-gif").assertDoesNotExist()
        compose.onNodeWithTag("media-preview").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithTag("playing-gif").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        val first = media.cached(photo, MediaSize.Original)
        assertNotNull(first)
        compose.waitUntil(5000) { media.cached(next, MediaSize.Preview) != null }
        assertFalse(requests.contains("/api/v4/files/$next"))
        compose.onNodeWithTag("gallery").performTouchInput { swipeLeft() }
        compose.waitUntil(5000) { media.cached(next, MediaSize.Original) != null }
        compose.onNodeWithText("2 / 2").assertIsDisplayed()
        compose.onNodeWithTag("gallery").performTouchInput { swipeRight() }
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        assertSame(first, media.cached(photo, MediaSize.Original))
        assertEquals(listOf("/api/v4/files/$photo/preview", "/api/v4/files/$photo",
            "/api/v4/files/$next/preview", "/api/v4/files/$next").sorted(), requests.sorted())
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithTag("media-viewer").assertDoesNotExist()
    }

    @Test fun carouselAndViewerKeepMetadataOrderWhenFileIdsDiffer() {
        val row = JSONObject("""{"create_at":1,"file_ids":["$photo","$next"],"metadata":{"files":[
            {"id":"$next","mime_type":"image/gif"},{"id":"$clip","mime_type":"image/gif"},
            {"id":"$photo","mime_type":"image/gif"}]}}""")
        val ids = row.toPost("p".repeat(26), "c".repeat(26)).imageIds
        compose.setContent {
            CompositionLocalProvider(LocalMedia provides media, LocalStrings provides UiStrings.English) {
                Column(Modifier.safeDrawingPadding()) { PostImages(ids) }
            }
        }
        compose.onAllNodesWithTag("media-preview")[0].performClick()
        compose.waitUntil(5000) { media.cached(next, MediaSize.Original) != null }
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        assertNull(media.cached(photo, MediaSize.Original))
        compose.onNodeWithTag("gallery").performTouchInput { swipeLeft() }
        compose.waitUntil(5000) { media.cached(photo, MediaSize.Original) != null }
        compose.onNodeWithText("2 / 2").assertIsDisplayed()
        assertFalse(requests.any { clip in it })
    }

    @Test fun lateReceiptReordersStripAndPreservesTheOpenPhoto() {
        val third = "z".repeat(26)
        val post = firstPost.copy(imageIds = listOf(next, photo, third))
        val albums = mutableStateOf(emptyMap<String, SentAlbum>())
        compose.setContent {
            CompositionLocalProvider(LocalMedia provides media, LocalStrings provides UiStrings.English,
                LocalSentAlbums provides albums, LocalGallery provides { listOf(post) }) {
                Column(Modifier.safeDrawingPadding()) { PostRowContent(post, "You", "10:00", false) }
            }
        }
        val previews = compose.onAllNodesWithTag("media-preview")
        previews[0].performClick()
        compose.waitUntil(5000) { media.cached(next, MediaSize.Original) != null }
        compose.onNodeWithText("1 / 3").assertIsDisplayed()
        compose.runOnIdle {
            albums.value = mapOf(post.id to SentAlbum(post.channelId, post.userId, listOf(photo, next, third)))
        }
        compose.onNodeWithText("2 / 3").assertIsDisplayed()
        assertFalse(requests.contains("/api/v4/files/$photo"))
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithTag("photo-strip-start").assertDoesNotExist()
        previews[0].performClick()
        compose.onNodeWithText("1 / 3").assertIsDisplayed()
        compose.waitUntil(5000) { media.cached(photo, MediaSize.Original) != null }
        assertEquals(listOf(next, photo, third), post.imageIds)
    }

    @Test fun changingTheViewedAlbumRemotelyDismissesARemovedPhoto() {
        val third = "z".repeat(26)
        val reply = secondPost.copy(imageIds = listOf(third, next))
        val albums = mutableStateOf(mapOf(reply.id to SentAlbum(reply.channelId, reply.userId, listOf(next, third))))
        val rows = mutableStateOf(listOf(firstPost, reply))
        compose.setContent {
            CompositionLocalProvider(LocalMedia provides media, LocalStrings provides UiStrings.English,
                LocalSentAlbums provides albums, LocalGallery provides { rows.value }) {
                Column(Modifier.safeDrawingPadding()) { PostImages(firstPost) }
            }
        }
        compose.onNodeWithTag("media-preview").performClick()
        compose.onNodeWithTag("gallery").performTouchInput { swipeLeft() }
        compose.waitUntil(5000) { media.cached(next, MediaSize.Original) != null }
        compose.onNodeWithText("2 / 3").assertIsDisplayed()
        compose.runOnIdle { rows.value = listOf(firstPost, reply.copy(imageIds = listOf(third))) }
        compose.onNodeWithTag("media-viewer").assertDoesNotExist()
        compose.onNodeWithTag("media-preview").performClick()
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
    }

    @Test fun openingAnEarlierPostUsesTheConfirmedOrderInTheNextAlbum() {
        val third = "z".repeat(26)
        val post = secondPost.copy(reply = true, rootId = firstPost.id, imageIds = listOf(third, next))
        val thread = ThreadState(true, firstPost.channelId, firstPost.id, firstPost, listOf(post), fetchedAt = 1)
        val albums = mutableStateOf(emptyMap<String, SentAlbum>())
        compose.setContent {
            CompositionLocalProvider(LocalMedia provides media, LocalStrings provides UiStrings.English,
                LocalSentAlbums provides albums, LocalGallery provides { listOf(firstPost, post) }) {
                ThreadScreen(thread, Directory(selfId = post.userId), {}, {}, { _, _ -> }, { _, _ -> }, {})
            }
        }
        compose.onNodeWithTag("thread-detail").performScrollToIndex(0)
        compose.onAllNodesWithTag("media-preview")[0].performClick()
        compose.waitUntil(5000) { media.cached(photo, MediaSize.Original) != null }
        compose.runOnIdle {
            albums.value = mapOf(post.id to SentAlbum(post.channelId, post.userId, listOf(next, third)))
        }
        compose.onNodeWithTag("gallery").performTouchInput { swipeLeft() }
        compose.waitUntil(5000) { media.cached(next, MediaSize.Original) != null }
        compose.onNodeWithText("2 / 3").assertIsDisplayed()
        assertNull(media.cached(third, MediaSize.Original))
    }

    @Test fun carouselOpensSelectedImageAndViewerDistinguishesTapZoomAndDismiss() {
        compose.setContent {
            CompositionLocalProvider(LocalMedia provides media, LocalStrings provides UiStrings.English) {
                Column(Modifier.safeDrawingPadding()) { PostImages(listOf(photo, next, "z".repeat(26))) }
            }
        }
        compose.waitUntil(5000) { media.cached(next, MediaSize.Preview) != null }
        val previews = compose.onAllNodesWithTag("media-preview")
        val first = previews[0].getUnclippedBoundsInRoot()
        val second = previews[1].getUnclippedBoundsInRoot()
        assertEquals(first.top, second.top)
        assertTrue(second.left > first.right)
        previews[1].performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithTag("playing-gif").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("2 / 3").assertIsDisplayed()
        assertNotNull(media.cached(next, MediaSize.Original))
        val gallery = compose.onNodeWithTag("gallery")
        gallery.performTouchInput { click() }
        compose.waitUntil(3000) { compose.onAllNodesWithText("Close").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("2 / 3").assertDoesNotExist()
        gallery.performTouchInput { click() }
        compose.waitUntil(3000) { compose.onAllNodesWithText("Close").fetchSemanticsNodes().isNotEmpty() }
        gallery.performTouchInput { doubleClick() }
        gallery.performTouchInput { swipeDown() }
        gallery.assertIsDisplayed()
        gallery.performTouchInput { doubleClick() }
        gallery.performTouchInput { swipeDown() }
        gallery.assertDoesNotExist()
    }

    @Test fun carouselHintsTrackHiddenEdgesAndLetTapsReachThePhoto() {
        val ids = listOf(photo, next, "a".repeat(26), "b".repeat(26), "c".repeat(26))
        val count = mutableIntStateOf(2)
        compose.setContent {
            CompositionLocalProvider(LocalMedia provides media, LocalStrings provides UiStrings.English) {
                Column(Modifier.safeDrawingPadding().width(280.dp)) { PostImages(ids.take(count.intValue)) }
            }
        }
        val strip = compose.onNodeWithTag("photo-strip")
        val start = compose.onNodeWithTag("photo-strip-start")
        val end = compose.onNodeWithTag("photo-strip-end")
        start.assertDoesNotExist()
        end.assertDoesNotExist()
        compose.onNodeWithText("Photos · 2").assertDoesNotExist()

        compose.runOnIdle { count.intValue = ids.size }
        start.assertDoesNotExist()
        end.assertIsDisplayed()
        val total = compose.onNodeWithText("Photos · 5")
        total.assertIsDisplayed()
        strip.performScrollToIndex(1)
        start.assertIsDisplayed()
        end.assertIsDisplayed()
        strip.performScrollToIndex(ids.lastIndex)
        start.assertIsDisplayed()
        end.assertDoesNotExist()
        total.performTouchInput { click() }
        compose.onNodeWithText("5 / 5").assertIsDisplayed()
    }

    @Test fun manualModeDoesNotPrefetchAdjacentPages() {
        runBlocking { media.configure(MediaPolicy(preload = Preload.Manual)) }
        compose.setContent {
            CompositionLocalProvider(LocalMedia provides media, LocalGallery provides { listOf(firstPost, secondPost) }) {
                Column(Modifier.safeDrawingPadding()) { PostImages(listOf(photo)) }
            }
        }
        compose.onNodeWithTag("media-preview").performClick()
        compose.waitUntil(5000) { media.cached(photo, MediaSize.Original) != null }
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        assertEquals(listOf("/api/v4/files/$photo"), requests.toList())
    }

    @Test fun manualPreviewsUseDiskWithoutNetworkAndSettingsSurviveRestart() = runBlocking<Unit> {
        assertNotNull(media.load(photo, MediaSize.Preview))
        val manual = MediaPolicy(16, Preload.Manual, confirmMetered = true)
        media.configure(manual)
        val reopened = ChatMedia(context, client, "fake") {}
        try {
            assertEquals(manual, reopened.settings())
            assertFalse(reopened.canWarmChats())
            requests.clear()
            assertNotNull(reopened.load(photo, MediaSize.Preview, automatic = true))
            assertNull(reopened.load(next, MediaSize.Preview, automatic = true))
            reopened.configure(manual, clear = true)
            assertNull(reopened.load(photo, MediaSize.Preview, automatic = true))
            assertTrue(requests.isEmpty())
            assertNotNull(reopened.load(next, MediaSize.Original))
            assertEquals(listOf("/api/v4/files/$next"), requests.toList())
        } finally {
            reopened.close()
        }
    }

    @Test fun tapOnServerCardUsesOriginalHttpDestinationExactlyOnce() {
        val clicks = mutableListOf<String>()
        val browser = object : UriHandler { override fun openUri(uri: String) { clicks += uri } }
        val card = JSONObject().put("url", "https://example.org/record").put("title", "Report").toString()
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides browser) {
                Column(Modifier.safeDrawingPadding()) { LinkPreviewCard(card) }
            }
        }
        compose.onNodeWithTag("link-preview").assertTextContains("example.org")
        assertTrue(clicks.isEmpty())
        compose.onNodeWithTag("link-preview").performClick()
        assertEquals(listOf("https://example.org/record"), clicks)
    }

    @Test fun localH264VideoOpensInPlayerAfterExplicitDownload() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val transfer = AttachmentReader(scope, context, client, "fake") { error("No session expected") }
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalAttachments provides transfer, LocalStrings provides UiStrings.English) {
                        Column(Modifier.safeDrawingPadding()) { AttachmentList(listOf(Attachment(clip, "clip.mp4"))) }
                    }
                }
            }
            compose.onNodeWithTag("play-video").assertDoesNotExist()
            assertTrue(requests.isEmpty())
            compose.onNodeWithTag("file-$clip").performClick()
            compose.waitUntil(5000) { compose.onAllNodesWithTag("play-video").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("play-video").performClick()
            // "video-ready" requires VIDEO_RENDERING_START and a nonzero playback position.
            compose.waitUntil(12000) { compose.onAllNodesWithTag("video-ready").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("video-player").assertIsDisplayed()
            compose.onNodeWithTag("video-external").assertDoesNotExist()
            assertEquals(listOf("/api/v4/files/$clip"), requests.toList())
            compose.onNodeWithText("Close").performClick()
            compose.onNodeWithTag("play-video").assertIsDisplayed()
            compose.onNodeWithText("Close").performClick()
        } finally {
            scope.cancel()
        }
    }

    @Test fun corruptLocalVideoOffersExternalPlaybackWithoutOpeningAnotherAppAutomatically() {
        val file = File.createTempFile("broken", ".mp4", context.cacheDir)
        var launches = 0
        try {
            file.writeBytes(video.copyOf(20))
            compose.setContent {
                MaterialTheme { VideoPlayer(file, openExternal = { launches++ }) {} }
            }
            compose.waitUntil(15000) { compose.onAllNodesWithTag("video-external").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(0, launches)
            compose.onNodeWithTag("video-external").assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(1, launches) }
        } finally { file.delete() }
    }
}
