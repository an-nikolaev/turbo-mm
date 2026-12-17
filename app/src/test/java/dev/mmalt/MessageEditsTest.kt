package dev.mmalt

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
