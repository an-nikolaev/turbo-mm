package dev.mmalt

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class MessageEditsTest {
    private val me = "m".repeat(26)
    private val id = "p".repeat(26)
    private val channel = "c".repeat(26)
    private val root = "r".repeat(26)
    private val post = ChatPost(id, channel, me, "Текст", 1, reply = true, rootId = root, otherFiles = 1)
    private fun response(text: String) = JSONObject().put("id", id).put("user_id", me).put("channel_id", channel)
        .put("message", text).put("root_id", root).put("create_at", 1).put("file_ids", org.json.JSONArray().put(root))

    @Test fun patchOnlySendsRawMessageAndNeverChangesReplyOrAttachmentMetadata() = runTest {
        val newText = "Изменено\n**жирный**"
        val requests = mutableListOf<String>()
        val api = MattermostEdits("fake") { request ->
            requests += request.method
            assertEquals("Bearer fake", request.header("Authorization"))
            if (request.method == "GET") {
                assertEquals("/api/v4/posts/$id", request.url.encodedPath)
                response("Текст").toString()
            } else {
                assertEquals("/api/v4/posts/$id/patch", request.url.encodedPath)
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals(1, body.length())
                assertEquals(newText, body.getString("message"))
                response(newText).put("edit_at", 2).toString()
            }
        }
        assertEquals("Текст", api.original(post, me))
        val edited = post.copy(text = api.save(post, me, newText))
        assertEquals(newText, edited.text)
        assertEquals("$newText\nВложения · 1", edited.displayText(UiStrings.Russian))
        for (target in listOf(post.copy(userId = root), post.copy(system = true), post.copy(deleted = true),
            post.copy(authorOverride = "hook"), post.copy(id = "../bad"))) {
            assertTrue(runCatching { api.original(target, me) }.isFailure)
            assertTrue(runCatching { api.save(target, me, newText) }.isFailure)
        }
        assertTrue(runCatching { api.save(post, me, "  ") }.isFailure)
        assertEquals(listOf("GET", "PUT"), requests)
    }

    @Test fun rejectsRemoteMismatchAndUnconfirmedEdit() = runTest {
        for ((key, value) in mapOf("id" to root, "user_id" to root, "root_id" to "", "channel_id" to root,
            "delete_at" to 8, "type" to "burn_on_read", "props" to JSONObject().put("from_webhook", "true"),
            "message" to "old")) {
            val api = MattermostEdits("fake") { response("new").put(key, value).toString() }
            assertTrue(key, runCatching { api.save(post, me, "new") }.exceptionOrNull() is IOException)
        }
    }

    @Test fun attachmentsCanChangeWithoutRetypingCaptionAndLatestFilesAreKept() = runTest {
        val photo = Attachment("i".repeat(26), "new.png")
        val old = Attachment(root, "old.pdf")
        var uploads = 0
        val api = MattermostEdits("fake") { request ->
            val result = response("Текст")
            val files = JSONArray().put(old.toJson())
            if (request.method == "PUT") {
                uploads++
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals("Текст", body.getString("message"))
                assertEquals(listOf(root, photo.id), body.receiptFiles()?.toList())
                result.getJSONArray("file_ids").put(photo.id)
                files.put(photo.toJson().put("mime_type", "image/png"))
            }
            result.put("metadata", JSONObject().put("files", files)).toString()
        }
        var saved: ChatPost? = null
        val editor = PostEditor(this, api, StandardTestDispatcher(testScheduler), {}, savedFiles = { saved = it }) { _, _ ->
            fail("Text-only edit")
        }
        editor.open(post, me)
        runCurrent()
        assertEquals(listOf(old), editor.state.value!!.files)
        assertFalse(editor.state.value!!.canSave)
        assertFalse(editor.attach(channel, photo))
        assertTrue(editor.attach(id, photo))
        assertTrue(editor.state.value!!.canSave)
        editor.confirm()
        runCurrent()
        assertEquals(1, uploads)
        assertNull(editor.state.value)
        val updated = checkNotNull(saved)
        assertEquals(listOf(photo.id), updated.imageIds)
        assertEquals(listOf(old), updated.files)
        assertEquals(1, updated.otherFiles)
        val local = post.copy(replyCount = 3, following = true, reactions = listOf("heart:$me"))
        val applied = local.applyEdit(updated.text, updated)
        assertEquals(local.copy(edited = true, imageIds = listOf(photo.id), files = listOf(old)), applied)
    }

    private fun photos(text: String, ids: List<String>) = response(text)
        .put("file_ids", JSONArray(ids))
        .put("metadata", JSONObject().put("files", JSONArray(ids.reversed().map {
            Attachment(it, "photo.jpg").toJson().put("mime_type", "image/jpeg")
        })))

    private fun timedPhotos(wire: List<String>, metadata: List<String>): JSONObject {
        val byTime = listOf(root, channel, me)
        val row = photos("old", metadata.reversed()).put("file_ids", JSONArray(wire))
        val files = row.getJSONObject("metadata").getJSONArray("files")
        metadata.forEachIndexed { i, id -> files.getJSONObject(i).put("create_at", 1 + byTime.indexOf(id)) }
        return row
    }

    private class Albums : SentAlbumStore {
        override val sentAlbums = MutableStateFlow(emptyMap<String, SentAlbum>())
        var writes = 0
        var failWrites = false
        override suspend fun setSentAlbum(postId: String, album: SentAlbum) {
            writes++
            if (failWrites) throw IOException()
            sentAlbums.value = if (album.fileIds.size < 2) sentAlbums.value - postId
                else sentAlbums.value + (postId to album)
        }
    }

    @Test fun onlyAnExactAlbumChangesTheInitialOrderAndCaptionEditsKeepIt() = runTest {
        val wire = listOf(root, channel, me)
        val album = SentAlbum(channel, me, listOf(channel, me, root))
        val albums = Albums()
        val api = MattermostEdits("fake") { request ->
            photos(if (request.method == "GET") "old" else "new", wire).toString()
        }
        var saved: String? = null
        val editor = PostEditor(this, api, StandardTestDispatcher(testScheduler), {}, albums = albums) { _, text ->
            saved = text
        }
        for (stale in listOf(album.copy(channelId = root), album.copy(userId = root),
            album.copy(fileIds = listOf(root, me, id)), album.copy(fileIds = wire + root))) {
            albums.sentAlbums.value = mapOf(id to stale)
            editor.open(post, me)
            runCurrent()
            assertEquals(wire.reversed(), editor.state.value!!.files.map { it.id })
            editor.close()
        }
        albums.sentAlbums.value = mapOf(id to album)
        editor.open(post, me)
        runCurrent()
        val edit = editor.state.value!!
        assertEquals(wire, edit.originalWireIds)
        assertEquals(album.fileIds, edit.originalIds)
        assertEquals(album.fileIds, edit.files.map { it.id })
        assertFalse(edit.canSave)
        editor.change("new")
        editor.confirm()
        runCurrent()
        assertEquals("new", saved)
        assertEquals(0, albums.writes)
    }

    @Test fun rejectedDragClearsThePreviousLocalOrderForTheSameFiles() = runTest {
        val wire = listOf(root, channel, me)
        val albums = Albums()
        albums.sentAlbums.value = mapOf(id to SentAlbum(channel, me, listOf(root, me, channel)))
        val methods = mutableListOf<String>()
        val api = MattermostEdits("fake") { request ->
            methods += request.method
            photos("old", wire).toString()
        }
        var saved: ChatPost? = null
        val editor = PostEditor(this, api, StandardTestDispatcher(testScheduler), {},
            savedFiles = { saved = it }, albums = albums) { _, _ -> }
        editor.open(post, me)
        runCurrent()
        val files = editor.state.value!!.files
        editor.reorderFiles(id, listOf(files[2], files[0], files[1]))
        editor.confirm()
        advanceUntilIdle()
        assertTrue(editor.state.value!!.orderRejected)
        assertNull(albums.sentAlbums.value[id])
        assertEquals(wire.reversed(), saved?.imageIds)
        assertEquals(listOf("GET", "GET", "PUT", "GET", "GET"), methods)
    }

    @Test fun keepingOnePhotoClearsTheAlbumAndCacheFailureNeverRetriesThePatch() = runTest {
        val wire = listOf(root, channel)
        for (failure in listOf(false, true)) {
            val albums = Albums()
            albums.sentAlbums.value = mapOf(id to SentAlbum(channel, me, wire))
            albums.failWrites = failure
            var writes = 0
            val api = MattermostEdits("fake") { request ->
                if (request.method == "PUT") writes++
                photos("old", if (writes == 0) wire else listOf(root)).toString()
            }
            var saved: ChatPost? = null
            val editor = PostEditor(this, api, StandardTestDispatcher(testScheduler), {},
                savedFiles = { saved = it }, albums = albums) { _, _ -> }
            editor.open(post, me)
            runCurrent()
            editor.detach(channel)
            editor.confirm()
            advanceUntilIdle()
            assertEquals(1, writes)
            assertEquals(1, albums.writes)
            if (!failure) assertNull(albums.sentAlbums.value[id])
            assertNull(editor.state.value)
            assertEquals(listOf(root), saved?.imageIds)
        }
    }

    @Test fun movingOnlyExistingPhotosSendsOneOrderedPatchAndRecognizesACompletedRetry() = runTest {
        val wire = listOf(root, channel, me)
        val moved = listOf(channel, me, root)
        val methods = mutableListOf<String>()
        val api = MattermostEdits("fake") { request ->
            methods += request.method
            if (request.method == "PUT") {
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals(moved, body.receiptFiles()?.toList())
            }
            when (methods.size) {
                1 -> photos("old", wire)
                // Partial metadata plus a placeholder would look like the requested order.
                2 -> photos("old", listOf(me, channel)).put("file_ids", JSONArray(wire))
                else -> photos("old", moved.reversed()).put("file_ids", JSONArray(moved))
            }.toString()
        }
        val editor = PostEditor(this, api, StandardTestDispatcher(testScheduler), {}) { _, _ -> }
        editor.open(post, me)
        runCurrent()
        val files = editor.state.value!!.files
        val order = listOf(files[1], files[0], files[2])
        editor.reorderFiles(root, order)
        editor.reorderFiles(id, order.drop(1))
        assertFalse(editor.state.value!!.canSave)
        editor.reorderFiles(id, order)
        val edit = editor.state.value!!
        assertTrue(edit.canSave)
        editor.confirm()
        editor.reorderFiles(id, files)
        assertEquals(order, editor.state.value!!.files)
        advanceUntilIdle()
        assertNull(editor.state.value)
        assertEquals(moved, api.saveFiles(edit).imageIds)
        assertEquals(listOf("GET", "GET", "PUT", "GET"), methods)
    }

    @Test fun draggingIntoPreexistingMetadataOrderStillWritesAndChecksWireOrder() = runTest {
        val wire = listOf(root, channel, me)
        val target = listOf(me, root, channel)
        for (accept in listOf(true, false)) {
            val methods = mutableListOf<String>()
            var current = wire
            val api = MattermostEdits("fake") { request ->
                methods += request.method
                if (request.method == "PUT") {
                    val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                    assertEquals(target, body.receiptFiles()?.toList())
                    if (accept) current = target
                }
                timedPhotos(current, target).toString()
            }
            val loaded = api.load(EditState(post, me))
            assertEquals(wire, loaded.originalIds)
            val edit = loaded.copy(files = listOf(loaded.files.last()) + loaded.files.dropLast(1))
            if (accept) {
                assertEquals(target, api.saveFiles(edit).imageIds)
                assertEquals(target, api.saveFiles(edit).imageIds)
                assertEquals(listOf("GET", "GET", "PUT", "GET"), methods)
            } else {
                val error = runCatching { api.saveFiles(edit) }.exceptionOrNull()
                assertEquals(wire, (error as EditOrderRejected).updated.imageIds)
                assertEquals(listOf("GET", "GET", "PUT", "GET", "GET"), methods)
            }
        }
    }

    @Test fun changedMetadataCanStillConfirmAnInterruptedDragWithStableWireIds() = runTest {
        val wire = listOf(root, channel, me)
        val target = listOf(me, root, channel)
        var reads = 0
        val api = MattermostEdits("fake") { request ->
            assertEquals("GET", request.method)
            timedPhotos(wire, if (++reads == 1) wire else target).toString()
        }
        val edit = api.load(EditState(post, me))
        assertEquals(target, api.saveFiles(edit.copy(files = listOf(edit.files.last()) + edit.files.dropLast(1))).imageIds)
        assertEquals(2, reads)
    }

    @Test fun rejectedDragRestoresDesktopOrderAndClearsTheLocalAlbum() = runTest {
        val wire = listOf(root, channel, me)
        val metadata = listOf(me, root, channel)
        val album = SentAlbum(channel, me, listOf(root, me, channel))
        val albums = Albums()
        albums.sentAlbums.value = mapOf(id to album)
        val api = MattermostEdits("fake") { timedPhotos(wire, metadata).toString() }
        var saved: ChatPost? = null
        val editor = PostEditor(this, api, StandardTestDispatcher(testScheduler), {},
            savedFiles = { saved = it }, albums = albums) { _, _ -> }
        editor.open(post, me)
        runCurrent()
        val files = editor.state.value!!.files
        assertEquals(album.fileIds, files.map { it.id })
        editor.reorderFiles(id, listOf(files.last()) + files.dropLast(1))
        editor.confirm()
        advanceUntilIdle()
        assertTrue(editor.state.value!!.orderRejected)
        assertNull(albums.sentAlbums.value[id])
        assertEquals(timedPhotos(wire, metadata).toPost(id, channel).imageIds, saved?.imageIds)
        assertEquals(wire, saved?.imageIds)
    }

    @Test fun replacingThenDraggingPhotosReportsIgnoredOrderWithoutResubmittingFiles() = runTest {
        val files = listOf(Attachment(channel, "a.jpg"), Attachment(me, "b.jpg"))
        val methods = mutableListOf<String>()
        val api = MattermostEdits("fake") { request ->
            methods += request.method
            if (request.method == "PUT") {
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals(listOf(me, channel), body.receiptFiles()?.toList())
            }
            if (methods.size < 3) response("old").toString() else photos("old", listOf(me, channel)).toString()
        }
        var saved: ChatPost? = null
        val editor = PostEditor(this, api, StandardTestDispatcher(testScheduler), {}, savedFiles = { saved = it }) { _, _ -> }
        editor.open(post, me)
        runCurrent()
        editor.detach(root)
        files.forEach { assertTrue(editor.attach(id, it)) }
        editor.reorderFiles(id, files.reversed())
        editor.confirm()
        advanceUntilIdle()
        assertEquals(listOf(channel, me), saved?.imageIds)
        assertTrue(editor.state.value!!.orderRejected)
        assertFalse(editor.state.value!!.canSave)
        editor.confirm()
        advanceUntilIdle()
        assertEquals(listOf("GET", "GET", "PUT", "GET", "GET"), methods)
    }

    @Test fun anotherDeviceReorderingOriginalsStopsAnOverwritingDrag() = runTest {
        val wire = listOf(root, channel, me)
        var reads = 0
        val api = MattermostEdits("fake") { request ->
            assertEquals("GET", request.method)
            photos("old", wire).apply {
                if (++reads == 2) put("file_ids", JSONArray(listOf(me, root, channel)))
            }.toString()
        }
        val edit = api.load(EditState(post, me))
        val reordered = listOf(edit.files[1], edit.files[0], edit.files[2])
        assertTrue(runCatching { api.saveFiles(edit.copy(files = reordered)) }.exceptionOrNull() is EditConflict)
        assertEquals(2, reads)
    }

    @Test fun missingPatchReceiptWithNewUploadsInServerOrderDoesNotResubmit() = runTest {
        val files = listOf(Attachment(channel, "a.jpg"), Attachment(me, "b.jpg"))
        val edit = EditState(post, me, "old", "old", originalIds = listOf(root),
            files = files.reversed(), beforeReorder = files)
        var reads = 0
        val api = MattermostEdits("fake") { request ->
            assertEquals("GET", request.method)
            reads++
            photos("old", listOf(me, channel)).put("file_ids", JSONArray(listOf(channel, me))).toString()
        }
        val error = runCatching { api.saveFiles(edit) }.exceptionOrNull()
        assertEquals(listOf(channel, me), (error as EditOrderRejected).updated.imageIds)
        assertEquals(3, reads)
    }

    @Test fun replacingAllPhotosKeepsTheSelectedOrderSeparatelyFromTheServerResponse() = runTest {
        val old = listOf(root, "o".repeat(26))
        val files = ('a'..'d').map { Attachment(it.toString().repeat(26), "photo.jpg") }
        val ids = files.map { it.id }
        val albums = Albums()
        val methods = mutableListOf<String>()
        val api = MattermostEdits("fake") { request ->
            methods += request.method
            if (request.method == "PUT") {
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals(ids, body.receiptFiles()?.toList())
                photos("Текст", ids).toString()
            } else photos("Текст", old).toString()
        }
        var saved: ChatPost? = null
        val editor = PostEditor(this, api, StandardTestDispatcher(testScheduler), {},
            savedFiles = { saved = it }, albums = albums) { _, _ ->
            fail("Unexpected text-only confirmation")
        }
        editor.open(post, me)
        runCurrent()
        assertEquals(old.reversed(), editor.state.value!!.files.map { it.id })
        assertFalse(editor.state.value!!.canSave)
        old.forEach(editor::detach)
        files.forEach { assertTrue(editor.attach(id, it)) }
        editor.confirm()
        advanceUntilIdle()
        assertNull(editor.state.value)
        assertEquals(ids.reversed(), saved?.imageIds)
        assertEquals(SentAlbum(channel, me, ids), albums.sentAlbums.value[id])
        assertEquals(ids, saved?.orderedImages(albums.sentAlbums.value))
        assertEquals(0, saved?.otherFiles)
        assertEquals(listOf("GET", "GET", "PUT"), methods)
    }

    @Test fun partialEditKeepsServerIdsWhileShowingThumbnailsInMetadataOrder() = runTest {
        val old = listOf(root, channel, me)
        val added = Attachment("x".repeat(26), "new.jpg")
        val sent = listOf(root, me, added.id)
        val api = MattermostEdits("fake") { request ->
            if (request.method == "PUT") {
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals(sent, body.receiptFiles()?.toList())
                photos("old", sent).toString()
            } else photos("old", old).toString()
        }
        val edit = api.load(EditState(post, me))
        assertEquals(old.reversed(), edit.files.map { it.id })
        assertFalse(edit.filesChanged)
        val result = api.saveFiles(edit.copy(files = edit.files.filterNot { it.id == channel } + added))
        assertEquals(sent.reversed(), result.imageIds)
    }

    @Test fun staleReadThenMetadataOnlyConfirmsReorderedFilesAndRetryDoesNotWrite() = runTest {
        val files = listOf(Attachment(channel, "a.jpg"), Attachment(me, "b.jpg"))
        val edit = EditState(post, me, "old", "new", originalIds = listOf(root), files = files)
        val methods = mutableListOf<String>()
        val api = MattermostEdits("fake") { request ->
            methods += request.method
            when (methods.size) {
                1 -> response("old")
                2 -> response("new").apply { remove("file_ids") }
                3 -> response("new")
                else -> photos("new", listOf(channel, me)).apply { remove("file_ids") }
            }.toString()
        }
        assertEquals(listOf(me, channel), api.saveFiles(edit).imageIds)
        assertEquals(listOf(me, channel), api.saveFiles(edit).imageIds)
        assertEquals(listOf("GET", "PUT", "GET", "GET", "GET"), methods)
    }

    @Test fun retryWithIdsOnlyRecoversImageMetadataWithoutAnotherWrite() = runTest {
        val edit = EditState(post, me, "old", "new", originalIds = listOf(root),
            files = listOf(Attachment(channel, "a.jpg")))
        val methods = mutableListOf<String>()
        val api = MattermostEdits("fake") { request ->
            methods += request.method
            photos("new", listOf(channel)).apply { if (methods.size == 1) remove("metadata") }.toString()
        }
        assertEquals(listOf(channel), api.saveFiles(edit).imageIds)
        assertEquals(listOf("GET", "GET"), methods)
    }

    @Test fun equalCountDuplicatesRedactionAndStaleMetadataDoNotConfirmTheFiles() = runTest {
        val edit = EditState(post, me, "old", "new", originalIds = listOf(root),
            files = listOf(Attachment(channel, "a.jpg"), Attachment(me, "b.jpg")))
        for (result in listOf(
            photos("new", listOf(channel, root)), photos("new", listOf(channel, channel)),
            photos("new", listOf(me, channel)).apply { getJSONObject("metadata").put("redacted_file_count", 1) },
            photos("new", listOf(me, channel)).put("file_ids", JSONArray()),
        )) {
            val methods = mutableListOf<String>()
            val api = MattermostEdits("fake") { request ->
                methods += request.method
                if (methods.size == 1) response("old").toString() else result.toString()
            }
            assertTrue(runCatching { api.saveFiles(edit) }.exceptionOrNull() is EditFilesRejected)
            assertEquals(listOf("GET", "PUT", "GET", "GET"), methods)
        }
    }

    @Test fun patchWithoutAFileListDoesNotProveAllFilesWereRemoved() = runTest {
        val edit = EditState(post, me, "old", "old", originalIds = listOf(root))
        val methods = mutableListOf<String>()
        val api = MattermostEdits("fake") { request ->
            methods += request.method
            response("old").apply { if (request.method == "PUT") remove("file_ids") }.toString()
        }
        assertTrue(runCatching { api.saveFiles(edit) }.exceptionOrNull() is EditFilesRejected)
        assertEquals(listOf("GET", "PUT", "GET", "GET"), methods)
    }

    @Test fun matchingPhotosAloneCannotConfirmAChangedCaption() = runTest {
        val edit = EditState(post, me, "old", "new", originalIds = listOf(root),
            files = listOf(Attachment(channel, "a.jpg")))
        val methods = mutableListOf<String>()
        val api = MattermostEdits("fake") { request ->
            methods += request.method
            if (methods.size == 1) response("old").toString() else photos("third", listOf(channel)).toString()
        }
        assertTrue(runCatching { api.saveFiles(edit) }.exceptionOrNull() is EditConflict)
        assertEquals(listOf("GET", "PUT", "GET"), methods)
    }

    @Test fun cannotRemoveTheLastFileFromAnEmptyPostButCanReplaceIt() = runTest {
        val file = Attachment("d".repeat(26), "doc.txt")
        var writes = 0
        val api = MattermostEdits("fake") { request ->
            if (request.method == "PUT") {
                writes++
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals("", body.getString("message"))
                assertEquals(setOf(file.id), body.receiptFiles())
                response("").put("file_ids", JSONArray().put(file.id))
                    .put("metadata", JSONObject().put("files", JSONArray().put(file.toJson()))).toString()
            } else response("").toString()
        }
        var result: ChatPost? = null
        val editor = PostEditor(this, api, StandardTestDispatcher(testScheduler), {}) { value, _ -> result = value }
        editor.open(post, me)
        runCurrent()
        editor.detach(root)
        assertFalse(editor.state.value!!.canSave)
        editor.confirm()
        runCurrent()
        assertEquals(0, writes)
        assertTrue(editor.attach(id, file))
        editor.confirm()
        runCurrent()
        assertEquals(1, writes)
        assertEquals(listOf(file), result?.files)
    }

    @Test fun fileEditsRejectConflictsAndDoNotResendAnAlreadyConfirmedWrite() = runTest {
        val edit = EditState(post, me, original = "old", text = "edited", busy = false, originalIds = listOf(root))
        var writes = 0
        var remote = response("changed elsewhere")
        val api = MattermostEdits("fake") { request ->
            if (request.method == "PUT") {
                writes++
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals(0, body.getJSONArray("file_ids").length())
                response("edited").toString() // Old server silently ignored file_ids.
            } else remote.toString()
        }
        assertTrue(runCatching { api.saveFiles(edit) }.exceptionOrNull() is EditConflict)
        remote = response("old").put("file_ids", JSONArray().put(channel))
        assertTrue(runCatching { api.saveFiles(edit) }.exceptionOrNull() is EditConflict)
        assertEquals(0, writes)
        remote = response("old")
        assertTrue(runCatching { api.saveFiles(edit) }.exceptionOrNull() is IOException)
        assertEquals(1, writes)
        remote = response("edited").put("file_ids", JSONArray())
        assertEquals(emptyList<Attachment>(), api.saveFiles(edit).files)
        assertEquals(1, writes)
    }

    @Test fun redactedFilesAreNeverReplaced() = runTest {
        val api = MattermostEdits("fake") {
            response("old").put("metadata", JSONObject().put("redacted_file_count", 1)).toString()
        }
        val edit = api.load(EditState(post, me))
        assertFalse(edit.canAttach)
        assertTrue(edit.copy(text = "new").canSave)
        assertFalse(edit.copy(text = "").canSave)
    }

    @Test fun oldServerThatOnlySavedTextDoesNotReportAttachmentSuccess() = runTest {
        var remoteText = "old"
        var textSaved: String? = null
        var writes = 0
        val api = MattermostEdits("fake") { request ->
            if (request.method == "PUT") {
                writes++
                remoteText = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).getString("message")
            }
            response(remoteText).toString()
        }
        val editor = PostEditor(this, api, StandardTestDispatcher(testScheduler), {},
            savedFiles = { fail("File removal ignored by server") }) { _, text -> textSaved = text }
        editor.open(post, me)
        runCurrent()
        editor.detach(root)
        editor.change("new")
        editor.confirm()
        advanceUntilIdle()
        assertEquals("new", textSaved)
        assertTrue(editor.state.value!!.filesRejected)
        assertFalse(editor.state.value!!.canSave)
        editor.confirm()
        runCurrent()
        assertEquals(1, writes)
    }

    @Test fun retryKeepsTextWithoutResendingAutomaticallyAndExpiresOn401() = runTest {
        var count = 0
        var expired = false
        var saved: String? = null
        val api = MattermostEdits("fake") {
            when (++count) {
                1, 3 -> throw IOException()
                2 -> response("old").toString()
                4 -> response("new").toString()
                else -> throw ChatHttpException(401)
            }
        }
        val editor = PostEditor(this, api, StandardTestDispatcher(testScheduler), { expired = true }) { p, text ->
            assertEquals(post, p)
            saved = text
        }
        editor.open(post, me)
        runCurrent()
        assertNotNull(editor.state.value!!.error)
        editor.confirm()
        runCurrent()
        assertEquals("old", editor.state.value!!.text)
        editor.confirm()
        assertEquals(2, count)
        editor.change("new")
        editor.confirm()
        editor.confirm()
        runCurrent()
        assertEquals(3, count)
        assertEquals("new", editor.state.value!!.text)
        assertNotNull(editor.state.value!!.error)
        assertNull(saved)
        editor.confirm()
        runCurrent()
        assertEquals("new", saved)
        assertNull(editor.state.value)
        editor.open(post, me)
        runCurrent()
        assertTrue(expired)
        assertNull(editor.state.value)
    }
}
