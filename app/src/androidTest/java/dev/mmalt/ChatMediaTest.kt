package dev.mmalt

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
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
import java.io.File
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
    private var image: (String) -> ByteArray = { picture }
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        // Synthetic responses only. Never forward a request to a real server.
        val request = chain.request()
        val path = request.url.encodedPath
        if (request.url.toString() != SERVER + path.removePrefix(serverOrigin.encodedPath.removeSuffix("/")) ||
            request.header("Authorization") != "Bearer fake") {
            authenticated.set(false)
        }
        paths.add(path)
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code(path))
            .message("Synthetic").body(image(path).toResponseBody()).build()
    }.build()

    private fun loader() = ChatMedia(context, client, "fake") { expired.set(true) }
    private var media = loader()

    @Before fun start() = ChatMedia.clear(context)
    @After fun finish() {
        media.close()
        ChatMedia.clear(context)
    }

    @Test fun avatarsAndPreviewsUseTheConfiguredBasePath() = runBlocking<Unit> {
        val previous = SERVER
        try {
            media.close()
            useServer("https://chat.example.invalid/org/mm")
            media = loader()
            assertNotNull(media.load(id, MediaSize.Avatar))
            assertNotNull(media.load(id, MediaSize.Preview))
            assertEquals(listOf("/org/mm/api/v4/users/$id/image", "/org/mm/api/v4/files/$id/preview"), paths.toList())
            assertTrue(authenticated.get())
        } finally {
            useServer(previous)
        }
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

    @Test fun repeatedBotHeadersShareMissingAvatarResultWithinOneLogin() = runBlocking<Unit> {
        code = { 404 }
        repeat(5) { assertNull(media.load(id, MediaSize.Avatar)) }
        assertEquals(listOf("/api/v4/users/$id/image"), paths.toList())
        assertFalse(expired.get())
        code = { 200 }
        assertNotNull(media.load("y".repeat(26), MediaSize.Avatar))
        media.close()
        media = loader()
        assertNotNull(media.load(id, MediaSize.Avatar))
    }

    @Test fun invalidIdsOrDeniedFilesNeverFallBackToOtherRequests() = runBlocking<Unit> {
        assertNull(media.load("../other", MediaSize.Preview))
        assertTrue(paths.isEmpty())
        code = { 403 }
        assertNull(media.load(id, MediaSize.Preview))
        assertFalse(expired.get())
        assertEquals(listOf("/api/v4/files/$id/preview"), paths.toList())
    }

    private fun jpeg(orientation: Int?, width: Int = 80, height: Int = 48, corners: String = "RGBW"): ByteArray {
        val colors = mapOf('R' to Color.RED, 'G' to Color.GREEN, 'B' to Color.BLUE, 'W' to Color.WHITE)
        val pixels = IntArray(width * height) { index ->
            val quadrant = (index / width) / (height / 2) * 2 + (index % width) / (width / 2)
            colors.getValue(corners[quadrant])
        }
        val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        val file = File.createTempFile("orientation", ".jpg", context.cacheDir)
        try {
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it)) }
            if (orientation != null) ExifInterface(file.absolutePath).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                saveAttributes()
            }
            return file.readBytes()
        } finally {
            bitmap.recycle()
            file.delete()
        }
    }

    private fun corners(bitmap: Bitmap): String = buildString {
        for (y in listOf(1, 3)) for (x in listOf(1, 3)) {
            val pixel = bitmap.getPixel(bitmap.width * x / 4, bitmap.height * y / 4)
            append(when {
                Color.red(pixel) > 128 && Color.green(pixel) > 128 && Color.blue(pixel) > 128 -> 'W'
                Color.red(pixel) > 128 -> 'R'
                Color.green(pixel) > 128 -> 'G'
                Color.blue(pixel) > 128 -> 'B'
                else -> '?'
            })
        }
    }

    @Test fun jpegOrientationsIncludeMirroringOnBothDecoders() = runBlocking<Unit> {
        val expected = listOf("RGBW", "GRWB", "WBGR", "BWRG", "RBGW", "BRWG", "WGBR", "GWRB")
        for ((index, order) in expected.withIndex()) {
            val bytes = jpeg(index + 1)
            image = { bytes }
            val photo = media.load(id.dropLast(1) + index, MediaSize.Original)!!
            assertEquals("EXIF ${index + 1}", order, corners(photo))
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)!!
            assertEquals("Legacy EXIF ${index + 1}", order, corners(raw.orientJpeg { bytes.inputStream() }))
        }
    }

    @Test fun normalizedPreviewAndRotatedOriginalMatchAfterDiskReload() = runBlocking<Unit> {
        val preview = jpeg(null, 48, 80, "BRWG")
        val full = jpeg(ExifInterface.ORIENTATION_ROTATE_90)
        image = { path -> if (path.endsWith("/preview")) preview else full }
        repeat(2) {
            for (size in listOf(MediaSize.Preview, MediaSize.Original)) {
                val photo = media.load(id, size)!!
                assertEquals(48, photo.width)
                assertEquals(80, photo.height)
                assertEquals("BRWG", corners(photo))
                assertSame(photo, media.cached(id, size))
            }
            media.close()
            media = loader()
        }
        assertEquals(listOf("/api/v4/files/$id/preview", "/api/v4/files/$id"), paths.toList())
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
