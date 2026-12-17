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
