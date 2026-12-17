package dev.mmalt

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BotCardsTest {
    private val author = "u".repeat(26)
    private val channel = "c".repeat(26)
    private val id = "p".repeat(26)
    private val ui = UiStrings.English

    private fun raw(props: JSONObject, text: String = "") = JSONObject()
        .put("id", id).put("channel_id", channel).put("user_id", author).put("message", text)
        .put("create_at", 1200L).put("props", props)

    private fun props(vararg cards: JSONObject) = JSONObject().put("attachments", JSONArray(cards.toList()))

    @Test fun monitoringPostAndTaskUpdateKeepDistinctTitlesDescriptionsAndLinks() {
        val alert = JSONObject().put("title", "High latency").put("color", "WARNING")
            .put("text", "[Latency above 1s](https://example.org/graph)")
            .put("fallback", "Do not repeat")
        val ticket = JSONObject().put("pretext", "🚨 **Priority changed**").put("title", "Slow search")
            .put("title_link", "https://example.org/task/7").put("author_name", "Triage")
            .put("author_link", "~General").put("color", "#08F").put("footer", "Please investigate")
            .put("fields", JSONArray("""[{"title":"Count","value":0,"short":true},
                {"title":"Blocking","value":false,"short":"true"},null,{"value":{"ignore":"nested"}}]"""))
        val post = raw(props(alert, ticket)).toPost(id, channel)
        assertTrue(post.hasBotCards)
        assertFalse(post.webhook)
        assertEquals("", post.messageText(ui))
        val cards = post.botCards()
        assertEquals(2, cards.size)
        assertEquals("warning", cards.first().color)
        assertEquals("#0088ff", cards.last().color)
        assertEquals("~general", cards.last().authorLink)
        assertEquals("https://example.org/task/7", cards.last().titleLink)
        assertEquals(listOf(BotField("Count", "0", true), BotField("Blocking", "false", true)), cards.last().fields)
        assertEquals("High latency\n[Latency above 1s](https://example.org/graph)\n🚨 **Priority changed**\n" +
            "Triage\nSlow search\nCount\n0\nBlocking\nfalse\nPlease investigate", post.displayText(ui))
    }

    @Test fun onlyVisiblePropertiesSurviveAndCardsCoexistWithUploadedMediaAndMessage() {
        val attachment = JSONObject().put("title", "Build").put("title_link", "javascript:ignored()")
            .put("author_name", "QA").put("author_link", "https://user:password@example.org/path")
            .put("text", "See ~general").put("color", "url(ignored)")
            .put("actions", JSONArray("""[{"integration":{"context":{"token":"private"}}}]"""))
            .put("image_url", "https://example.org/photo.png").put("footer_icon", "ignored")
        val post = raw(props(attachment), "Started").put("file_ids", JSONArray().put(author))
            .toPost(id, channel)
        assertEquals(author, post.files.single().id)
        val card = post.botCards().single()
        assertEquals("https://example.org/photo.png", card.imageUrl)
        assertEquals("", card.titleLink)
        assertEquals("", card.authorLink)
        assertEquals("", card.color)
        val json = requireNotNull(post.cardsJson)
        listOf("private", "ignored", "password", "actions", "footer_icon").forEach { assertFalse(json.contains(it)) }
        assertEquals("Started", post.copy(otherFiles = 0).messageText(ui))
        assertEquals("Started\nAttachments · 1\nQA\nBuild\nSee ~general", post.displayText(ui))
    }

    @Test fun fallbackIsUsedOnlyForEmptyCardsAndBadRowsDoNotDiscardTheOtherCards() {
        val rows = JSONArray().put("bad").put(JSONObject()).put(JSONObject().put("text", JSONObject.NULL)
            .put("fallback", "Fallback").put("fields", JSONArray().put(12)))
        val post = raw(JSONObject().put("attachments", rows)).toPost(id, channel)
        assertEquals("Fallback", post.displayText(ui))
        assertEquals("Fallback", post.botCards().single().fallback)
        assertEquals("Attachment", raw(props(JSONObject())).toPost(id, channel).displayText(ui))
        assertEquals("Attachment", post.copy(cardsJson = "invalid").displayText(ui))
        assertEquals("Fallback", post.copy(text = "Fallback").displayText(ui))
        assertEquals("", post.copy(deleted = true).botCardText())
        assertTrue(post.copy(caption = PostCaption.Disappearing).botCards().isEmpty())
    }

    @Test fun webhookOverridesRequireVisibleWebhookAndSafeDestinations() {
        val data = props(JSONObject().put("title", "Event").put("title_link", "/team/channels/qa"))
            .put("override_username", "Robot").put("override_icon_url", "/static/robot.png")
        val row = raw(data)
        val plain = row.toPost(id, channel)
        assertNull(plain.iconUrl)
        assertEquals("", plain.authorOverride)
        assertEquals("$SERVER/team/channels/qa", plain.botCards().single().titleLink)
        data.put("from_webhook", "true")
        val webhook = row.toPost(id, channel)
        assertTrue(webhook.webhook)
        assertEquals("Robot", webhook.authorOverride)
        assertEquals("$SERVER/static/robot.png", webhook.iconUrl)
        data.put("use_user_icon", true)
        assertEquals("$SERVER/api/v4/users/$author/image", row.toPost(id, channel).iconUrl)
        data.put("use_user_icon", false)
        for (bad in listOf("//example.org", "/\\other", "http://example.org", "https://u:p@example.org",
            "data:text/plain,abc", "file:///etc", "https://example.org/" + "z".repeat(4100))) {
            data.put("override_icon_url", bad)
            assertNull(row.toPost(id, channel).iconUrl)
        }
        assertFalse(MattermostEdits("stub") { error("No request") }
            .allowed(webhook.copy(authorOverride = ""), author))
    }

    @Test fun deletedAndDisappearingBodiesNeverRetainCardsOrOverrides() {
        val data = props(JSONObject().put("text", "Not for cache")).put("from_webhook", true)
            .put("override_username", "Masked").put("override_icon_url", "https://example.org/icon")
        for (row in listOf(raw(data).put("type", "burn_on_read"), raw(data).put("delete_at", 1))) {
            val post = row.toPost(id, channel)
            assertNull(post.cardsJson)
            assertNull(post.iconUrl)
            assertFalse(post.webhook)
            assertEquals("", post.authorOverride)
            assertFalse(post.displayText(ui).contains("Not for cache"))
        }
    }

    @Test fun overlongOrExcessivePayloadsAreBoundedAndUnicodeRemainsValid() {
        val fields = JSONArray()
        repeat(60) { fields.put(JSONObject().put("value", "x".repeat(3000))) }
        val rows = JSONArray()
        repeat(30) { rows.put(JSONObject().put("title", "prefix").put("fields", fields)) }
        val post = raw(JSONObject().put("attachments", rows)).toPost(id, channel)
        assertTrue(requireNotNull(post.cardsJson).length <= 32_768)
        assertTrue(post.botCards().size in 1..10)
        assertTrue(post.displayText(ui).startsWith("prefix"))
        val unicode = raw(props(JSONObject().put("title", "a".repeat(2046) + "🚦💡"))).toPost(id, channel)
        assertEquals("a".repeat(2046) + "…", unicode.botCards().single().title)
    }

    @Test fun channelAndServerSearchMapTheSamePostWithoutMakingExtraRequests() = runTest {
        val card = JSONObject().put("text", "Deployment complete")
        val row = raw(props(card))
        val body = JSONObject().put("posts", JSONObject().put(id, row)).put("order", JSONArray().put(id)).toString()
        var requests = 0
        val timeline = ChatApi { _, _ -> requests++; body }.posts(channel, null).posts.single()
        val hit = MattermostSearch("stub") { requests++; body }.page("deployment", 0).posts.single()
        assertEquals(2, requests)
        assertEquals(timeline, hit)
        assertEquals("Deployment complete", hit.displayText(ui))
    }
}
