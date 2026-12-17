package dev.mmalt

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class MessageActionsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun longPressOpensFirstReplyAndManualUnreadSurvivesTheVisiblePost() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "message-actions-${UUID.randomUUID()}.db"
        val db = ChatDatabase.open(context, name)
        val cache = RoomChatCache(db)
        val parent = CoroutineScope(Dispatchers.Main.immediate)
        val team = "t".repeat(26)
        val me = "u".repeat(26)
        val peer = "p".repeat(26)
        val id = "c".repeat(26)
        val root = "r".repeat(26)
        val channel = ChatChannel(id, ChannelKind.Public, "Команда", 30, teamId = team, teamSlug = "example",
            totalCount = 1, totalRootCount = 1)
        val post = ChatPost(root, id, peer, "Первое сообщение", 30)
        val source = object : ChatSource {
            override suspend fun directory() = Directory(listOf(channel), me, 30)
            override suspend fun names(userIds: List<String>) = emptyMap<String, String>()
            override suspend fun posts(channelId: String, before: String?) = PostPage(listOf(post), null)
        }
        val writes = CopyOnWriteArrayList<String>()
        val views = CopyOnWriteArrayList<String>()
        val read = """{"channel_id":"$id","user_id":"$me","msg_count_root":1,"last_viewed_at":30}"""
        val unread = """{"channel_id":"$id","user_id":"$me","msg_count":0,"msg_count_root":0,
            "mention_count":1,"mention_count_root":1,"last_viewed_at":29}"""
        val http = ChatHttp { path, _ ->
            when {
                path.endsWith("/channels/categories") -> """{"categories":[]}"""
                path.endsWith("/channels/members") -> if (writes.isEmpty()) "[$read]" else "[$unread]"
                path.startsWith("/posts/$root/thread?") -> """{"order":["$root"],"posts":{
                    "$root":{"id":"$root","channel_id":"$id","user_id":"$peer","create_at":30,"message":"${post.text}"}}}"""
                else -> throw IOException("Offline")
            }
        }
        val receipts = object : ReadReceipts {
            override suspend fun channel(channelId: String): Long { views += channelId; return 30 }
            override suspend fun thread(teamId: String, rootId: String, through: Long) { views += rootId }
        }
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("No network") }.build()
        val reader = ChatController(parent, source, cache, {}, receipts = receipts, createFeatures = { scope ->
            ReaderFeatures(
                SidebarReader(scope, http, cache, {}), ThreadReader(scope, http, cache, {}, receipts = receipts),
                ChatMedia(context, client, "fake") {},
                unread = MattermostUnread("fake") { request ->
                    writes += "${request.method} ${request.url.encodedPath}"
                    unread
                },
            )
        })
        val features = reader.features!!
        fun openMenu() {
            compose.waitUntil(5000) {
                compose.onAllNodes(hasText(post.text), useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithText(post.text, useUnmergedTree = true).performTouchInput { longClick() }
            compose.onNodeWithTag("message-unread").assertIsDisplayed()
        }
        try {
            val preferences = ThemePreferences().apply { setUnreadCounts(true) }
            compose.setContent {
                CompositionLocalProvider(LocalThemePreferences provides preferences) {
                    ReaderScreen(reader, reader.state.collectAsState().value) {}
                }
            }
            compose.runOnIdle { reader.resume() }
            compose.waitUntil(5000) { features.sidebar.state.value.badges[id]?.lastViewedAt == 30L }
            compose.onNodeWithTag("channel-$id").performClick()
            openMenu()
            // Inspect copy actions without reading or mutating the device clipboard.
            compose.onNodeWithTag("message-copy").assertTextContains("Скопировать текст")
            compose.onNodeWithTag("message-link").assertTextContains("Скопировать ссылку")
            assertEquals("$SERVER/example/pl/$root", PostActions(reader).link(post))
            compose.onNodeWithTag("message-reply").assertTextContains("Ответить в треде").performClick()
            compose.waitUntil(5000) { features.threads.state.value.root?.id == root }
            assertTrue(features.threads.state.value.replies.isEmpty())
            compose.onNodeWithTag("thread-back").performClick()
            compose.waitUntil(5000) { !features.threads.state.value.visible }
            compose.runOnIdle { preferences.messages(MessageLayout(130, MessageSpacing.Compact, RightSwipe.Menu)) }
            compose.onNodeWithTag("message-body-$root").performTouchInput { swipeRight() }
            compose.onNodeWithTag("message-unread").assertIsDisplayed()
            compose.onNodeWithTag("message-unread").performClick()
            compose.waitUntil(5000) { features.sidebar.state.value.badges[id]?.mentions == 1L }
            compose.mainClock.advanceTimeBy(1000)
            compose.runOnIdle {
                assertEquals(listOf("POST /api/v4/users/me/posts/$root/set_unread"), writes.toList())
                assertTrue(views.isEmpty())
                assertTrue(reader.state.value.pendingReads.isEmpty())
                assertTrue(reader.state.value.positions.isEmpty())
                assertEquals(ChatBadge(1, 1, 29), features.sidebar.state.value.badges[id])
            }
            if (reader.state.value.selected != null) compose.onNodeWithTag("chat-back").performClick()
            compose.onNodeWithTag("channel-$id").assertTextContains("1").assertTextContains("@1")
        } finally {
            withContext(Dispatchers.Main.immediate) { reader.stop() }
            parent.cancel()
            db.close()
            context.deleteDatabase(name)
        }
    }
}
