package dev.mmalt

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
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

class ChatNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun backRestoresScrolledChatAndThreadAfterFollowingPostAndReplyLinks() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "post-links-${UUID.randomUUID()}.db"
        val db = ChatDatabase.open(context, name)
        val cache = RoomChatCache(db)
        val parent = CoroutineScope(Dispatchers.Main.immediate)
        val me = "m".repeat(26)
        val channel = ChatChannel("a".repeat(26), ChannelKind.Private, "Source", 50)
        val other = channel.copy(id = "b".repeat(26), title = "Target")
        val directory = Directory(listOf(channel, other), me, 1)
        val target = ChatPost("t".repeat(26), other.id, me, "Destination root", 42)
        val rootLink = "[Open post]($SERVER/team/pl/${target.id})"
        val reply = ChatPost("y".repeat(26), other.id, me, "[Nested post]($SERVER/team/pl/${target.id})",
            43, reply = true, rootId = target.id)
        val replyLink = "[Open reply]($SERVER/team/pl/${reply.id})"
        val posts = List(48) {
            ChatPost(it.toString().padStart(26, 'p'), channel.id, me, if (it == 22) rootLink else "Post $it", 100L - it)
        }
        val root = posts[20]
        val replies = List(42) {
            val body = when (it) {
                20 -> rootLink
                21 -> replyLink
                else -> "Reply $it"
            }
            ChatPost(it.toString().padStart(26, 'r'), channel.id, me, body, 200L + it, reply = true, rootId = root.id)
        }
        val source = object : ChatSource {
            override suspend fun directory() = directory
            override suspend fun names(userIds: List<String>) = emptyMap<String, String>()
            override suspend fun posts(channelId: String, before: String?) = PostPage(posts, null)
            override suspend fun post(id: String) = if (id == reply.id) reply else target
        }
        val http = ChatHttp { _, _ -> throw IOException("Offline") }
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("No network") }.build()
        val reader = ChatController(parent, source, cache, {}, createFeatures = { scope ->
            ReaderFeatures(SidebarReader(scope, http, cache, {}), ThreadReader(scope, http, cache, {}),
                ChatMedia(context, client, "fake") {})
        })
        val threads = reader.features!!.threads
        fun systemBack() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        fun clickLink(label: String) {
            compose.waitUntil(5000) { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(label).assertIsDisplayed().performTouchInput { click() }
        }
        fun clickPreview(id: String) {
            val tag = "post-preview-$id"
            compose.waitUntil(5000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(tag).assertIsDisplayed().performClick()
        }
        fun chatTop() = compose.onNodeWithTag("post-${root.id}").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        fun threadTop(): Float {
            compose.waitUntil(5000) { threads.state.value.replies.size == replies.size }
            return compose.onNodeWithText("Reply 19").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        }
        try {
            compose.setContent { ReaderScreen(reader, reader.state.collectAsState().value) {} }
            compose.runOnIdle { reader.resume() }
            compose.waitUntil(5000) { reader.state.value.directory.selfId == me }
            cache.write("thread:${channel.id}:${root.id}",
                ThreadPage((listOf(root) + replies.asReversed()).map { ThreadEntry(it) }, fetchedAt = 500).serialize())
            compose.runOnIdle { reader.open(channel) }
            compose.waitUntil(5000) { reader.state.value.displayed.posts.size == posts.size }
            compose.onNodeWithTag("timeline").performScrollToIndex(20)
            val chatY = chatTop()
            clickPreview(target.id)
            compose.waitUntil(5000) { reader.state.value.focusPost == target.id }
            compose.onNodeWithTag("post-${target.id}").assertIsDisplayed()
            systemBack()
            assertEquals(chatY, chatTop(), 1f)

            compose.runOnIdle { threads.open(channel.id, root.id) }
            compose.waitUntil(5000) { threads.state.value.replies.size == replies.size }
            compose.onNodeWithTag("thread-detail").performScrollToIndex(21)
            val threadY = threadTop()
            clickLink("Open post")
            compose.waitUntil(5000) { reader.state.value.focusPost == target.id }
            compose.onNodeWithTag("chat-back").performClick()
            assertEquals(threadY, threadTop(), 1f)
            clickPreview(reply.id)
            compose.waitUntil(5000) { threads.state.value.focusReply == reply.id }
            compose.onNodeWithTag("focused-reply").assertIsDisplayed()
            // Only the linked reply is known. A nested link must restore it even if
            // the full destination thread has never made it into Room.
            clickPreview(target.id)
            compose.waitUntil(5000) { reader.state.value.focusPost == target.id }
            compose.onNodeWithTag("chat-back").performClick()
            compose.onNodeWithTag("focused-reply").assertIsDisplayed()
            systemBack()
            assertEquals(threadY, threadTop(), 1f)
            compose.onNodeWithTag("thread-back").performClick()
            assertEquals(chatY, chatTop(), 1f)
        } finally {
            withContext(Dispatchers.Main.immediate) { reader.stop() }
            parent.cancel()
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun channelAndPostLinksStayInReaderAndOnlyTheViewedChannelIsAcknowledged() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "links-${UUID.randomUUID()}.db"
        val db = ChatDatabase.open(context, name)
        val cache = RoomChatCache(db)
        val parent = CoroutineScope(Dispatchers.Main.immediate)
        val team = "t".repeat(26)
        val a = "a".repeat(26)
        val b = "b".repeat(26)
        val root = "r".repeat(26)
        val reply = "s".repeat(26)
        val first = ChatChannel(a, ChannelKind.Public, "Первый", 30, teamId = team, slug = "first", totalRootCount = 1)
        val other = first.copy(id = b, title = "Другой", slug = "other")
        val directory = Directory(listOf(first, other), "me", 10)
        val initial = ChatPost("first", a, "me", "~other", 10)
        val link = ChatPost("link", b, "me", "[Читать пост]($SERVER/alpha/pl/$root)", 20)
        val target = ChatPost(root, a, "me", "[Читать ответ]($SERVER/alpha/pl/$reply)", 30)
        val source = object : ChatSource {
            override suspend fun directory() = directory
            override suspend fun names(userIds: List<String>) = emptyMap<String, String>()
            override suspend fun posts(channelId: String, before: String?) =
                PostPage(listOf(if (channelId == a) initial else link), null)
            override suspend fun post(id: String) = when (id) {
                root -> target
                reply -> ChatPost(reply, a, "me", "Ответ по ссылке", 40, reply = true, rootId = root)
                else -> error("Unexpected request")
            }
        }
        val http = ChatHttp { path, _ ->
            when {
                path.endsWith("/channels/categories") -> """{"categories":[]}"""
                path.endsWith("/channels/members") -> """[{"channel_id":"$b","msg_count_root":0,"last_viewed_at":12}]"""
                path.startsWith("/posts/$root/thread?") -> """{"order":["$reply","$root"],"posts":{
                    "$root":{"id":"$root","channel_id":"$a","user_id":"me","create_at":30,"message":"Начало"},
                    "$reply":{"id":"$reply","channel_id":"$a","user_id":"me","root_id":"$root","create_at":40,"message":"Ответ по ссылке"}}}"""
                else -> throw IOException("Offline")
            }
        }
        val views = CopyOnWriteArrayList<String>()
        val receipts = object : ReadReceipts {
            override suspend fun channel(channelId: String): Long { views += channelId; return 20 }
            override suspend fun thread(teamId: String, rootId: String, through: Long) { views += rootId }
        }
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("No network") }.build()
        val reader = ChatController(parent, source, cache, {}, receipts = receipts, createFeatures = { scope ->
            ReaderFeatures(SidebarReader(scope, http, cache, {}), ThreadReader(scope, http, cache, {}, receipts = receipts),
                ChatMedia(context, client, "fake") {})
        })
        val external = mutableListOf<String>()
        val browser = object : UriHandler { override fun openUri(uri: String) { external += uri } }
        fun clickText(text: String) {
            compose.waitUntil(5000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(text).performTouchInput { click() }
        }
        try {
            compose.setContent {
                CompositionLocalProvider(LocalUriHandler provides browser) {
                    ReaderScreen(reader, reader.state.collectAsState().value) {}
                }
            }
            compose.runOnIdle { reader.resume() }
            compose.waitUntil(5000) { reader.features!!.sidebar.state.value.badges[b]?.unread == 1L }
            compose.onNodeWithTag("channel-$a").performClick()
            clickText("~other")
            compose.waitUntil(5000) { reader.state.value.selected?.id == b && !reader.state.value.timelineSync.refreshing }
            compose.mainClock.advanceTimeBy(800)
            val sidebar = reader.features!!.sidebar
            compose.waitUntil(5000) { views.size == 1 && sidebar.state.value.badges[b]?.unread == 0L }
            // The synthetic membership endpoint still reports unread, as if the same post
            // had just been marked unread on another device while this chat remained open.
            compose.runOnIdle { sidebar.refresh(directory, includeFolders = false) }
            compose.waitUntil(5000) { sidebar.state.value.badges[b]?.unread == 1L }
            compose.mainClock.advanceTimeBy(800)
            compose.runOnIdle {
                assertEquals(listOf(b), views.toList())
                reader.read(b, link.id, manualEnd = true)
            }
            compose.waitUntil(5000) { views.size == 2 && sidebar.state.value.badges[b]?.unread == 0L }
            clickText("Читать пост")
            compose.waitUntil(5000) { reader.state.value.focusPost == root }
            compose.onNodeWithTag("post-$root").assertIsDisplayed()
            clickText("Читать ответ")
            compose.waitUntil(5000) { reader.features!!.threads.state.value.replies.size == 1 }
            compose.onNodeWithTag("focused-reply").assertIsDisplayed()
            compose.onNodeWithText("Ответ по ссылке").assertIsDisplayed()
            compose.mainClock.advanceTimeBy(800)
            assertTrue(external.isEmpty())
            assertEquals(listOf(b, b), views.toList())
            compose.onNodeWithTag("thread-back").performClick()
            compose.onNodeWithTag("post-$root").assertIsDisplayed()
            compose.onNodeWithTag("chat-back").performClick()
            compose.onNodeWithTag("post-${link.id}").assertIsDisplayed()
        } finally {
            withContext(Dispatchers.Main.immediate) { reader.stop() }
            parent.cancel()
            db.close()
            context.deleteDatabase(name)
        }
    }
}
