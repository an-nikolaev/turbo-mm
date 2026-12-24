package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException

@OptIn(ExperimentalCoroutinesApi::class)
class OutboxTest {
    private val channel = MessageTarget("c".repeat(26))
    private val thread = channel.copy(rootId = "r".repeat(26))
    private val other = MessageTarget("d".repeat(26))
    private val ids = setOf(channel.channelId, other.channelId)
    private val first = Outgoing("first", channel, "A", emptyList(), 100L)
    private val second = Outgoing("second", channel, "B", emptyList(), 101L)
    private val postId = "p".repeat(26)
    private val self = "s".repeat(26)
    private val photo = Attachment("f".repeat(26), "test.png", 8L)
    private val video = Attachment("v".repeat(26), "test.mp4", 128L)
    private val photos = (1..3).map { Attachment(it.toString().repeat(26), "$it.png", 8L) }
    private val album = first.copy(files = photos)
    private val serverPhotos = listOf(photos[1], photos[0], photos[2])

    private fun post(item: Outgoing) = JSONObject().put("id", postId).put("user_id", self)
        .put("channel_id", item.target.channelId).put("root_id", item.target.rootId)
        .put("message", item.text).put("file_ids", org.json.JSONArray(item.files.map { it.id }))

    private fun TestScope.mediaQueue(execute: suspend (okhttp3.Request) -> String) =
        Outbox(backgroundScope, store, MattermostSender("test", execute), { expired = true },
            StandardTestDispatcher(testScheduler), { sent.add(it) })

    private fun albumPost(item: Outgoing, metadata: List<Attachment> = serverPhotos) =
        post(item).put("create_at", item.at).put("metadata", JSONObject().put("files", JSONArray(metadata.map {
            it.toJson().put("mime_type", if (it in photos) "image/png" else "application/pdf")
        })))

    @Test fun restoredAlbumKeepsSelectionOrderAtHttpConfirmationEvenWhenServerReordersIds() = runTest {
        store.storeOutgoing(album, false)
        val result = albumPost(album.copy(files = serverPhotos))
        val box = mediaQueue { request ->
            calls += request.method
            val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            assertEquals(photos.map { it.id }, body.receiptFiles()?.toList())
            result.toString()
        }
        box.directory(ids, true, self)
        runCurrent()
        assertEquals(1, store.deliveries.size)
        assertTrue(box.items.value.isEmpty())
        box.confirm(checkNotNull(result.receipt()))
        runCurrent()
        assertEquals(listOf("POST"), calls)
        assertEquals(Triple(album.copy(delivery = Delivery.Sending), postId, self), store.deliveries.single())
        assertEquals(listOf(SentMessage(channel, postId)), sent)
        assertTrue(store.queued().isEmpty())
    }

    @Test fun socketBeforeHttpKeepsTheOriginalThreadAlbumExactlyOnce() = runTest {
        val item = album.copy(target = thread)
        val box = mediaQueue { request ->
            calls += request.method
            awaitCancellation()
        }
        box.directory(ids, true, self)
        box.enqueue(item)
        runCurrent()
        assertEquals(Delivery.Sending, box.items.value.single().delivery)
        val receipt = checkNotNull(albumPost(item.copy(files = serverPhotos)).receipt())
        box.confirm(receipt)
        box.confirm(receipt)
        runCurrent()
        assertEquals(listOf("POST"), calls)
        assertEquals(Triple(item.copy(delivery = Delivery.Sending), postId, self), store.deliveries.single())
        assertEquals(listOf(SentMessage(thread, postId)), sent)
        assertTrue(store.queued().isEmpty())
    }

    @Test fun failedAlbumWriteStillDiscardsConfirmedMessageAcrossReconnectAndRestart() = runTest {
        store.failAlbum = true
        val box = mediaQueue { request ->
            calls += request.method
            albumPost(album.copy(files = serverPhotos)).toString()
        }
        box.directory(ids, true, self)
        box.enqueue(album)
        runCurrent()
        assertEquals(1, store.deliveries.size)
        assertTrue(box.items.value.isEmpty())
        assertTrue(store.queued().isEmpty())
        box.directory(ids, true, self)
        mediaQueue { throw AssertionError("Already confirmed") }.directory(ids, true, self)
        runCurrent()
        assertEquals(listOf("POST"), calls)
        assertEquals(listOf(SentMessage(channel, postId)), sent)
    }

