package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class BotActionApiTest {
    private val id = "p".repeat(26)
    private val channel = "c".repeat(26)
    private val author = "u".repeat(26)
    private val button get() = JSONObject().put("id", "go_2-A").put("name", "Go").put("type", "button")
    private fun raw(action: JSONObject = button) = JSONObject()
        .put("id", id).put("channel_id", channel).put("user_id", author)
        .put("message", "Details").put("root_id", "").put("create_at", 100).put("delete_at", 0)
        .put("props", JSONObject().put("attachments", JSONArray().put(
            JSONObject().put("title", "Ticket").put("actions", JSONArray().put(action))
        )))

    private fun ChatPost.action() = botCards().single().actions.single()
    private fun Request.payload(): JSONObject {
        val buffer = Buffer()
        val body = requireNotNull(body)
        assertTrue(body.isOneShot())
        body.writeTo(buffer)
        return JSONObject(buffer.readUtf8())
    }

    @Test fun buttonUsesOnlyFreshCookieAndReturnsReceiptWithoutFollowingLocation() = runTest {
        val post = raw(button.put("cookie", "previous")).toPost(id, channel)
        assertFalse(post.cardsJson!!.contains("previous"))
        val requests = mutableListOf<Request>()
        val api = BotActionApi("token") {
            requests.add(it)
            if (it.method == "GET") raw(button.put("cookie", "fresh")
                .put("integration", JSONObject().put("url", "https://other.example.org").put("context", "hidden")))
                .toString()
            else """{"status":"OK","trigger_id":"next","goto_location":"https://example.org"}"""
        }
        assertEquals(BotActionReceipt(BotActionResult.Success, "next", "https://example.org"),
            api.perform(post, post.action(), null))
        assertEquals(listOf("GET", "POST"), requests.map { it.method })
        val path = "$SERVER/api/v4/posts/$id"
        assertEquals(listOf(path, "$path/actions/go_2-A"), requests.map { it.url.toString() })
        for (request in requests) {
            assertEquals("Bearer token", request.header("Authorization"))
            assertEquals("no-store", request.header("Cache-Control"))
            assertNull(request.header("Cookie"))
        }
        val payload = requests.last().payload()
        assertEquals(3, payload.length())
        assertEquals("attachment", payload.getString("integration_format"))
        assertEquals("", payload.getString("selected_option"))
        assertEquals("fresh", payload.getString("cookie"))
    }

    @Test fun staticAndDynamicSelectOnlySendAValidMatchingValue() = runTest {
        val choice = "A/Я & #1"
        for (source in listOf("", "users", "channels")) {
            val menu = button.put("type", "select").put("data_source", source)
            if (source.isEmpty()) menu.put("options", JSONArray().put(JSONObject().put("text", "A").put("value", choice)))
            val row = raw(menu)
            val post = row.toPost(id, channel)
            val value = if (source.isEmpty()) choice else author
            val requests = mutableListOf<Request>()
            val api = BotActionApi("token") {
                requests.add(it)
                if (it.method == "GET") row.toString() else """{"status":"OK"}"""
            }
            for (wrong in listOf(null, "", "missing")) {
                assertEquals(BotActionResult.Rejected, api.submit(post, post.action(), wrong))
            }
            assertTrue(requests.isEmpty())
            assertEquals(BotActionResult.Success, api.submit(post, post.action(), value))
            val payload = requests.last().payload()
            assertEquals(2, payload.length())
            assertEquals(value, payload.getString("selected_option"))
        }
    }

    @Test fun cannotSubstituteActionOrPostOrAttachValueToButton() = runTest {
        val api = BotActionApi("token") { error("Must reject before GET") }
        val post = raw().toPost(id, channel)
        val action = post.action()
        for (bad in listOf(action.copy(id = "../a"), action.copy(name = "Other"), action.copy(disabled = true))) {
            assertEquals(BotActionResult.Rejected, api.submit(post, bad, null))
        }
        assertEquals(BotActionResult.Rejected, api.submit(post, action, "value"))
        for (bad in listOf(post.copy(deleted = true), post.copy(id = "../"), post.copy(system = true),
            post.copy(cardsJson = null), post.copy(caption = PostCaption.Disappearing))) {
            assertEquals(BotActionResult.Rejected, api.submit(bad, action, null))
        }
    }

    @Test fun staleMalformedAndAmbiguousCardsNeverPostEvenOutsideDisplayLimit() = runTest {
        val post = raw().toPost(id, channel)
        val duplicate = raw()
        val cards = duplicate.getJSONObject("props").getJSONArray("attachments")
        repeat(10) { cards.put(JSONObject()) }
        cards.put(JSONObject().put("actions", JSONArray().put(button)))
        val changed = raw()
        changed.getJSONObject("props").getJSONArray("attachments").getJSONObject(0).put("title", "Other")
        for (response in listOf(raw().put("id", author), raw().put("user_id", id), raw().put("channel_id", id),
            raw().put("message", "Now different"), raw().put("root_id", author), raw().put("delete_at", 1),
            raw().put("type", "burn_on_read"), raw(button.put("name", "Delete")), raw(button.put("disabled", true)),
            raw(button.put("cookie", 42)), raw(button.put("cookie", "a".repeat(65_537))), duplicate, changed, "html")) {
            val api = BotActionApi("token") {
                assertEquals("GET", it.method)
                response.toString()
            }
            assertEquals(BotActionResult.Changed, api.submit(post, post.action(), null))
        }
    }

    @Test fun comparesUploadIdsWithoutDependingOnImageOrDocumentMetadata() = runTest {
        val image = "i".repeat(26)
        val document = "d".repeat(26)
        val files = JSONArray().put(image).put(document)
        val metadata = JSONObject().put("files", JSONArray()
            .put(JSONObject().put("id", image).put("mime_type", "image/png"))
            .put(JSONObject().put("id", document).put("name", "Notes.txt")))
        val post = raw().put("file_ids", files).put("metadata", metadata).toPost(id, channel)
        assertEquals(listOf(image), post.imageIds)
        assertEquals(document, post.files.single().id)
        var response = raw().put("file_ids", files)
        var sends = 0
        val api = BotActionApi("token") {
            if (it.method == "GET") response.toString() else {
                sends++
                """{"status":"OK"}"""
            }
        }
        assertEquals(BotActionResult.Success, api.submit(post.copy(otherFiles = 0), post.action(), null))
        response = raw().put("metadata", metadata)
        assertEquals(BotActionResult.Success, api.submit(post, post.action(), null))
        response = raw().put("file_ids", JSONArray().put(image).put("x".repeat(26))).put("metadata", metadata)
        assertEquals(BotActionResult.Changed, api.submit(post, post.action(), null))
        response = raw().put("file_ids", JSONArray().put(document))
        assertEquals(BotActionResult.Changed, api.submit(post, post.action(), null))
        assertEquals(2, sends)
    }

    @Test fun unchangedCardCannotBeSubmittedAfterWebhookIdentityChange() = runTest {
        fun webhook(name: String, icon: String) = raw().apply {
            getJSONObject("props").put("from_webhook", true).put("override_username", name)
                .put("override_icon_url", "https://images.example.org/$icon")
        }
        val post = webhook("Bot", "avatar").toPost(id, channel)
        for (response in listOf(webhook("Other", "avatar"), webhook("Bot", "other"), raw())) {
            val api = BotActionApi("token") {
                assertEquals("GET", it.method)
                response.toString()
            }
            assertEquals(BotActionResult.Changed, api.submit(post, post.action(), null))
        }
    }

    @Test fun noAutomaticRetryAfterAmbiguousDelivery() = runTest {
        val post = raw().toPost(id, channel)
        for ((failure, expected) in listOf(
            "html" to BotActionResult.Unconfirmed, "{}" to BotActionResult.Unconfirmed,
            IOException() to BotActionResult.Unconfirmed, ChatHttpException(400) to BotActionResult.Unconfirmed,
            ChatHttpException(401) to BotActionResult.Expired, ChatHttpException(403) to BotActionResult.Rejected,
            ChatHttpException(503) to BotActionResult.Unconfirmed,
        )) {
            var sent = 0
            val api = BotActionApi("token") {
                if (it.method == "GET") raw().toString() else {
                    sent++
                    if (failure is IOException) throw failure
                    failure.toString()
                }
            }
            assertEquals(expected, api.submit(post, post.action(), null))
            assertEquals(1, sent)
        }
        val offline = BotActionApi("token") { throw IOException() }
        assertEquals(BotActionResult.Offline, offline.submit(post, post.action(), null))
        val deleted = BotActionApi("token") { throw ChatHttpException(404) }
        assertEquals(BotActionResult.Changed, deleted.submit(post, post.action(), null))
    }

    @Test fun concurrentTapsCannotSendTwiceAndCancelledPreflightReleasesGuard() = runTest {
        val post = raw().toPost(id, channel)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var sends = 0
        val api = BotActionApi("token") {
            if (it.method == "GET") {
                started.complete(Unit)
                release.await()
                raw().toString()
            } else {
                sends++
                """{"status":"OK"}"""
            }
        }
        val first = async { api.submit(post, post.action(), null) }
        started.await()
        assertEquals(BotActionResult.Rejected, api.submit(post, post.action(), null))
        first.cancelAndJoin()
        release.complete(Unit)
        assertEquals(BotActionResult.Success, api.submit(post, post.action(), null))
        assertEquals(1, sends)
    }
}
