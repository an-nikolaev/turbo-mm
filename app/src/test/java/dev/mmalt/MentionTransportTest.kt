package dev.mmalt

import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

class MentionTransportTest {
    private val self = "u".repeat(26)
    private val channel = "c".repeat(26)

    @Test fun slowSearchHasItsOwnDeadlineAndStillRejectsOtherOrigins() {
        val origin = "https://chat.example.invalid"
        val server = Mattermost(origin)
        fun post(path: String) = Request.Builder().url("$origin/api/v4/$path").post("{}".toRequestBody()).build()
        for (path in listOf("posts/search", "files/search")) {
            val search = server.clientFor(post(path))
            assertEquals(40_000, search.readTimeoutMillis)
            assertEquals(45_000, search.callTimeoutMillis)
            assertFalse(search.followRedirects)
            assertSame(server.client, server.clientFor(post(path).newBuilder().get().build()))
            val foreign = post(path).newBuilder().url("https://elsewhere.example.invalid/api/v4/$path").build()
            val error = assertThrows(IOException::class.java) { search.newCall(foreign).execute().close() }
            assertEquals("Wrong session origin", error.message)
        }
        assertEquals(15_000, server.client.callTimeoutMillis)
        for (path in listOf("posts", "posts/ids", "users/ids")) assertSame(server.client, server.clientFor(post(path)))
    }

    @Test fun timeoutsDoNotConflateNetworkErrorsInterruptionsOrInvalidPayloads() = runTest {
        assertTrue(SocketTimeoutException().isSearchTimeout())
        assertTrue(InterruptedIOException("timeout").isSearchTimeout())
        assertTrue(ChatHttpException(408).isSearchTimeout())
        assertTrue(ChatHttpException(504).isSearchTimeout())
        assertFalse(InterruptedIOException("interrupted").isSearchTimeout())
        assertFalse(IOException("timeout").isSearchTimeout())
        assertFalse(ChatHttpException(403).isSearchTimeout())
        val search = MattermostSearch("fake") { "<html>bad response</html>" }
        val error = runCatching { search.page("@alex", 0, orSearch = true) }.exceptionOrNull()
        assertTrue(error is JSONException)
        assertFalse(error!!.isSearchTimeout())
    }

    @Test fun onlyMentionsUseSmallPagesAndPaginationRespectsTheRequestedSize() = runTest {
        val requests = mutableListOf<JSONObject>()
        val search = MattermostSearch("fake") { request ->
            val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            requests.add(body)
            val count = if (body.getInt("page") == 0) 25 else 24
            val ids = List(count) { it.toString().padStart(26, '0') }
            val posts = JSONObject()
            for (id in ids) posts.put(id, JSONObject().put("id", id).put("create_at", 1).put("channel_id", channel))
            JSONObject().put("order", JSONArray(ids)).put("posts", posts).toString()
        }
        assertTrue(search.page("@alex", 0, orSearch = true).more)
        assertFalse(search.page("@alex", 1, orSearch = true).more)
        assertFalse(search.page("@alex", 0).more)
        assertEquals(listOf(25, 25, 60), requests.map { it.getInt("per_page") })
    }

    @Test fun directorySharesOnlyValidatedKeysOfThisAccountWithoutAnotherProfileRequest() = runTest {
        var calls = 0
        fun source(username: String) = ChatApi { path, _ ->
            when (path) {
                "/users/me" -> {
                    calls++
                    """{"id":"$self","username":"$username","notify_props":{"mention_keys":"keyword"}}"""
                }
                "/users/me/channels?include_deleted=false" -> "[]"
                else -> error("Unexpected request")
            }
        }
        val api = source("alex")
        assertNull(api.mentionKeys(self))
        api.directory()
        assertEquals("@alex keyword", api.mentionKeys(self)?.terms)
        assertNull(api.mentionKeys(channel))
        api.directory()
        assertEquals(1, calls)
        val invalid = source("invalid username")
        assertEquals(self, invalid.directory().selfId)
        assertNull(invalid.mentionKeys(self))
    }
}