    @Test fun onlyAnExactVisiblePostAlbumOverridesImageOrderWithoutIncludingDocuments() {
        val doc = Attachment("d".repeat(26), "document.pdf")
        val item = album.copy(files = listOf(photos[0], doc, photos[1], photos[2]))
        val json = albumPost(item, serverPhotos + doc)
        val parsed = json.toPost(postId, channel.channelId)
        val selected = SentAlbum(channel.channelId, self, item.files.map { it.id })
        val orders = mapOf(postId to selected)
        val serverIds = serverPhotos.map { it.id }
        assertEquals(serverIds, parsed.imageIds)
        assertEquals(photos.map { it.id }, parsed.orderedImages(orders))
        assertEquals(doc.id, parsed.files.single().id)
        assertEquals(serverIds, parsed.orderedImages(emptyMap()))
        assertEquals(serverIds, parsed.copy(id = self).orderedImages(orders))
        assertEquals(serverIds, parsed.copy(channelId = other.channelId).orderedImages(orders))
        assertEquals(serverIds, parsed.copy(userId = postId).orderedImages(orders))
        val changed = item.copy(files = photos + video)
        assertEquals(serverIds, albumPost(changed, serverPhotos + video).toPost(postId, channel.channelId)
            .orderedImages(orders))
        json.getJSONArray("file_ids").put("unknown")
        assertEquals(serverIds, json.toPost(postId, channel.channelId).orderedImages(orders))
        json.getJSONObject("metadata").put("redacted_file_count", 1)
        assertTrue(json.toPost(postId, channel.channelId).orderedImages(orders).isEmpty())
    }

    @Test fun metadataMissingForOnePhotoNeverCreatesAnImageFromTheOrderHint() {
        val partial = albumPost(album, serverPhotos.take(2)).toPost(postId, channel.channelId)
        val orders = mapOf(postId to SentAlbum(channel.channelId, self, photos.map { it.id }))
        assertEquals(photos[2].id, partial.files.single().id)
        assertEquals(photos.take(2).map { it.id }, partial.orderedImages(orders))
    }

    @Test fun uploadResponseCanReorderFilesOrReturnMetadataAndNullRoot() = runTest {
        val item = first.copy(files = listOf(video, photo))
        val result = post(item).put("root_id", JSONObject.NULL)
        val sender = MattermostSender("test") { result.toString() }
        suspend fun send() = sender.send(channel, first.text, first.id, listOf(photo.id, video.id))
        assertEquals(postId, send())
        result.remove("file_ids")
        result.put("metadata", JSONObject().put("files", org.json.JSONArray(item.files.map { it.toJson() })))
        assertEquals(postId, send())
        result.put("file_ids", org.json.JSONArray(listOf(photo.id, photo.id)))
        assertTrue(runCatching { send() }.exceptionOrNull() is IOException)
    }

    @Test fun unconfirmedPhotoDoesNotBlockVideoOrRepeatWhileReadOnlyVerificationWaits() = runTest {
        val gate = CompletableDeferred<Unit>()
        val item = first.copy(files = listOf(photo))
        val movie = second.copy(files = listOf(video))
        val box = mediaQueue { request ->
            calls += request.method
            when {
                request.method == "POST" && calls.size == 1 -> throw IOException()
                request.method == "POST" -> post(movie).put("id", "m".repeat(26)).toString()
                request.url.encodedPath.endsWith("/info") -> {
                    gate.await()
                    JSONObject().put("id", photo.id).put("post_id", postId).toString()
                }
                else -> post(item).toString()
            }
        }
        box.directory(ids, true, self)
        box.enqueue(item)
        runCurrent()
        box.enqueue(movie)
        runCurrent()
        assertEquals(listOf("POST", "GET", "POST"), calls)
        val unresolved = box.items.value.single()
        assertEquals(Delivery.Unconfirmed, unresolved.delivery)
        box.change(unresolved, true)
        gate.complete(Unit)
        runCurrent()
        assertTrue(store.queued().isEmpty())
        assertEquals(2, sent.size)
        assertEquals(listOf("POST", "GET", "POST", "GET"), calls)
    }

