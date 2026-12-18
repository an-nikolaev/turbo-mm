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
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
