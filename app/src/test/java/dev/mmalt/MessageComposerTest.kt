package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class MessageComposerTest {
    private val channel = MessageTarget("c".repeat(26))
    private val thread = channel.copy(rootId = "r".repeat(26))
    private val other = MessageTarget("d".repeat(26))
    private val postId = "p".repeat(26)
    private val saved = mutableMapOf<String, String>()
    private val cache = object : FeatureCache {
        override suspend fun read(key: String) = saved[key]
        override suspend fun write(key: String, data: String) { saved[key] = data }
        override suspend fun remove(key: String) { saved.remove(key) }
    }
    private val noSend = MessageSender { _, _, _ -> error("Unexpected automatic post") }

    @Test fun rearrangedPhotoOrderSurvivesDraftRestoreAndSend() = runTest {
        val files = ('a'..'c').map { Attachment(it.toString().repeat(26), "$it.jpg") }
        val moved = listOf(files[2], files[0], files[1])
        val requests = mutableListOf<JSONObject>()
        val sender = MattermostSender("fake") { request ->
            val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            requests += body
            body.put("id", postId).toString()
        }
        fun create() = MessageComposer(backgroundScope, cache, sender, {}, StandardTestDispatcher(testScheduler))
        val composer = create()
        val state = composer.open(channel)
        runCurrent()
        files.forEach { assertTrue(composer.attach(channel, it)) }
        composer.reorderFiles(channel, moved.drop(1))
        composer.reorderFiles(channel, listOf(files[0], files[1], files[0]))
        composer.reorderFiles(channel, moved.drop(1) + Attachment(postId, "other.jpg"))
        assertEquals(files, state.value.files)
        composer.reorderFiles(channel, moved)
        runCurrent()
        val restored = create()
        val draft = restored.open(channel)
        runCurrent()
        assertEquals(moved, draft.value.files)
        restored.send(channel)
        restored.reorderFiles(channel, files)
        runCurrent()
        assertEquals(moved.map { it.id }, requests.single().receiptFiles()?.toList())
        assertTrue(draft.value.files.isEmpty())
    }

    @Test fun priorityIsRootOnlyAndSurvivesDraftEditsUntilConfirmed() = runTest {
        val requests = mutableListOf<JSONObject>()
        val gate = CompletableDeferred<Unit>()
        val sender = MattermostSender("fake") { request ->
            val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            requests += body
            gate.await()
            if (requests.size == 1) throw IOException("lost")
            body.put("id", postId).toString()
        }
        fun create() = MessageComposer(backgroundScope, cache, sender, {}, StandardTestDispatcher(testScheduler))
        val composer = create()
        val draft = composer.open(channel)
        val reply = composer.open(thread)
        composer.setPriority(channel, MessagePriority.Urgent)
        runCurrent()
        assertNull(draft.value.priority)
        composer.setPriority(thread, MessagePriority.Urgent)
        assertNull(reply.value.priority)
        composer.setPriority(channel, MessagePriority.Important)
        composer.edit(channel, "one")
        val file = Attachment("f".repeat(26), "test.txt")
        composer.attach(channel, file)
        composer.detach(channel, file.id)
        composer.flush(channel)
        runCurrent()
        val next = create()
        val restored = next.open(channel)
        runCurrent()
        assertEquals(MessageDraft("one", priority = MessagePriority.Important), restored.value)
        next.send(channel)
        next.setPriority(channel, null)
        runCurrent()
        assertEquals(MessagePriority.Important, restored.value.priority)
        gate.complete(Unit)
        runCurrent()
        next.setPriority(channel, MessagePriority.Urgent)
        assertEquals(SendIssue.Unconfirmed, restored.value.issue)
        assertEquals(MessagePriority.Important, restored.value.priority)
        next.send(channel, confirmRetry = true)
        runCurrent()
        assertEquals(2, requests.size)
        assertEquals(requests.first().getString("pending_post_id"), requests.last().getString("pending_post_id"))
        requests.forEach {
            val options = it.getJSONObject("metadata").getJSONObject("priority")
            assertEquals("important", options.getString("priority"))
            assertEquals(1, options.length())
        }
        assertEquals(MessageDraft(), restored.value)
        assertTrue(saved.isEmpty())
        assertTrue(runCatching { sender.send(thread, "hello", "key", emptyList(), MessagePriority.Urgent) }
            .exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun onlyPostsTheRequestedTextAndDestinationAndChecksServerResponse() = runTest {
        val text = "  Первая строка\n> цитата 😀\n"
        for (target in listOf(channel, thread)) {
            val api = MattermostSender("fake") { request ->
                assertEquals("POST", request.method)
                assertEquals("$SERVER/api/v4/posts", request.url.toString())
                assertEquals("Bearer fake", request.header("Authorization"))
                val buffer = Buffer()
                request.body!!.writeTo(buffer)
                val body = JSONObject(buffer.readUtf8())
                assertEquals(if (target == thread) 4 else 3, body.length())
                assertEquals(channel.channelId, body.getString("channel_id"))
                assertEquals(target.rootId, body.optString("root_id"))
                assertEquals(target == thread, body.has("root_id"))
                assertEquals(text, body.getString("message"))
                assertEquals("pending", body.getString("pending_post_id"))
                body.put("id", postId).toString()
            }
            assertEquals(postId, api.send(target, text, "pending"))
        }
        val mismatched = MattermostSender("fake") {
            JSONObject().put("id", postId).put("channel_id", other.channelId).toString()
        }
        assertTrue(runCatching { mismatched.send(channel, text, "p") }.exceptionOrNull() is IOException)
        val rootless = MattermostSender("fake") {
            JSONObject().put("id", postId).put("channel_id", channel.channelId).toString()
        }
        assertTrue(runCatching { rootless.send(thread, text, "p") }.exceptionOrNull() is IOException)
        assertTrue(runCatching { rootless.send(thread.copy(rootId = "bad"), text, "p") }
            .exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { rootless.send(channel, "  ", "p") }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun draftsStaySeparateAndRestoreWithoutSendingOnStartup() = runTest {
        fun composer() = MessageComposer(backgroundScope, cache, noSend, {}, StandardTestDispatcher(testScheduler))
        val first = composer()
        val targets = listOf(channel, thread, other)
        targets.forEach { first.open(it) }
        runCurrent()
        targets.forEachIndexed { index, target ->
            first.edit(target, "old")
            first.edit(target, "draft $index")
        }
        first.flush(channel)
        runCurrent()
        assertEquals(setOf(channel.key), saved.keys)
        advanceTimeBy(200)
        runCurrent()
        val restored = composer()
        val drafts = targets.map { restored.open(it) }
        runCurrent()
        drafts.forEachIndexed { index, draft -> assertEquals(MessageDraft("draft $index"), draft.value) }
        restored.edit(channel, "")
        restored.flush(channel)
        runCurrent()
        assertEquals(setOf(thread.key, other.key), saved.keys)
    }

    @Test fun oneInFlightSendPerDestinationAndNoDraftLossOnNavigation() = runTest {
        val calls = mutableListOf<Pair<MessageTarget, String>>()
        val waiting = CompletableDeferred<Unit>()
        val sender = MessageSender { target, text, _ ->
            calls += target to text
            waiting.await()
            postId
        }
        val composer = MessageComposer(backgroundScope, cache, sender, {}, StandardTestDispatcher(testScheduler))
        val emitted = async { composer.sent.first() }
        val draft = composer.open(thread)
        runCurrent()
        composer.edit(thread, "   ")
        composer.send(thread)
        composer.edit(thread, "reply")
        repeat(2) { composer.send(thread) }
        composer.edit(thread, "ignored")
        val room = composer.open(channel)
        runCurrent()
        composer.edit(channel, "another draft")
        composer.flush(channel)
        runCurrent()
        assertEquals(listOf(thread to "reply"), calls)
        assertTrue(draft.value.sending)
        assertEquals("reply", draft.value.text)
        assertEquals(setOf(channel.key, thread.key), saved.keys)
        waiting.complete(Unit)
        runCurrent()
        assertEquals(SentMessage(thread, postId), emitted.await())
        assertEquals(MessageDraft(), draft.value)
        assertEquals("another draft", room.value.text)
        assertEquals(setOf(channel.key), saved.keys)
    }

    @Test fun ambiguousFailureRequiresExplicitRetryWithSameKeyEvenAfterRestart() = runTest {
        val keys = mutableListOf<String>()
        val sender = MessageSender { _, _, id ->
            keys += id
            if (keys.size < 3) throw IOException("Confirmation lost")
            postId
        }
        fun composer() = MessageComposer(backgroundScope, cache, sender, {}, StandardTestDispatcher(testScheduler))
        val first = composer()
        first.open(channel)
        runCurrent()
        first.edit(channel, "test")
        first.send(channel)
        runCurrent()
        val next = composer()
        val draft = next.open(channel)
        runCurrent()
        assertEquals(SendIssue.Unconfirmed, draft.value.issue)
        assertEquals("test", draft.value.text)
        next.send(channel)
        runCurrent()
        assertEquals(1, keys.size)
        next.send(channel, confirmRetry = true)
        runCurrent()
        assertEquals(2, keys.size)
        assertEquals(keys.first(), keys.last())
        next.edit(channel, "changed")
        next.send(channel)
        runCurrent()
        assertNotEquals(keys.first(), keys.last())
        assertTrue(saved.isEmpty())
    }

    @Test fun rejectedPostKeepsDraftAndUnauthorizedResponseExpiresSession() = runTest {
        var code = 403
        var expired = false
        val sender = MessageSender { _, _, _ -> throw ChatHttpException(code) }
        val composer = MessageComposer(backgroundScope, cache, sender, { expired = true }, StandardTestDispatcher(testScheduler))
        val draft = composer.open(channel)
        runCurrent()
        composer.edit(channel, "kept")
        composer.send(channel)
        runCurrent()
        assertEquals(MessageDraft("kept", issue = SendIssue.NoAccess), draft.value)
        assertFalse(expired)
        code = 401
        composer.send(channel)
        runCurrent()
        assertTrue(expired)
    }

    @Test fun membershipLossCancelsAllChannelEditorsAndUnrelatedDraftSurvives() = runTest {
        var cancelled = false
        val sender = MessageSender { _, _, _ ->
            try { awaitCancellation() } finally { cancelled = true }
        }
        val composer = MessageComposer(backgroundScope, cache, sender, {}, StandardTestDispatcher(testScheduler))
        listOf(channel, thread, other).forEach { composer.open(it) }
        runCurrent()
        composer.edit(channel, "abandoned")
        composer.edit(thread, "aborted")
        composer.edit(other, "kept")
        composer.send(thread)
        runCurrent()
        saved.remove(thread.key) // Room drops this namespace when access is revoked.
        composer.retain(setOf(other.channelId))
        advanceTimeBy(200)
        runCurrent()
        assertTrue(cancelled)
        assertEquals(setOf(other.key), saved.keys)
        val restored = composer.open(thread)
        runCurrent()
        assertEquals(MessageDraft(), restored.value)
    }
}
