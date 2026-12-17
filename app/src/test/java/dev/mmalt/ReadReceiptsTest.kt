package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ReadReceiptsTest {
    private val channel = "c".repeat(26)
    private val team = "t".repeat(26)
    private val root = "r".repeat(26)
    private val db = TestChats()
    private fun post(n: Int) = ChatPost("p$n", "one", "peer", "Message $n", n.toLong())
    private var failure: IOException? = null
    private var reply: CompletableDeferred<Unit>? = null
    private val views = mutableListOf<String>()
    private val recorder = object : ReadReceipts {
        override suspend fun channel(channelId: String): Long {
            views += channelId
            reply?.await()
            failure?.let { throw it }
            return 30
        }
        override suspend fun thread(teamId: String, rootId: String, through: Long) = error("Unexpected thread read")
    }

    @Test fun updatesOnlyTheRequestedResourceAndValidatesAcknowledgements() = runTest {
        val api = MattermostReceipts("fake") { request ->
            assertEquals("Bearer fake", request.header("Authorization"))
            when (request.method) {
                "POST" -> {
                    assertEquals("/api/v4/channels/members/me/view", request.url.encodedPath)
                    val buffer = Buffer()
                    request.body!!.writeTo(buffer)
                    val body = JSONObject(buffer.readUtf8())
                    assertEquals(2, body.length())
                    assertEquals(channel, body.getString("channel_id"))
                    assertTrue(body.getBoolean("collapsed_threads_supported"))
                    """{"status":"OK","last_viewed_at_times":{"$channel":40}}"""
                }
                "PUT" -> {
                    assertEquals("/api/v4/users/me/teams/$team/threads/$root/read/39", request.url.encodedPath)
                    """{"id":"$root","last_viewed_at":40}"""
                }
                else -> error("Unexpected method")
            }
        }
        assertEquals(40L, api.channel(channel))
        api.thread(team, root, 39)
        val invalid = MattermostReceipts("fake") { """{"id":"$root","last_viewed_at":38}""" }
        assertTrue(runCatching { invalid.thread(team, root, 39) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { invalid.channel(channel) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { api.channel("../test") }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun firstUnreadUsesServerTimestampThenCountAsFallback() {
        val timeline = Timeline((5 downTo 1).map(::post))
        assertEquals(2, timeline.firstUnread(ChatBadge(2, 0, 2)))
        assertEquals(3, timeline.firstUnread(ChatBadge(4)))
        assertEquals(0, timeline.firstUnread(ChatBadge(0, 1)))
        assertEquals(-1, timeline.firstUnread(ChatBadge(2, 0, 5)))
        assertEquals(-1, timeline.firstUnread(ChatBadge()))
    }

    @Test fun firstUnreadSkipsMembershipAtEitherEdgeAndAroundOldCursors() {
        fun event(n: Int) = post(n).copy(system = true, membership = true)
        val timeline = Timeline(listOf(event(9), post(8), event(7), event(6), post(5).copy(system = true), event(4)))
        val badge = ChatBadge(unread = 2, lastViewedAt = 3)
        assertEquals(4, timeline.firstUnread(badge))
        assertEquals(4, timeline.firstUnread(ChatBadge(2)))
        assertEquals(4, timeline.firstUnread(ChatBadge(20)))
        assertEquals(1, timeline.firstUnread(ChatBadge(0, 1)))
        val cursor = ReadPosition("one", "p6", 6, 3, 1)
        assertEquals(1, timeline.firstUnread(badge, cursor))
        assertEquals(1, timeline.firstUnread(badge, cursor.copy(postId = "evicted")))
        assertEquals(1, timeline.firstUnread(badge, cursor.copy(postId = "p5", readAt = 5)))
        assertEquals(-1, timeline.firstUnread(badge, cursor.copy(postId = "p8", readAt = 8)))
        assertEquals(-1, timeline.firstUnread(badge.copy(lastViewedAt = 8)))
        assertEquals(-1, Timeline(listOf(event(9), event(8))).firstUnread(ChatBadge(2)))
        // Rewinding the server cursor invalidates the local one.
        assertEquals(4, timeline.firstUnread(badge.copy(lastViewedAt = 2), cursor))
    }

    @Test fun fetchesBoundaryThenForwardPagesWithCollapsedThreads() = runTest {
        val api = ChatApi { path, body ->
            assertNull(body)
            assertTrue(path.endsWith("&collapsedThreads=true&skipFetchThreads=true"))
            val id = when {
                path.startsWith("/users/me/channels/$channel/posts/unread?limit_before=8&limit_after=50&") -> root
                path.startsWith("/channels/$channel/posts?after=$root&per_page=50&") -> team
                else -> error("Unexpected URL")
            }
            """{"order":["$id"],"posts":{"$id":{"id":"$id","channel_id":"$channel","create_at":1}}}"""
        }
        assertEquals(root, api.unread(channel, null).single().id)
        assertEquals(team, api.unread(channel, root).single().id)
    }

    @Test fun readIsImmediateSurvivesNavigationAndPauseAndIsNeverSentTwice() = runTest {
        val pending = CompletableDeferred<Unit>()
        reply = pending
        db.fetch = { _, _ -> PostPage(listOf(post(3)), null) }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), receipts = recorder)
        reader.resume()
        runCurrent()
        reader.open(db.first)
        val marker = ChatBadge(1, 1, 2)
        reader.initialBadge("one", marker)
        runCurrent()
        reader.progress(listOf(post(3)))
        reader.read("one", "p3")
        reader.read("one", "p3", manualEnd = true)
        reader.open(db.second)
        reader.pause()
        val state = reader.state.value
        val sidebar = SidebarState(badges = mapOf("one" to marker))
        assertEquals(marker, state.pendingReads["one"])
        assertFalse(sidebar.withProgress(state.positions, state.pendingReads).badges.getValue("one").hasUnread())
        assertTrue(views.isEmpty())
        runCurrent()
        assertEquals(listOf("one"), views)
        pending.complete(Unit)
        runCurrent()
        assertTrue(reader.state.value.pendingReads.isEmpty())
        assertTrue(reader.state.value.positions.isEmpty())
        assertEquals("two", reader.state.value.selected?.id)
        reader.stop()
    }

    @Test fun rollbackRestoresBadgeEvenAfterReadingEveryPostAndDoesNotRetryInALoop() = runTest {
        failure = IOException()
        db.fetch = { _, _ -> PostPage(listOf(post(3)), null) }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), receipts = recorder)
        reader.resume()
        runCurrent()
        reader.open(db.first)
        val badge = ChatBadge(1, 0, 2)
        reader.initialBadge("one", badge)
        runCurrent()
        reader.progress(listOf(post(3)))
        reader.read("one", "p3")
        runCurrent()
        reader.read("one", "p3")
        runCurrent()
        assertEquals(listOf("one"), views)
        assertTrue(reader.state.value.readFailed)
        reader.back()
        val state = reader.state.value
        val sidebar = SidebarState(badges = mapOf("one" to badge))
        assertEquals(sidebar, sidebar.withProgress(state.positions, state.pendingReads, state.failedReads))
        assertTrue(state.pendingReads.isEmpty())
        reader.stop()
    }

    @Test fun manualUnreadOverridesIdenticalCursorAndDelayedViewUntilAnotherGesture() = runTest {
        val events = MutableSharedFlow<LiveEvent>()
        val pending = CompletableDeferred<Unit>()
        reply = pending
        db.fetch = { _, _ -> PostPage(listOf(post(3)), null) }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), events, recorder)
        reader.resume()
        runCurrent()
        reader.open(db.first)
        reader.initialBadge("one", ChatBadge(1, 1, 2))
        runCurrent()
        reader.progress(listOf(post(3)))
        reader.read("one", "p3")
        runCurrent()
        events.emit(LiveEvent.Change("one", unread = UnreadEvent("other", 2)))
        runCurrent()
        assertTrue("one" in reader.state.value.pendingReads)
        val gesture = reader.state.value.readRevision
        events.emit(LiveEvent.Change("one", unread = UnreadEvent("me", 2)))
        runCurrent()
        pending.complete(Unit)
        reader.read("one", "p3", manualEnd = true, revision = gesture)
        reader.progress(listOf(post(3)))
        reader.read("one", "p3")
        runCurrent()
        assertTrue(reader.state.value.pendingReads.isEmpty())
        assertTrue(reader.state.value.positions.isEmpty())
        assertEquals(listOf("one"), views)
        reader.read("one", "p3", manualEnd = true)
        runCurrent()
        assertEquals(listOf("one", "one"), views)
        reader.stop()
    }

    @Test fun pendingBadgeDoesNotHideNewPostsAndNeverSubtractsTheLocalPrefixTwice() {
        val marker = ChatBadge(300, 2, 10, muted = true)
        val sidebar = SidebarState(badges = mapOf("one" to marker.copy(unread = 302, mentions = 3)))
        val positions = mapOf("one" to ReadPosition("one", "p18", 18, 10, 8))
        val pending = mapOf("one" to marker)
        assertEquals(ChatBadge(2, 1, 10, true), sidebar.withProgress(positions, pending).badges["one"])
        val newer = sidebar.copy(badges = mapOf("one" to ChatBadge(1, 1, 305)))
        assertEquals(newer, newer.withProgress(positions, pending))
    }

    @Test fun interruptedViewCannotPersistACompleteReadOverAnUnconfirmedBadge() = runTest {
        var saved: ReadPosition? = null
        val cache = object : ChatCache by db {
            override suspend fun savePosition(position: ReadPosition) { saved = position }
            override suspend fun positions() = listOfNotNull(saved)
        }
        db.fetch = { _, _ -> PostPage((5 downTo 1).map(::post), null) }
        fun reader() = ChatController(backgroundScope, db.source, cache, {}, StandardTestDispatcher(testScheduler), receipts = recorder)
        val first = reader()
        first.resume()
        runCurrent()
        first.open(db.first)
        val badge = ChatBadge(3, 0, 2)
        first.initialBadge("one", badge)
        runCurrent()
        first.progress(listOf(post(3), post(4)))
        first.progress(listOf(post(5)))
        reply = CompletableDeferred()
        first.read("one", "p5")
        runCurrent()
        first.stop()
        val next = reader()
        next.resume()
        runCurrent()
        val sidebar = SidebarState(badges = mapOf("one" to badge))
        assertEquals(1L, sidebar.withProgress(next.state.value.positions).badges.getValue("one").unread)
        next.stop()
    }

    @Test fun logoutCancelsUnfinishedViewsAndClearsOptimisticState() = runTest {
        reply = CompletableDeferred()
        db.fetch = { _, _ -> PostPage(listOf(post(3)), null) }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), receipts = recorder)
        reader.resume()
        runCurrent()
        reader.open(db.first)
        reader.initialBadge("one", ChatBadge(1))
        runCurrent()
        reader.read("one", "p3", manualEnd = true)
        runCurrent()
        assertTrue("one" in reader.state.value.pendingReads)
        reader.stop()
        assertEquals(ChatState(), reader.state.value)
    }

    @Test fun onlyFreshVisibleHeadOfActiveChannelIsAcknowledgedOnce() = runTest {
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), receipts = recorder)
        db.history["one"] = Timeline(listOf(post(2)), 2)
        db.fetch = { _, _ -> throw IOException() }
        reader.resume()
        runCurrent()
        reader.open(db.first)
        reader.initialBadge("one", ChatBadge(2))
        runCurrent()
        reader.read("one", "p2")
        db.fetch = { _, _ -> PostPage(listOf(post(3), post(2)), null) }
        reader.refresh()
        reader.read("one", "p2")
        runCurrent()
        reader.read("one", "p2")
        reader.read("two", "p3")
        reader.pause()
        reader.read("one", "p3")
        runCurrent()
        assertTrue(views.isEmpty())
        reader.resume()
        runCurrent()
        reader.progress(listOf(post(3), post(2)))
        repeat(2) { reader.read("one", "p3") }
        runCurrent()
        reader.read("one", "p3")
        reader.original(post(3), emptyMap(), 3)
        runCurrent()
        reader.initialBadge("one", ChatBadge(1))
        reader.read("one", "p3")
        runCurrent()
        assertEquals(listOf("one"), views)
        reader.stop()
    }

    @Test fun manualEndClearsBotConversationAfterSkippingRowsButNeverWhileStaleOrHidden() = runTest {
        val bot = db.first.copy(kind = ChannelKind.Direct, peerId = "bot")
        db.saved = db.saved.copy(channels = listOf(bot))
        val posts = (42 downTo 1).map(::post)
        db.history["one"] = Timeline(posts, 10)
        db.fetch = { _, _ -> throw IOException() }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), receipts = recorder)
        reader.resume()
        runCurrent()
        reader.open(bot)
        reader.initialBadge("one", ChatBadge(40, 40, 2))
        runCurrent()
        reader.progress(posts.takeLast(8))
        reader.progress(posts.take(4))
        assertEquals("p8", reader.state.value.positions["one"]?.postId)
        reader.read("one", "p42", manualEnd = true)
        runCurrent()
        db.fetch = { _, _ -> PostPage(posts, null) }
        reader.refresh()
        reader.read("one", "p42", manualEnd = true)
        runCurrent()
        reader.read("one", "p42")
        reader.read("one", "p41", manualEnd = true)
        reader.pause()
        reader.read("one", "p42", manualEnd = true)
        runCurrent()
        assertTrue(views.isEmpty())
        reader.resume()
        runCurrent()
        reader.read("one", "p42", manualEnd = true)
        runCurrent()
        assertNull(reader.state.value.positions["one"])
        reader.read("one", "p42", manualEnd = true)
        reader.original(posts.first(), emptyMap(), 45)
        runCurrent()
        reader.read("one", "p42", manualEnd = true)
        runCurrent()
        assertEquals(listOf("one"), views)
        reader.stop()
    }

    @Test fun forwardPagingKeepsReadingWhileLoadingAndCanJoinPastADeletedCursor() = runTest {
        val pending = CompletableDeferred<Unit>()
        val source = object : ChatSource by db.source {
            override suspend fun unread(channelId: String, after: String?): List<ChatPost> {
                if (after == null) return (60 downTo 4).map(::post)
                pending.await()
                return (110 downTo 61).filterNot { it == 91 }.map(::post)
            }
        }
        db.fetch = { _, _ -> PostPage((140 downTo 92).map(::post), "p91") }
        val reader = ChatController(backgroundScope, source, db, {}, StandardTestDispatcher(testScheduler), receipts = recorder)
        reader.resume()
        runCurrent()
        reader.open(db.first)
        reader.initialBadge("one", ChatBadge(129, 0, 10))
        runCurrent()
        reader.continueUnread()
        runCurrent()
        assertTrue(reader.state.value.locatingUnread)
        reader.progress((15 downTo 11).map(::post))
        assertEquals(5L, reader.state.value.positions["one"]?.seen)
        pending.complete(Unit)
        runCurrent()
        assertNull(reader.state.value.unreadWindow)
        assertEquals((140 downTo 4).filterNot { it == 91 }.map(::post), reader.state.value.timeline.posts)
        assertTrue(views.isEmpty())
        reader.stop()
    }

    @Test fun unreadWindowJoinsFreshPageWithoutGapsAndRetryNeedsVisibleHead() = runTest {
        val cursors = mutableListOf<String?>()
        val source = object : ChatSource by db.source {
            override suspend fun unread(channelId: String, after: String?): List<ChatPost> {
                cursors += after
                return if (after == null) (60 downTo 4).map(::post) else (110 downTo 61).map(::post)
            }
        }
        db.fetch = { _, _ -> PostPage((140 downTo 91).map(::post), "p91") }
        val reader = ChatController(backgroundScope, source, db, {}, StandardTestDispatcher(testScheduler), receipts = recorder)
        reader.resume()
        runCurrent()
        reader.open(db.first)
        runCurrent()
        reader.initialBadge("one", ChatBadge(lastViewedAt = 10))
        reader.initialBadge("one", ChatBadge(130, 0, 10))
        reader.read("one", "p140")
        runCurrent()
        val window = reader.state.value.displayed
        assertEquals("p11", window.posts[window.firstUnread(reader.state.value.unreadStart)].id)
        reader.read("one", "p60", manualEnd = true)
        reader.read("one", "p140", manualEnd = true)
        reader.continueUnread()
        runCurrent()
        assertTrue(views.isEmpty())
        assertEquals(listOf(null, "p60"), cursors)
        assertEquals((140 downTo 4).map(::post), reader.state.value.displayed.posts)
        assertNull(reader.state.value.unreadWindow)
        assertEquals("p4", reader.state.value.displayed.before)
        reader.progress(listOf(post(140)))
        reader.read("one", "p140")
        runCurrent()
        assertTrue(views.isEmpty())
        reader.progress(reader.state.value.displayed.posts)
        failure = IOException()
        reader.read("one", "p140")
        runCurrent()
        assertTrue(reader.state.value.readFailed)
        failure = null
        reader.refresh()
        runCurrent()
        assertEquals(1, views.size)
        reader.read("one", "p140")
        runCurrent()
        assertFalse(reader.state.value.readFailed)
        assertEquals(2, views.size)
        reader.stop()
    }
}
