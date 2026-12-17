package dev.mmalt

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

class HomeNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun shortcutsMoreAndBackRestoreReaderDestinationsOffline() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val cache = RoomChatCache(db)
        val parent = CoroutineScope(Dispatchers.Main.immediate)
        val self = "s".repeat(26)
        val peer = "u".repeat(26)
        val room = ChatChannel("c".repeat(26), ChannelKind.Public, "Project", 42,
            teamId = "t".repeat(26), slug = "project", totalRootCount = 1)
        val direct = ChatChannel("d".repeat(26), ChannelKind.Direct, "Peer", 27, peerId = peer)
        val directory = Directory(listOf(room, direct), self, 1, mapOf(peer to "Peer"), "sam")
        val unread = ChatPost("p".repeat(26), room.id, peer, "Project update", 42)
        val message = ChatPost("m".repeat(26), direct.id, peer, "Direct update", 27)
        val reply = message.copy(id = "r".repeat(26), text = "Response", createdAt = 29,
            reply = true, rootId = message.id)
        val posts = listOf(unread, message)
        val source = object : ChatSource {
            override suspend fun directory() = directory
            override suspend fun names(userIds: List<String>) = directory.names
            override suspend fun posts(channelId: String, before: String?) =
                PostPage(posts.filter { it.channelId == channelId }, null)
            override suspend fun post(id: String) = if (id == reply.id) reply else posts.single { it.id == id }
        }
        val http = ChatHttp { path, _ ->
            when {
                path.endsWith("/channels/categories") -> """{"categories":[]}"""
                path.endsWith("/channels/members") ->
                    """[{"channel_id":"${room.id}","msg_count_root":0,"last_viewed_at":12}]"""
                else -> throw IOException("Offline")
            }
        }
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("Offline") }.build()
        val api = AccountApi("fake") { """{"id":"$self","username":"sam"}""" }
        val search = MattermostSearch("fake") { """{"order":[],"posts":{}}""" }
        val task = Todo(message.id, direct.id, message.createdAt, "Read again")
        val followUp = Todo(reply.id, direct.id, reply.createdAt, "Reply later")
        val prefs = ThemePreferences().apply {
            setHomeShortcuts(listOf(HomeShortcut.CatchUp, HomeShortcut.Threads, HomeShortcut.Todos))
        }
        val reader = ChatController(parent, source, cache, {}, createFeatures = { scope ->
            ReaderFeatures(SidebarReader(scope, http, cache, {}), ThreadReader(scope, http, cache, {}),
                ChatMedia(context, client, "fake") {},
                search = MessageSearch(scope, search, {}),
                bookmarks = BookmarkReader(scope, MattermostBookmarks("fake") { "[]" }, {}),
                mentions = MentionsReader(scope, api, {}, search),
                openTodos = { TodoController(listOf(task, followUp), { _, _ -> true }, { false }) })
        })
        fun back() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        fun shown(tag: String): SemanticsNodeInteraction {
            compose.waitUntil(5000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            return compose.onNodeWithTag(tag).assertIsDisplayed()
        }
        try {
            cache.replaceDirectory(directory)
            posts.forEach { cache.savePage(it.channelId, PostPage(listOf(it), null), null, 50) }
            compose.setContent {
                CompositionLocalProvider(LocalThemePreferences provides prefs, LocalStrings provides UiStrings.English) {
                    ReaderScreen(reader, reader.state.collectAsState().value) {}
                }
            }
            compose.runOnIdle { reader.resume() }
            compose.waitUntil(5000) { reader.features!!.sidebar.state.value.badges[room.id]?.unread == 1L }
            shown("tab-chats").assertIsSelected()
            shown("todos")
            val tops = listOf("catch-up", "threads", "todos", "home-more").map {
                shown(it).fetchSemanticsNode().boundsInRoot.top
            }
            assertTrue(tops.zipWithNext().all { (a, b) -> a < b })
            compose.onNodeWithTag("activity").assertDoesNotExist()

            shown("home-more").performClick()
            shown("activity").performClick()
            compose.onNodeWithTag("tab-chats").assertDoesNotExist()
            shown("activity-filter-Direct").performClick()
            shown("activity-message:${message.id}").performClick()
            shown("post-${message.id}")
            back()
            shown("activity-filter-Direct").assertIsSelected()
            back()
            shown("tab-chats").assertIsSelected()
            compose.onNodeWithTag("activity").assertDoesNotExist()

            shown("catch-up").performClick()
            shown("catch-up-skip").performClick()
            shown("catch-up-revisit").performClick()
            shown("catch-up-open").performClick()
            shown("post-${unread.id}")
            back()
            shown("catch-up-back").performClick()
            shown("tab-chats").assertIsSelected()

            shown("todos").performClick()
            shown("todo-source-${message.id}").performClick()
            shown("post-${message.id}")
            shown("chat-back").performClick()
            shown("tab-chats").assertIsSelected()

            // A reply opened from a task has no preceding Threads list on the back stack.
            shown("todos").performClick()
            shown("todo-source-${reply.id}").performClick()
            shown("thread-back")
            compose.runOnIdle { assertTrue(reader.features!!.threads.state.value.focusReply == reply.id) }
            back()
            shown("tab-chats").assertIsSelected()

            // Interrupt each transition before it finishes. Only the current screen may handle Back.
            val channel = shown("channel-${room.id}")
            val chatBack = compose.onNodeWithTag("chat-back")
            val threadBack = compose.onNodeWithTag("thread-back")
            compose.mainClock.autoAdvance = false
            try {
                channel.performClick()
                compose.mainClock.advanceTimeBy(32)
                compose.waitUntil(5000) { reader.state.value.displayed.posts.any { it.id == unread.id } }
                compose.mainClock.advanceTimeBy(48)
                channel.assertDoesNotExist()
                chatBack.assertExists()
                compose.onNodeWithTag("message-body-${unread.id}")
                    .performSemanticsAction(SemanticsActions.OnClick) { click -> assertTrue(click()) }
                compose.mainClock.advanceTimeBy(48)
                threadBack.assertExists()
                chatBack.assertDoesNotExist()
                back()
                compose.mainClock.advanceTimeBy(48)
                threadBack.assertDoesNotExist()
                chatBack.assertExists()
                back()
                compose.mainClock.advanceTimeBy(48)
                chatBack.assertDoesNotExist()
                channel.assertExists()
            } finally {
                compose.mainClock.autoAdvance = true
            }
            channel.assertIsDisplayed()
            shown("tab-chats").assertIsSelected()
        } finally {
            withContext(Dispatchers.Main.immediate) { reader.stop() }
            parent.cancel()
            db.close()
        }
    }
}
