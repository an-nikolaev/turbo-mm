package dev.mmalt

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class MarkdownUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun plainLookingEmoticonsReachTheChatParser() {
        compose.setContent { MarkdownMessage("Hello ;) ;-) X-D") }
        compose.waitUntil(5000) { compose.onAllNodes(hasText("Hello 😉 😉 😝")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun clicksDispatchChatTargetsInternallyAndKeepExternalUriHandling() {
        val id = "p".repeat(26)
        val message = "~my-channel\n\n[Сообщение]($SERVER/alpha/pl/$id)\n\n[Документ](https://example.org/page)"
        readMarkdown(message)
        val opened = mutableListOf<ChatLink>()
        val external = mutableListOf<String>()
        val browser = object : UriHandler {
            override fun openUri(uri: String) { external += uri }
        }
        compose.setContent {
            CompositionLocalProvider(LocalChatLink provides { opened += it }, LocalUriHandler provides browser) {
                MaterialTheme { Column(Modifier.padding(40.dp)) { MarkdownMessage(message) } }
            }
        }
        for (label in listOf("~my-channel", "Сообщение", "Документ")) {
            compose.onNodeWithText(label).performTouchInput { click() }
        }
        compose.runOnIdle {
            assertEquals(listOf(ChatLink.Channel("my-channel"), ChatLink.Post(id)), opened)
            assertEquals(listOf("https://example.org/page"), external)
        }
    }

    @Test fun maskedHostNeedsConfirmationAndCancellationDoesNotNavigate() {
        val message = "[sso.**example**](https://other.example/login)"
        readMarkdown(message)
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        }
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                MaterialTheme { Column(Modifier.padding(40.dp)) { MarkdownMessage(message) } }
            }
        }
        val label = compose.onNodeWithText("sso.example")
        label.performTouchInput { click() }
        compose.onNodeWithTag("link-host").assertTextEquals("other.example")
        compose.onNodeWithTag("link-address").assertTextEquals("https://other.example/login")
        compose.onNodeWithTag("link-cancel").performClick()
        label.performTouchInput { click() }
        compose.runOnIdle { assertTrue(opened.isEmpty()) }
        compose.onNodeWithTag("link-open").performClick()
        compose.runOnIdle { assertEquals(listOf("https://other.example/login"), opened) }
    }

    @Test fun unavailableBrowserAndDevicePolicyAreHandled() {
        val message = "[Read](https://example.org)"
        readMarkdown(message)
        var attempts = 0
        val browser = object : UriHandler {
            override fun openUri(uri: String) {
                if (++attempts == 1) throw IllegalArgumentException("No handler")
                throw SecurityException("Blocked")
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides browser) {
                MaterialTheme { Column(Modifier.padding(40.dp)) { MarkdownMessage(message) } }
            }
        }
        repeat(2) { compose.onNodeWithText("Read").performTouchInput { click() } }
        compose.runOnIdle { assertEquals(2, attempts) }
    }

    @Test fun mentionsDoNotOverrideBroadcastsLinksOrLiteralText() {
        val message = "@here @ALL @Channel @Me @alex.s. a@example.org `@code` [@label](https://example.org)"
        val body = readMarkdown(message).blocks.single() as MarkdownBlock.Body
        val text = annotatedMarkdown(body.spans, Color.Blue, Color.LightGray, "me", onMention = {})
        val links = text.getLinkAnnotations(0, text.length)
        assertEquals(listOf("@Me", "@alex.s", "@label"), links.map { text.text.substring(it.start, it.end) })
        assertTrue(links.last().item is LinkAnnotation.Url)
    }

    @Test fun mentionTapInPostAndReplyOpensTheProfileInsteadOfTheThread() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val self = "s".repeat(26)
        val alex = "a".repeat(26)
        val directory = Directory(selfId = self)
        val profile = """{"id":"$alex","username":"alex.s","first_name":"Alex"}"""
        val paths = mutableListOf<String>()
        val api = AccountApi("test") { request ->
            val path = request.url.encodedPath.removePrefix("/api/v4")
            paths += path
            when (path) {
                "/users/username/alex.s" -> if (paths.count { it == path } == 1) throw ChatHttpException(404) else profile
                "/users/status/ids" -> """[{"user_id":"$alex","status":"online"}]"""
                "/users/$alex/status" -> """{"user_id":"$alex","status":"online"}"""
                else -> error("Unexpected test request $path")
            }
        }
        val people = PeopleReader(scope, api, TypingSender(), {}, Dispatchers.Main.immediate)
        val post = ChatPost("p".repeat(26), "c".repeat(26), self, "**@Alex.S**", 100)
        val reply = post.copy(id = "r".repeat(26), rootId = post.id, reply = true, text = "@ALEX.S")
        readMarkdown(post.text)
        readMarkdown(reply.text)
        var threadOpens = 0
        try {
            compose.setContent {
                CompositionLocalProvider(LocalPeople provides people, LocalStrings provides UiStrings.English) {
                    PeopleHost(directory, null) { error("Unexpected conversation") }
                    MaterialTheme {
                        Column(Modifier.padding(40.dp)) {
                            PostRowContent(post, "Author", "10:00", grouped = true, showStatus = false,
                                onThread = { threadOpens++ })
                            PostRowContent(reply, "Author", "10:01", grouped = true, showStatus = false)
                        }
                    }
                }
            }
            compose.runOnIdle { assertTrue(paths.none { it.startsWith("/users/username/") }) }
            compose.onNodeWithText("@Alex.S").performTouchInput { click() }
            compose.onNodeWithText("Profile unavailable").assertIsDisplayed()
            compose.onNodeWithTag("start-conversation").assertDoesNotExist()
            compose.onNodeWithText(UiStrings.English.retry).performClick()
            compose.onNodeWithText("Alex").assertIsDisplayed()
            compose.runOnIdle { assertFalse("/users/$alex" in paths) }
            compose.onNodeWithText(UiStrings.English.close).performClick()
            compose.onNodeWithText("@ALEX.S").performTouchInput { click() }
            compose.onNodeWithText("Alex").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(0, threadOpens)
                assertEquals(3, paths.count { it == "/users/username/alex.s" })
                assertFalse("/users/$alex" in paths)
            }
        } finally { scope.cancel() }
    }

    @Test fun rendersCachedStylesEmojiCodeAndTableInNightTheme() {
        val message = "# Заголовок\n\n> **Важно** :rocket:\n\n```kt\nprintln(1)\n```\n\n| A | B |\n|---|---|\n|a|b|"
        compose.setContent {
            MaterialTheme(colorScheme = Night) {
                Column { MarkdownMessage(message, edited = true) }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Важно 🚀")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Заголовок").assertIsDisplayed()
        compose.onNodeWithTag("markdown-quote").assertIsDisplayed()
        compose.onNodeWithTag("markdown-code").assertIsDisplayed()
        compose.onNodeWithText("println(1)").assertIsDisplayed()
        compose.onNodeWithTag("markdown-table").assertIsDisplayed()
        compose.onNodeWithText("изменено").assertIsDisplayed()
    }

    @Test fun highlightsOwnUsernameAndSupportsLinksInsideStyledText() {
        val message = "**[документ](https://example.org)** @Me @other"
        val body = readMarkdown(message).blocks.single() as MarkdownBlock.Body
        val text = annotatedMarkdown(body.spans, Color.Blue, Color.LightGray, "me")
        val own = text.spanStyles.single { text.text.substring(it.start, it.end) == "@Me" }
        val other = text.spanStyles.single { text.text.substring(it.start, it.end) == "@other" }
        assertEquals(FontWeight.Bold, own.item.fontWeight)
        assertNotEquals(Color.Unspecified, own.item.background)
        assertEquals(Color.Unspecified, other.item.background)
        assertEquals(1, text.getLinkAnnotations(0, text.length).size)
        compose.setContent {
            CompositionLocalProvider(LocalUsername provides "me") {
                MaterialTheme(colorScheme = Day) { MarkdownMessage(message) }
            }
        }
        compose.onNodeWithText("документ @Me @other").assertIsDisplayed()
    }
}
