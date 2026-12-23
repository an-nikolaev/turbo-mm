package dev.mmalt

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class LanguageTest {
    @get:Rule val compose = createComposeRule()
    private val read = ChatChannel("one", ChannelKind.Private, "Прочитанный", 2)
    private val unread = ChatChannel("two", ChannelKind.Private, "Непрочитанный", 1)
    private val state = ChatState(Directory(listOf(read, unread), "me", 1), directorySync = SyncState())
    private val sidebar = SidebarState(badges = mapOf("two" to ChatBadge(2)))

    @Test fun switchesWithoutLosingFilterAndPersistsIndependentlyOfTheme() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "language-${UUID.randomUUID()}"
        val storage = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val preferences = ThemePreferences(storage)
        preferences.chooseLanguage(AppLanguage.Russian)
        try {
            compose.setContent {
                AppLanguageProvider(preferences) {
                    ChatScreen(state, {}, {}, {}, {}, { error("Logout") }, sidebar = sidebar, onSearchMessages = {})
                }
            }
            val input = compose.onNodeWithTag("filter")
            input.performTextInput("прочитанный")
            compose.onNodeWithText("Чаты").assertIsDisplayed()
            compose.onNodeWithTag("menu").performClick()
            compose.onNodeWithTag("settings").performClick()
            compose.onNodeWithTag("language").assertTextContains("Язык").performClick()
            compose.onNodeWithTag("language-English").performClick().assertIsSelected()
            compose.onNodeWithText("Done").performClick()
            compose.onNodeWithTag("settings-back").performClick()
            compose.onNodeWithText("Chats").assertIsDisplayed()
            compose.onNodeWithText("Private channels").assertIsDisplayed()
            compose.onNodeWithText(unread.title).assertIsDisplayed()
            input.assertTextContains("прочитанный")
            compose.onNodeWithTag("menu").performClick()
            compose.onNodeWithTag("search-messages").assertTextContains("Search messages")
            compose.onNodeWithTag("settings").performClick()
            compose.onNodeWithTag("language").assertTextContains("Language").performClick()
            assertEquals(AppLanguage.English, ThemePreferences(storage).language)
            compose.onNodeWithTag("language-System").assertTextContains("System default").performClick()
            assertEquals(AppLanguage.System, ThemePreferences(storage).language)
            compose.onNodeWithTag("language-Russian").performClick()
            compose.onNodeWithText("Готово").performClick()
            compose.onNodeWithTag("settings-back").performClick()
            compose.onNodeWithText("Чаты").assertIsDisplayed()
            assertEquals(AppLanguage.Russian, ThemePreferences(storage).language)
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    @Test fun mutedChannelUsesTheSameGreyBeforeAndAfterReading() {
        val muted = SidebarState(badges = mapOf("one" to ChatBadge(muted = true), "two" to ChatBadge(2, muted = true)))
        val prefs = ThemePreferences().apply { setUnreadCounts(true) }
        compose.setContent {
            CompositionLocalProvider(LocalThemePreferences provides prefs) {
                ChatScreen(state, {}, {}, {}, {}, {}, sidebar = muted)
            }
        }
        for (id in listOf("one", "two")) {
            val node = compose.onNodeWithTag("channel-$id")
            node.assert(hasStateDescription(UiStrings.Russian.muted))
            val pixels = node.captureToImage().toPixelMap()
            val title = (pixels.width / 5 until pixels.width * 3 / 4)
            assertTrue(title.any { x -> (0 until pixels.height).any { y -> pixels[x, y].toArgb() == Color(0xff8f9cba).toArgb() } })
        }
        compose.onNodeWithTag("channel-two").assertTextContains("2")
        compose.runOnIdle { prefs.setUnreadCounts(false) }
        compose.onNodeWithTag("chat-counts", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("section-Private").assertTextContains("2")
        compose.onNodeWithTag("channel-two").assert(hasStateDescription("${UiStrings.Russian.muted}, ${UiStrings.Russian.newMessages}"))
    }

    @Test fun navyColorsMatchReferenceAndRefreshIsOneConnectedStroke() {
        compose.setContent { ChatScreen(state, {}, {}, {}, {}, {}, sidebar = sidebar) }
        fun colors(tag: String): Set<Int> {
            val map = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
            return buildSet {
                for (y in 0 until map.height) for (x in 0 until map.width) add(map[x, y].toArgb())
            }
        }
        val seen = colors("channel-one")
        assertTrue(Color(0xff1f325c).toArgb() in seen)
        assertTrue(Color(0xffadbcda).toArgb() in seen)
        assertTrue(Color(0xffa1b3d4).toArgb() in seen)
        assertTrue(Color.White.toArgb() in colors("channel-two"))
        val map = compose.onNodeWithTag("refresh").captureToImage().toPixelMap()
        val pixels = mutableSetOf<Int>()
        for (y in 0 until map.height) for (x in 0 until map.width) {
            if (map[x, y].red > .65f) pixels += y * map.width + x
        }
        assertTrue(pixels.size > 40)
        val todo = ArrayDeque<Int>()
        todo.add(pixels.first())
        while (todo.isNotEmpty()) {
            val point = todo.removeFirst()
            if (!pixels.remove(point)) continue
            for (dy in -1..1) for (dx in -1..1) todo.add(point + dy * map.width + dx)
        }
        assertTrue("Detached pixels in refresh arrow", pixels.isEmpty())
    }
}
