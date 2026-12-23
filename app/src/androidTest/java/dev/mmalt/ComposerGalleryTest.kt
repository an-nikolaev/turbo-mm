package dev.mmalt

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException

class ComposerGalleryTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val client = OkHttpClient.Builder().addInterceptor { throw IOException("No network") }.build()
    private val reader = AttachmentReader(scope, context, client, "synthetic") {}
    private val channel = "c".repeat(26)
    private val postId = "p".repeat(26)
    private var launched: Int? = null
    private val gallery = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
            ) {
                assertTrue(contract is PickMultipleVisualMedia)
                assertEquals(PickVisualMedia.ImageOnly, (input as PickVisualMediaRequest).mediaType)
                launched = requestCode
            }
        }
    }

    @After fun cleanup() = scope.cancel()

    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides gallery, LocalAttachments provides reader) {
                MaterialTheme { Box(Modifier.safeDrawingPadding()) { content() } }
            }
        }
    }

    private fun pickAndCancel() {
        val file = File.createTempFile("gallery-", ".png", File(context.cacheDir, "picker-fixtures").apply { mkdirs() })
        try {
            val image = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            image.recycle()
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.pickerfixtures", file)
            compose.onNodeWithTag("attach").assertIsEnabled().performClick()
            compose.onNodeWithTag("attach-photo").performClick()
            compose.runOnIdle {
                gallery.activityResultRegistry.dispatchResult(checkNotNull(launched), Activity.RESULT_OK, Intent().setData(uri))
            }
            compose.onNodeWithTag("photo-preview").assertIsDisplayed()
            compose.waitUntil(5000) {
                compose.onAllNodes(hasTestTag("photo-attach") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(reader.pending.value.isEmpty())
            compose.onNodeWithTag("photo-cancel").performClick()
            compose.onNodeWithTag("photo-preview").assertDoesNotExist()
            assertTrue(reader.pending.value.isEmpty())
        } finally {
            file.delete()
        }
    }

    private fun afterDraftRestore(root: String) {
        val ready = CompletableDeferred<Unit>()
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? { ready.await(); return null }
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("Unexpected send") }, {})
        show { CompositionLocalProvider(LocalComposer provides composer) { MessageInput(channel, root) } }
        // The launcher first registers while the draft is locked. Its result must see the unlocked draft.
        compose.onNodeWithTag("attach").assertIsNotEnabled()
        val draft = compose.runOnIdle { composer.open(MessageTarget(channel, root)) }
        ready.complete(Unit)
        compose.waitUntil(5000) { !draft.value.loading }
        pickAndCancel()
        assertTrue(draft.value.files.isEmpty())
    }

    @Test fun channelGalleryAfterDraftRestore() = afterDraftRestore("")

    @Test fun threadGalleryAfterDraftRestore() = afterDraftRestore(postId)

    @Test fun editGalleryKeepsOriginalOnCancel() {
        val user = "u".repeat(26)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Direct, "Test", 10)), user)
        val editor = PostEditor(scope, MattermostEdits("synthetic") { request ->
            assertEquals("GET", request.method)
            JSONObject().put("id", postId).put("channel_id", channel).put("user_id", user)
                .put("message", "Original").put("file_ids", JSONArray()).toString()
        }, Dispatchers.IO, {}, reader) { _, _ -> error("Unexpected save") }
        show { EditPostDialog(editor, directory) }
        compose.runOnIdle { editor.open(ChatPost(postId, channel, user, "Original", 10), user) }
        compose.waitUntil(5000) { editor.state.value?.canAttach == true }
        pickAndCancel()
        compose.onNodeWithTag("edit-text").assertTextContains("Original")
        compose.onNodeWithTag("edit-save").assertIsNotEnabled()
    }
}
