package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class MessageSearchTest {
    private val self = "u".repeat(26)
    private val other = "x".repeat(26)
    private val channel = "c".repeat(26)
    private val dm = "d".repeat(26)
    private val root = "r".repeat(26)
    private val id = "p".repeat(26)
    private val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Room", 1),
        ChatChannel(dm, ChannelKind.Direct, "DM", 1)), self)
    private fun post(id: String, channel: String = this.channel) = JSONObject().put("id", id)
        .put("channel_id", channel).put("create_at", 1L).put("user_id", other).put("message", "Text")

    private fun results(vararg rows: JSONObject): String {
        val order = JSONArray()
        val posts = JSONObject()
        for (row in rows) {
            val key = row.getString("id")
            order.put(key)
            posts.put(key, row)
        }
        return JSONObject().put("order", order).put("posts", posts).toString()
    }

    @Test fun explicitPostSearchSendsFiltersOnlyInBodyAndKeepsReplyContext() = runTest {
        var calls = 0
        val terms = "in:room from:alice \"тест\""
        val api = MattermostSearch("fake") { request ->
            calls++
            assertEquals("POST", request.method)
            assertEquals("$SERVER/api/v4/posts/search", request.url.toString())
            assertEquals("Bearer fake", request.header("Authorization"))
            assertEquals("no-store", request.header("Cache-Control"))
            val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            assertEquals(terms, body.getString("terms"))
            assertFalse(body.getBoolean("include_deleted_channels"))
            assertFalse(body.getBoolean("is_or_search"))
            assertEquals(0, body.getInt("page"))
            val data = JSONObject(results(post(id, dm).put("root_id", root), post(dm, other),
                post(other).put("delete_at", 3), post(self)))
            data.getJSONObject("posts").put(root, post(root, dm))
            data.toString()
        }
        val reader = MessageSearch(this, api, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        reader.edit("   ")
        reader.submit()
        reader.edit(" $terms ")
        runCurrent()
        assertEquals(0, calls)
        reader.submit()
        reader.submit()
        runCurrent()
        assertEquals(1, calls)
        val posts = reader.state.value.posts
        assertEquals(listOf(id, self), posts.map { it.id })
        assertTrue(posts.first().reply)
        assertEquals(root, posts.first().rootId)
        assertEquals(dm, posts.first().channelId)
        reader.updateText(dm, id, "Changed")
        assertEquals("Changed", reader.state.value.posts.first().text)
        reader.updateDirectory(directory.copy(channels = directory.channels.take(1)))
        assertEquals(listOf(self), reader.state.value.posts.map { it.id })
        reader.updateDirectory(directory.copy(selfId = other))
        assertEquals(MessageSearchState(), reader.state.value)
    }

    @Test fun cancelledSlowRequestsCannotReplaceNewResultsAndResumeOnlyRetriesInterruptedPage() = runTest {
        val waiting = CompletableDeferred<Unit>()
        var calls = 0
        val api = MattermostSearch("fake") {
            when (++calls) {
                1, 2 -> { waiting.await(); results(post(other)) }
                else -> results(post(id))
            }
        }
        val reader = MessageSearch(this, api, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        reader.edit("first")
        reader.submit()
        runCurrent()
        assertTrue(reader.state.value.loading)
        reader.edit("second")
        reader.submit()
        runCurrent()
        reader.pause()
        assertFalse(reader.state.value.loading)
        reader.resume()
        waiting.complete(Unit)
        runCurrent()
        assertEquals(listOf(id), reader.state.value.posts.map { it.id })
        reader.pause()
        reader.resume()
        runCurrent()
        assertEquals(3, calls)
        reader.clear()
        assertEquals(MessageSearchState(), reader.state.value)
    }

    @Test fun preserveResultsOnPagingFailureAndStopIfServerIgnoresPage() = runTest {
        val rows = Array(60) { post(it.toString().padStart(26, '0')) }
        val calls = mutableListOf<Int>()
        val api = MattermostSearch("fake") { request ->
            val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            calls += body.getInt("page")
            if (calls.size == 2) throw IOException()
            results(*rows)
        }
        val reader = MessageSearch(this, api, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        reader.edit("find")
        reader.submit()
        runCurrent()
        assertEquals(1, reader.state.value.nextPage)
        reader.more()
        runCurrent()
        assertEquals(60, reader.state.value.posts.size)
        assertEquals(SearchIssue.Offline, reader.state.value.issue)
        reader.retry()
        runCurrent()
        assertNull(reader.state.value.nextPage)
        assertNull(reader.state.value.issue)
        assertEquals(60, reader.state.value.posts.size)
        assertEquals(listOf(0, 1, 1), calls)
    }

    @Test fun switchingKeepsBothPositionsPagingFailureAndEmptyOfflineResultUntilExplicitRefresh() = runTest {
        val rows = Array(60) { post(it.toString().padStart(26, '0')) }
        val pages = mutableListOf<Int>()
        val api = MattermostSearch("fake") { request ->
            pages += JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).getInt("page")
            if (pages.size == 2) throw IOException()
            if (pages.size == 4) results(post(id)) else results(*rows)
        }
        var reads = 0
        val reader = MessageSearch(this, api, {}, StandardTestDispatcher(testScheduler), localSearch = { _, _ ->
            reads++
            LocalMatches(emptyList(), emptyMap())
        })
        reader.updateDirectory(directory)
        reader.edit("find")
        reader.submit()
        runCurrent()
        reader.more()
        runCurrent()
        reader.position = 31 to 19
        val before = reader.state.value
        reader.useLocal(true)
        runCurrent()
        assertEquals(0 to 0, reader.position)
        val empty = reader.state.value
        assertTrue(empty.local && empty.fetchedAt > 0 && empty.posts.isEmpty())
        reader.useLocal(false)
        runCurrent()
        assertEquals(before, reader.state.value)
        assertEquals(31 to 19, reader.position)
        assertEquals(listOf(0, 1), pages)
        reader.retry()
        runCurrent()
        assertNull(reader.state.value.nextPage)
        assertEquals(listOf(0, 1, 1), pages)
        reader.useLocal(true)
        runCurrent()
        assertEquals(empty, reader.state.value)
        assertEquals(1, reads)
        reader.submit()
        runCurrent()
        assertEquals(2, reads)
        reader.useLocal(false)
        reader.submit()
        runCurrent()
        assertEquals(0 to 0, reader.position)
        assertEquals(listOf(0, 1, 1, 0), pages)
        assertEquals(id, reader.state.value.posts.single().id)
        assertEquals(2, reader.recent.value.size)
    }

    @Test fun inactiveResultsRespectEditsDeletesMembershipChangesNewQueriesAndAccountSwitches() = runTest {
        val api = MattermostSearch("fake") { results(post(id), post(root), post(other, dm)) }
        val reader = MessageSearch(this, api, {}, StandardTestDispatcher(testScheduler), localSearch = { _, _ ->
            LocalMatches(listOf(ChatPost(id, channel, other, "Text", 1), ChatPost(root, channel, other, "Reply", 2),
                ChatPost(self, dm, self, "DM", 3)), mapOf(other to "Alex", self to "Me"))
        })
        reader.updateDirectory(directory)
        reader.edit("Text")
        reader.submit()
        runCurrent()
        reader.useLocal(true)
        runCurrent()
        reader.hidePost(root)
        reader.updateText(channel, id, "Edited")
        reader.useLocal(false)
        reader.updateDirectory(directory.copy(channels = directory.channels.take(1)))
        reader.updateDirectory(directory)
        assertEquals("Edited", reader.state.value.posts.single().text)
        reader.useLocal(true)
        assertEquals("Edited", reader.state.value.posts.single().text)
        assertEquals(mapOf(other to "Alex"), reader.state.value.names)
        reader.edit("Other")
        reader.useLocal(false)
        assertEquals(MessageSearchState(query = "Other"), reader.state.value)
        reader.submit()
        runCurrent()
        reader.useLocal(true)
        runCurrent()
        reader.updateDirectory(directory.copy(selfId = other))
        assertEquals(MessageSearchState(), reader.state.value)
        reader.edit("Other")
        reader.useLocal(true)
        reader.useLocal(false)
        runCurrent()
        assertEquals(MessageSearchState(query = "Other"), reader.state.value)
    }

    @Test fun switchingDuringRefreshCancelsItWithoutLosingTheLastCompletedPage() = runTest {
        val waiting = CompletableDeferred<Unit>()
        var calls = 0
        val api = MattermostSearch("fake") {
            if (++calls == 1) results(post(id)) else { waiting.await(); results(post(other)) }
        }
        val reader = MessageSearch(this, api, {}, StandardTestDispatcher(testScheduler), localSearch = { _, _ ->
            LocalMatches(emptyList(), emptyMap())
        })
        reader.updateDirectory(directory)
        reader.edit("find")
        reader.submit()
        runCurrent()
        reader.submit()
        runCurrent()
        reader.useLocal(true)
        waiting.complete(Unit)
        runCurrent()
        reader.useLocal(false)
        reader.resume()
        runCurrent()
        assertEquals(2, calls)
        assertFalse(reader.state.value.loading)
        assertEquals(id, reader.state.value.posts.single().id)
    }

    @Test fun validatePostIdentityAndDiscardParserDetails() = runTest {
        val invalid = JSONObject(results(post(id)))
        invalid.getJSONObject("posts").put(id, post(other))
        for (body in listOf(invalid.toString(), results(post(id).put("root_id", "bad")), "private data")) {
            val api = MattermostSearch("fake") { body }
            val error = runCatching { api.page("query", 0) }.exceptionOrNull()
            assertTrue(error is JSONException)
            assertEquals("Invalid search response", error?.message)
        }
    }

    @Test fun showMatchesBeforeProfilesAndDropLateNamesOnMembershipLoss() = runTest {
        val waiting = CompletableDeferred<Unit>()
        val profiles = ChatApi(ChatHttp { path, body ->
            assertEquals("/users/ids", path)
            val ids = JSONArray(requireNotNull(body))
            assertEquals(1, ids.length())
            assertEquals(other, ids.getString(0))
            waiting.await()
            """[{"id":"$other","username":"alice"}]"""
        })
        val api = MattermostSearch("fake") { results(post(id, dm)) }
        val reader = MessageSearch(this, api, {}, StandardTestDispatcher(testScheduler), profiles)
        reader.updateDirectory(directory)
        reader.edit("Text")
        reader.submit()
        runCurrent()
        assertFalse(reader.state.value.loading)
        assertEquals(id, reader.state.value.posts.single().id)
        reader.updateDirectory(directory.copy(channels = directory.channels.take(1)))
        waiting.complete(Unit)
        runCurrent()
        assertTrue(reader.state.value.posts.isEmpty())
        assertTrue(reader.state.value.names.isEmpty())
    }

    @Test fun errorsAreRecoverableAndUnauthorizedExpiresSession() = runTest {
        var code = 400
        var expired = false
        val api = MattermostSearch("fake") { throw ChatHttpException(code) }
        val reader = MessageSearch(this, api, { expired = true }, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        reader.edit("find")
        for ((status, issue) in mapOf(400 to SearchIssue.InvalidQuery, 403 to SearchIssue.Unavailable,
            408 to SearchIssue.Timeout, 504 to SearchIssue.Timeout, 500 to SearchIssue.Server)) {
            code = status
            reader.submit()
            runCurrent()
            assertEquals(issue, reader.state.value.issue)
            assertFalse(expired)
        }
        code = 401
        reader.retry()
        runCurrent()
        assertTrue(expired)
        assertEquals(MessageSearchState(), reader.state.value)
    }
}
