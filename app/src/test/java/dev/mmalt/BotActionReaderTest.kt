package dev.mmalt

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class BotActionReaderTest {
    private val action = BotAction("review", "Review")
    private val post = ChatPost("post", "c".repeat(26), "bot", "", 1)
    private val form = BotForm("token", post.channelId, "/plugins/example", "Review")
    private val accepted = BotActionReceipt(BotActionResult.Success, form.trigger)
    private val forms = BotFormTransport { _, _, _ -> BotFormResult(BotActionResult.Success) }
    private fun receipt(value: BotActionReceipt) = object : BotActionTransport {
        override suspend fun submit(post: ChatPost, action: BotAction, option: String?) = value.result
        override suspend fun perform(post: ChatPost, action: BotAction, option: String?) = value
    }

    @Test fun actionAndSocketEnvelopeEndInExactlyOneSubmissionToMattermost() = runTest {
        val id = "p".repeat(26)
        val card = JSONObject().put("actions", JSONArray().put(action.encode()))
        val payload = JSONObject().put("id", id).put("user_id", "u".repeat(26))
            .put("channel_id", form.channel).put("message", "").put("create_at", 100)
            .put("props", JSONObject().put("attachments", JSONArray().put(card))).toString()
        val request = JSONObject().put("url", form.url).put("trigger_id", form.trigger)
            .put("channel_id", form.channel).put("dialog", JSONObject().put("title", form.title))
        val frame = JSONObject().put("event", "open_dialog")
            .put("data", JSONObject().put("dialog", request.toString()))
        val event = liveEvent(frame.toString()) as LiveEvent.OpenDialog
        val calls = mutableListOf<String>()
        val transport = BotActionApi("test") { req ->
            calls += req.method + " " + req.url.encodedPath
            if (req.method == "GET") payload else """{"status":"OK","trigger_id":"token"}"""
        }
        val submit = BotFormApi("test") { req ->
            calls += req.method + " " + req.url.encodedPath
            "{}"
        }
        val reader = BotActionReader(backgroundScope, transport, {}, submit, StandardTestDispatcher(testScheduler))
        reader.submit(JSONObject(payload).toPost(id, form.channel), action)
        reader.receive(event.form)
        runCurrent()
        val source = requireNotNull(reader.prompt.value)
        assertEquals(form, source.form)
        reader.sendForm(source, "", emptyMap())
        runCurrent()
        assertNull(reader.prompt.value)
        assertEquals(listOf("GET /api/v4/posts/$id", "POST /api/v4/posts/$id/actions/review",
            "POST /api/v4/actions/dialogs/submit"), calls)
    }

    @Test fun cacheKeepsOnlyDisplayFieldsAndRejectsAmbiguousActions() {
        val button = action.encode().put("cookie", "secret").put("integration", JSONObject().put("url", "private"))
        val choice = BotAction("choose", "Pick", select = true, options = listOf(BotOption("First", "a")))
        val rows = JSONArray().put(JSONObject().put("image_url", "https://example.org/pic#part")
            .put("actions", JSONArray().put(button).put(choice.encode()).put(BotAction("a/b", "Bad").encode())))
            .put(JSONObject().put("actions", JSONArray().put(button)))
        val data = requireNotNull(rows.botCardsJson())
        assertFalse(data.contains("secret") || data.contains("private") || data.contains("integration"))
        val cached = post.copy(cardsJson = data)
        val cards = cached.botCards()
        assertEquals("https://example.org/pic", cards.first().imageUrl)
        assertEquals(listOf(action.copy(disabled = true), choice), cards.first().actions)
        assertFalse(cards.last().actions.single().allows(null))
        assertTrue(choice.allows("a"))
        assertFalse(choice.allows("b"))
        assertFalse(cached.botCardText().contains("secret"))
    }

    @Test fun missingOrDuplicateOptionsAreDisabledEvenAfterCaching() {
        val option = BotOption("Green", "g")
        val options = listOf(emptyList(), listOf(option, option), List(101) { BotOption("Option", it.toString()) })
        for (items in options) {
            val select = BotAction("choose", "Pick", select = true, options = items)
            val json = JSONArray().put(JSONObject().put("actions", JSONArray().put(select.encode()))).botCardsJson()
            assertTrue(post.copy(cardsJson = json).botCards().single().actions.single().disabled)
        }
    }

    @Test fun doubleTapAndLostResponseNeverReplay() = runTest {
        var count = 0
        val refreshes = mutableListOf<String>()
        val reader = BotActionReader(backgroundScope, BotActionTransport { _, _, _ ->
            count++
            throw IOException()
        }, {}, io = StandardTestDispatcher(testScheduler), refresh = { refreshes += it.channel })
        reader.submit(post.copy(deleted = true), action)
        reader.submit(post, action.copy(disabled = true))
        reader.submit(post, action, "bad")
        assertTrue(reader.state.value.isEmpty())
        repeat(2) { reader.submit(post, action) }
        runCurrent()
        assertEquals(BotActionResult.Unconfirmed, reader.state.value.getValue(post.id).result)
        assertEquals(listOf(post.channelId), refreshes)
        advanceTimeBy(31_000)
        assertTrue(reader.state.value.isEmpty())
        assertEquals(1, count)
    }

    @Test fun earlyDialogNeedsMatchingTriggerAndResponseOnThisDevice() = runTest {
        val reader = BotActionReader(backgroundScope, receipt(accepted), {}, forms, StandardTestDispatcher(testScheduler))
        reader.receive(form.copy(title = "Different device"))
        reader.submit(post, action)
        reader.receive(form.copy(trigger = "unrelated"))
        reader.receive(form)
        assertNull(reader.prompt.value)
        runCurrent()
        assertEquals(form, reader.prompt.value?.form)
        reader.dismiss()
        reader.receive(form)
        assertNull(reader.prompt.value)
    }

    @Test fun delayedDialogRejectsWrongChannelMismatchedTriggerAndExpiredRequest() = runTest {
        val reader = BotActionReader(backgroundScope, receipt(accepted), {}, forms, StandardTestDispatcher(testScheduler))
        reader.submit(post, action)
        runCurrent()
        reader.receive(form.copy(channel = "other"))
        reader.receive(form.copy(trigger = "other"))
        assertNull(reader.prompt.value)
        reader.receive(form.copy(channel = ""))
        assertEquals(form, reader.prompt.value?.form)
        reader.dismiss()
        reader.submit(post, action)
        advanceTimeBy(31_000)
        reader.receive(form)
        assertNull(reader.prompt.value)
    }

    @Test fun closeTogetherRepliesShowOnceInOrderAndRespectNavigation() = runTest {
        var active = true
        val api = object : BotActionTransport {
            override suspend fun submit(post: ChatPost, action: BotAction, option: String?) = BotActionResult.Success
            override suspend fun perform(post: ChatPost, action: BotAction, option: String?) =
                if (post.id == "post") accepted else accepted.copy(location = "https://example.org/${post.id}")
        }
        val reader = BotActionReader(backgroundScope, api, {}, forms, StandardTestDispatcher(testScheduler), { active })
        for (id in listOf("post", "second", "third")) reader.submit(post.copy(id = id), action)
        reader.receive(form)
        runCurrent()
        assertEquals(form, reader.prompt.value?.form)
        reader.dismiss()
        assertEquals("https://example.org/second", reader.prompt.value?.location)
        active = false
        reader.dismiss()
        assertNull(reader.prompt.value)
    }

    @Test fun locationAndFormCanBothArriveForTheSameAction() = runTest {
        val url = "https://example.org/"
        val reader = BotActionReader(backgroundScope, receipt(accepted.copy(location = url)), {}, forms,
            StandardTestDispatcher(testScheduler))
        reader.submit(post, action)
        reader.receive(form)
        runCurrent()
        assertEquals(url, reader.prompt.value?.location)
        reader.dismiss()
        assertEquals(form, reader.prompt.value?.form)
    }

    @Test fun validationCanRepeatButUnknownDeliveryCannot() = runTest {
        var calls = 0
        val api = BotFormTransport { _, _, _ ->
            if (++calls <= 2) BotFormResult(BotActionResult.Rejected, "Fix it") else throw IOException()
        }
        val reader = BotActionReader(backgroundScope, receipt(accepted), {}, api, StandardTestDispatcher(testScheduler))
        reader.submit(post, action)
        runCurrent()
        reader.receive(form)
        repeat(3) { index ->
            val source = requireNotNull(reader.prompt.value)
            repeat(2) { reader.sendForm(source, "", emptyMap()) }
            runCurrent()
            assertEquals(index + 1, reader.prompt.value?.feedback?.attempt)
        }
        val last = requireNotNull(reader.prompt.value)
        assertEquals(BotActionResult.Unconfirmed, last.feedback?.result)
        reader.sendForm(last, "", emptyMap())
        runCurrent()
        assertEquals(3, calls)
    }

    @Test fun inactiveChannelAndExpiredSessionNeverShowPrompt() = runTest {
        var active = true
        var expired = 0
        val io = StandardTestDispatcher(testScheduler)
        val reader = BotActionReader(backgroundScope, receipt(accepted), {}, forms, io, { active })
        reader.submit(post, action)
        active = false
        runCurrent()
        reader.receive(form)
        assertNull(reader.prompt.value)
        val other = BotActionReader(backgroundScope, receipt(accepted.copy(result = BotActionResult.Expired)),
            { expired++ }, forms, io)
        other.submit(post, action)
        other.receive(form)
        runCurrent()
        assertNull(other.prompt.value)
        assertEquals(1, expired)
    }

    @Test fun browserRedirectNeedsExplicitDecisionAndHttps() = runTest {
        for (url in listOf("https://example.org/", "http://example.org", "https://user@example.org/", "//example.org")) {
            val reader = BotActionReader(backgroundScope, receipt(accepted.copy(location = url)), {},
                io = StandardTestDispatcher(testScheduler))
            reader.submit(post, action)
            runCurrent()
            assertEquals(url.takeIf { it == "https://example.org/" }, reader.prompt.value?.location)
        }
    }
}
