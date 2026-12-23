package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class MentionsTest {
    private val self = "u".repeat(26)
    private val room = "c".repeat(26)
    private val root = "r".repeat(26)
    private val id = "p".repeat(26)
    private val directory = Directory(listOf(ChatChannel(room, ChannelKind.Public, "Example", 1)), self)
    private val profile = """{"id":"$self","username":"alex","first_name":"Alice","notify_props":{
        "mention_keys":"@alex,important,@all,@here,@channel","first_name":"true","highlight_keys":"highlight"}}"""
    private val result = """{"order":["$id"],"posts":{"$id":{
        "id":"$id","channel_id":"$room","root_id":"$root","user_id":"$self","message":"Hi @Alex!","create_at":3}}}"""

    @Test fun onlyPersonalKeysCountAndMarkdownCodeLinksAndPartialNamesAreIgnored() {
        val keys = MentionKeys(JSONObject(profile), self)
        assertEquals("@alex important Alice", keys.terms)
        fun hit(text: String) = keys.hit(ChatPost(id, room, self, text, 1))?.key
        assertEquals("@Alex", hit("Hi **@Alex**."))
        assertEquals("IMPORTANT", hit("- IMPORTANT"))
        assertEquals("@Alex", hit("IMPORTANT\n\n> Hello @Alex"))
        assertEquals("important", hit("important `@alex` [link](https://example.org/@alex)"))
        assertEquals("Alice", hit("Alice, are you here?"))
        assertNull(hit("alex @alex.smith @alex2 bob@alex @here @all @channel highlight unimportant alice"))
        assertNull(hit("`@alex` [link](https://example.org/@alex)"))
        assertNull(hit("important@example.org :important:"))
        val text = "https://example.org/@alex " + "a".repeat(600) + " real **@Alex**"
        val late = keys.hit(ChatPost(id, room, self, text, 1))!!
        assertTrue(late.preview.endsWith("real @Alex"))
        assertEquals("@Alex", late.preview.substring(late.start))
        val noFirstName = MentionKeys(JSONObject(profile).apply { getJSONObject("notify_props").put("first_name", "false") }, self)
        assertNull(noFirstName.hit(ChatPost(id, room, self, "Alice", 1)))
    }

    @Test fun lazyOrSearchKeepsRepliesAndSurvivesAnOfflineRefresh() = runTest {
        var lookups = 0
        var searches = 0
        val account = AccountApi("fake") {
            assertEquals("/api/v4/users/me", it.url.encodedPath)
            lookups++
            profile
        }
        val api = MattermostSearch("fake") { req ->
            assertEquals("/api/v4/posts/search", req.url.encodedPath)
            val body = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
            assertTrue(body.getBoolean("is_or_search"))
            assertEquals("@alex important Alice", body.getString("terms"))
            if (++searches > 1) throw IOException()
            result
        }
        val reader = MentionsReader(this, account, {}, api, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        runCurrent()
        assertEquals(0, lookups)
        reader.show()
        runCurrent()
        assertEquals(root, reader.state.value.hits.single().post.rootId)
        reader.show()
        runCurrent()
        assertEquals(1, searches)
        reader.refresh()
        runCurrent()
        assertEquals(SyncIssue.Offline, reader.state.value.sync.issue)
        assertEquals(id, reader.state.value.hits.single().post.id)
        reader.updateText(room, id, "Removed")
        assertTrue(reader.state.value.hits.isEmpty())
        reader.updateDirectory(directory.copy(selfId = room))
        assertEquals(MentionsState(), reader.state.value)
    }

    @Test fun usesSessionProfileWithoutWaitingForAnotherGetAndDistinguishesTimeout() = runTest {
        val keys = MentionKeys(JSONObject(profile), self)
        var fetched = 0
        var searches = 0
        val reader = MentionsReader(this, AccountApi("fake") { fetched++; profile }, {},
            MattermostSearch("fake") {
                when (++searches) {
                    1, 2 -> throw java.net.SocketTimeoutException("slow server")
                    3 -> result
                    else -> throw ChatHttpException(504)
                }
            }, StandardTestDispatcher(testScheduler), profileKeys = { if (it == self) keys else null })
        reader.updateDirectory(directory)
        reader.show()
        runCurrent()
        assertEquals(0, fetched)
        assertEquals(2, searches)
        assertTrue(reader.state.value.timedOut)
        assertEquals(SyncIssue.Server, reader.state.value.sync.issue)
        reader.show()
        runCurrent()
        assertFalse(reader.state.value.timedOut)
        assertEquals(id, reader.state.value.hits.single().post.id)
        reader.refresh()
        runCurrent()
        assertEquals(1, fetched)
        assertEquals(5, searches)
        assertTrue(reader.state.value.timedOut)
        assertEquals(id, reader.state.value.hits.single().post.id)
    }

    @Test fun localHitsAppearBeforeTheServerAndSurviveATimeoutUntilRetry() = runTest {
        val reply = CompletableDeferred<String>()
        var attempts = 0
        val cache = MentionPreview { _, rules ->
            listOfNotNull(rules.hit(ChatPost(root, room, self, "@alex from cache", 1)))
        }
        val reader = MentionsReader(this, AccountApi("fake") { profile }, {},
            MattermostSearch("fake") { if (++attempts <= 2) reply.await() else result },
            StandardTestDispatcher(testScheduler), preview = cache)
        reader.updateDirectory(directory.copy(username = "alex"))
        reader.show()
        runCurrent()
        val local = reader.state.value
        assertTrue(local.localPreview && local.sync.refreshing)
        assertEquals(root, local.hits.single().post.id)
        assertEquals(0L, local.fetchedAt)
        reply.completeExceptionally(java.net.SocketTimeoutException())
        runCurrent()
        assertTrue(reader.state.value.timedOut)
        assertEquals(local.hits, reader.state.value.hits)
        reader.show()
        runCurrent()
        assertEquals(2, attempts)
        assertTrue(reader.state.value.timedOut)
        reader.refresh()
        runCurrent()
        assertFalse(reader.state.value.localPreview)
        assertEquals(id, reader.state.value.hits.single().post.id)
    }

    @Test fun timeoutRetriesOnlyPageZeroOnceWithDirectHandleAndUsesItsCursor() = runTest {
        for (failure in listOf(java.net.SocketTimeoutException(), ChatHttpException(408), ChatHttpException(504))) {
            val calls = mutableListOf<JSONObject>()
            val full = JSONObject(result).put("order", org.json.JSONArray(List(25) { id })).toString()
            val reader = MentionsReader(this, AccountApi("fake") { profile }, {},
                MattermostSearch("fake") { req ->
                    calls += JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
                    if (calls.size == 2) full else throw failure
                }, StandardTestDispatcher(testScheduler))
            reader.updateDirectory(directory)
            reader.show()
            runCurrent()
            assertEquals(id, reader.state.value.hits.single().post.id)
            val query = reader.state.value.recentQuery!!
            assertTrue(query.startsWith("@alex after:"))
            assertEquals(1, reader.state.value.next)
            assertFalse(reader.state.value.timedOut)
            reader.more()
            runCurrent()
            assertEquals(listOf(0, 0, 1), calls.map { it.getInt("page") })
            assertEquals(listOf(true, false, false), calls.map { it.getBoolean("is_or_search") })
            assertEquals(listOf(query, query), calls.drop(1).map { it.getString("terms") })
            assertTrue(reader.state.value.timedOut)
            assertEquals(id, reader.state.value.hits.single().post.id)
        }
    }

    @Test fun timeoutAfterKeywordResultsKeepsOnlyAPreviewUntilTheFirstDirectMatch() = runTest {
        val partial = JSONObject(result.replace(id, "x".repeat(26)).replace("Hi @Alex!", "@alex.smith"))
            .put("order", org.json.JSONArray(List(25) { "x".repeat(26) })).toString()
        for (more in listOf(false, true)) {
            var calls = 0
            val reader = MentionsReader(this, AccountApi("fake") { profile }, {},
                MattermostSearch("fake") {
                    when (++calls) {
                        1 -> result.replace("Hi @Alex!", "important")
                        2 -> throw ChatHttpException(504)
                        3 -> if (more) partial else """{"order":[],"posts":{}}"""
                        else -> result.replace(id, "z".repeat(26))
                    }
                }, StandardTestDispatcher(testScheduler))
            reader.updateDirectory(directory)
            reader.show()
            runCurrent()
            reader.refresh()
            runCurrent()
            val preview = reader.state.value
            assertTrue(preview.localPreview && preview.fetchedAt > 0)
            assertEquals("important", preview.hits.single().key)
            assertEquals(!more, preview.noServerMatches)
            assertEquals(more, preview.next != null)
            assertNotNull(preview.recentQuery)
            if (more) {
                reader.more()
                runCurrent()
                assertFalse(reader.state.value.localPreview)
                assertEquals("@Alex", reader.state.value.hits.single().key)
                reader.updateText(room, "z".repeat(26), "important")
                assertTrue(reader.state.value.hits.isEmpty())
            }
        }
    }

    @Test fun supplementUsesUpdatedBodyForAnOverlappingBroadHit() = runTest {
        for (edited in listOf("important", "@alex.smith")) {
            val cached = "x".repeat(26)
            val cache = MentionPreview { _, rules -> listOfNotNull(rules.hit(ChatPost(cached, room, self, "@alex", 9))) }
            var calls = 0
            val reader = MentionsReader(this, AccountApi("fake") { profile }, {},
                MattermostSearch("fake") { if (++calls == 1) result else result.replace("Hi @Alex!", edited) },
                StandardTestDispatcher(testScheduler), preview = cache)
            reader.updateDirectory(directory.copy(username = "alex"))
            reader.show()
            runCurrent()
            assertEquals(2, calls)
            val rows = reader.state.value.hits
            assertEquals(cached, rows.first().post.id)
            val row = rows.singleOrNull { it.post.id == id }
            if (edited == "important") assertEquals(edited, row?.post?.text)
            else assertNull(row)
        }
    }

    @Test fun olderKeywordDoesNotHideNewerCachedDirectOrRestoreARevokedMention() = runTest {
        val cached = "x".repeat(26)
        val cache = MentionPreview { _, rules ->
            listOfNotNull(rules.hit(ChatPost(cached, room, self, "@alex cached", 9)))
        }
        val broad = result.replace("Hi @Alex!", "important")
        val direct = result.replace(id, cached).replace("Hi @Alex!", "@alex confirmed").replace("create_at\":3", "create_at\":9")
        for (action in listOf("empty", "confirmed", "deleted", "edited", "timeout", "left")) {
            var calls = 0
            val supplement = CompletableDeferred<String>()
            val reader = MentionsReader(this, AccountApi("fake") { profile }, {},
                MattermostSearch("fake") { if (++calls == 1) broad else supplement.await() },
                StandardTestDispatcher(testScheduler), preview = cache)
            reader.updateDirectory(directory.copy(username = "alex"))
            reader.show()
            runCurrent()
            assertEquals(2, calls)
            when (action) {
                "confirmed" -> supplement.complete(direct)
                "deleted" -> supplement.complete(direct.replace("\"create_at\"", "\"delete_at\":10,\"create_at\""))
                "edited" -> supplement.complete(direct.replace("@alex confirmed", "removed"))
                "timeout" -> supplement.completeExceptionally(ChatHttpException(504))
                else -> {
                    if (action == "left") reader.updateDirectory(directory.copy(channels = emptyList()))
                    supplement.complete("""{"order":[],"posts":{}}""")
                }
            }
            runCurrent()
            val state = reader.state.value
            assertNull(state.recentQuery)
            assertFalse(state.localPreview)
            when (action) {
                "deleted", "edited" -> assertEquals(id, state.hits.single().post.id)
                "left" -> assertTrue(state.hits.isEmpty())
                else -> {
                    assertEquals(listOf(cached, id), state.hits.map { it.post.id })
                    assertEquals(action != "confirmed", state.hits.first().cached)
                    if (action == "confirmed") assertEquals("@alex confirmed", state.hits.first().post.text)
                }
            }
        }
    }

    @Test fun emptySuccessfulSearchUsesBoundedDirectFallbackAndKeepsKnownLocalMatches() = runTest {
        for (found in listOf(true, false)) {
            val calls = mutableListOf<JSONObject>()
            val cache = MentionPreview { _, rules ->
                listOfNotNull(rules.hit(ChatPost(root, room, self, "@alex from cache", 1)))
            }
            val reader = MentionsReader(this, AccountApi("fake") { profile }, {},
                MattermostSearch("fake") { req ->
                    calls += JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
                    if (found && calls.size == 2) result else """{"order":[],"posts":{}}"""
                }, StandardTestDispatcher(testScheduler), preview = cache)
            reader.updateDirectory(directory.copy(username = "alex"))
            reader.show()
            runCurrent()
            assertEquals(2, calls.size)
            assertFalse(calls.last().getBoolean("is_or_search"))
            assertTrue(calls.last().getString("terms").startsWith("@alex after:"))
            assertEquals(if (found) id else root, reader.state.value.hits.single().post.id)
            assertEquals(!found, reader.state.value.localPreview)
            assertEquals(!found, reader.state.value.noServerMatches)
            assertEquals(found, reader.state.value.recentQuery != null)
        }
    }

    @Test fun filteredFirstPageStillAllowsPagingAndRemovedParentsCannotSurviveInCache() = runTest {
        val ids = List(25) { it.toString().padStart(26, '0') }
        val terms = mutableListOf<Int>()
        val rows = JSONObject()
        for (key in ids) rows.put(key, JSONObject().put("id", key).put("channel_id", room)
            .put("user_id", self).put("create_at", 1L).put("message", "@alex.smith"))
        rows.getJSONObject(ids[0]).put("delete_at", 100)
        val cache = MentionPreview { _, rules -> listOfNotNull(
            rules.hit(ChatPost(root, room, self, "@alex cached", 1)),
            rules.hit(ChatPost("q".repeat(26), room, self, "@alex reply", 1, rootId = ids[0]))) }
        val reader = MentionsReader(this, AccountApi("fake") { profile }, {}, MattermostSearch("fake") { req ->
            val query = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
            terms += query.getInt("page")
            when {
                terms.last() == 1 -> result
                query.getBoolean("is_or_search") -> JSONObject().put("order", org.json.JSONArray(ids)).put("posts", rows).toString()
                else -> """{"order":[],"posts":{}}"""
            }
        }, StandardTestDispatcher(testScheduler), preview = cache)
        reader.updateDirectory(directory.copy(username = "alex"))
        reader.show()
        runCurrent()
        assertNull(reader.state.value.sync.issue)
        assertEquals(root, reader.state.value.hits.single().post.id)
        assertEquals(1, reader.state.value.next)
        reader.more()
        runCurrent()
        assertEquals(id, reader.state.value.hits.single().post.id)
        assertEquals(listOf(0, 0, 1), terms)
    }

    @Test fun slowPreviewCannotOverwriteRemotePageOrResurrectStalePosts() = runTest {
        for (action in listOf("remote", "deleted", "edited", "left", "switch")) {
            val wait = CompletableDeferred<Unit>()
            val cache = MentionPreview { _, rules ->
                wait.await()
                listOfNotNull(rules.hit(ChatPost(id, room, self, "@alex from cache", 1)))
            }
            val reader = MentionsReader(this, AccountApi("fake") { profile }, {},
                MattermostSearch("fake") {
                    if (action == "remote") result else throw IOException()
                }, StandardTestDispatcher(testScheduler), preview = cache)
            reader.updateDirectory(directory.copy(username = "alex"))
            reader.show()
            runCurrent()
            when (action) {
                "deleted" -> reader.hidePost(id)
                "edited" -> reader.updateText(room, id, "Removed")
                "left" -> reader.updateDirectory(directory.copy(channels = emptyList()))
                "switch" -> reader.updateDirectory(directory.copy(selfId = root))
            }
            wait.complete(Unit)
            runCurrent()
            if (action == "remote") {
                assertFalse(reader.state.value.localPreview)
                assertEquals("Hi @Alex!", reader.state.value.hits.single().post.text)
            } else assertTrue(action, reader.state.value.hits.isEmpty())
        }
    }

    @Test fun inFlightResultsCannotRestoreDeletedOrRevokedPosts() = runTest {
        for (revoke in listOf(true, false)) {
            val wait = CompletableDeferred<Unit>()
            val reader = MentionsReader(this, AccountApi("fake") { profile }, {},
                MattermostSearch("fake") { wait.await(); result }, StandardTestDispatcher(testScheduler))
            reader.updateDirectory(directory)
            reader.show()
            runCurrent()
            if (revoke) reader.updateDirectory(directory.copy(channels = emptyList())) else reader.hidePost(id)
            wait.complete(Unit)
            runCurrent()
            assertTrue(reader.state.value.hits.isEmpty())
            assertTrue(reader.state.value.fetchedAt > 0)
        }
    }
}
