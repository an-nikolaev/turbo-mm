package dev.mmalt

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class CardImageUiTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val image = "https://images.example.org/chart.png?range=week"
    private val thumb = "https://images.example.org/thumbnail.png"
    private val icon = "$SERVER/static/test.png"
    private val calls = CopyOnWriteArrayList<Request>()
    private val opened = mutableListOf<String>()
    private val browser = object : UriHandler { override fun openUri(uri: String) { opened += uri } }
    private val picture by lazy { instrumentation.context.assets.open("preview.gif").use { it.readBytes() } }
    @Volatile private var proxy = true
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        calls += request
        val bytes = if (request.url.encodedPath == "/api/v4/config/client") {
            """{"EnablePostIconOverride":false,"HasImageProxy":$proxy}""".toByteArray()
        } else picture
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
            .message("Synthetic").body(bytes.toResponseBody()).build()
    }.build()
    private val media = ChatMedia(context, client, "test-only") { error("No session changes") }
    private lateinit var previous: MediaPolicy
    @Before fun before() = runBlocking<Unit> {
        previous = media.settings()
        media.configure(MediaPolicy(preload = Preload.Always), clear = true)
    }
    @After fun after() {
        runBlocking { media.configure(previous, clear = true) }
        media.close()
    }

    private fun show(card: JSONObject, belowFold: Boolean = false) {
        val post = ChatPost("card", "channel", "author", "", 1, cardsJson = JSONArray().put(card).botCardsJson())
        compose.setContent {
            CompositionLocalProvider(LocalMedia provides media, LocalStrings provides UiStrings.English,
                LocalUriHandler provides browser) {
                Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState())) {
                    if (belowFold) Spacer(Modifier.height(2000.dp))
                    BotCards(post)
                }
            }
        }
    }

    @Test fun proxyAndIconsShareDownloadsAndGalleryReusesDiskBytes() {
        show(JSONObject().put("title", "Chart").put("author_name", "Bot").put("author_icon", icon)
            .put("footer", "Daily").put("footer_icon", icon).put("image_url", image).put("thumb_url", thumb))
        compose.waitUntil(5000) {
            media.cachedCard(icon, MediaSize.Avatar) != null && media.cachedCard(image, MediaSize.Preview) != null &&
                media.cachedCard(thumb, MediaSize.Preview) != null
        }
        compose.onNodeWithTag("card-author-icon").assertIsDisplayed()
        compose.onNodeWithTag("card-footer-icon").assertIsDisplayed()
        compose.onNodeWithTag("card-thumb").assertIsDisplayed()
        compose.onNodeWithTag("card-image").performClick()
        compose.waitUntil(5000) { media.cachedCard(image, MediaSize.Original) != null }
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        assertNull(media.cachedCard(thumb, MediaSize.Original))
        compose.onNodeWithTag("gallery").performTouchInput { swipeLeft() }
        compose.waitUntil(5000) { media.cachedCard(thumb, MediaSize.Original) != null }
        compose.onNodeWithText("2 / 2").assertIsDisplayed()
        compose.onNodeWithText("Close").performClick()
        assertTrue(calls.all { it.url.belongsTo(serverOrigin) })
        assertEquals(4, calls.size)
        assertNull(calls.single { it.url.toString() == icon }.header("Authorization"))
        val images = calls.filter { it.url.encodedPath == "/api/v4/image" }
        assertEquals(setOf(image, thumb), images.map { it.url.queryParameter("url") }.toSet())
        assertTrue(images.all { it.header("Authorization") == "Bearer test-only" })
        assertTrue(opened.isEmpty())
    }

    @Test fun manualModeWaitsForTapAndBrowserFallbackRequiresAnotherExplicitTap() {
        proxy = false
        runBlocking { media.configure(MediaPolicy(preload = Preload.Manual)) }
        show(JSONObject().put("image_url", image).put("fallback", "Daily report"))
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Daily report").assertIsDisplayed()
        compose.onNodeWithTag("card-image").assertHasClickAction()
        assertTrue(calls.isEmpty())
        compose.onNodeWithTag("card-image").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithTag("card-open-external").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(opened.isEmpty())
        assertEquals(listOf("/api/v4/config/client"), calls.map { it.url.encodedPath })
        compose.onNodeWithTag("card-open-external").assertTextContains("images.example.org", substring = true).performClick()
        assertEquals(listOf(image), opened)
    }

    @Test fun repeatedFallbackAndRepeatedImageAreEachShownOnlyOnce() {
        runBlocking { media.configure(MediaPolicy(preload = Preload.Manual)) }
        val card = JSONObject().put("image_url", image).put("thumb_url", image).put("fallback", "Summary")
        val post = ChatPost("card", "channel", "author", "Summary", 1, cardsJson = JSONArray().put(card).botCardsJson())
        compose.setContent {
            CompositionLocalProvider(LocalMedia provides media, LocalStrings provides UiStrings.English) {
                Column(Modifier.safeDrawingPadding()) { MessageContents(post) }
            }
        }
        compose.onNodeWithText("Summary").assertIsDisplayed()
        compose.onNodeWithTag("card-thumb").assertDoesNotExist()
        compose.onNodeWithTag("card-image").assertIsDisplayed()
        assertTrue(calls.isEmpty())
    }

    @Test fun offscreenPictureWaitsForScrollAndRemainsAvailableInManualModeAfterRestart() {
        show(JSONObject().put("image_url", icon), belowFold = true)
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithTag("card-image").assertIsNotDisplayed()
        assertTrue(calls.isEmpty())
        compose.onNodeWithTag("card-image").performScrollTo()
        compose.waitUntil(5000) { media.cachedCard(icon, MediaSize.Preview) != null }
        runBlocking { media.configure(MediaPolicy(preload = Preload.Manual)) }
        val reopened = ChatMedia(context, client, "test-only") { error("No session changes") }
        try {
            runBlocking {
                assertNotNull(reopened.cardImage(icon, MediaSize.Preview, automatic = true))
                assertNull(reopened.cardImage(image, MediaSize.Preview, automatic = true))
            }
            assertEquals(listOf(icon), calls.map { it.url.toString() })
        } finally { reopened.close() }
    }
}