    @Test fun restoredUploadRequiresExactOwnerTargetCaptionAndFileSet() = runTest {
        val item = first.copy(files = listOf(photo), delivery = Delivery.Sending)
        store.storeOutgoing(item, false)
        val box = mediaQueue { request ->
            calls += request.method
            if (request.url.encodedPath.endsWith("/info")) JSONObject().put("id", photo.id)
                .put("post_id", postId).toString()
            else post(item).put("message", "different").toString()
        }
        box.directory(ids, true, self)
        runCurrent()
        val receipt = checkNotNull(post(item).receipt())
        listOf(receipt.copy(author = "x".repeat(26)), receipt.copy(target = thread),
            receipt.copy(target = other), receipt.copy(files = setOf(video.id)),
            receipt.copy(pending = "other"), receipt.copy(caption = null)).forEach(box::confirm)
        runCurrent()
        assertEquals(Delivery.Unconfirmed, store.queued().single().delivery)
        box.confirm(receipt)
        box.confirm(receipt)
        runCurrent()
        assertEquals(listOf("GET", "GET"), calls)
        assertEquals(listOf(SentMessage(channel, postId)), sent)
        assertTrue(store.queued().isEmpty())
    }

    @Test fun socketDuringRoomRestoreConfirmsOnlyMatchingPendingId() = runTest {
        val item = first.copy(delivery = Delivery.Sending)
        store.storeOutgoing(item, false)
        val box = queue()
        box.directory(ids, true, self)
        assertNull(post(item).receipt())
        box.confirm(checkNotNull(post(item).put("pending_post_id", item.id).receipt()))
        runCurrent()
        assertEquals(listOf(SentMessage(channel, postId)), sent)
        assertTrue(store.queued().isEmpty())
        assertTrue(calls.isEmpty())
    }

