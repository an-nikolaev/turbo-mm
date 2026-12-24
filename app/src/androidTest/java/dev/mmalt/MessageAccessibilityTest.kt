package dev.mmalt

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MessageAccessibilityTest {
    @get:Rule val compose = createComposeRule()

    private fun textLayout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    @Test fun groupedTimeAndFollowingBadgeHaveRoomAtDoubleFontSize() {
        val ui = UiStrings.Russian
        var opened = 0
        val post = ChatPost("p", "c", "u", "Привет", 1, replyCount = 128, following = true,
            participantIds = listOf("a", "b", "c"), participantCount = 3)
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides ui,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Column(Modifier.width(260.dp)) {
                        PostRowContent(post, "Автор", "23:48", grouped = true, showStatus = false) { opened++ }
                    }
                }
            }
        }
        for (text in listOf("23:48", ui.replyCount(128), ui.following)) {
            val result = textLayout(text)
            // GetTextLayoutResult may report the full column as the paragraph width for
            // Text(String). Compare the rendered lines to the actual text node instead.
            if (text == "23:48") assertEquals(1, result.lineCount)
            assertFalse(text, result.didOverflowHeight)
            assertEquals(text, text.length, result.getLineEnd(result.lineCount - 1, visibleEnd = true))
            for (line in 0 until result.lineCount) {
                assertFalse(text, result.isLineEllipsized(line))
                assertTrue(text, result.getLineRight(line) - result.getLineLeft(line) <= result.size.width + 1f)
            }
        }
        val replies = compose.onNodeWithTag("replies-p")
        assertEquals(ui.openThread, replies.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        replies.performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test fun reactionActionsIdentifyAddRemoveAndParticipantsAtDoubleFontSize() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reactions = ReactionReader(scope, MattermostReactions("fake") { error("Unexpected request") }, {})
        val self = "a".repeat(26)
        val other = "b".repeat(26)
        val post = ChatPost("p", "c", other, "Hello", 1, reactions = listOf("heart:$self", "fire:$other"))
        val ui = UiStrings.English
        try {
            compose.setContent {
                CompositionLocalProvider(LocalStrings provides ui, LocalReactions provides reactions,
                    LocalReactionUser provides self, LocalReactorNames provides mapOf(other to "Alex"),
                    LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    MaterialTheme { Column(Modifier.width(260.dp)) { PostReactions(post) } }
                }
            }
            val heart = compose.onNodeWithTag("reaction-p-heart").fetchSemanticsNode().config
            assertEquals("Remove reaction", heart[SemanticsActions.OnClick].label)
            val fire = compose.onNodeWithTag("reaction-p-fire").fetchSemanticsNode().config
            assertEquals(ui.addReaction, fire[SemanticsActions.OnClick].label)
            val inspect = fire[SemanticsActions.OnLongClick]
            assertEquals("See who reacted", inspect.label)
            compose.runOnIdle { assertTrue(inspect.action?.invoke() == true) }
            compose.onNodeWithTag("reactor-$other").assertIsDisplayed()
            compose.onNodeWithTag("reactor-emoji-name").assertTextEquals(":fire:")
            compose.onNodeWithTag("reactor-close").assertIsDisplayed().performClick()
        } finally {
            scope.cancel()
        }
    }

    @Test fun nestedBotLinksCanBeInspectedOrFollowedWithoutOpeningTheThread() {
        val text = "[**First** link](https://one.example/a) [Second](https://two.example/b)\n\n" +
            "[**Only** link](https://one.example/c)"
        readMarkdown(text)
        val card = JSONObject().put("title", "Updates").put("title_link", "~updates").put("text", text)
        val post = JSONObject().put("user_id", "bot").put("create_at", 1).put("message", "")
            .put("props", JSONObject().put("attachments", JSONArray().put(card))).toPost("notice", "c")
        val channels = mutableListOf<ChatLink>()
        val browser = object : UriHandler {
            override fun openUri(uri: String) = error("Unconfirmed browser navigation")
        }
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalUriHandler provides browser,
                LocalChatLink provides { channels += it }) {
                MaterialTheme {
                    PostRowContent(post, "Bot", "10:00", false) { error("Thread opened instead of nested link") }
                }
            }
        }
        val title = compose.onNodeWithText("Updates")
        assertEquals("Open channel", title.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        title.performClick()
        val inspect = compose.onNodeWithText("First link Second", useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        assertEquals("Inspect link address", inspect.label)
        compose.runOnIdle { assertTrue(inspect.action()) }
        compose.onNodeWithText("2. two.example").performClick()
        compose.onNodeWithTag("link-address").assertTextEquals("https://two.example/b")
        compose.onNodeWithTag("link-cancel").performClick()
        val single = compose.onNodeWithText("Only link", useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnIdle { assertTrue(single.action()) }
        compose.onNodeWithTag("link-address").assertTextEquals("https://one.example/c")
        compose.onNodeWithTag("link-cancel").performClick()
        compose.runOnIdle { assertEquals(listOf(ChatLink.Channel("updates")), channels) }
    }
}
