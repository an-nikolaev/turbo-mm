package dev.mmalt

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ChannelInfoUiTest {
    @get:Rule val compose = createComposeRule()
    private val links = mutableListOf<ChatLink>()
    private val external = mutableListOf<String>()
    private val browser = object : UriHandler {
        override fun openUri(uri: String) { external += uri }
    }

    @Test fun stripScrollsAndRoutesLinksByDestination() {
        val bookmarks = listOf(
            ChannelBookmark("doc", "Documentation", "https://example.org/start"),
            ChannelBookmark("help", "Support channel", "~help"),
            ChannelBookmark("more", "Another team", "$SERVER/team/channels/releases"),
        )
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides browser, LocalChatLink provides { links += it }) {
                Column(Modifier.width(208.dp)) { ChannelInfoBar(ChannelInfo("room", bookmarks)) }
            }
        }
        compose.onNodeWithTag("channel-banner").assertDoesNotExist()
        bookmarks.forEachIndexed { index, item ->
            compose.onNodeWithTag("channel-bookmarks").performScrollToIndex(index)
            compose.onNodeWithTag("channel-bookmark-${item.id}").assertIsDisplayed().performClick()
        }
        compose.runOnIdle {
            assertEquals(listOf(ChatLink.Channel("help"), ChatLink.Channel("releases", "team")), links)
            assertEquals(listOf("https://example.org/start"), external)
        }
    }

    @Test fun stripResolvesShortcodesAndKeepsUnicodeSequencesIntact() {
        val link = ChannelBookmark("link", "Security", "~help", emoji = ":ninja:")
        var item by mutableStateOf(link)
        compose.setContent { ChannelInfoBar(ChannelInfo("room", listOf(item))) }
        compose.waitUntil(5000) {
            compose.onAllNodesWithText("🥷", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        for ((code, glyph) in listOf("ninja" to "🥷", "+1" to "👍", "1️⃣" to "1️⃣", "👩🏽‍💻" to "👩🏽‍💻",
                ":missing_emote:" to "↗")) {
            compose.runOnIdle { item = link.copy(emoji = code) }
            compose.onNodeWithText(glyph, useUnmergedTree = true).assertIsDisplayed()
        }
        compose.runOnIdle {
            item = ChannelBookmark("file", "Guide", file = Attachment("f".repeat(26), "guide.pdf"),
                emoji = "missing_emote")
        }
        compose.onNodeWithText("↓", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun stripUsesLinkIconUntilTheCustomEmojiAppears() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val bytes = instrumentation.context.assets.open("preview.gif").use { it.readBytes() }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("Synthetic").body(bytes.toResponseBody()).build()
        }.build()
        val media = ChatMedia(context, client, "fake") {}
        val bookmarks = listOf(
            ChannelBookmark("one", "A", "~help", emoji = ":demo_icon:"),
            ChannelBookmark("two", "B", "~help", emoji = "demo_icon"),
        )
        var custom by mutableStateOf(CustomEmojiIndex.Empty)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalMedia provides media, LocalCustomEmoji provides custom, LocalAnimatedEmoji provides true) {
                    ChannelInfoBar(ChannelInfo("room", bookmarks))
                }
            }
            val fallback = compose.onAllNodesWithText("↗", useUnmergedTree = true)
            fallback.assertCountEquals(2)
            compose.runOnIdle { custom = CustomEmojiIndex(mapOf("demo_icon" to "b".repeat(26))) }
            val icons = compose.onAllNodesWithTag("custom-emoji-demo_icon", useUnmergedTree = true)
            compose.waitUntil(5000) { icons.fetchSemanticsNodes().size == 2 }
            fallback.assertCountEquals(0)
            compose.waitUntil(5000) {
                compose.onAllNodesWithTag("animated-emoji", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.runOnIdle { custom = CustomEmojiIndex.Empty }
            fallback.assertCountEquals(2)
            icons.assertCountEquals(0)
        } finally {
            media.close()
            ChatMedia.clear(context)
        }
    }

    @Test fun bannerLinksWorkBeforeAndAfterExpansionAndResetWhenChanged() {
        val text = "> - ~ops\n\n[Status](https://example.org/status)\n\n[Team]($SERVER/team/channels/help)"
        readMarkdown(text)
        var info by mutableStateOf(ChannelInfo("room", banner = ChannelBanner(text, "#ffffff")))
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides browser, LocalChatLink provides { links += it }) {
                MaterialTheme(colorScheme = Night) { Column { ChannelInfoBar(info) } }
            }
        }
        compose.onNodeWithTag("channel-banner-expanded", true).assertDoesNotExist()
        compose.onNodeWithText("~ops", useUnmergedTree = true).performTouchInput { click() }
        compose.onNodeWithTag("channel-banner-expanded", true).assertDoesNotExist()
        compose.onNodeWithTag("channel-banner-toggle").performTouchInput { click() }
        compose.onNodeWithTag("channel-banner-expanded", true).assertIsDisplayed()
        for (caption in listOf("Status", "Team")) {
            compose.onNodeWithText(caption, useUnmergedTree = true).performTouchInput { click() }
        }
        compose.runOnIdle {
            assertEquals(listOf(ChatLink.Channel("ops"), ChatLink.Channel("help", "team")), links)
            assertEquals(listOf("https://example.org/status"), external)
            info = info.copy(banner = ChannelBanner("Next", "#003333"))
        }
        compose.onNodeWithTag("channel-banner-expanded", true).assertDoesNotExist()
        compose.onNodeWithTag("channel-banner-toggle").performClick().performClick()
        compose.onNodeWithTag("channel-banner-expanded", true).assertDoesNotExist()
        compose.runOnIdle { info = ChannelInfo("room") }
        compose.onNodeWithTag("channel-banner").assertDoesNotExist()
    }

    @Test fun arrowOwnsItsWholeHitAreaEvenBesideAnEllipsizedChannelLink() {
        val text = "~" + "a".repeat(60)
        readMarkdown(text)
        compose.setContent {
            CompositionLocalProvider(LocalChatLink provides { links += it }, LocalUriHandler provides browser) {
                Column(Modifier.width(260.dp)) {
                    ChannelInfoBar(ChannelInfo("room", banner = ChannelBanner(text, "#004080")))
                }
            }
        }
        val arrow = compose.onNodeWithTag("channel-banner-toggle")
        arrow.performTouchInput { click(center.copy(x = 2f)) }
        compose.onNodeWithTag("channel-banner-expanded", true).assertIsDisplayed()
        arrow.performTouchInput { click() }
        compose.onNodeWithTag("channel-banner-expanded", true).assertDoesNotExist()
        compose.runOnIdle { assertTrue(links.isEmpty() && external.isEmpty()) }
        compose.onNodeWithText(text, useUnmergedTree = true).performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(ChatLink.Channel(text.drop(1))), links) }
    }

    @Test fun previousChannelInfoDoesNotFlashInNextRoom() {
        val row = ChatChannel("current", ChannelKind.Public, "Current", 1)
        val screen = ChatState(Directory(listOf(row), "me", 1), selected = row)
        var info by mutableStateOf(ChannelInfo("old", banner = ChannelBanner("Old banner", "#ff5500")))
        compose.setContent { ChatScreen(screen, {}, {}, {}, {}, {}, channelInfo = info) }
        compose.onNodeWithTag("channel-banner").assertDoesNotExist()
        compose.runOnIdle { info = info.copy(channelId = row.id) }
        compose.onNodeWithTag("channel-banner").assertIsDisplayed()
    }

    @Test fun feedbackDelegatesOnlyTheFormUrlAndDraftsHaveASeparateShortcut() {
        val row = ChatChannel("room", ChannelKind.Public, "Room", 1)
        var opened = false
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides browser, LocalStrings provides UiStrings.English) {
                ChatScreen(ChatState(Directory(listOf(row), "me", 1)), {}, {}, {}, {}, {},
                    onDrafts = { opened = true }, draftCount = 4)
            }
        }
        compose.onNodeWithTag("drafts").assertTextContains("4").performClick()
        compose.onNodeWithTag("menu").performClick()
        compose.onNodeWithTag("feedback").assertDoesNotExist()
        compose.onNodeWithTag("settings").performClick()
        compose.runOnIdle { assertTrue(external.isEmpty()) }
        compose.onNodeWithTag("github-issues").performScrollTo().assertTextContains("Report an issue on GitHub").performClick()
        compose.onNodeWithTag("feedback").performScrollTo().assertTextContains("Anonymous feedback").performClick()
        compose.onNodeWithTag("settings-back").performClick()
        compose.onNodeWithTag("feedback").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(opened)
            assertEquals(listOf("https://github.com/an-nikolaev/turbo-mm/issues", "https://forms.gle/663mZwb7DkEoHJBx7"), external)
        }
    }
}
