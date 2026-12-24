package dev.mmalt

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ReadSyncTest {
    @get:Rule val compose = createComposeRule()

    @Test fun livePostRefreshesOnlyItsChannelAndRefusedMembershipForcesAFullRead() = activityRefresh(false)

    @Test fun sentBurstSharesASingleTargetedReadEvenWithoutASocketEcho() = activityRefresh(true)

    private fun activityRefresh(own: Boolean) = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "live-sync-${UUID.randomUUID()}.db"
        val db = ChatDatabase.open(context, name)
        val cache = RoomChatCache(db)
        val parent = CoroutineScope(Dispatchers.Main.immediate)
        val team = "t".repeat(26)
        val me = "u".repeat(26)
        val id = "c".repeat(26)
        val second = "b".repeat(26)
        val channel = ChatChannel(id, ChannelKind.Public, "Test", 30, teamId = team, totalCount = 10, totalRootCount = 10)
        val other = channel.copy(id = second, updatedAt = 35)
        val removed = AtomicBoolean()
        val calls = CopyOnWriteArrayList<String>()
        val source = object : ChatSource {
            override suspend fun directory(): Directory {
                calls += "directory"
                return Directory(if (removed.get()) listOf(other) else listOf(other, channel), me, 40)
            }
            override suspend fun names(userIds: List<String>) = emptyMap<String, String>()
            override suspend fun posts(channelId: String, before: String?): PostPage = error("Unexpected chat open")
        }
        val events = MutableSharedFlow<LiveEvent>()
        val http = ChatHttp { path, _ ->
            calls += path
            when (path) {
                "/users/me/teams/$team/channels/categories" -> """{"categories":[]}"""
                "/users/me/teams/$team/channels/members" ->
                    """[{"channel_id":"$second","msg_count_root":8,"mention_count_root":1,"last_viewed_at":10}]"""
                "/channels/$id" -> """{"id":"$id","team_id":"$team","last_post_at":50,
                    "total_msg_count":11,"total_msg_count_root":11}"""
                "/channels/$id/members/$me" -> if (removed.get()) throw ChatHttpException(403) else
                    """{"channel_id":"$id","user_id":"$me","msg_count_root":10,"mention_count_root":1,
                        "msg_count":10,"mention_count":1,"last_viewed_at":30,"notify_props":{}}"""
                else -> error("Unexpected request")
            }
        }
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("No network") }.build()
        val posted = CopyOnWriteArrayList<String>()
        val sender = MessageSender { _, _, pending ->
            posted += pending
            pending.padEnd(26, 'p')
        }
        val reader = ChatController(parent, source, cache, {}, events = events, createFeatures = { scope ->
            ReaderFeatures(SidebarReader(scope, http, cache, {}), ThreadReader(scope, http, cache, {}),
                ChatMedia(context, client, "fake") {}, composer = MessageComposer(scope, cache, sender, {}))
        })
        val sidebar = reader.features!!.sidebar
        try {
            compose.runOnIdle { reader.resume() }
            compose.waitUntil(5000) {
                sidebar.state.value.badges[second]?.unread == 2L && calls.any { it.endsWith("/channels/categories") }
            }
            compose.runOnIdle { reader.pause(); reader.resume() }
            events.emit(LiveEvent.Ready)
            compose.waitUntil(5000) {
                calls.count { it.endsWith("/channels/members") } == 2 && calls.count { it.endsWith("/channels/categories") } == 2
            }
            calls.clear()
            if (own) {
                val box = checkNotNull(reader.features.composer?.outbox)
                withContext(Dispatchers.Main.immediate) {
                    repeat(3) {
                        box.enqueue(Outgoing("post$it", MessageTarget(id), "hello", emptyList(), it.toLong()))
                    }
                }
                compose.waitUntil(5000) { posted.size == 3 && box.items.value.isEmpty() }
                assertEquals(listOf("post0", "post1", "post2"), posted.toList())
            } else repeat(3) { events.emit(LiveEvent.Change(id, posts = true, threads = true)) }
            compose.waitUntil(7000) { sidebar.state.value.badges[id]?.unread == 1L }
            assertEquals(listOf("/channels/$id", "/channels/$id/members/$me"), calls.toList())
            assertEquals(1L, sidebar.state.value.badges[id]?.mentions)
            assertEquals(2L, sidebar.state.value.badges[second]?.unread)
            assertEquals(id, cache.directory().channels.first().id)
            assertEquals(40L, cache.directory().fetchedAt)
            removed.set(true)
            events.emit(LiveEvent.Change(id, unread = UnreadEvent(me, 20, msgCountRoot = 8, mentionCountRoot = 1)))
            compose.waitUntil(8000) { reader.state.value.directory.channels == listOf(other) }
            assertEquals(listOf(other), cache.directory().channels)
            assertEquals(1, calls.count { it == "directory" })
        } finally {
            withContext(Dispatchers.Main.immediate) { reader.stop() }
            parent.cancel()
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun failedViewRestoresMentionsAndLateSuccessCannotUndoNewerMarkUnread() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "read-sync-${UUID.randomUUID()}.db"
        val db = ChatDatabase.open(context, name)
        val cache = RoomChatCache(db)
        val parent = CoroutineScope(Dispatchers.Main.immediate)
        val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val team = "t".repeat(26)
        val me = "u".repeat(26)
        val id = "c".repeat(26)
        val channel = ChatChannel(id, ChannelKind.Public, "Команда", 30, teamId = team, totalCount = 10, totalRootCount = 10)
        val source = object : ChatSource {
            override suspend fun directory() = Directory(listOf(channel), me, 30)
            override suspend fun names(userIds: List<String>) = emptyMap<String, String>()
            override suspend fun posts(channelId: String, before: String?): PostPage = error("Unexpected chat open")
        }
        val initialMembership = AtomicBoolean(true)
        val http = ChatHttp { path, _ ->
            when {
                path.endsWith("/channels/categories") -> """{"categories":[]}"""
                path.endsWith("/channels/members") && initialMembership.getAndSet(false) ->
                    """[{"channel_id":"$id","user_id":"$me","msg_count_root":9,"mention_count_root":1,"last_viewed_at":20}]"""
                else -> throw IOException("Offline")
            }
        }
        val events = MutableSharedFlow<LiveEvent>()
        val views = CopyOnWriteArrayList<String>()
        val responses = List(2) { CompletableDeferred<Long>() }
        val receipts = object : ReadReceipts {
            override suspend fun channel(channelId: String): Long {
                views += channelId
                // A transport already processing a response can return even after cancellation.
                return withContext(NonCancellable) { responses[views.lastIndex].await() }
            }
            override suspend fun thread(teamId: String, rootId: String, through: Long) { error("Unexpected thread view") }
        }
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("No network") }.build()
        val reader = ChatController(parent, source, cache, {}, io, events, receipts, createFeatures = { scope ->
            ReaderFeatures(SidebarReader(scope, http, cache, {}), ThreadReader(scope, http, cache, {}, receipts = receipts),
                ChatMedia(context, client, "fake") {})
        })
        val sidebar = reader.features!!.sidebar
        val row = compose.onNodeWithTag("channel-$id")
        fun markRead(attempt: Int) {
            row.assertTextContains("@1").performTouchInput { longClick() }
            compose.onNodeWithTag("mark-read").performClick()
            compose.waitUntil(5000) { views.size == attempt && id in reader.state.value.pendingReads }
            compose.onNodeWithTag("chat-counts", useUnmergedTree = true).assertDoesNotExist()
            assertNull(reader.state.value.selected)
        }
        try {
            val prefs = ThemePreferences().apply { setUnreadCounts(true) }
            compose.setContent {
                CompositionLocalProvider(LocalThemePreferences provides prefs) {
                    ReaderScreen(reader, reader.state.collectAsState().value) {}
                }
            }
            compose.runOnIdle { reader.resume() }
            compose.waitUntil(5000) {
                events.subscriptionCount.value > 0 && sidebar.state.value.badges[id]?.mentions == 1L
            }
            markRead(1)
            responses.first().completeExceptionally(IOException("Offline"))
            compose.waitUntil(5000) { id !in reader.state.value.pendingReads }
            row.assertTextContains("1").assertTextContains("@1")

            markRead(2)
            events.emit(checkNotNull(liveEvent("""{"event":"post_unread",
                "broadcast":{"channel_id":"$id","user_id":"$me"},
                "data":{"channel_id":"$id","user_id":"$me","team_id":"$team","msg_count":7,
                    "msg_count_root":7,"mention_count":2,"mention_count_root":2,"last_viewed_at":10}}""")))
            compose.waitUntil(5000) { sidebar.state.value.badges[id]?.mentions == 2L }
            row.assertTextContains("3").assertTextContains("@2")

            responses.last().complete(30)
            // Drain the delayed response on the same serial dispatcher before checking Main.
            withContext(io) { }
            compose.runOnIdle {
                assertEquals(ChatBadge(3, 2, 10), sidebar.state.value.badges[id])
                assertEquals(listOf(id, id), views.toList())
                assertNull(reader.state.value.pendingReads[id])
                assertNull(reader.state.value.selected)
            }
            row.assertTextContains("3").assertTextContains("@2")
        } finally {
            responses.forEach { it.cancel() }
            withContext(Dispatchers.Main.immediate) { reader.stop() }
            parent.cancel()
            io.close()
            db.close()
            context.deleteDatabase(name)
        }
    }
}
