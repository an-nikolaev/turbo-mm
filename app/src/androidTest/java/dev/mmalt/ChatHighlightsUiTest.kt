package dev.mmalt

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatHighlightsUiTest {
    @get:Rule val compose = createComposeRule()

    private val chat = ChatChannel("dm", ChannelKind.Direct, "Peer", 10)
    private val directory = Directory(listOf(chat), "me")
    private val message = ChatPost("m", chat.id, "peer", "Preview", 10)

    @Test fun previewDoesNotReadAndSwipesMatchButtons() {
        val actions = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                AppTheme {
                    CatchUpCard(UnreadChat(chat, ChatBadge(unread = 1)), directory,
                        ChatPreview(Timeline(listOf(message)), loading = false), emptySet(),
                        onSkip = { actions += "skip" }, onRead = { actions += "read" }, onOpen = { actions += "open" })
                }
            }
        }
        compose.onNodeWithText("Preview").assertIsDisplayed()
        compose.runOnIdle { assertTrue(actions.isEmpty()) }
        val card = compose.onNodeWithTag("catch-up-card")
        card.performTouchInput { swipeLeft() }
        card.performTouchInput { swipeRight() }
        compose.onNodeWithTag("catch-up-open").performClick()
        compose.onNodeWithTag("catch-up-skip").performClick()
        compose.onNodeWithTag("catch-up-read").performClick()
        compose.runOnIdle { assertEquals(listOf("skip", "read", "open", "skip", "read"), actions) }
    }

    @Test fun roomWindowsAreScopedToCurrentAccountAndSkipPrivateTombstones() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        try {
            val cache = RoomChatCache(db)
            val public = ChatChannel("room", ChannelKind.Public, "Room", 20)
            cache.replaceDirectory(directory.copy(channels = listOf(chat, public)))
            cache.saveNames(mapOf("peer" to "Name"))
            val page = listOf(message, message.copy(id = "own", createdAt = 9, userId = "me"),
                message.copy(id = "deleted", createdAt = 8), message.copy(id = "reply", createdAt = 7, rootId = "m", reply = true),
                message.copy(id = "disappearing", createdAt = 6, caption = PostCaption.Disappearing))
            cache.savePage(chat.id, PostPage(page, null), null, 15)
            cache.clearPost(chat.id, "deleted")
            cache.savePage(public.id, PostPage(listOf(message.copy(channelId = public.id)), null), null, 25)
            val direct = cache.highlights("me")
            assertEquals(listOf(message), direct.posts)
            assertEquals("Name", direct.names["peer"])
            assertTrue(cache.highlights("different").posts.isEmpty())
            assertTrue(cache.highlights("different", chat.id).posts.isEmpty())
            assertEquals(listOf("own", "m"),
                cache.highlights("me", chat.id).unreadPreview(chat.id, 0, false).posts.map { it.id })
            cache.clearPost(chat.id, "m")
            assertEquals(listOf("own"),
                cache.highlights("me", chat.id).unreadPreview(chat.id, 0, true).posts.map { it.id })
            val oldRoot = message.copy(id = "old", createdAt = 1)
            val reply = message.copy(id = "recent", createdAt = 100, reply = true, rootId = "old")
            val gap = List(34) { message.copy(id = "member$it", membership = true, system = true, createdAt = 99L - it) }
            cache.savePage(chat.id, PostPage(listOf(reply) + gap + oldRoot, null), null, 101)
            cache.clearPost(chat.id, oldRoot.id)
            assertTrue(cache.highlights("me", chat.id).unreadPreview(chat.id, 0, true).posts.isEmpty())
            cache.removeChannel(chat.id)
            assertTrue(cache.highlights("me").posts.isEmpty())
        } finally {
            db.close()
        }
    }
}