    @Test fun secondLostResponseDuringVerificationIsAlsoCheckedWithoutRefresh() = runTest {
        val gate = CompletableDeferred<Unit>()
        val box = mediaQueue { request ->
            if (request.method == "POST") throw IOException()
            calls += request.url.encodedPath
            gate.await()
            "{}"
        }
        box.directory(ids, true, self)
        box.enqueue(first.copy(files = listOf(photo)))
        runCurrent()
        box.enqueue(second.copy(files = listOf(video)))
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(photo, video).map { "/api/v4/files/${it.id}/info" }, calls)
        assertEquals(2, box.items.value.size)
        assertTrue(box.items.value.all { it.delivery == Delivery.Unconfirmed })
    }

    // As in Room, rewriting a record changes its physical order. Reload through the real codec.
    private class Store : OutboxStore, FeatureCache {
        val rows = linkedMapOf<String, String>()
        val deliveries = mutableListOf<Triple<Outgoing, String, String>>()
        var failAlbum = false
        var beforeWrite: suspend (Outgoing) -> Unit = {}
        override suspend fun read(key: String) = rows[key]
        override suspend fun write(key: String, data: String) { rows[key] = data }
        override suspend fun remove(key: String) { rows.remove(key) }
        override suspend fun queued() = rows.mapNotNull { (key, data) ->
            if (":outbox:" in key) Outgoing.decode(key, data) else null
        }
        override suspend fun storeOutgoing(item: Outgoing, moveDraft: Boolean) {
            beforeWrite(item)
            rows.remove(item.key)
            rows[item.key] = item.encode()
            if (moveDraft) remove(item.target.key)
        }
        override suspend fun discard(item: Outgoing) = remove(item.key)
        override suspend fun delivered(item: Outgoing, postId: String, owner: String) {
            deliveries += Triple(item, postId, owner)
            if (failAlbum) throw IOException("Could not save order")
            discard(item)
        }
    }

    private val store = Store()
    private val sent = mutableListOf<SentMessage>()
    private val calls = mutableListOf<String>()
    private var expired = false
    private fun TestScope.queue(send: suspend (String) -> String = { postId }) = Outbox(
        backgroundScope, store, MessageSender { _, _, key -> calls.add(key); send(key) },
        { expired = true }, StandardTestDispatcher(testScheduler), { sent.add(it) },
    )

    @Test fun offlinePriorityTravelsWithItsUploadAcrossProcessRestart() = runTest {
        val composer = MessageComposer(backgroundScope, store, MessageSender { _, _, _ -> error("offline") },
            {}, StandardTestDispatcher(testScheduler))
        composer.outbox!!.directory(ids, false)
        val draft = composer.open(channel)
        runCurrent()
        composer.setPriority(channel, MessagePriority.Urgent)
        composer.attach(channel, photo)
        composer.send(channel)
        runCurrent()
        assertEquals(MessageDraft(), draft.value)
        val item = store.queued().single()
        assertEquals(MessagePriority.Urgent, item.priority)
        assertNull(Outgoing.decode(item.key, JSONObject(item.encode()).put("priority", "other").toString()))
        assertNull(Outgoing.decode(item.key, item.copy(target = thread).encode()))
        assertEquals(first, Outgoing.decode(first.key, first.encode()))
        val requests = mutableListOf<JSONObject>()
        val restored = mediaQueue { request ->
            val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            requests += body
            body.put("id", postId).toString()
        }
        restored.directory(ids, true, self)
        runCurrent()
        val posted = requests.single()
        assertEquals(item.id, posted.getString("pending_post_id"))
        assertEquals(photo.id, posted.getJSONArray("file_ids").getString(0))
        assertEquals("urgent", posted.getJSONObject("metadata").getJSONObject("priority").getString("priority"))
        assertTrue(store.queued().isEmpty())
    }

    @Test fun offlineThreadKeepsFilesAndNewEditsAndPostsOnceAfterReconnect() = runTest {
        val file = Attachment("f".repeat(26), "test.txt", 8L)
        val bodies = mutableListOf<JSONObject>()
        val sender = MattermostSender("fake") { request ->
            val body = requireNotNull(request.body)
            assertTrue(body.isOneShot())
            val buffer = Buffer()
            body.writeTo(buffer)
            assertEquals(buffer.size, body.contentLength())
            val data = JSONObject(buffer.readUtf8())
            bodies.add(data)
            data.put("id", postId).toString()
        }
        val composer = MessageComposer(backgroundScope, store, sender, {}, StandardTestDispatcher(testScheduler))
        val outbox = requireNotNull(composer.outbox)
        outbox.directory(ids, false)
        val draft = composer.open(thread)
        runCurrent()
        composer.edit(thread, "Offline")
        assertTrue(composer.attach(thread, file))
        composer.send(thread)
        composer.send(thread)
        runCurrent()
        assertEquals(MessageDraft(), draft.value)
        val queued = store.queued().single()
        assertEquals(thread, queued.target)
        assertEquals(listOf(file), queued.files)
        assertFalse(store.rows.containsKey(thread.key))
        composer.edit(thread, "Next draft")
        composer.flush(thread)
        runCurrent()
        assertTrue(bodies.isEmpty())
        outbox.directory(ids, true)
        runCurrent()
        val posted = bodies.single()
        assertEquals("Offline", posted.getString("message"))
        assertEquals(thread.channelId, posted.getString("channel_id"))
        assertEquals(thread.rootId, posted.getString("root_id"))
        assertEquals(file.id, posted.getJSONArray("file_ids").getString(0))
        assertEquals(queued.id, posted.getString("pending_post_id"))
        assertTrue(store.queued().isEmpty())
        assertEquals("Next draft", JSONObject(store.rows.getValue(thread.key)).getString("text"))
    }

    @Test fun restartWithEarlierClockAndRewrittenFailureDoesNotOvertakeFirstPost() = runTest {
        val box = queue { throw ChatHttpException(403) }
        box.directory(ids, false)
        box.enqueue(first)
        box.enqueue(second.copy(at = 50L, sequence = 50L))
        box.directory(ids, true)
        runCurrent()
        assertEquals(listOf(first.id), calls)
        val restored = queue()
        restored.directory(ids, true)
        runCurrent()
        assertEquals(listOf(100L, 50L), restored.items.value.map { it.at })
        assertEquals(Delivery.Rejected, restored.items.value.first().delivery)
        assertEquals(listOf(first.id), calls)
        restored.change(restored.items.value.first(), retry = false)
        runCurrent()
        assertEquals(listOf(first.id, second.id), calls)
        assertTrue(restored.items.value.isEmpty())
    }

    @Test fun retryOnlyAfterExplicitConfirmationWhenResponseLostAndOtherThreadsStillSend() = runTest {
        val box = queue { if (calls.size == 1) throw IOException("lost response") else postId }
        box.directory(ids, false)
        box.enqueue(first)
        box.enqueue(second)
        box.enqueue(Outgoing("reply", thread, "C", emptyList(), 102L))
        box.directory(ids, true)
        runCurrent()
        assertEquals(listOf(first.id, "reply"), calls)
        box.directory(ids, true)
        runCurrent()
        val failed = box.items.value.first()
        assertEquals(Delivery.Unconfirmed, failed.delivery)
        assertEquals(2, calls.size)
        box.change(failed, retry = true)
        runCurrent()
        assertEquals(listOf(first.id, "reply", first.id, second.id), calls)
        assertEquals(listOf(thread, channel, channel), sent.map { it.target })
    }

    @Test fun interruptedPostNeedsConfirmationAndUnknownStatesDoNotPoisonTheQueue() = runTest {
        store.rows[first.key] = JSONObject(first.encode()).put("delivery", "unknown").toString()
        store.storeOutgoing(second.copy(delivery = Delivery.Sending), false)
        store.storeOutgoing(Outgoing("third", other, "C", emptyList(), 102L), false)
        val box = queue()
        box.directory(ids, true)
        runCurrent()
        assertEquals(listOf("third"), calls)
        assertEquals(Delivery.Unconfirmed, box.items.value.single().delivery)
    }

    @Test fun transientConnectFailureRecoversInOrderWithoutARefresh() = runTest {
        val box = queue {
            when (calls.size) {
                1 -> throw UnknownHostException()
                2 -> throw java.net.NoRouteToHostException()
                else -> postId
            }
        }
        box.directory(ids, false)
        box.enqueue(first.copy(target = thread))
        box.enqueue(second.copy(target = thread))
        box.directory(ids, true)
        advanceTimeBy(2_000)
        assertEquals(listOf(first.id), calls)
        advanceTimeBy(6_000)
        assertEquals(listOf(first.id, first.id), calls)
        runCurrent()
        assertEquals(listOf(first.id, first.id, first.id, second.id), calls)
        assertEquals(listOf(thread, thread), sent.map { it.target })
        assertTrue(store.queued().isEmpty())
    }

    @Test fun retriesStopUntilFreshDirectoryAndNeverWakeAPausedOrRevokedSession() = runTest {
        val box = queue { throw ConnectException() }
        box.directory(ids, true)
        box.enqueue(first)
        advanceTimeBy(300_000)
        assertEquals(4, calls.size)
        assertEquals(listOf(first), store.queued())
        box.directory(ids, true)
        runCurrent()
        box.pause()
        advanceTimeBy(60_000)
        assertEquals(5, calls.size)
        box.directory(ids, true)
        runCurrent()
        box.directory(setOf(other.channelId), true)
        advanceTimeBy(60_000)
        assertEquals(6, calls.size)
        assertTrue(box.items.value.isEmpty())
    }

    @Test fun pauseDuringConnectAndDiscardDuringDelayDoNotSendAgain() = runTest {
        val release = CompletableDeferred<Unit>()
        val box = queue { release.await(); throw ConnectException() }
        box.directory(ids, true)
        box.enqueue(first)
        runCurrent()
        box.pause()
        release.complete(Unit)
        advanceTimeBy(60_000)
        assertEquals(1, calls.size)
        box.directory(ids, true)
        runCurrent()
        box.change(first, retry = false)
        advanceTimeBy(60_000)
        assertEquals(2, calls.size)
        assertTrue(store.queued().isEmpty())
    }

    @Test fun lostResponseNeverReplaysThePostAndLateEchoUnblocksTheNextText() = runTest {
        val box = mediaQueue { request ->
            val body = checkNotNull(request.body)
            assertTrue(body.isOneShot())
            val pending = JSONObject(Buffer().also { body.writeTo(it) }.readUtf8()).getString("pending_post_id")
            calls += pending
            if (pending == first.id) throw java.net.SocketTimeoutException("lost response")
            post(second).toString()
        }
        box.directory(ids, false, self)
        box.enqueue(first)
        box.enqueue(second)
        box.directory(ids, true)
        repeat(3) { advanceTimeBy(60_000); box.directory(ids, true) }
        runCurrent()
        assertEquals(listOf(first.id), calls)
        assertEquals(Delivery.Unconfirmed, box.items.value.first().delivery)
        box.confirm(checkNotNull(post(first).put("pending_post_id", first.id).receipt()))
        runCurrent()
        assertEquals(listOf(first.id, second.id), calls)
        assertTrue(store.queued().isEmpty())
    }

    @Test fun freshDirectoryBypassesBackoffIncludingRefreshDuringPersistence() = runTest {
        val writing = CompletableDeferred<Unit>()
        val box = queue {
            when (calls.size) {
                1 -> throw UnknownHostException()
                2 -> throw ConnectException()
                else -> postId
            }
        }
        box.directory(ids, false)
        box.enqueue(first)
        box.directory(ids, true)
        runCurrent()
        assertEquals(Delivery.Waiting, box.items.value.single().delivery)
        assertEquals(1, calls.size)
        store.beforeWrite = { if (it.delivery == Delivery.Waiting) writing.await() }
        box.directory(ids, true)
        runCurrent()
        assertEquals(2, calls.size)
        box.directory(ids, true)
        writing.complete(Unit)
        runCurrent()
        assertEquals(3, calls.size)
        assertTrue(store.queued().isEmpty())
    }

    @Test fun discardHiddenBeforeStorageIoAndPauseBeforeNetworkRestoresWaiting() = runTest {
        val writing = CompletableDeferred<Unit>()
        val box = queue()
        box.directory(ids, false)
        box.enqueue(first)
        store.beforeWrite = { if (it.delivery == Delivery.Sending) writing.await() }
        box.directory(ids, true)
        runCurrent()
        assertEquals(Delivery.Sending, box.items.value.single().delivery)
        assertTrue(calls.isEmpty())
        box.pause()
        writing.complete(Unit)
        runCurrent()
        assertEquals(listOf(first), store.queued())
        box.change(first, retry = false)
        runCurrent()
        box.directory(ids, true)
        runCurrent()
        assertTrue(calls.isEmpty())
        assertTrue(store.queued().isEmpty())
    }

    @Test fun failedStorageDoesNotSendOrLeaveASendingIndicator() = runTest {
        val box = queue()
        box.directory(ids, false)
        box.enqueue(first)
        store.beforeWrite = { throw IOException("full") }
        box.directory(ids, true)
        runCurrent()
        assertEquals(listOf(first), box.items.value)
        assertTrue(calls.isEmpty())
        store.beforeWrite = {}
        box.directory(ids, true)
        runCurrent()
        assertEquals(listOf(first.id), calls)
    }

    @Test fun revokedChannelCancelsInFlightAndUnauthorizedStopsOtherDeliveries() = runTest {
        val box = queue { if (it == first.id) awaitCancellation() else throw ChatHttpException(401) }
        box.directory(ids, false)
        box.enqueue(first)
        box.enqueue(second.copy(target = other))
        box.directory(ids, true)
        runCurrent()
        assertEquals(listOf(first.id), calls)
        box.directory(setOf(other.channelId), true)
        runCurrent()
        assertTrue(expired)
        assertEquals(listOf(first.id, second.id), calls)
        assertEquals(other, box.items.value.single().target)
        assertTrue(sent.isEmpty())
    }
}
