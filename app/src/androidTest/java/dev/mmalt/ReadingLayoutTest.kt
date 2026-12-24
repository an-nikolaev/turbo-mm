package dev.mmalt

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class ReadingLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun recentChatReturnsToVisiblePostThenForgetsHistory() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val history = RecentChats(scope, null, Dispatchers.IO)
        val links = PostLinkHistory()
        val channel = ChatChannel("c".repeat(26), ChannelKind.Public, "Project", 12)
        val directory = Directory(listOf(channel), "me", 1)
        val posts = List(150) { ChatPost(it.toString().padStart(26, 'p'), channel.id, "other", "Line $it", 5000L - it) }
        history.update(directory)
        var selected by mutableStateOf<ChatChannel?>(null)
        var newPosts by mutableStateOf(false)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalRecentChats provides history, LocalPostLinkHistory provides links) {
                    val page = if (newPosts) listOf(posts.first().copy(id = "n".repeat(26), text = "New")) + posts else posts
                    ChatScreen(ChatState(directory, selected, Timeline(page, 100)), onOpen = {
                        history.opened(it.id)
                        selected = it
                    }, onBack = {
                        history.rememberPlace(channel.id, checkNotNull(links.chat.capture(channel.id)))
                        selected = null
                    }, onRefresh = {}, onOlder = {}, onSignOut = {})
                }
            }
            compose.onNodeWithTag("channel-${channel.id}").performClick()
            compose.onNodeWithTag("timeline").performScrollToIndex(70)
            compose.onNodeWithTag("post-${posts[70].id}").assertIsDisplayed()
            compose.onNodeWithTag("chat-back").performClick()
            compose.runOnIdle {
                assertEquals(posts[70].id, history.anchor(channel.id)?.key)
                newPosts = true
            }
            fun recent() = compose.onNodeWithTag("recent-chats", useUnmergedTree = true).performClick()
            recent()
            compose.onNodeWithTag("recent-${channel.id}").performClick()
            compose.onNodeWithTag("post-${posts[70].id}").assertIsDisplayed()
            compose.runOnIdle { assertEquals(71, links.chat.list?.firstVisibleItemIndex) }
            compose.onNodeWithTag("chat-back").performClick()
            recent()
            repeat(2) { compose.onNodeWithTag("clear-recent").performClick() }
            compose.runOnIdle { assertTrue(history.visits.value.isEmpty()) }
        } finally { scope.cancel() }
    }

    @Test fun settingsPersistAndSwipeRequiresAHorizontalDrag() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "layout-${UUID.randomUUID()}"
        val storage = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val prefs = ThemePreferences(storage)
        var shown by mutableStateOf(true)
        var invoked = 0
        try {
            compose.setContent {
                CompositionLocalProvider(LocalThemePreferences provides prefs) {
                    MaterialTheme {
                        if (shown) SettingsPage({}) { shown = false }
                        else Box(Modifier.size(260.dp).testTag("drag").then(
                            messageSwipe("id", prefs.layout.swipe) { invoked++ }))
                    }
                }
            }
            assertEquals(MessageLayout(), prefs.layout)
            compose.onNodeWithTag("home-shortcuts").assertTextContains("Быстрый доступ")
                .assertTextContains("Разделы над избранным")
            compose.onNodeWithTag("chat-layout").performScrollTo().assertTextContains("Размер текста и интервалы").performClick()
            compose.onNodeWithTag("layout-swipe-1").assertDoesNotExist()
            compose.onNodeWithTag("layout-expand-first").assertDoesNotExist()
            for (option in listOf("size-3", "spacing-0")) {
                compose.onNodeWithTag("layout-$option").performScrollTo().performClick().assertIsSelected()
            }
            compose.onNodeWithTag("layout-close").performClick()
            compose.onNodeWithTag("chat-gestures").performScrollTo().assertTextContains("Жесты в чате").performClick()
            compose.onNodeWithTag("layout-size-3").assertDoesNotExist()
            compose.onNodeWithTag("layout-spacing-0").assertDoesNotExist()
            compose.onNodeWithTag("layout-swipe-1").performScrollTo().performClick().assertIsSelected()
            compose.onNodeWithTag("layout-close").performClick()
            compose.onNodeWithTag("settings-back").performClick()
            compose.runOnIdle {
                assertEquals(MessageLayout(130, MessageSpacing.Compact, RightSwipe.Quote), ThemePreferences(storage).layout)
            }
            val node = compose.onNodeWithTag("drag")
            node.performTouchInput { swipeUp() }
            node.performTouchInput { swipeLeft() }
            node.performTouchInput { swipe(center, center + Offset(20f, 0f)) }
            compose.runOnIdle { assertEquals(0, invoked) }
            node.performTouchInput { swipeRight() }
            compose.runOnIdle { assertEquals(1, invoked) }
        } finally { context.deleteSharedPreferences(name) }
    }

    @Test fun quoteSwipeCanBeCancelledAndHasAnAccessibleEquivalent() {
        var action by mutableStateOf(RightSwipe.Quote)
        var invoked = 0
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                Box(Modifier.size(240.dp).testTag("post").then(messageSwipe("id", action) { invoked++ }))
            }
        }
        val post = compose.onNodeWithTag("post")
        val quote = post.fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        assertEquals("Quote", quote.label)
        compose.runOnIdle {
            assertTrue(quote.action())
            assertEquals(1, invoked)
        }
        val delta = with(compose.density) { 80.dp.toPx() }
        post.performTouchInput {
            down(center)
            moveBy(Offset(delta, 0f))
            moveBy(Offset(0f, delta * 1.25f))
            up()
        }
        post.performTouchInput {
            down(center)
            moveBy(Offset(delta, 0f))
            moveBy(Offset(-delta, 0f))
            up()
        }
        compose.runOnIdle { assertEquals(1, invoked) }
        post.performTouchInput { swipeRight() }
        compose.runOnIdle {
            assertEquals(2, invoked)
            action = RightSwipe.Off
        }
        assertFalse(SemanticsActions.CustomActions in post.fetchSemanticsNode().config)
        post.performTouchInput { swipeRight() }
        compose.runOnIdle { assertEquals(2, invoked) }
    }

    @Test fun markdownPreviewLeavesSelectedDraftUntouched() {
        var text by mutableStateOf(TextFieldValue("пример", TextRange(0, 6)))
        compose.setContent { MaterialTheme { FormattingBar(text) { text = it } } }
        compose.onNodeWithTag("format-Bold").performClick()
        compose.onNodeWithTag("format-preview").performClick()
        compose.onNodeWithTag("draft-preview").assertIsDisplayed()
        compose.onNodeWithText("пример", useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle { assertEquals("**пример**", text.text) }
    }

    @Test fun togglingMidLineCodeRestoresExactDraft() {
        val source = TextFieldValue("xay", TextRange(1, 2))
        var text by mutableStateOf(source)
        compose.setContent { MaterialTheme { FormattingBar(text) { text = it } } }
        val block = compose.onNodeWithTag("format-Block")
        block.performScrollTo().performClick()
        compose.runOnIdle { assertNotEquals(source, text) }
        block.performClick()
        compose.runOnIdle { assertEquals(source, text) }
    }
}
