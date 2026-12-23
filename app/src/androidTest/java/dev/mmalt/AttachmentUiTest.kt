package dev.mmalt

import android.content.ContentUris
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.content.FileProvider
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID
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

    @Test fun savingRejectsInternalDestinationWithoutChangingIt() = runBlocking<Unit> {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = AttachmentReader(scope, context, client, "test-only") {}
        val destination = File.createTempFile("export-", ".txt",
            File(context.cacheDir, "photo-edits").apply { mkdirs() })
        try {
            destination.writeText("original")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.attachments", destination)
            reader.view(file, {}) { _, temp ->
                val error = runCatching { reader.save(temp, uri) {} }.exceptionOrNull()
                assertTrue(error is IllegalArgumentException)
            }
            assertEquals("original", destination.readText())
        } finally {
            scope.cancel()
            destination.delete()
        }
    }

    private val photoKey = "turbo-test-${UUID.randomUUID()}"
    private data class Download(val uri: Uri, val name: String, val folder: String, val pending: Boolean)

    @RequiresApi(29)
    @Suppress("DEPRECATION") // Include unfinished rows on Android 10 as well.
    private fun photos(): List<Download> {
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING)
        val rows = context.contentResolver.query(MediaStore.setIncludePending(downloads), columns,
            "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?", arrayOf("%$photoKey%"), null)
        return checkNotNull(rows).use {
            buildList {
                while (it.moveToNext()) add(Download(ContentUris.withAppendedId(downloads, it.getLong(0)),
                    it.getString(1), it.getString(2), it.getInt(3) != 0))
            }
        }
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun savingAnOriginalTwiceKeepsBothCopiesInDownloadsWithoutAPicker() {
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish") || Build.PRODUCT.startsWith("sdk_gphone"))
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("preview.gif").use { it.readBytes() }
        val names = listOf("$photoKey.gif", "$photoKey.gif", "$photoKey-no-extension")
        val metadata = names.map { file.copy(name = it, size = bytes.size.toLong()).toJson().toString().toByteArray() }.iterator()
        val photosClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request.url.encodedPath)
            val data = if (request.url.encodedPath == "$path/info") metadata.next() else bytes
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("Synthetic").body(data.toResponseBody()).build()
        }.build()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = AttachmentReader(scope, context, photosClient, photoKey) {}
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalAttachments provides reader) {
                        Column(Modifier.safeDrawingPadding()) { SaveOriginal(file.id) }
                    }
                }
            }
            assertTrue(photos().isEmpty())
            for (count in 1..names.size) {
                compose.onNodeWithTag("save-original-${file.id}").performClick()
                compose.waitUntil(10000) {
                    requests.size == 2 * count && compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
                        photos().count { !it.pending } == count
                }
            }
            val copies = photos()
            assertEquals(names.size, copies.size)
            assertEquals(names.size, copies.map { it.name }.distinct().size)
            assertTrue(copies.any { it.name == names.first() })
            for (copy in copies) {
                assertEquals(Environment.DIRECTORY_DOWNLOADS, copy.folder.trimEnd('/'))
                assertEquals("image/gif", context.contentResolver.getType(copy.uri))
                assertArrayEquals(bytes, context.contentResolver.openInputStream(copy.uri)!!.use { it.readBytes() })
            }
        } finally {
            scope.cancel()
            photos().forEach { context.contentResolver.delete(it.uri, null, null) }
        }
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun failedAndCancelledSavesLeaveNoPendingDownload() = runBlocking<Unit> {
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish") || Build.PRODUCT.startsWith("sdk_gphone"))
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = AttachmentReader(scope, context, client, photoKey) {}
        val temp = File.createTempFile("image", ".gif", context.cacheDir)
        try {
            temp.writeBytes(InstrumentationRegistry.getInstrumentation().context.assets.open("preview.gif").use { it.readBytes() })
            val failure = runCatching {
                reader.savePhotoToDownloads(temp, "$photoKey.gif", "image/gif") {
                    if (it.bytes > 0) throw IOException("Interrupted write")
                }
            }.exceptionOrNull()
            assertEquals("Interrupted write", failure?.message)
            assertTrue(photos().isEmpty())
            val job = launch {
                reader.savePhotoToDownloads(temp, "$photoKey.gif", "image/gif") {
                    if (it.bytes > 0) this@launch.cancel()
                }
            }
            job.join()
            assertTrue(job.isCancelled)
            assertTrue(photos().isEmpty())
        } finally {
            scope.cancel()
            temp.delete()
            photos().forEach { context.contentResolver.delete(it.uri, null, null) }
        }
    }

    @Test fun apkDetectionChecksExtensionAndViewerMimeIndependently() {
        assertTrue(isApkAttachment("build.Apk", "application/octet-stream"))
        assertTrue(isApkAttachment("download.bin", "application/vnd.android.package-archive"))
        assertFalse(isApkAttachment("build.apk.pdf", "application/pdf"))
        assertFalse(isApkAttachment("video.mp4", "video/mp4"))
    }

    @Test fun chatApkOffersOnlySaveAfterDownload() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = AttachmentReader(scope, context, client, "test-only") {}
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalAttachments provides reader, LocalStrings provides UiStrings.English) {
                        Column(Modifier.safeDrawingPadding()) { AttachmentList(listOf(file.copy(name = "Synthetic.APK"))) }
                    }
                }
            }
            compose.onNodeWithTag("file-${file.id}").performClick()
            compose.waitUntil(5000) { compose.onAllNodesWithTag("save-file").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("save-file").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("open-file").assertDoesNotExist()
            compose.onNodeWithTag("play-video").assertDoesNotExist()
            assertEquals(listOf(path), requests.toList())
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

    @Test fun editUploadIsolatedFromDraftAndRemovedFilesNeverReachPatch() = runBlocking<Unit> {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val user = "u".repeat(26)
        val channel = "c".repeat(26)
        val id = "p".repeat(26)
        val old = Attachment("f".repeat(26), "old.pdf")
        val post = ChatPost(id, channel, user, "caption", 5)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Room", 5)), user)
        val reader = AttachmentReader(scope, context, client, "test-only") {}
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("Unexpected send") }, {})
        val target = MessageTarget(channel)
        val draft = compose.runOnIdle { composer.open(target) }
        var result: ChatPost? = null
        val api = MattermostEdits("fake") { request ->
            val attached = if (request.method == "PUT") {
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals(setOf(file.id), body.receiptFiles())
                file
            } else old
            JSONObject().put("id", id).put("channel_id", channel).put("user_id", user)
                .put("message", post.text).put("create_at", 5).put("file_ids", JSONArray().put(attached.id))
                .put("metadata", JSONObject().put("files", JSONArray().put(attached.toJson()))).toString()
        }
        val editor = PostEditor(scope, api, Dispatchers.IO, {}, reader, savedFiles = { result = it }) { _, _ ->
            fail("Unexpected text-only edit")
        }
        try {
            compose.setContent { MaterialTheme { EditPostDialog(editor, directory) } }
            compose.waitUntil(5000) { !draft.value.loading }
            compose.runOnIdle { composer.edit(target, "not part of the edit"); editor.open(post, user) }
            compose.waitUntil(5000) { editor.state.value?.original != null }
            for (tag in listOf("attach", "format-toggle")) {
                compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag("edit-actions")))
                    .assertIsDisplayed().assertIsEnabled()
            }
            compose.onNodeWithTag("edit-save").assertIsNotEnabled()
            compose.onNodeWithTag("detach-${old.id}").performClick()
            reader.view(file, {}) { _, temp ->
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.attachments", temp, file.name)
                compose.runOnIdle {
                    assertTrue(reader.addToEdit(id, listOf(uri), editor))
                    editor.confirm()
                    assertFalse(editor.state.value!!.busy)
                }
                compose.waitUntil(5000) { editor.state.value?.files == listOf(file) && reader.pending.value.isEmpty() }
            }
            compose.onNodeWithTag("edit-save").assertIsEnabled().performClick()
            compose.waitUntil(5000) { editor.state.value == null }
            compose.runOnIdle {
                assertEquals(listOf(file), result?.files)
                assertEquals("not part of the edit", draft.value.text)
                assertTrue(draft.value.files.isEmpty())
            }
        } finally { scope.cancel() }
    }

    private val picks = listOf("z", "b", "m").map { Attachment(it.repeat(26), "$it.pdf", 4) }

    private fun retrySelection(test: (CoroutineScope, AttachmentReader, List<Uri>) -> Unit) = runBlocking<Unit> {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val attempts = CopyOnWriteArrayList<String>()
        val uploads = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (code, data) = if (request.method == "POST") {
                val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                val picked = picks.singleOrNull { "filename=\"${it.name}\"" in body }
                    ?: throw IOException("Unexpected multipart filename")
                attempts.add(picked.name)
                if (picked == picks.first() && attempts.count { it == picked.name } == 1) 500 to ""
                else 201 to """{"file_infos":[${picked.toJson()}]}"""
            } else 200 to "test"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(code).message("Synthetic").body(data.toResponseBody()).build()
        }.build()
        val reader = AttachmentReader(scope, context, uploads, "test-only") {}
        try {
            reader.view(file, {}) { _, temp ->
                val uris = picks.map {
                    FileProvider.getUriForFile(context, "${context.packageName}.attachments", temp, it.name)
                }
                test(scope, reader, uris)
                assertEquals(picks.map { it.name } + picks.first().name, attempts.toList())
            }
        } finally { scope.cancel() }
    }

    private fun failedFirst(reader: AttachmentReader): Long {
        compose.waitUntil(5000) { reader.pending.value.singleOrNull()?.issue == TransferIssue.Failed }
        val pending = reader.pending.value.single()
        assertEquals(picks.first().name, pending.name)
        return pending.key
    }

    @Test fun retryInEditRestoresPickerOrderInEditorAndPatch() = retrySelection { scope, reader, uris ->
        val user = "u".repeat(26)
        val post = ChatPost("p".repeat(26), "c".repeat(26), user, "caption", 5)
        val patches = CopyOnWriteArrayList<List<String>>()
        val api = MattermostEdits("fake") { request ->
            val attached = if (request.method == "PUT") {
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                val ids = body.getJSONArray("file_ids")
                patches.add(List(ids.length()) { ids.getString(it) })
                picks
            } else emptyList()
            JSONObject().put("id", post.id).put("channel_id", post.channelId).put("user_id", user)
                .put("message", post.text).put("create_at", 5).put("file_ids", JSONArray(attached.map { it.id }))
                .put("metadata", JSONObject().put("files", JSONArray(attached.map { it.toJson() }))).toString()
        }
        val editor = PostEditor(scope, api, Dispatchers.IO, {}, reader) { _, _ -> }
        val directory = Directory(listOf(ChatChannel(post.channelId, ChannelKind.Public, "Room", 5)), user)
        compose.setContent { MaterialTheme { EditPostDialog(editor, directory) } }
        compose.runOnIdle { editor.open(post, user) }
        compose.waitUntil(5000) { editor.state.value?.canAttach == true }
        compose.runOnIdle { assertTrue(reader.addToEdit(post.id, uris, editor)) }
        val key = failedFirst(reader)
        assertEquals(picks.drop(1), editor.state.value?.files)
        compose.onNodeWithTag("edit-save").assertIsNotEnabled()
        compose.runOnIdle { reader.uploadEdit(key, editor) }
        compose.waitUntil(5000) { reader.pending.value.isEmpty() }
        assertEquals(picks, editor.state.value?.files)
        compose.onNodeWithTag("edit-save").assertIsEnabled().performClick()
        compose.waitUntil(5000) { editor.state.value == null }
        assertEquals(listOf(picks.map { it.id }), patches.toList())
    }

    @Test fun retryInReplyKeepsOrderAfterRemovalAndLeavesChannelAlone() = retrySelection { scope, reader, uris ->
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        val posts = CopyOnWriteArrayList<List<String>>()
        val sender = MattermostSender("fake") { request ->
            val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            val ids = body.getJSONArray("file_ids")
            posts.add(List(ids.length()) { ids.getString(it) })
            body.put("id", "s".repeat(26)).toString()
        }
        val composer = MessageComposer(scope, cache, sender, {})
        val target = MessageTarget("c".repeat(26), "p".repeat(26))
        val channel = MessageTarget(target.channelId)
        compose.setContent {
            CompositionLocalProvider(LocalAttachments provides reader, LocalComposer provides composer) {
                MaterialTheme { Column(Modifier.safeDrawingPadding()) { MessageInput(target.channelId, target.rootId) } }
            }
        }
        val reply = compose.runOnIdle { composer.open(target) }
        val other = compose.runOnIdle { composer.open(channel) }
        compose.waitUntil(5000) { !reply.value.loading && !other.value.loading }
        compose.runOnIdle { assertTrue(reader.add(target, uris, composer)) }
        val key = failedFirst(reader)
        assertEquals(picks.drop(1), reply.value.files)
        compose.onNodeWithTag("send-message").assertIsNotEnabled()
        compose.runOnIdle {
            composer.detach(target, picks[1].id)
            assertTrue(composer.attach(channel, file))
            reader.upload(key, composer)
        }
        compose.waitUntil(5000) { reader.pending.value.isEmpty() }
        val expected = listOf(picks.first(), picks.last())
        assertEquals(expected, reply.value.files)
        compose.onNodeWithTag("send-message").assertIsEnabled().performClick()
        compose.waitUntil(5000) { posts.isNotEmpty() && !reply.value.sending }
        assertEquals(listOf(expected.map { it.id }), posts.toList())
        assertTrue(reply.value.files.isEmpty())
        assertEquals(listOf(file), other.value.files)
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
            fun bounds(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val field = bounds("message-input")
            val actions = bounds("message-actions")
            assertTrue(field.bottom <= actions.top)
            assertTrue(field.width >= actions.width * .9f)
            val buttons = listOf("attach", "format-toggle", "message-emoji", "send-message").map(::bounds)
            for (button in buttons) assertTrue(actions.contains(button.center))
            assertTrue(buttons.zipWithNext().all { (left, right) -> left.right <= right.left })
            assertTrue(buttons.last().center.x > actions.left + actions.width * .85f)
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
