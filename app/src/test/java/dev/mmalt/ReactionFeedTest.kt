package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ReactionFeedTest {
    private val me = "m".repeat(26)
    private val other = "a".repeat(26)
    private val channel = "c".repeat(26)
    private val dm = "d".repeat(26)
    private val post = "p".repeat(26)
    private val reply = "r".repeat(26)
    private val directory = Directory(listOf(
        ChatChannel(channel, ChannelKind.Public, "Test", 5, teamId = "team"),
        ChatChannel(dm, ChannelKind.Direct, "DM", 5, peerId = other),
    ), me, username = "tester")
    private val cache = object : FeatureCache {
        var data: String? = null
        override suspend fun read(key: String) = data
        override suspend fun write(key: String, data: String) { this.data = data }
        override suspend fun remove(key: String) { data = null }
    }

    private fun emoji(id: String, time: Long, name: String = "heart", actor: String = other) =
        JSONObject().put("post_id", id).put("user_id", actor).put("emoji_name", name).put("create_at", time)

    private fun message(id: String, vararg reactions: JSONObject, room: String = channel, author: String = me) =
        JSONObject().put("id", id).put("channel_id", room).put("user_id", author)
            .put("root_id", if (id == reply) post else "").put("message", "Message $id").put("create_at", 1)
            .put("metadata", JSONObject().put("reactions", JSONArray(reactions.toList())))

    private fun page(vararg rows: JSONObject): String {
        val order = JSONArray()
        val posts = JSONObject()
        rows.forEach { order.put(it.getString("id")); posts.put(it.getString("id"), it) }
        return JSONObject().put("order", order).put("posts", posts).toString()
    }

    private fun change(row: JSONObject, add: Boolean = true): LiveEvent.Change {
        val name = if (add) "reaction_added" else "reaction_removed"
        val data = JSONObject().put("reaction", row.toString())
        return liveEvent("""{"event":"$name","broadcast":{"channel_id":"$channel"},"data":$data}""") as LiveEvent.Change
    }

    private fun TestScope.reader(http: ChatHttp, expired: () -> Unit = {}) =
        ReactionFeed(backgroundScope, http, cache, expired, StandardTestDispatcher(testScheduler)) {
            10_000L + testScheduler.currentTime
        }.also { it.updateDirectory(directory); it.resume() }

    @Test fun silentHistoryReconcilesNewRepliesAndOnlyCountsTheWorkspaceAndDirectMessages() = runTest {
        var recent = page(message(post, emoji(post, 6), emoji(post, 7, actor = me), emoji(reply, 8)),
            message(reply, emoji(reply, 9, "vzhuh"), room = dm),
            message(other, emoji(other, 10), author = other),
            message(dm, emoji(dm, 11), room = "z".repeat(26)))
        var requests = 0
        val reader = reader(ChatHttp { path, json ->
            assertEquals("/posts/search", path)
            val body = JSONObject(json!!)
            assertEquals("from:tester", body.getString("terms"))
            assertEquals(60, body.getInt("per_page"))
            requests++
            recent
        })
        advanceTimeBy(1_501)
        val initial = reader.state.value
        assertEquals(listOf("vzhuh", "heart"), initial.entries.map { it.name })
        assertEquals(0, initial.unread)
        assertTrue(initial.entries.first().post.reply)
        repeat(12) { reader.refresh() }
        advanceTimeBy(2_000)
        assertEquals(1, requests)
        recent = page(message(post, emoji(post, 13_000, "rocket")),
            message(reply, emoji(reply, 9, "vzhuh"), emoji(reply, 13_200, "rocket"), room = dm))
        reader.refresh(force = true)
        runCurrent()
        val added = reader.state.value
        assertEquals(2, added.unread(directory, "team"))
        assertEquals(1, added.unread(directory, "elsewhere"))
        assertEquals(3, added.entries.size)
        reader.markSeen(setOf(added.entries.first().id))
        reader.refresh(force = true)
        runCurrent()
        assertEquals(1, reader.state.value.unread)
        assertEquals(0, reader.state.value.unread(directory, "elsewhere"))
    }

    @Test fun cachedReplyAvailableOfflineAndPurgedOnLosingAccess() = runTest {
        val online = reader(ChatHttp { _, _ -> page(message(reply, emoji(reply, 50))) })
        advanceTimeBy(1_501)
        val event = change(emoji(reply, 11_501, "wave"))
        online.onChange(event)
        online.onChange(event)
        online.onChange(change(emoji(reply, 11_503, actor = me)))
        assertEquals(1, online.state.value.unread)
        online.updateText(channel, reply, "Edit")
        runCurrent()
        online.pause()
        val offline = reader(ChatHttp { _, _ -> throw IOException("offline") })
        runCurrent()
        val received = offline.state.value.entries.first()
        assertEquals(post, received.post.rootId)
        assertEquals("Edit", received.post.text)
        assertEquals(1, offline.state.value.unread)
        offline.markSeen(setOf(received.id))
        offline.onChange(event)
        assertEquals(0, offline.state.value.unread)
        advanceTimeBy(1_501)
        assertEquals(SyncIssue.Offline, offline.state.value.sync.issue)
        offline.onChange(change(emoji(reply, 0, "wave"), add = false))
        assertEquals("heart", offline.state.value.entries.single().name)
        offline.updateDirectory(directory.copy(channels = emptyList()))
        runCurrent()
        assertTrue(offline.state.value.entries.isEmpty())
        assertTrue(decodeFeed(cache.data!!, me, setOf(channel)).entries.isEmpty())
    }

    @Test fun burstsBatchOnlyUnknownPostsAndDoNotTreatUnrelatedOldReactionsAsNew() = runTest {
        var batches = 0
        val reader = reader(ChatHttp { path, body ->
            if (path == "/posts/search") page(message(post))
            else {
                assertEquals("/posts/ids", path)
                batches++
                val ids = JSONArray(body!!)
                assertEquals(1, ids.length())
                assertEquals(reply, ids.getString(0))
                JSONArray().put(message(reply, emoji(reply, 1), emoji(reply, 12_000, "fire"))).toString()
            }
        })
        advanceTimeBy(1_501)
        val posted = message(other, author = other)
        reader.onChange(liveEvent("""{"event":"posted","data":{"post":$posted}}""") as LiveEvent.Change)
        repeat(30) {
            reader.onChange(change(emoji(other, 12_000)))
            reader.onChange(change(emoji(reply, 12_000, "fire")))
            reader.onChange(change(emoji(post, 12_000, "rocket")))
        }
        assertEquals(1, reader.state.value.unread)
        advanceTimeBy(1_501)
        assertEquals(1, batches)
        assertEquals(3, reader.state.value.entries.size)
        assertEquals(2, reader.state.value.unread)
        reader.onChange(liveEvent("""{"event":"post_deleted","data":{"post":${message(post)}}}""") as LiveEvent.Change)
        assertTrue(reader.state.value.entries.isEmpty())
    }

    @Test fun inFlightSearchCannotResurrectRemovedReactionsAndExpiryIsReported() = runTest {
        val slow = CompletableDeferred<String>()
        var calls = 0
        var expired = false
        val recent = page(message(post, emoji(post, 5)))
        val reader = reader(ChatHttp { _, _ ->
            when (++calls) {
                1 -> recent
                2 -> slow.await()
                else -> throw ChatHttpException(401)
            }
        }) { expired = true }
        advanceTimeBy(1_501)
        reader.refresh(force = true)
        runCurrent()
        reader.onChange(change(emoji(post, 0), add = false))
        slow.complete(recent)
        runCurrent()
        assertTrue(reader.state.value.entries.isEmpty())
        reader.refresh(force = true)
        runCurrent()
        assertTrue(expired)
    }

    @Test fun scheduledChangesAreIndependentAndInvalidReactionsDoNotStartLookups() {
        for (kind in listOf("created", "updated", "deleted")) {
            assertEquals(LiveEvent.Change(null, scheduled = true), liveEvent("""{"event":"scheduled_post_$kind"}"""))
        }
        assertNull(change(emoji("bad", 1)).reaction)
        assertNull(change(emoji(post, 1, "bad:name")).reaction)
        assertNull(change(emoji(post, 0)).reaction)
        assertFalse(change(emoji(post, 0), add = false).reaction!!.added)
    }

    @Test fun openingChecksPostsMissingFromRecentSearchBeforeDiscardingTheCachedCopy() = runTest {
        var searches = 0
        var batches = 0
        val reader = reader(ChatHttp { path, body ->
            if (path == "/posts/search") {
                if (++searches == 1) page(message(post, emoji(post, 5))) else page()
            } else if (path == "/users/ids") {
                assertEquals(other, JSONArray(body!!).getString(0))
                """[{"id":"$other","username":"alice"}]"""
            } else {
                assertEquals("/posts/ids", path)
                assertEquals(post, JSONArray(body!!).getString(0))
                when (++batches) {
                    1 -> throw IOException("offline")
                    2 -> JSONArray().put(message(post, emoji(post, 5))).toString()
                    else -> "[]"
                }
            }
        })
        advanceTimeBy(1_501)
        reader.pause()
        advanceTimeBy(300_001)
        reader.resume()
        advanceTimeBy(1_501)
        assertEquals(2, searches)
        assertEquals(0, batches)
        assertEquals(1, reader.state.value.entries.size)
        reader.show()
        runCurrent()
        assertEquals(2, searches)
        assertEquals(1, batches)
        assertEquals(SyncIssue.Offline, reader.state.value.sync.issue)
        assertEquals("@alice", reader.state.value.names[other])
        assertEquals(1, reader.state.value.entries.size)
        reader.refresh(force = true)
        runCurrent()
        assertEquals(1, reader.state.value.entries.size)
        assertEquals(0, reader.state.value.unread)
        reader.refresh(force = true)
        runCurrent()
        assertTrue(reader.state.value.entries.isEmpty())
        assertTrue(reader.state.value.names.isEmpty())
        assertTrue(decodeFeed(cache.data!!, me, setOf(channel)).entries.isEmpty())
        reader.onChange(change(emoji(post, 312_000, "wave")))
        assertTrue(reader.state.value.entries.isEmpty())
    }

    @Test fun oldPostMissingFromNewerSearchStillReportsReactionAddedOffline() = runTest {
        var first = true
        val reader = reader(ChatHttp { path, _ ->
            when (path) {
                "/posts/search" -> if (first) {
                    first = false
                    page(message(post, emoji(post, 12)))
                } else page()
                "/posts/ids" -> JSONArray().put(message(post, emoji(post, 12), emoji(post, 19_000, "wave"))).toString()
                else -> error("Unexpected request")
            }
        })
        advanceTimeBy(1_501)
        assertEquals(0, reader.state.value.unread)
        reader.pause()
        advanceTimeBy(300_001)
        reader.resume()
        advanceTimeBy(1_501)
        reader.refresh(force = true)
        runCurrent()
        assertEquals("wave", reader.state.value.entries.single { it.unread }.name)
    }

    @Test fun slowVerificationCannotOverrideALiveAdditionOrResurrectADeletedPost() = runTest {
        val batch = CompletableDeferred<String>()
        val original = message(post, emoji(post, 12))
        val second = message(other, emoji(other, 13))
        var first = true
        val reader = reader(ChatHttp { path, _ ->
            if (path == "/posts/ids") batch.await()
            else if (first) { first = false; page(original, second) }
            else page()
        })
        advanceTimeBy(1_501)
        reader.refresh(force = true)
        runCurrent()
        reader.onChange(change(emoji(post, 12_000, "wave")))
        reader.onChange(liveEvent("""{"event":"post_deleted","data":{"post":$second}}""") as LiveEvent.Change)
        batch.complete(JSONArray().put(second).toString())
        runCurrent()
        assertEquals(listOf("wave", "heart"), reader.state.value.entries.map { it.name })
        assertEquals(1, reader.state.value.unread)
        assertEquals(reader.state.value.entries, decodeFeed(cache.data!!, me, setOf(channel)).entries)
    }
}
