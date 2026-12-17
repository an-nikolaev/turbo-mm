package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DraftIndexTest {
    private val channel = MessageTarget("c".repeat(26))
    private val thread = channel.copy(rootId = "r".repeat(26))
    private val other = MessageTarget("d".repeat(26))
    private val file = Attachment("f".repeat(26), "example.pdf", 500)
    private val channels = setOf(channel.channelId, other.channelId)
    private val saved = mutableMapOf<String, String>()
    private val noSend = MessageSender { _, _, _ -> error("Unexpected send") }
    private val cache = object : FeatureCache {
        override suspend fun draftKeys() = saved.keys.toList()
        override suspend fun read(key: String) = saved[key]
        override suspend fun write(key: String, data: String) { saved[key] = data }
        override suspend fun remove(key: String) { saved.remove(key) }
    }

    @Test fun legacyAndFileOnlyPreviewsOpenTheExactEditorAndKeepAmbiguousSchedulesLocked() = runTest {
        saved[channel.key] = """{"text":"channel draft"}"""
        saved[thread.key] = JSONObject().put("text", "").put("pending", "p").put("scheduled_at", 123L)
            .put("files", JSONArray().put(file.toJson())).toString()
        saved[other.key] = """{"text":"inaccessible"}"""
        saved["thread:${channel.channelId}:draft:invalid:root"] = "not a draft"
        val before = saved.toMap()
        val composer = MessageComposer(backgroundScope, cache, noSend, {}, StandardTestDispatcher(testScheduler))
        composer.loadDrafts(setOf(channel.channelId))
        runCurrent()
        val index = composer.drafts.value
        assertFalse(index.failed)
        assertEquals(setOf(channel, thread), index.items.keys)
        assertEquals("channel draft", index.items.getValue(channel).text)
        assertEquals(listOf(file.name), index.items.getValue(thread).files)
        assertEquals(SendIssue.ScheduleUnknown, index.items.getValue(thread).issue)
        val reply = composer.open(index.items.getValue(thread).target)
        runCurrent()
        assertTrue(reply.value.locked)
        assertEquals(listOf(file), reply.value.files)
        assertEquals("p", reply.value.pendingId)
        assertEquals(before, saved)
    }

    @Test fun lateRoomScanCannotUndoEditsClearsOrRevokedMembership() = runTest {
        saved[channel.key] = """{"text":"old"}"""
        saved[thread.key] = """{"text":"cleared"}"""
        saved[other.key] = """{"text":"removed"}"""
        val delayed = CompletableDeferred<Unit>()
        var scanning = false
        val slowCache = object : FeatureCache by cache {
            override suspend fun read(key: String): String? {
                val value = saved[key]
                if (scanning && key == other.key) delayed.await()
                return value
            }
        }
        val composer = MessageComposer(backgroundScope, slowCache, noSend, {}, StandardTestDispatcher(testScheduler))
        composer.open(channel)
        composer.open(thread)
        runCurrent()
        scanning = true
        composer.loadDrafts(channels)
        runCurrent()
        assertTrue(composer.drafts.value.loading)
        composer.edit(channel, "new")
        composer.edit(thread, "")
        composer.forget(other.channelId)
        delayed.complete(Unit)
        runCurrent()
        assertEquals(setOf(channel), composer.drafts.value.items.keys)
        assertEquals("new", composer.drafts.value.items.getValue(channel).text)
        assertEquals("""{"text":"old"}""", saved[channel.key])
    }

    @Test fun attachmentOnlyEditsAndSuccessfulDeliveryChangeTheCountWithoutARescan() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val composer = MessageComposer(backgroundScope, cache, MessageSender { _, _, _ -> "sent" }, {}, dispatcher)
        composer.loadDrafts(channels)
        composer.open(channel)
        composer.open(thread)
        runCurrent()
        composer.edit(channel, "draft")
        composer.edit(thread, "   ")
        assertEquals(setOf(channel), composer.drafts.value.items.keys)
        composer.attach(thread, file)
        assertEquals(setOf(channel, thread), composer.drafts.value.items.keys)
        composer.detach(thread, file.id)
        assertEquals(setOf(channel), composer.drafts.value.items.keys)
        composer.flush(channel)
        runCurrent()
        assertTrue(checkNotNull(cache.readDraft(channel)).updatedAt > 0)
        composer.send(channel)
        runCurrent()
        assertTrue(composer.drafts.value.items.isEmpty())
        assertNull(saved[channel.key])
    }

    @Test fun corruptRowsAndLostResponsesDoNotDiscardOtherPreviews() = runTest {
        saved[channel.key] = """{"text":"channel"}"""
        saved[thread.key] = "{"
        val composer = MessageComposer(backgroundScope, cache, MessageSender { _, _, _ -> throw IOException() },
            {}, StandardTestDispatcher(testScheduler))
        composer.loadDrafts(channels)
        composer.open(channel)
        runCurrent()
        assertTrue(composer.drafts.value.failed)
        assertEquals(setOf(channel), composer.drafts.value.items.keys)
        composer.send(channel)
        runCurrent()
        assertEquals(SendIssue.Unconfirmed, composer.drafts.value.items.getValue(channel).issue)
        assertEquals("{", saved[thread.key])
        saved[thread.key] = """{"text":"fixed"}"""
        composer.loadDrafts(channels)
        runCurrent()
        assertFalse(composer.drafts.value.failed)
        assertEquals(setOf(channel, thread), composer.drafts.value.items.keys)
        composer.retain(emptySet())
        assertTrue(composer.drafts.value.items.isEmpty())
    }

    @Test fun anEditorReadFailureIsRetriedButAnIntentionalClearWithAWriteFailureWins() = runTest {
        var fail = false
        saved[thread.key] = """{"text":"reply"}"""
        val unstable = object : FeatureCache by cache {
            override suspend fun read(key: String): String? {
                if (fail) throw IOException()
                return saved[key]
            }
            override suspend fun remove(key: String) = throw IOException()
        }
        val composer = MessageComposer(backgroundScope, unstable, noSend, {}, StandardTestDispatcher(testScheduler))
        composer.loadDrafts(channels)
        runCurrent()
        fail = true
        val draft = composer.open(thread)
        runCurrent()
        assertTrue(draft.value.storageError)
        fail = false
        composer.loadDrafts(channels)
        runCurrent()
        assertEquals("reply", composer.drafts.value.items.getValue(thread).text)
        composer.open(thread)
        runCurrent()
        assertEquals("reply", draft.value.text)
        composer.edit(thread, "")
        composer.flush(thread)
        runCurrent()
        assertTrue(draft.value.storageError)
        composer.loadDrafts(channels)
        composer.open(thread)
        runCurrent()
        assertTrue(composer.drafts.value.items.isEmpty())
        assertEquals("", draft.value.text)
    }
}
