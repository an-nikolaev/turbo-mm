package dev.mmalt

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class AttachmentUiTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = Attachment("a".repeat(26), "Synthetic.pdf", 4)
    private val path = "/api/v4/files/${file.id}"
    private val requests = CopyOnWriteArrayList<String>()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests.add(request.url.encodedPath)
        val (code, data) = when {
            request.url.encodedPath == "$path/info" -> 200 to file.toJson().toString()
            request.url.encodedPath == path -> 200 to "test"
            request.method == "POST" -> {
                val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                if ("test" in body && "Synthetic.pdf" in body) 201 to """{"file_infos":[${file.toJson()}]}"""
                else 400 to ""
            }
            else -> 403 to ""
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(code).message("Synthetic").body(data.toResponseBody()).build()
    }.build()

    @Test fun explicitTapDownloadsAndEnablesViewAndSaveOnlyAfterSuccess() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = AttachmentReader(scope, context, client, "test-only") {}
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalAttachments provides reader, LocalStrings provides UiStrings.English) {
                        Column(Modifier.safeDrawingPadding()) {
                            AttachmentList(listOf(Attachment(file.id, "")))
                            SaveOriginal(file.id)
                        }
                    }
                }
            }
            compose.onNodeWithTag("save-original-${file.id}").assertIsDisplayed()
            assertTrue(requests.isEmpty())
            compose.onNodeWithTag("file-${file.id}").performClick()
            compose.waitUntil(5000) { compose.onAllNodesWithTag("open-file").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("save-file").assertIsDisplayed()
            assertEquals(listOf("$path/info", path), requests.toList())
            compose.onNodeWithText("Close").performClick()
        } finally {
            scope.cancel()
        }
    }

    @Test fun pauseKeepsTheFirstBytesPrivateUntilResumeCompletes() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val firstChunk = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pausedClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val range = request.header("Range")
            requests.add(range.orEmpty())
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .header("ETag", "\"version-one\"").message("Synthetic")
            if (range == null) {
                response.code(200).body(object : ResponseBody() {
                    private val source = object : ForwardingSource(Buffer().writeUtf8("te")) {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            val count = super.read(sink, byteCount)
                            if (count < 0) {
                                firstChunk.countDown()
                                release.await(10, TimeUnit.SECONDS)
                                throw IOException("Interrupted")
                            }
                            return count
                        }
                    }.buffer()
                    override fun contentType() = null
                    override fun contentLength() = 4L
                    override fun source() = source
                })
            } else {
                response.code(206).header("Content-Range", "bytes 2-3/4").body("st".toResponseBody())
            }
            response.build()
        }.build()
        // An interrupted test can leave a resumable partial download in the app cache.
        val reader = AttachmentReader(scope, context, pausedClient, "pause-test-" + java.util.UUID.randomUUID()) {}
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                        AttachmentDialog(reader, file) {}
                    }
                }
            }
            assertTrue(firstChunk.await(5, TimeUnit.SECONDS))
            compose.waitUntil(5000) { compose.onAllNodesWithTag("pause-download").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("pause-download").performClick()
            compose.onNodeWithTag("resume-download").assertIsDisplayed()
            compose.onNodeWithTag("open-file").assertDoesNotExist()
            compose.onNodeWithTag("save-file").assertDoesNotExist()
            release.countDown()
            compose.onNodeWithTag("resume-download").performClick()
            compose.waitUntil(5000) { compose.onAllNodesWithTag("save-file").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(listOf("", "bytes=2-"), requests.toList())
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    @Test fun bookmarkedFileUsesTheSameViewerOnlyAfterTap() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = AttachmentReader(scope, context, client, "test-only") {}
        try {
            val info = ChannelInfo("room", listOf(ChannelBookmark("doc", "Reference", file = Attachment(file.id, ""))))
            compose.setContent {
                CompositionLocalProvider(LocalAttachments provides reader, LocalStrings provides UiStrings.English) {
                    MaterialTheme { Column(Modifier.safeDrawingPadding()) { ChannelInfoBar(info) } }
                }
            }
            compose.onNodeWithText("Reference").assertIsDisplayed()
            assertTrue(requests.isEmpty())
            compose.onNodeWithTag("channel-bookmark-doc").performClick()
            compose.waitUntil(5000) { compose.onAllNodesWithTag("open-file").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("save-file").assertIsDisplayed()
            assertEquals(listOf("$path/info", path), requests.toList())
            compose.onNodeWithText("Close").performClick()
        } finally {
            scope.cancel()
        }
    }

    @Test fun deniedFileCannotBeOpenedOrSaved() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = AttachmentReader(scope, context, client, "test-only") {}
        val denied = file.copy(id = "b".repeat(26))
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalAttachments provides reader, LocalStrings provides UiStrings.English) {
                        Column(Modifier.safeDrawingPadding()) { AttachmentList(listOf(denied)) }
                    }
                }
            }
            compose.onNodeWithTag("file-${denied.id}").assertIsDisplayed().performClick()
            compose.waitUntil(5000) { requests.isNotEmpty() }
            assertEquals(listOf("/api/v4/files/${denied.id}"), requests.toList())
            try {
                compose.waitUntil(5000) {
                    compose.onAllNodesWithTag("transfer-error", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
            } catch (e: ComposeTimeoutException) {
                val roots = compose.onAllNodes(isRoot(), useUnmergedTree = true)
                val tree = roots.fetchSemanticsNodes().indices.joinToString("\n") { roots[it].printToString() }
                throw AssertionError(tree, e)
            }
            compose.onNodeWithTag("transfer-error", useUnmergedTree = true)
                .assertIsDisplayed().assertTextEquals("File unavailable")
            compose.onNodeWithText("Retry").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("open-file").assertDoesNotExist()
            compose.onNodeWithTag("save-file").assertDoesNotExist()
            compose.onNodeWithText("Close").performClick()
        } finally {
            scope.cancel()
        }
    }

    @Test fun providerUploadIsScopedToThreadAndCanBeRemovedWithoutSending() = runBlocking<Unit> {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        val target = MessageTarget("c".repeat(26), "p".repeat(26))
        val reader = AttachmentReader(scope, context, client, "test-only") {}
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("Unexpected send") }, {})
        val draft = compose.runOnIdle { composer.open(target) }
        val chat = compose.runOnIdle { composer.open(MessageTarget(target.channelId)) }
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalAttachments provides reader, LocalComposer provides composer) {
                        MessageInput(target.channelId, target.rootId)
                    }
                }
            }
            compose.waitUntil(5000) { !draft.value.loading && !chat.value.loading }
            compose.onNodeWithTag("attach").assertIsDisplayed()
            compose.onNodeWithTag("send-message").assertIsNotEnabled()
            lateinit var local: File
            reader.view(file, {}) { _, temp ->
                local = temp
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.attachments", temp, file.name)
                assertEquals("test", context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
                compose.runOnIdle {
                    assertTrue(reader.add(target, listOf(uri), composer))
                    assertTrue(reader.add(target, listOf(uri), composer))
                }
                compose.waitUntil(5000) { draft.value.files == listOf(file) && reader.pending.value.isEmpty() }
                assertEquals(1, requests.count { it == "/api/v4/files" })
                assertTrue(chat.value.files.isEmpty())
                compose.onNodeWithTag("send-message").assertIsEnabled()
                compose.onNodeWithTag("detach-${file.id}").performClick()
                compose.onNodeWithTag("send-message").assertIsNotEnabled()
                assertTrue(draft.value.files.isEmpty())
            }
            assertFalse(local.exists())
        } finally {
            scope.cancel()
        }
    }
}
