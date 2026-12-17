package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class BookmarkReaderTest {
    private val me = "u".repeat(26)
    private val channel = "c".repeat(26)
    private val id = "p".repeat(26)
    private val root = "r".repeat(26)
    private val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Тест", 1)), me)
    private val post = ChatPost(id, channel, me, "Synthetic", 123, reply = true, rootId = root)
    private val index = """[{"user_id":"$me","category":"flagged_post","name":"$id","value":"true"}]"""
    private val ok = """{"status":"OK"}"""

    @Test fun deletedPostDoesNotReappearFromAnEarlierBookmarkRequest() = runTest {
        val result = CompletableDeferred<String>()
        val reader = BookmarkReader(backgroundScope, MattermostBookmarks("fake") { request ->
            if (request.url.pathSegments.last() == "flagged_post") index else result.await()
        }, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        reader.show()
        runCurrent()
        assertTrue(reader.state.value.sync.refreshing)
        reader.hidePost(id)
        result.complete("""{"order":["$id"],"posts":{"$id":{"id":"$id","channel_id":"$channel",
            "create_at":100,"message":"Deleted","user_id":"$me"}}}""")
        runCurrent()
        assertEquals(SyncState(), reader.state.value.sync)
        assertTrue(reader.state.value.posts.isEmpty())
    }

    @Test fun firstSaveAndRemovalUseAuthenticatedPreferencesAndCheckServerAck() = runTest {
        val calls = mutableListOf<String>()
        val api = MattermostBookmarks("fake") { req ->
            assertEquals("Bearer fake", req.header("Authorization"))
            calls += "${req.method} ${req.url.encodedPath}"
            if (req.method == "GET") throw ChatHttpException(404)
            val body = JSONArray(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
            assertEquals(1, body.length())
            val pref = body.getJSONObject(0)
            assertEquals(me, pref.getString("user_id"))
            assertEquals("flagged_post", pref.getString("category"))
            assertEquals(id, pref.getString("name"))
            assertEquals("true", pref.getString("value"))
            ok
        }
        assertEquals(emptySet<String>(), api.ids(me))
        api.change(me, id, true)
        api.change(me, id, false)
        assertTrue(runCatching { api.change(me, "bad", true) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(listOf("GET /api/v4/users/me/preferences/flagged_post",
            "PUT /api/v4/users/me/preferences", "POST /api/v4/users/me/preferences/delete"), calls)
        val failed = MattermostBookmarks("fake") { """{"status":"FAIL"}""" }
        assertTrue(runCatching { failed.change(me, id, true) }.exceptionOrNull() is IOException)
    }

    @Test fun onlyLoadBodiesWhileVisibleAndUseServerOrderAndMembershipForSavedReplies() = runTest {
        val apiCalls = mutableListOf<String>()
        val api = MattermostBookmarks("fake") { req ->
            apiCalls += req.url.pathSegments.last()
            if (apiCalls.last() == "flagged_post") {
                """[{"category":"flagged_post","name":"$id","user_id":"$me"},
                    {"category":"flagged_post","name":"$root","user_id":"$channel"},
                    {"category":"other","name":"$channel","user_id":"$me"}]"""
            } else {
                assertEquals("/api/v4/users/me/posts/flagged", req.url.encodedPath)
                assertEquals(POSTS_PER_PAGE.toString(), req.url.queryParameter("per_page"))
                if (req.url.queryParameter("page") == "0") {
                    val keys = List(POSTS_PER_PAGE) { it.toString().padStart(26, '0') }
                    val rows = JSONObject()
                    for (key in keys) rows.put(key, JSONObject().put("id", key).put("channel_id", root).put("create_at", 20))
                    JSONObject().put("order", JSONArray(keys)).put("posts", rows).toString()
                } else {
                    assertEquals("1", req.url.queryParameter("page"))
                    """{"order":["$id"],"posts":{
                        "$id":{"id":"$id","root_id":"$root","channel_id":"$channel","user_id":"$me","create_at":123,"message":"Synthetic"},
                        "$root":{"id":"$root","channel_id":"$channel","create_at":1}}}"""
                }
            }
        }
        val reader = BookmarkReader(backgroundScope, api, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        runCurrent()
        assertEquals(listOf("flagged_post"), apiCalls)
        assertEquals(setOf(id), reader.state.value.ids)
        reader.show()
        runCurrent()
        assertTrue(reader.state.value.posts.isEmpty())
        assertEquals(1, reader.state.value.next)
        reader.more()
        runCurrent()
        assertEquals(listOf(post), reader.state.value.posts)
        assertNull(reader.state.value.next)
        reader.hide()
        reader.show()
        runCurrent()
        assertEquals(listOf(post), reader.state.value.posts)
        assertNull(reader.state.value.next)
        reader.hide()
        reader.updateDirectory(directory.copy(channels = emptyList()))
        assertTrue(reader.state.value.posts.isEmpty())
        runCurrent()
        assertEquals(listOf("flagged_post", "flagged", "flagged"), apiCalls)
    }

    @Test fun savedElsewhereWhileHiddenRefreshesOnNextVisit() = runTest {
        var saved = false
        var pages = 0
        val api = MattermostBookmarks("fake") { req ->
            if (req.url.pathSegments.last() == "flagged_post") {
                if (saved) index else "[]"
            } else {
                pages++
                if (saved) """{"order":["$id"],"posts":{"$id":{"id":"$id","channel_id":"$channel","create_at":123}}}"""
                else """{"order":[],"posts":{}}"""
            }
        }
        val reader = BookmarkReader(backgroundScope, api, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        runCurrent()
        reader.show()
        runCurrent()
        reader.hide()
        saved = true
        reader.refresh()
        runCurrent()
        assertEquals(1, pages)
        reader.show()
        runCurrent()
        assertEquals(2, pages)
        assertEquals(id, reader.state.value.posts.single().id)
    }

    @Test fun duplicateTapsAndLateReadsCannotUndoRemovalAndOnlyIdsPersistOffline() = runTest {
        val stored = mutableMapOf<String, String>()
        val cache = object : FeatureCache {
            override suspend fun read(key: String) = stored[key]
            override suspend fun write(key: String, data: String) { stored[key] = data }
            override suspend fun remove(key: String) { stored.remove(key) }
        }
        val slow = CompletableDeferred<Unit>()
        var reads = 0
        var writes = 0
        val api = MattermostBookmarks("fake") { req ->
            if (req.method == "GET") {
                when (++reads) {
                    1 -> index
                    2 -> { slow.await(); index }
                    else -> throw ChatHttpException(404)
                }
            } else {
                writes++
                ok
            }
        }
        val io = StandardTestDispatcher(testScheduler)
        val reader = BookmarkReader(backgroundScope, api, {}, io, cache)
        reader.updateDirectory(directory)
        runCurrent()
        assertEquals(mapOf("bookmarks:$me" to id), stored)
        val offline = BookmarkReader(backgroundScope, MattermostBookmarks("fake") { throw IOException() }, {}, io, cache)
        offline.updateDirectory(directory)
        offline.show()
        runCurrent()
        assertEquals(setOf(id), offline.state.value.ids)
        assertEquals(SyncIssue.Offline, offline.state.value.sync.issue)
        reader.refresh()
        runCurrent()
        repeat(2) { reader.change(post, save = false) }
        assertEquals(setOf(id), reader.state.value.pending)
        runCurrent()
        slow.complete(Unit)
        runCurrent()
        assertEquals(1, writes)
        assertEquals(emptySet<String>(), reader.state.value.ids)
        assertEquals("", stored["bookmarks:$me"])
        assertTrue(reader.state.value.pending.isEmpty())
    }

    @Test fun failedWritesKeepKnownStateAndHttp401ExpiresTheSession() = runTest {
        var expired = false
        var failure: IOException = IOException()
        val api = MattermostBookmarks("fake") { if (it.method == "GET") index else throw failure }
        val reader = BookmarkReader(backgroundScope, api, { expired = true }, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        runCurrent()
        reader.change(post, false)
        runCurrent()
        assertEquals(setOf(id), reader.state.value.ids)
        assertFalse(expired)
        failure = ChatHttpException(401)
        reader.change(post, false)
        runCurrent()
        assertTrue(expired)
        assertTrue(reader.state.value.pending.isEmpty())
    }
}
