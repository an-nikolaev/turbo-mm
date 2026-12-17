package dev.mmalt

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class MediaExtraShareTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = Uri.parse("content://example.documents/shared/42")
    private val second = Uri.parse("content://example.documents/shared/43")
    private fun share(uri: Uri): Intent = Intent(Intent.ACTION_SEND).apply {
        type = "image/png"
        clipData = ClipData("Image", arrayOf("image/png"), ClipData.Item(uri))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        putExtra(Intent.EXTRA_STREAM, uri)
    }

    @Test fun clipboardAndShareGuardAuthoritySchemeItemCountAndActualGrants() {
        val intent = share(file)
        assertEquals(listOf(file), parseSharedContent(intent)?.files)
        assertFalse(context.canReadSharedFile(file))
        assertEquals(listOf(file), intent.clipData!!.imageUris())
        assertTrue(ClipData.newPlainText("Text", "text").imageUris().isEmpty())
        assertNull(parseSharedContent(share(file).apply { flags = 0 }))
        assertNull(parseSharedContent(share(file).putExtra(Intent.EXTRA_STREAM, second)))
        for (uri in listOf("file:///local", "https://example.org", "content://dev.mmalt.attachments/1",
            "content://dev.mmalt.debug.attachments/1", "content://0@dev.mmalt.attachments/1",
            "content://%64ev.mmalt.attachments/1")) {
            val invalid = share(Uri.parse(uri))
            assertNull(parseSharedContent(invalid))
            assertTrue(invalid.clipData!!.imageUris().isEmpty())
        }
        val multiple = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            clipData = intent.clipData!!.also { it.addItem(ClipData.Item(second)) }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(file, second))
        }
        assertEquals(listOf(file, second), parseSharedContent(multiple)?.files)
        assertEquals(listOf(file, second), multiple.clipData!!.imageUris())
        repeat(MAX_ATTACHMENTS) { multiple.clipData!!.addItem(ClipData.Item(second)) }
        assertNull(parseSharedContent(multiple))
        assertTrue(multiple.clipData!!.imageUris().isEmpty())
    }

    @Test fun chooserAppendsTextOnlyAfterConfirmationAndDoesNotSendOrOverwrite() {
        val target = MessageTarget("c".repeat(26))
        val channel = ChatChannel(target.channelId, ChannelKind.Public, "Room", 1)
        val directory = Directory(listOf(channel), "me", 1)
        val cache = object : FeatureCache {
            override suspend fun read(key: String) = """{"text":"Prior draft"}"""
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) = error("Should not remove draft")
        }
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("No post expected") }, {})
        val client = OkHttpClient.Builder().addInterceptor { error("No HTTP expected") }.build()
        val transfer = AttachmentReader(scope, context, client, "synthetic") {}
        val inbox = SharedContentInbox()
        val draft = compose.runOnIdle { composer.open(target) }
        var opened: ChatChannel? = null
        try {
            inbox.receive(share(file))
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalComposer provides composer,
                        LocalSharedContent provides inbox, LocalAttachments provides transfer) {
                        SharedContentDialog(directory) { opened = it }
                    }
                }
            }
            val room = compose.onNodeWithTag("share-to-${channel.id}")
            val confirm = compose.onNodeWithTag("share-confirm")
            confirm.assertDoesNotExist()
            room.performClick()
            compose.waitUntil(5000) { !draft.value.loading }
            confirm.assertIsEnabled().performClick()
            compose.waitUntil(5000) {
                compose.onAllNodesWithText("Could not add to the draft", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertNull(opened)
            assertTrue(transfer.pending.value.isEmpty())
            compose.runOnIdle {
                inbox.receive(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "Shared note"))
            }
            confirm.assertDoesNotExist()
            room.performClick()
            confirm.assertIsEnabled()
            assertNull(opened)
            assertEquals("Prior draft", draft.value.text)
            confirm.performClick()
            compose.waitUntil(5000) { draft.value.text == "Prior draft\nShared note" }
            compose.runOnIdle {
                assertEquals(channel, opened)
                assertNull(inbox.pending)
            }
        } finally {
            scope.cancel()
        }
    }
}
