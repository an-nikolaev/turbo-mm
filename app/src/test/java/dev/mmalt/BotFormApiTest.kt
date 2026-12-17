package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class BotFormApiTest {
    private val channel = "c".repeat(26)
    private val team = "t".repeat(26)
    private val endpoint = "https://bot.example.org/answer"
    private fun field(type: String) = JSONObject().put("type", type).put("name", type).put("display_name", "Field")
    private fun select() = field("select").put("options", JSONArray()
        .put(JSONObject().put("text", "Blue").put("value", "b"))
        .put(JSONObject().put("text", "Green").put("value", "g")))
    private fun data(vararg fields: JSONObject, url: String = endpoint, channelId: String? = channel): JSONObject {
        val dialog = JSONObject().put("title", "Review").put("elements", JSONArray(fields.toList()))
            .put("callback_id", "review").put("submit_label", "Apply")
            .put("state", "opaque").put("introduction_text", "Details")
        val request = JSONObject().put("trigger_id", "response-id").put("url", url).put("dialog", dialog)
        if (channelId != null) request.put("channel_id", channelId)
        return JSONObject().put("dialog", request.toString())
    }

    @Test fun parsesEventAndSubmitsOnlyFormFieldsToMattermost() = runTest {
        val form = requireNotNull(data(
            field("text").put("placeholder", "Type").put("help_text", "Help").put("min_length", 2).put("max_length", 6),
            field("textarea").put("max_length", 0).put("optional", true),
            field("bool"), select().put("default", "b"),
        ).botForm())
        assertTrue(form.supported)
        assertEquals("response-id", form.trigger)
        assertEquals("Review", form.title)
        assertEquals("Apply", form.submitLabel)
        assertEquals("Details", form.introduction)
        assertEquals("Type", form.fields.first().hint)
        assertEquals("Help", form.fields.first().help)
        assertEquals(3000, form.fields[1].max)
        assertEquals("false", form.fields[2].initial)
        assertEquals("b", form.fields.last().initial)
        for (checked in listOf(true, false)) {
            val requests = mutableListOf<Request>()
            val api = BotFormApi("token") { requests.add(it); "{}" }
            val values = mapOf("text" to "OK", "textarea" to "", "bool" to checked.toString(), "select" to "g")
            assertEquals(BotActionResult.Success, api.submit(form, team, values).result)
            val request = requests.single()
            assertEquals("POST", request.method)
            assertEquals("$SERVER/api/v4/actions/dialogs/submit", request.url.toString())
            assertEquals("Bearer token", request.header("Authorization"))
            assertEquals("no-store", request.header("Cache-Control"))
            val buffer = Buffer()
            val body = requireNotNull(request.body)
            assertTrue(body.isOneShot())
            body.writeTo(buffer)
            val payload = JSONObject(buffer.readUtf8())
            assertEquals(8, payload.length())
            assertEquals(endpoint, payload.get("url"))
            assertEquals("dialog_submission", payload.get("type"))
            assertEquals("review", payload.get("callback_id"))
            assertEquals("opaque", payload.get("state"))
            assertEquals(false, payload.get("cancelled"))
            assertEquals(channel, payload.get("channel_id"))
            assertEquals(team, payload.get("team_id"))
            val submission = payload.getJSONObject("submission")
            assertEquals(4, submission.length())
            assertEquals(checked, submission.get("bool"))
            assertEquals("g", submission.get("select"))
            assertEquals("", submission.get("textarea"))
            assertEquals("OK", submission.get("text"))
        }
    }

    @Test fun malformedEnvelopeCannotCreateAFormAndMissingChannelRequiresResolution() = runTest {
        assertNull(JSONObject().put("dialog", "junk").botForm())
        assertNull(JSONObject().put("dialog", "x".repeat(65_537)).botForm())
        assertNull(data(channelId = "bad").botForm())
        for (url in listOf("", "//example.org", "file:///tmp", "https://user@example.org")) {
            assertNull(data(url = url).botForm())
        }
        val missing = requireNotNull(data(url = "/plugins/demo/submit", channelId = null).botForm())
        assertEquals("", missing.channel)
        var sends = 0
        val api = BotFormApi("token") { sends++; """{"type":"ok"}""" }
        assertEquals(BotActionResult.Rejected, api.submit(missing, "", emptyMap()).result)
        assertEquals(BotActionResult.Success, api.submit(missing.copy(channel = channel), "", emptyMap()).result)
        assertEquals(1, sends)
    }

    @Test fun unsupportedOrAmbiguousFieldsBlockTheWholeForm() = runTest {
        val api = BotFormApi("token") { error("Unsupported forms must not be submitted") }
        val duplicateValues = select().apply { getJSONArray("options").getJSONObject(1).put("value", "b") }
        for (row in listOf(
            field("file"), field("date"), field("text").put("subtype", "password"),
            field("text").put("refresh", true), field("text").put("max_length", 9999),
            field("text").put("min_length", 20).put("max_length", 3), field("text").put("name", "textarea"),
            field("bool").put("default", "yes"), field("select"), select().put("default", "x"),
            select().put("multiselect", true), select().put("data_source", "users"),
            select().put("data_source_url", "https://lookup.example.org"), duplicateValues,
        )) {
            val form = requireNotNull(data(field("textarea"), row).botForm())
            assertFalse(form.supported)
            assertTrue(form.fields.isEmpty())
            assertEquals(BotActionResult.Rejected, api.submit(form, team, emptyMap()).result)
        }
    }

    @Test fun invalidInputCannotOverrideMetadataOrBypassRequiredFields() = runTest {
        val api = BotFormApi("token") { error("Invalid input cannot be submitted") }
        val form = requireNotNull(data(field("text").put("min_length", 2).put("max_length", 4),
            field("bool"), select()).botForm())
        val ok = mapOf("text" to "Yes", "bool" to "false", "select" to "b")
        for (values in listOf(ok - "bool", ok + ("bool" to "yes"), ok + ("text" to "  "), ok + ("text" to "X"),
            ok + ("text" to "12345"), ok + ("select" to "x"), ok + ("url" to "other"))) {
            assertEquals(BotActionResult.Rejected, api.submit(form, team, values).result)
        }
        assertEquals(BotActionResult.Rejected, api.submit(form, "unknown", ok).result)
    }

    @Test fun validationErrorsAreReturnedButAmbiguousRepliesAreNeverRetried() = runTest {
        val form = requireNotNull(data(field("text")).botForm())
        val api = BotFormApi("token") { """{"error":"Invalid","errors":{"text":"Try again","unknown":"Other"}}""" }
        val values = mapOf("text" to "OK")
        assertEquals(BotFormResult(BotActionResult.Rejected, "Invalid", mapOf("text" to "Try again")),
            api.submit(form, team, values))
        for (failure in listOf("html", """{"type":"form","form":{}}""", """{"type":"navigate"}""",
            """{"status":"error"}""", ChatHttpException(400), ChatHttpException(503), IOException())) {
            var sends = 0
            val uncertain = BotFormApi("token") {
                sends++
                if (failure is IOException) throw failure
                failure.toString()
            }
            assertEquals(BotActionResult.Unconfirmed, uncertain.submit(form, team, values).result)
            assertEquals(1, sends)
        }
        val expired = BotFormApi("token") { throw ChatHttpException(401) }
        assertEquals(BotActionResult.Expired, expired.submit(form, team, values).result)
    }

    @Test fun sameTriggerCannotSubmitTwiceAtOnce() = runTest {
        val form = requireNotNull(data().botForm())
        val began = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        val api = BotFormApi("token") { began.complete(Unit); done.await(); "{}" }
        val first = async { api.submit(form, team, emptyMap()) }
        began.await()
        assertEquals(BotActionResult.Rejected, api.submit(form, team, emptyMap()).result)
        done.complete(Unit)
        assertEquals(BotActionResult.Success, first.await().result)
    }
}
