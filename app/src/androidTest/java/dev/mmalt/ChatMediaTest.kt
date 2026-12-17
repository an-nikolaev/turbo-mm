package dev.mmalt

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class ChatMediaTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val id = "x".repeat(26)
    private val paths = CopyOnWriteArrayList<String>()
    private val expired = AtomicBoolean()
    private val authenticated = AtomicBoolean(true)
    private val picture by lazy {
        val bitmap = Bitmap.createBitmap(400, 100, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        bitmap.recycle()
        output.toByteArray()
    }
    private var code: (String) -> Int = { 200 }
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        // Synthetic responses only. Never forward a request to a real server.
        val request = chain.request()
        val path = request.url.encodedPath
        if (request.url.toString() != SERVER + path || request.header("Authorization") != "Bearer fake") {
            authenticated.set(false)
        }
        paths.add(path)
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code(path))
            .message("Synthetic").body(picture.toResponseBody()).build()
    }.build()

    private fun loader() = ChatMedia(context, client, "fake") { expired.set(true) }
    private var media = loader()

    @Before fun start() = ChatMedia.clear(context)
    @After fun finish() {
        media.close()
        ChatMedia.clear(context)
    }

    @Test fun diskSurvivesReopeningButLogoutClearsIt() = runBlocking<Unit> {
        val avatar = media.load(id, MediaSize.Avatar)!!
        assertTrue(avatar.width <= 192)
        assertSame(avatar, media.load(id, MediaSize.Avatar))
        media.close()
        assertNull(media.cached(id, MediaSize.Avatar))
        media = loader()
        assertNotNull(media.load(id, MediaSize.Avatar))
        assertEquals(listOf("/api/v4/users/$id/image"), paths.toList())
        assertTrue(authenticated.get())
        media.close()
        ChatMedia.clear(context)
        code = { 401 }
        media = loader()
        assertNull(media.load(id, MediaSize.Avatar))
        assertTrue(expired.get())
    }

    @Test fun invalidIdsOrDeniedFilesNeverFallBackToOtherRequests() = runBlocking<Unit> {
        assertNull(media.load("../other", MediaSize.Preview))
        assertTrue(paths.isEmpty())
        code = { 403 }
        assertNull(media.load(id, MediaSize.Preview))
        assertFalse(expired.get())
        assertEquals(listOf("/api/v4/files/$id/preview"), paths.toList())
    }

    @Test fun fullAvatarUsesOriginalCachedBytesWithoutConfusingFilesOrKeepingThumbnailsLarge() = runBlocking<Unit> {
        assertNull(media.fullAvatar("../other"))
        assertNull(media.fullAvatar(id))
        assertTrue(paths.isEmpty())
        val avatar = media.load(id, MediaSize.Avatar)!!
        assertTrue(avatar.width <= 192)
        val full = media.fullAvatar(id)!!
        assertEquals(400, full.width)
        assertEquals(100, full.height)
        assertSame(avatar, media.cached(id, MediaSize.Avatar))
        assertNull(media.cached(id, MediaSize.Original))
        media.close()
        assertNull(media.fullAvatar(id))
        assertEquals(listOf("/api/v4/users/$id/image"), paths.toList())
        assertTrue(authenticated.get())
    }

    @Test fun thumbnailFallbackAndExplicitFullScreen() {
        code = { if (it.endsWith("/preview")) 400 else 200 }
        compose.setContent {
            CompositionLocalProvider(LocalMedia provides media) { PostImages(listOf(id)) }
        }
        compose.waitUntil(5000) { media.cached(id, MediaSize.Preview) != null }
        assertEquals(listOf("/api/v4/files/$id/preview", "/api/v4/files/$id/thumbnail"), paths.toList())
        compose.onNodeWithTag("media-preview").performClick()
        compose.onNodeWithTag("media-viewer").assertIsDisplayed()
        compose.waitUntil(5000) { media.cached(id, MediaSize.Original) != null }
        assertEquals("/api/v4/files/$id", paths.last())
        assertTrue(authenticated.get())
        compose.onNodeWithText("Закрыть").performClick()
        compose.onNodeWithTag("media-viewer").assertDoesNotExist()
    }
}
