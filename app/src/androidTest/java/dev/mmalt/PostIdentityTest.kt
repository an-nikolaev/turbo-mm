package dev.mmalt

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

class PostIdentityTest {
    @get:Rule val compose = createComposeRule()
    private val user = "a".repeat(26)
    private val self = "s".repeat(26)
    private val channel = "c".repeat(26)
    private val post = ChatPost("p".repeat(26), channel, user, "test", 1_700_000_000_000L)
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun conversation(posts: List<ChatPost>) = ChatState(
        directory = Directory(selfId = self, names = mapOf(user to "Build")),
        timeline = Timeline(posts, posts.first().createdAt),
    )

    @Test fun consecutiveWebhooksAndCachedOverridesKeepEveryHeaderWithoutShowingTheOwner() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = PeopleReader(scope, AccountApi("fake") { error("Unexpected request") }, TypingSender(), {})
        val state = conversation(List(4) { i ->
            post.copy(id = "hook$i", createdAt = post.createdAt - i, webhook = i < 2, authorOverride = "Notifications")
        })
        try {
            compose.setContent {
                CompositionLocalProvider(LocalPeople provides reader) {
                    ChatTimeline(state, {}, {}, {}, {}, {}, {}, null, null)
                }
            }
            compose.onAllNodesWithTag("webhook-avatar", true).assertCountEquals(4)
            compose.onAllNodesWithTag("bot-badge", true).assertCountEquals(4)
            compose.onAllNodesWithText("Notifications", useUnmergedTree = true).assertCountEquals(4)
            compose.onNodeWithTag("profile-$user").assertDoesNotExist()
            compose.runOnIdle { assertEquals(0, reader.slot(user).observers) }
        } finally { scope.cancel() }
    }

    @Test fun botProfileSeparatesNotificationsEvenWhenTheFirstHeaderIsOffscreen() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val gate = CompletableDeferred<Unit>()
        val profiles = CopyOnWriteArrayList<String>()
        val api = AccountApi("fake") { request ->
            when (request.url.encodedPath) {
                "/api/v4/users/status/ids" -> "[]"
                "/api/v4/users/ids" -> {
                    profiles += "batch"
                    gate.await()
                    """[{"id":"$user","username":"buildbot","is_bot":true}]"""
                }
                else -> error("Unexpected request")
            }
        }
        val reader = PeopleReader(scope, api, TypingSender(), {})
        val state = conversation(List(80) { i -> post.copy(id = "notice$i", createdAt = post.createdAt - i) })
        try {
            compose.setContent {
                CompositionLocalProvider(LocalPeople provides reader) {
                    PeopleHost(state.directory, null) { true }
                    ChatTimeline(state, {}, {}, {}, {}, {}, {}, null, null)
                }
            }
            compose.waitUntil(5000) { profiles.isNotEmpty() }
            compose.onNodeWithTag("message-body-notice0").assertIsDisplayed()
            compose.onNodeWithText("Build", useUnmergedTree = true).assertDoesNotExist()
            compose.runOnIdle { assertEquals(0, reader.slot(user).observers) }
            gate.complete(Unit)
            compose.waitUntil(5000) {
                compose.onAllNodesWithTag("bot-badge", true).fetchSemanticsNodes().size >= 2
            }
            repeat(2) { i ->
                val row = hasAnyAncestor(hasTestTag("message-body-notice$i"))
                compose.onNode(row and hasTestTag("bot-badge"), true).assertIsDisplayed()
                compose.onNode(row and hasText("Build"), true).assertIsDisplayed()
                compose.onNode(row and hasTestTag("profile-$user"), true).assertIsDisplayed()
            }
            assertEquals(listOf("batch"), profiles.toList())
        } finally {
            gate.cancel()
            scope.cancel()
        }
    }

    @Test fun ordinaryMessagesShareAHeaderAndRespectTheSelectedGap() {
        val prefs = ThemePreferences()
        val state = conversation(listOf(post.copy(id = "second", text = "Next", createdAt = post.createdAt + 1000), post))
        compose.setContent {
            CompositionLocalProvider(LocalThemePreferences provides prefs) {
                ChatTimeline(state, {}, {}, {}, {}, {}, {}, null, null)
            }
        }
        for ((mode, gap) in listOf(MessageSpacing.Regular to 10f, MessageSpacing.Compact to 2f, MessageSpacing.Relaxed to 12f)) {
            compose.runOnIdle { prefs.messages(prefs.layout.copy(spacing = mode)) }
            compose.onAllNodesWithText("Build", useUnmergedTree = true).assertCountEquals(1)
            val first = compose.onNodeWithText("test", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val next = compose.onNodeWithText("Next", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertEquals(mode.name, gap, (next.top - first.bottom).value, 1f)
        }
    }

    @Test fun webhookNeverShowsTheOwnerWhileOrdinaryBotsUseBatchedProfiles() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val profiles = CopyOnWriteArrayList<String>()
        val api = AccountApi("fake") { request ->
            when (request.url.encodedPath) {
                "/api/v4/users/status/ids" -> "[]"
                "/api/v4/users/ids" -> {
                    profiles += "batch"
                    """[{"id":"$user","username":"buildbot","is_bot":true}]"""
                }
                else -> error("Unexpected request")
            }
        }
        val reader = PeopleReader(scope, api, TypingSender(), {})
        val hook = post.copy(id = "q".repeat(26), userId = self, webhook = true, authorOverride = "Notifications")
        try {
            compose.setContent {
                CompositionLocalProvider(LocalPeople provides reader) {
                    PeopleHost(Directory(emptyList(), self, 1), null) { true }
                    Column(Modifier.padding(32.dp)) {
                        PostRowContent(hook, hook.authorOverride, "10:00", false)
                        PostRowContent(post, "Build", "10:01", false)
                    }
                }
            }
            compose.onNodeWithTag("webhook-avatar").assertIsDisplayed()
            compose.onNodeWithTag("profile-$self").assertDoesNotExist()
            compose.onNodeWithTag("profile-$user").assertIsDisplayed()
            compose.waitUntil(5000) { compose.onAllNodesWithTag("bot-badge", useUnmergedTree = true)
                .fetchSemanticsNodes().size == 2 }
            compose.runOnIdle { assertEquals(0, reader.slot(self).observers) }
            assertEquals(listOf("batch"), profiles.toList())
        } finally { scope.cancel() }
    }

    @Test fun manualPreloadingAndUnavailableConfigLeaveTheFallbackAvatar() = runBlocking<Unit> {
        val calls = CopyOnWriteArrayList<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls += chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(403)
                .message("Forbidden").body("{}".toResponseBody()).build()
        }.build()
        ChatMedia.clear(context)
        val media = ChatMedia(context, client, "test-only") { error("No session changes") }
        val original = media.settings()
        val icon = "https://assets.example.org/icon.png"
        try {
            media.configure(original.copy(preload = Preload.Manual))
            assertNull(media.webhookIcon(icon))
            assertTrue(calls.isEmpty())
            media.configure(original.copy(preload = Preload.Always))
            assertNull(media.webhookIcon(icon))
            assertNull(media.webhookIcon("https://assets.example.org/other.png"))
            assertEquals(listOf("/api/v4/config/client"), calls.map { it.url.encodedPath })
        } finally {
            media.configure(original)
            media.close()
            ChatMedia.clear(context)
        }
    }

    @Test fun webhookImagesAreCachedSharedAndRejectRedirectResponses() = runBlocking<Unit> {
        val calls = CopyOnWriteArrayList<Request>()
        val png = ByteArrayOutputStream().apply {
            val bitmap = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, this)
            bitmap.recycle()
        }.toByteArray()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            calls += request
            val path = request.url.encodedPath
            val bytes = if (path == "/api/v4/config/client") {
                """{"EnablePostIconOverride":true,"HasImageProxy":true}""".toByteArray()
            } else png
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Synthetic")
                .apply {
                    if (path == "/static/test.png") {
                        code(302)
                        header("Location", "https://assets.example.org/redirect")
                    } else code(200)
                }.body(bytes.toResponseBody()).build()
        }.build()
        ChatMedia.clear(context)
        val media = ChatMedia(context, client, "test-only") { error("No session changes") }
        val original = media.settings()
        val icon = "https://assets.example.org/icon.png"
        try {
            media.configure(original.copy(preload = Preload.Always))
            val loaded = List(4) { async { media.webhookIcon(icon) } }.awaitAll()
            assertNotNull(loaded.first())
            assertTrue(loaded.all { it === loaded.first() })
            assertNull(media.webhookIcon("$SERVER/static/test.png"))
            assertEquals(listOf("/api/v4/config/client", "/api/v4/image", "/static/test.png"),
                calls.map { it.url.encodedPath })
            assertTrue(calls.all { it.url.belongsTo(serverOrigin) })
            assertEquals(icon, calls[1].url.queryParameter("url"))
            assertEquals("Bearer test-only", calls[1].header("Authorization"))
            assertNull(calls[2].header("Authorization"))
            val reopened = ChatMedia(context, client, "test-only") { error("No session changes") }
            try {
                assertNotNull(reopened.webhookIcon(icon))
                assertEquals(3, calls.size)
            } finally { reopened.close() }
        } finally {
            media.configure(original)
            media.close()
            ChatMedia.clear(context)
        }
    }
}
