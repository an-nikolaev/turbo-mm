package dev.mmalt

import android.content.ClipDescription
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

@SdkSuppress(minSdkVersion = 29)
class PhotoInputTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val added = mutableListOf<List<Uri>>()
    private data class Keyboard(val info: EditorInfo, val input: InputConnection)
    @Volatile private var keyboard: Keyboard? = null

    @Before fun emulatorOnly() {
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish") || Build.PRODUCT.startsWith("sdk_gphone"))
    }

    @After fun cleanup() {
        added.flatten().forEach { context.deleteEditedPhoto(it) }
    }

    // Never publish this row to the gallery or query the collection. Only use our own pending URI.
    private fun withImage(test: (Uri) -> Unit) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "ime-test-${UUID.randomUUID()}.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        try {
            val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.CYAN)
            checkNotNull(resolver.openOutputStream(uri)).use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            bitmap.recycle()
            test(uri)
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun withKeyboard(content: @Composable () -> Unit) {
        compose.setContent {
            InterceptPlatformTextInput(interceptor = { request, _ ->
                val info = EditorInfo()
                val current = Keyboard(info, request.createInputConnection(info))
                keyboard = current
                try {
                    awaitCancellation()
                } finally {
                    if (keyboard === current) keyboard = null
                }
            }) { MaterialTheme { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() } } }
        }
    }

    private fun focus(enabled: Boolean = true, remaining: Int = 1): Keyboard {
        withKeyboard {
            val preview = rememberPhotoPreview(enabled, remaining) { added += it; true }
            PhotoInput(enabled, remaining, preview) { modifier ->
                var text by remember { mutableStateOf(TextFieldValue()) }
                BasicTextField(text, { text = it }, modifier.size(200.dp, 56.dp).testTag("input"))
            }
        }
        compose.onNodeWithTag("input").performClick().assertIsFocused()
        compose.waitUntil(5000) { keyboard != null }
        return checkNotNull(keyboard)
    }

    private fun Keyboard.commit(uri: Uri, mime: String = "image/png"): Boolean =
        input.commitContent(InputContentInfo(uri, ClipDescription("fixture", arrayOf(mime)), null), 0, null)

    private fun awaitPreview() {
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("photo-attach") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("photo-preview").assertIsDisplayed()
        compose.runOnIdle { assertTrue(added.isEmpty()) }
    }

    @Test fun realComposerPreviewsAndCancelsKeyboardPhotosInChannelAndThread() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { throw java.io.IOException("No network") }.build()
        val reader = AttachmentReader(scope, context, client, "synthetic") {}
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("No send expected") }, {})
        val channel = "c".repeat(26)
        var root by mutableStateOf("")
        try {
            withKeyboard {
                CompositionLocalProvider(LocalComposer provides composer, LocalAttachments provides reader) {
                    MessageInput(channel, root)
                }
            }
            for (thread in listOf("", "p".repeat(26))) {
                val draft = compose.runOnIdle { root = thread; composer.open(MessageTarget(channel, thread)) }
                compose.waitUntil(5000) { !draft.value.loading }
                val text = if (thread.isEmpty()) "Channel" else "Reply"
                val field = compose.onNodeWithTag("message-input")
                field.performClick().assertIsFocused()
                compose.waitUntil(5000) { keyboard != null }
                compose.runOnIdle { assertTrue(checkNotNull(keyboard).input.commitText(text, 1)) }
                field.assertTextContains(text)
                withImage { uri ->
                    compose.runOnIdle { assertTrue(checkNotNull(keyboard).commit(uri)) }
                    awaitPreview()
                    assertTrue(reader.pending.value.isEmpty())
                    compose.onNodeWithTag("photo-cancel").performClick()
                }
                compose.onNodeWithTag("photo-preview").assertDoesNotExist()
                field.assertTextContains(text)
                assertEquals(text, draft.value.text)
                assertTrue(draft.value.files.isEmpty() && reader.pending.value.isEmpty())
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun keyboardCopiesImageAndWaitsForConfirmationEvenWhenOriginalExpires() {
        val ime = focus()
        assertEquals(listOf("image/*"), ime.info.contentMimeTypes.orEmpty().toList())
        withImage { uri ->
            compose.runOnIdle {
                assertTrue(ime.commit(uri))
                assertFalse(ime.commit(uri))
            }
            awaitPreview()
        }
        compose.onNodeWithTag("photo-attach").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithTag("photo-preview").fetchSemanticsNodes().isEmpty() }
        val copy = compose.runOnIdle { added.single().single() }
        assertEquals("${context.packageName}.attachments", copy.authority)
        val bitmap = checkNotNull(context.contentResolver.openInputStream(copy)).use {
            checkNotNull(BitmapFactory.decodeStream(it))
        }
        assertEquals(Color.CYAN, bitmap.getPixel(24, 24))
        bitmap.recycle()
    }

    @Test fun cancellingKeyboardPhotoLeavesOrdinaryTextIntact() {
        val ime = focus()
        compose.runOnIdle { assertTrue(ime.input.commitText("Hello", 1)) }
        compose.onNodeWithTag("input").assertTextEquals("Hello")
        withImage { uri ->
            compose.runOnIdle { assertTrue(checkNotNull(keyboard).commit(uri)) }
            awaitPreview()
            compose.onNodeWithTag("photo-cancel").performClick()
        }
        compose.onNodeWithTag("photo-preview").assertDoesNotExist()
        compose.onNodeWithTag("input").assertTextEquals("Hello")
        compose.runOnIdle { assertTrue(added.isEmpty()) }
    }

    @Test fun privateProviderAndWrongMimeAreRejected() {
        val ime = focus()
        val file = File.createTempFile("ime-test-", ".png", File(context.cacheDir, "photo-edits").apply { mkdirs() })
        try {
            val own = FileProvider.getUriForFile(context, "${context.packageName}.attachments", file)
            withImage { uri ->
                compose.runOnIdle {
                    assertFalse(ime.commit(own))
                    assertFalse(ime.commit(uri, "video/mp4"))
                }
            }
        } finally {
            file.delete()
        }
        compose.onNodeWithTag("photo-preview").assertDoesNotExist()
        compose.runOnIdle { assertTrue(added.isEmpty()) }
    }

    private fun checkUnavailable(ime: Keyboard) {
        assertTrue(ime.info.contentMimeTypes.isNullOrEmpty())
        withImage { uri -> compose.runOnIdle { assertFalse(ime.commit(uri)) } }
        compose.onNodeWithTag("photo-preview").assertDoesNotExist()
        compose.runOnIdle { assertTrue(added.isEmpty()) }
    }

    @Test fun noRemainingSlotsRejectsKeyboardPhotos() = checkUnavailable(focus(remaining = 0))

    @Test fun disabledAttachmentsRejectKeyboardPhotos() = checkUnavailable(focus(enabled = false))
}
