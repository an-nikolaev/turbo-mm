package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduledTest {
    private val self = "u".repeat(26)
    private val team = "t".repeat(26)
    private val room = "c".repeat(26)
    private val dm = "d".repeat(26)
    private val id = "p".repeat(26)
    private val attachment = Attachment("a".repeat(26), "doc.pdf", 27)
    private val thread = MessageTarget(room, "r".repeat(26))
    private val at = System.currentTimeMillis() + 7200_000L
    private val directory = Directory(listOf(
        ChatChannel(room, ChannelKind.Public, "Room", 4L, teamId = team),
        ChatChannel(dm, ChannelKind.Direct, "DM", 4L),
    ), self)
    private val storage = mutableMapOf<String, String>()
    private val cache = object : FeatureCache {
        override suspend fun read(key: String) = storage[key]
        override suspend fun write(key: String, data: String) { storage[key] = data }
        override suspend fun remove(key: String) { storage.remove(key) }
    }
    private val noSend = MessageSender { _, _, _ -> error("Unexpected direct send") }
    private fun Request.json() = JSONObject(Buffer().also { body!!.writeTo(it) }.readUtf8())
    private fun scheduled(channel: String = room, key: String = id) = JSONObject()
        .put("user_id", self).put("id", key).put("channel_id", channel).put("message", "test")
        .put("create_at", 100).put("scheduled_at", at).put("props", JSONObject().put("unchanged", 1))
    private fun list(post: JSONObject, direct: JSONArray = JSONArray()) = JSONObject()
        .put(team, JSONArray().put(post)).put("directChannels", direct).toString()

    @Test fun presetDaysUseLocalCalendarIncludingNextMondayAndDst() {
        val monday = LocalDate.parse("2026-12-21")
        val tomorrow = SchedulePreset.decode(-1, 0)
        val next = SchedulePreset.decode(-1, 1)
        assertEquals(LocalDateTime.parse("2026-12-22T09:00"), tomorrow.next(monday))
        assertEquals(LocalDateTime.parse("2026-12-28T09:00"), next.next(monday))
        assertEquals(tomorrow.next(monday.minusDays(1)), next.next(monday.minusDays(1)))
        val custom = SchedulePreset(7, LocalTime.of(23, 59))
        assertEquals(custom, SchedulePreset.decode(custom.encoded, 0))
        val zone = ZoneId.of("Europe/Berlin")
        assertNull(LocalDateTime.parse("2026-03-29T02:30").scheduleTime(zone))
        val first = tomorrow.next(LocalDate.parse("2026-03-27")).scheduleTime(zone)!!
        val second = tomorrow.next(LocalDate.parse("2026-03-28")).scheduleTime(zone)!!
        assertEquals(23L * 3600_000, second - first)
    }

    @Test fun regularFileOnlySendKeepsTheThreadAndClearsUploadedFilesOnlyOnSuccess() = runTest {
        val calls = mutableListOf<String>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sender = MattermostSender("fake") { request ->
            val body = request.json()
            calls += body.getString("pending_post_id")
            assertEquals("/api/v4/posts", request.url.encodedPath)
            assertEquals(thread.rootId, body.getString("root_id"))
            assertEquals("", body.getString("message"))
            assertEquals(attachment.id, body.getJSONArray("file_ids").getString(0))
            if (calls.size == 1) throw ChatHttpException(403)
            body.put("id", id).toString()
        }
        val composer = MessageComposer(backgroundScope, cache, sender, {}, dispatcher)
        val state = composer.open(thread)
        runCurrent()
        assertTrue(composer.attach(thread, attachment))
        assertFalse(composer.attach(thread, attachment))
        composer.edit(thread, "temp")
        composer.edit(thread, "")
        assertTrue(state.value.canSend)
        composer.send(thread)
        runCurrent()
        assertEquals(listOf(attachment), state.value.files)
        assertEquals(SendIssue.NoAccess, state.value.issue)
        composer.send(thread)
        runCurrent()
        assertEquals(2, calls.size)
        assertEquals(MessageDraft(), state.value)
        assertTrue(storage.isEmpty())
    }

    @Test fun priorityCannotBeSilentlyDroppedByScheduling() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ScheduledApi("fake") { throw AssertionError("Priority post scheduled") }
        val reader = ScheduledReader(backgroundScope, api, {}, dispatcher)
        reader.updateDirectory(directory)
        val composer = MessageComposer(backgroundScope, cache, noSend, {}, dispatcher)
        val target = MessageTarget(room)
        val state = composer.open(target)
        runCurrent()
        composer.edit(target, "urgent")
        composer.setPriority(target, MessagePriority.Urgent)
        composer.schedule(target, reader, at)
        runCurrent()
        assertEquals(MessageDraft("urgent", priority = MessagePriority.Urgent), state.value)
    }

    @Test fun schedulingAfterTimeoutRestoresTheDraftAndReconcilesByGetOnly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val methods = mutableListOf<String>()
        var server: JSONObject? = null
        val api = ScheduledApi("fake") { request ->
            assertEquals("Bearer fake", request.header("Authorization"))
            methods += request.method
            if (request.method == "POST") {
                val body = request.json()
                assertEquals("/api/v4/posts/schedule", request.url.encodedPath)
                assertEquals(room, body.getString("channel_id"))
                assertEquals(thread.rootId, body.getString("root_id"))
                assertEquals(attachment.id, body.getJSONArray("file_ids").getString(0))
                assertEquals("Test", body.getString("message"))
                assertEquals(at, body.getLong("scheduled_at"))
                assertEquals(26, body.getString("id").length)
                server = body.put("user_id", self)
                throw IOException("Timeout after commit")
            }
            assertEquals("/api/v4/posts/scheduled/team/$team", request.url.encodedPath)
            assertEquals("false", request.url.queryParameter("includeDirectChannels"))
            list(server!!)
        }
        val reader = ScheduledReader(backgroundScope, api, {}, dispatcher)
        reader.updateDirectory(directory)
        fun composer() = MessageComposer(backgroundScope, cache, noSend, {}, dispatcher)
        val first = composer()
        val state = first.open(thread)
        runCurrent()
        first.edit(thread, "Test")
        first.attach(thread, attachment)
        repeat(2) { first.schedule(thread, reader, at) }
        assertFalse(first.attach(thread, attachment.copy(id = "b".repeat(26))))
        first.detach(thread, attachment.id)
        runCurrent()
        assertEquals(SendIssue.ScheduleUnknown, state.value.issue)
        val second = composer()
        val restored = second.open(thread)
        runCurrent()
        assertEquals(state.value, restored.value)
        assertTrue(restored.value.locked)
        second.edit(thread, "Test ")
        assertFalse(second.attach(thread, attachment.copy(id = "z".repeat(26))))
        second.detach(thread, attachment.id)
        assertEquals(state.value, restored.value)
        second.send(thread, confirmRetry = true)
        second.schedule(thread, reader, at + 1)
        runCurrent()
        assertEquals(listOf("POST"), methods)
        second.schedule(thread, reader, at)
        runCurrent()
        assertEquals(listOf("POST", "GET"), methods)
        assertEquals(MessageDraft(), restored.value)
        assertEquals(thread, reader.state.value.posts.single().target)
        assertTrue(storage.isEmpty())
    }

    @Test fun failedScheduleNeverDiscardsTheFileOnlyDraftOrAutomaticallyRetries() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val composer = MessageComposer(backgroundScope, cache, noSend, {}, dispatcher)
        val target = MessageTarget(dm)
        val state = composer.open(target)
        runCurrent()
        composer.attach(target, attachment)
        var requests = 0
        val api = ScheduledApi("fake") { request ->
            requests++
            val body = request.json()
            assertFalse(body.has("root_id"))
            assertEquals(attachment.id, body.getJSONArray("file_ids").getString(0))
            if (requests == 1) throw ChatHttpException(400)
            body.put("user_id", self).toString()
        }
        val reader = ScheduledReader(backgroundScope, api, {}, dispatcher)
        reader.updateDirectory(directory)
        composer.schedule(target, reader, at)
        runCurrent()
        assertEquals(1, requests)
        assertEquals(SendIssue.ScheduleRejected, state.value.issue)
        assertEquals(listOf(attachment), state.value.files)
        assertNull(state.value.pendingId)
        assertNotNull(cache.read(target.key))
        composer.schedule(target, reader, at)
        runCurrent()
        assertEquals(2, requests)
        assertEquals(MessageDraft(), state.value)
        assertEquals(target, reader.state.value.posts.single().target)
    }

    @Test fun manageTeamAndDirectMessagesPreservingRootFilesAndOriginalDraftFields() = runTest {
        val methods = mutableListOf<String>()
        val original = scheduled().put("root_id", thread.rootId).put("file_ids", JSONArray().put(attachment.id))
        val api = ScheduledApi("fake") { request ->
            methods += request.method
            when (request.method) {
                "GET" -> {
                    assertEquals("true", request.url.queryParameter("includeDirectChannels"))
                    list(original, JSONArray().put(scheduled(dm, "q".repeat(26)).put("scheduled_at", at - 1)))
                }
                "PUT" -> {
                    val body = request.json()
                    assertEquals("/api/v4/posts/schedule/$id", request.url.encodedPath)
                    assertEquals(thread.rootId, body.getString("root_id"))
                    assertEquals("edited", body.getString("message"))
                    assertEquals(100, body.getInt("create_at"))
                    assertEquals(1, body.getJSONObject("props").getInt("unchanged"))
                    assertEquals(attachment.id, body.getJSONArray("file_ids").getString(0))
                    body.toString()
                }
                "DELETE" -> original.toString()
                else -> error("Unexpected new message")
            }
        }
        val reader = ScheduledReader(backgroundScope, api, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        reader.visible(true)
        runCurrent()
        val posts = reader.state.value.posts
        assertEquals(listOf(MessageTarget(dm), thread), posts.map { it.target })
        reader.save(posts.last(), "edited", at + 1)
        runCurrent()
        val edited = reader.state.value.posts.last()
        assertEquals(at + 1, edited.at)
        val before = System.currentTimeMillis()
        reader.save(edited, "edited", edited.at, sendNow = true)
        runCurrent()
        val immediate = reader.state.value.posts.first()
        assertTrue(immediate.at in (before + 10_000)..(System.currentTimeMillis() + 10_000))
        reader.remove(immediate)
        runCurrent()
        assertEquals(listOf("GET", "PUT", "PUT", "DELETE"), methods)
        assertEquals(dm, reader.state.value.posts.single().target.channelId)
    }

    @Test fun delayedRefreshCannotResurrectAnInaccessibleMessage() = runTest {
        val response = CompletableDeferred<String>()
        val api = ScheduledApi("fake") { response.await() }
        val reader = ScheduledReader(backgroundScope, api, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        reader.visible(true)
        runCurrent()
        reader.updateDirectory(Directory())
        response.complete(list(scheduled()))
        runCurrent()
        assertEquals(ScheduledState(), reader.state.value)
    }

    @Test fun lostPutResponseRequiresReconciliationBeforeSendingTheLatestVersion() = runTest {
        val reply = CompletableDeferred<String>()
        val original = scheduled()
        val methods = mutableListOf<String>()
        val api = ScheduledApi("fake") { req ->
            methods += req.method
            when (methods.size) {
                1 -> list(original)
                2 -> throw IOException("Lost response after server commit")
                3 -> reply.await()
                4 -> throw IOException("Offline")
                else -> list(scheduled().put("message", "new"))
            }
        }
        val reader = ScheduledReader(backgroundScope, api, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        reader.visible(true)
        runCurrent()
        val old = reader.state.value.posts.single()
        reader.save(old, "new", old.at)
        runCurrent()
        assertTrue(reader.state.value.loading)
        reader.save(old, old.message, old.at, sendNow = true)
        reply.complete(list(original))
        runCurrent()
        assertEquals(ScheduledIssue.Save, reader.state.value.issue)
        reader.save(old, old.message, old.at, sendNow = true)
        reader.refresh()
        runCurrent()
        assertEquals(ScheduledIssue.Load, reader.state.value.issue)
        reader.save(old, old.message, old.at, sendNow = true)
        reader.refresh()
        runCurrent()
        assertEquals("new", reader.state.value.posts.single().message)
        reader.save(old, old.message, old.at, sendNow = true)
        runCurrent()
        assertEquals(ScheduledIssue.Changed, reader.state.value.issue)
        assertEquals(listOf("GET", "PUT", "GET", "GET", "GET"), methods)
    }

    @Test fun mismatchedUserOrRecipientIsNeverConfirmation() = runTest {
        val api = ScheduledApi("fake") { list(scheduled().put("user_id", "x".repeat(26))) }
        assertTrue(runCatching { api.list(self, team, true) }.exceptionOrNull() is IOException)
        val foreign = ScheduledApi("fake") { scheduled().toString() }
        assertTrue(runCatching { foreign.create(self, thread, MessageDraft("test"), id, at) }.exceptionOrNull() is IOException)
    }

    @Test fun automaticRefreshCannotUnlockAnAmbiguousScheduledWriteWithAnOldSnapshot() = runTest {
        val original = scheduled()
        var mutations = 0
        val api = ScheduledApi("fake") { request ->
            if (request.method == "GET") list(original) else {
                mutations++
                throw IOException("Timeout")
            }
        }
        val reader = ScheduledReader(backgroundScope, api, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        reader.visible(true)
        runCurrent()
        val post = reader.state.value.posts.single()
        reader.save(post, "new", post.at)
        runCurrent()
        assertEquals(ScheduledIssue.Save, reader.state.value.issue)
        reader.visible(false)
        reader.visible(true)
        runCurrent()
        assertEquals(ScheduledIssue.Save, reader.state.value.issue)
        reader.onChanged()
        runCurrent()
        reader.remove(post)
        runCurrent()
        assertEquals(1, mutations)
        assertEquals(ScheduledIssue.Save, reader.state.value.issue)
        reader.refresh()
        runCurrent()
        assertNull(reader.state.value.issue)
    }

    @Test fun nullAndEmptyListsAreEquivalentButMissingKeysDoNotClearTheList() = runTest {
        val body = JSONObject().put(team, JSONObject.NULL).put("directChannels", JSONObject.NULL)
        val api = ScheduledApi("fake") { body.toString() }
        assertTrue(api.list(self, team, true).isEmpty())
        body.put(team, JSONArray()).put("directChannels", JSONArray())
        assertTrue(api.list(self, team, true).isEmpty())
        body.remove("directChannels")
        assertTrue(runCatching { api.list(self, team, true) }.isFailure)
        assertTrue(api.list(self, team, false).isEmpty())
    }
}
