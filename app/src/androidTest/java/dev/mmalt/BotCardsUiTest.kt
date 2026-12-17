package dev.mmalt

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class BotCardsUiTest {
    @get:Rule val compose = createComposeRule()
    private val channel = ChatChannel("room", ChannelKind.Public, "Updates", 10)
    private val directory = Directory(listOf(channel), "self", 1)

    private fun post(vararg cards: JSONObject, body: String = "") = JSONObject()
        .put("user_id", "integration").put("create_at", 123L).put("message", body)
        .put("props", JSONObject().put("attachments", JSONArray(cards.toList()))).toPost("notice", channel.id)

    @Test fun richCardLinksFollowTheirOwnDestinationAndBodyTapStillOpensThread() {
        val ref = "p".repeat(26)
        val title = "**[Review](https://example.org/ignored)** :rocket:"
        val body = "[Details]($SERVER/demo/pl/$ref)\n\n~updates\n\nNotes"
        readMarkdown(title)
        readMarkdown(body)
        val item = post(JSONObject().put("color", "warning").put("title", title)
            .put("title_link", "https://example.org/issue(1)").put("text", body)
            .put("author_name", "Publisher").put("author_link", "~news")
            .put("fallback", "Old summary"))
        val external = mutableListOf<String>()
        val internal = mutableListOf<ChatLink>()
        val browser = object : UriHandler {
            override fun openUri(uri: String) { external += uri }
        }
        var opens = 0
        compose.setContent {
            MaterialTheme(colorScheme = Night) {
                CompositionLocalProvider(LocalStrings provides UiStrings.English,
                    LocalUriHandler provides browser, LocalChatLink provides { internal += it }) {
                    Column(Modifier.safeDrawingPadding()) {
                        PostRowContent(item, "Publisher bot", "12:00", false, onThread = { opens++ })
                    }
                }
            }
        }
        compose.onNodeWithTag("bot-card-notice-0").assertIsDisplayed()
        compose.onNodeWithText("Old summary").assertDoesNotExist()
        compose.onNodeWithText("Attachment").assertDoesNotExist()
        for (label in listOf("Publisher", "Review 🚀", "Details", "~updates")) {
            compose.onNodeWithText(label).assertIsDisplayed().performTouchInput { click() }
        }
        compose.runOnIdle {
            assertEquals(0, opens)
            assertEquals(listOf("https://example.org/issue(1)"), external)
            assertEquals(listOf(ChatLink.Channel("news"), ChatLink.Post(ref), ChatLink.Channel("updates")), internal)
        }
        compose.onNodeWithText("Notes").performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, opens) }
    }

    @Test fun multipleCardsCoexistWithMessagePretextFieldsFooterAndFallback() {
        val item = post(
            JSONObject("""{
                "pretext":"Deployment finished", "title":"Status", "color":"#389F72",
                "fields":[{"title":"Region","value":"East","short":true},
                    {"title":"Jobs","value":42,"short":true}, {"title":"Report","value":"**Approved**"}],
                "footer":"Pipeline", "fallback":"Not visible"
            }"""),
            JSONObject().put("fallback", "Additional information"),
            body = "Result",
        )
        readMarkdown("**Approved**")
        compose.setContent {
            MaterialTheme(colorScheme = Day) {
                Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState())) {
                    PostRowContent(item, "Integration", "12:01", false)
                }
            }
        }
        for (label in listOf("Result", "Deployment finished", "Status", "Region", "East", "Jobs",
            "42", "Report", "Approved", "Pipeline", "Additional information")) {
            compose.onNodeWithText(label).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("Not visible").assertDoesNotExist()
    }

    @Test fun longCardExpandsDownInTimelineAndKeepsClippedContentUnread() {
        val lines = (1..18).joinToString("\n") { "Line $it" }
        readMarkdown(lines)
        val item = post(JSONObject().put("title", "Long alert").put("text", lines))
        val seen = mutableListOf<String>()
        val state = ChatState(selected = channel, directory = directory, timeline = Timeline(listOf(item), 123L))
        compose.setContent {
            MaterialTheme {
                ChatTimeline(state, {}, {}, {}, {}, {}, {}, null, { rows -> seen += rows.map { it.id } })
            }
        }
        val control = compose.onNodeWithTag("fold-notice").assertIsDisplayed()
        val title = compose.onNodeWithText("Long alert")
        val before = title.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        compose.mainClock.advanceTimeBy(350)
        compose.runOnIdle { assertTrue(seen.isEmpty()) }
        control.performClick()
        assertEquals(before, title.fetchSemanticsNode().boundsInRoot.top, 1f)
        compose.onNodeWithTag("timeline").performScrollToIndex(0)
        compose.waitUntil(5000) { "notice" in seen }
    }

    @Test fun deletedPostDoesNotHideNextAuthorAndGroupedShortLinksDoNotOpenThread() {
        val first = post(JSONObject().put("title", "New alert"))
        val removed = ChatPost("removed", channel.id, first.userId, "", 121L, deleted = true)
        val second = post(JSONObject().put("author_name", "A").put("author_link", "~alerts")
            .put("title", "B").put("title_link", "~tasks").put("text", "C")).copy(id = "short", createdAt = 124L)
        val page = Timeline(listOf(second, first, removed), 125L, names = mapOf(first.userId to "Alert robot"))
        val state = ChatState(selected = channel, directory = directory, timeline = page)
        val links = mutableListOf<ChatLink>()
        val threads = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalChatLink provides { links += it }) {
                    ChatTimeline(state, {}, {}, {}, { threads += it }, {}, {}, null, null)
                }
            }
        }
        compose.onNodeWithText("Alert robot").assertIsDisplayed()
        compose.onNodeWithTag("bot-card-notice-0").assertIsDisplayed()
        compose.onNodeWithTag("bot-card-short-0").assertIsDisplayed()
        for (label in listOf("A", "B", "C")) {
            compose.onNodeWithText(label).assertIsDisplayed().performTouchInput { click() }
        }
        compose.runOnIdle {
            assertEquals(listOf(ChatLink.Channel("alerts"), ChatLink.Channel("tasks")), links)
            assertEquals(listOf("short"), threads)
        }
    }

    @Test fun threadShowsCardsInRootAndReply() {
        val root = post(JSONObject().put("title", "Build started"))
        val reply = post(JSONObject().put("text", "Build complete")).copy(id = "answer", rootId = root.id, reply = true)
        val thread = ThreadState(true, channel.id, root.id, root, listOf(reply), fetchedAt = 123L)
        compose.setContent {
            MaterialTheme { ThreadScreen(thread, directory, {}, {}, { _, _ -> }, { _, _ -> }, {}) }
        }
        compose.onNodeWithText("Build started").assertIsDisplayed()
        compose.onNodeWithText("Build complete").assertIsDisplayed()
    }
}
