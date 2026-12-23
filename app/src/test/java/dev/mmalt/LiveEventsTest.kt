package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveEventsTest {
    @Test fun reconnectUsesTheSessionPathEvenAfterAnotherServerIsSelected() = runBlocking {
        val previous = SERVER
        val site = "https://chat.example.invalid/Org/chat"
        val captured = CompletableDeferred<Request>()
        val client = Mattermost(site).client.newBuilder().addInterceptor { chain ->
            captured.complete(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(401).message("Synthetic").body("".toResponseBody()).build()
        }.build()
        try {
            useServer(site)
            val socket = liveEvents(client, "fake")
            useServer("https://chat.example.invalid/Org/other")
            assertEquals(LiveEvent.Expired, withTimeout(5000) { socket.first() })
            val request = captured.await()
            assertEquals("$site/api/v4/websocket", request.url.toString())
            assertEquals("Bearer fake", request.header("Authorization"))
        } finally {
            useServer(previous)
        }
    }

    @Test fun healthySocketChecksLessOftenButReactionsStillUpdateAnOpenChat() = runTest {
        val db = TestChats()
        val stream = MutableSharedFlow<LiveEvent>(extraBufferCapacity = 8)
        var lists = 0
        var pages = 0
        db.remote = { lists++; db.saved }
        db.fetch = { _, _ -> pages++; PostPage(emptyList(), null) }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), stream)
        reader.resume()
        runCurrent()
        stream.emit(LiveEvent.Ready)
        advanceTimeBy(3000)
        reader.open(db.first)
        runCurrent()
        val reaction = FeedReaction("p".repeat(26), "wave:" + "w".repeat(26), 1, true)
        repeat(5) {
            stream.emit(LiveEvent.Change("two", posts = true, threads = true, reaction = reaction))
            advanceTimeBy(30_000)
        }
        assertEquals(2, lists)
        assertEquals(1, pages)
        stream.emit(LiveEvent.Change("one", posts = true, threads = true, reaction = reaction))
        advanceTimeBy(500)
        assertEquals(2, pages)
        advanceTimeBy(146_501)
        assertEquals(3, lists)
        assertEquals(3, pages)
        stream.emit(LiveEvent.Offline)
        advanceTimeBy(60_000)
        assertEquals(4, lists)
        assertEquals(7, pages)
        reader.stop()
    }

    @Test fun warmStartCombinesFastHelloButStillClosesALateHandshakeGap() = runTest {
        val db = TestChats()
        var reads = 0
        db.remote = { reads++; db.saved }
        val stream = MutableSharedFlow<LiveEvent>()
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), stream)
        reader.resume()
        runCurrent()
        assertEquals(1, reads)
        reader.pause()
        reader.resume()
        advanceTimeBy(350)
        assertEquals(2, reader.state.value.directory.channels.size)
        stream.emit(LiveEvent.Ready)
        advanceTimeBy(3000)
        assertEquals(2, reads)
        reader.pause()
        reader.resume()
        advanceTimeBy(501)
        assertEquals(3, reads)
        stream.emit(LiveEvent.Ready)
        advanceTimeBy(2501)
        assertEquals(4, reads)
        reader.pause()
        reader.resume()
        runCurrent()
        stream.emit(LiveEvent.Route(false))
        advanceTimeBy(90_000)
        assertEquals(4, reads)
        stream.emit(LiveEvent.Route(true))
        runCurrent()
        assertEquals(5, reads)
        reader.pause()
        reader.resume()
        advanceTimeBy(150)
        reader.pause()
        advanceTimeBy(1_000)
        assertEquals(5, reads)
        reader.stop()
    }

    @Test fun routeLossSuspendsSocketAndHandoverRestartsImmediately() = runTest {
        val path = MutableStateFlow<Long?>(null)
        var starts = 0
        var stops = 0
        val events = mutableListOf<LiveEvent>()
        val job = backgroundScope.launch {
            flow<LiveEvent> {
                starts++
                try { emit(LiveEvent.Ready); awaitCancellation() } finally { stops++ }
            }.onRoutes(path).collect { events += it }
        }
        runCurrent()
        assertEquals(0, starts)
        path.value = 1
        runCurrent()
        path.value = 2
        runCurrent()
        assertEquals(2, starts)
        assertEquals(1, stops)
        path.value = null
        runCurrent()
        advanceTimeBy(120_000)
        assertEquals(2, starts)
        assertEquals(2, stops)
        assertEquals(LiveEvent.Route(false), events.last())
        path.value = 2
        runCurrent()
        assertEquals(3, starts)
        assertEquals(LiveEvent.Ready, events.last())
        job.cancel()
        runCurrent()
        assertEquals(3, stops)
    }

    @Test fun pollingSleepsUntilARouteReturnsEvenWhenWebSocketIsBlocked() = runTest {
        val db = TestChats()
        val stream = MutableSharedFlow<LiveEvent>()
        var reads = 0
        db.remote = { reads++; db.saved }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), stream)
        reader.resume()
        runCurrent()
        stream.emit(LiveEvent.Route(false))
        advanceTimeBy(180_000)
        assertEquals(1, reads)
        stream.emit(LiveEvent.Route(true))
        runCurrent()
        assertEquals(2, reads)
        reader.stop()
    }

    @Test fun membershipEventsUseExactTypesAndIgnoreTextImitations() {
        fun event(type: String, kind: String = "posted") = liveEvent(
            """{"event":"$kind","data":{"post":{"channel_id":"${"c".repeat(26)}","id":"${"p".repeat(26)}",
                "message":"joined the channel","type":"$type","create_at":42}}}"""
        ) as LiveEvent.Change
        assertTrue(event("system_guest_join_channel").membership)
        assertEquals(42L, event("system_guest_join_channel").rootCreatedAt)
        assertFalse(event("system_generic").membership)
        assertFalse(event("").membership)
        assertFalse(event("system_leave_channel", "post_deleted").membership)
    }
    @Test fun bookmarkEventsOnlyInvalidateChannelInfoAndChannelEditsReconcileTheDirectory() {
        val channel = "c".repeat(26)
        fun frame(event: String) = """{"event":"$event","broadcast":{"channel_id":"$channel"}}"""
        for (action in listOf("created", "updated", "deleted", "sorted")) {
            assertEquals(LiveEvent.Change(channel, channelInfo = true), liveEvent(frame("channel_bookmark_$action")))
        }
        assertEquals(LiveEvent.Change(channel, folders = true), liveEvent(frame("channel_updated")))
    }

    @Test fun followAndUnfollowAreDistinctFromAbsentStateAndBookmarksCanBeRemovedRemotely() {
        val thread = "t".repeat(26)
        for (enabled in listOf(true, false, null)) {
            val event = liveEvent("""{"event":"thread_follow_changed","data":{"thread_id":"$thread","state":$enabled}}""")
            assertEquals(LiveEvent.Change(null, threads = true, threadId = thread, following = enabled), event)
        }
        for (name in listOf("preferences_changed", "preferences_deleted")) {
            assertEquals(LiveEvent.Change(null, folders = true, preferences = true), liveEvent("""{"event":"$name"}"""))
        }
    }

    @Test fun postUnreadCarriesBothReadOffsetsAndExplicitZeroRootMentions() {
        val channel = "a".repeat(26)
        val frame = """{"event":"post_unread","broadcast":{"channel_id":"$channel","user_id":"me"},
            "data":{"msg_count":87,"msg_count_root":48,"mention_count":2,
            "mention_count_root":0,"last_viewed_at":1700000000000}}"""
        assertEquals(LiveEvent.Change(channel, unread = UnreadEvent("me", 1700000000000, 87, 48, 2, 0)),
            liveEvent(frame))
        val legacy = """{"event":"post_unread","data":{"channel_id":"$channel","user_id":"other",
            "msg_count":87,"mention_count":1,"last_viewed_at":42}}"""
        assertEquals(LiveEvent.Change(channel, unread = UnreadEvent("other", 42, msgCount = 87, mentionCount = 1)),
            liveEvent(legacy))
    }

    @Test fun malformedRewindsOnlyTriggerReconciliation() {
        val channel = "b".repeat(26)
        fun parse(data: String) = liveEvent(
            """{"event":"post_unread","broadcast":{"channel_id":"$channel"},"data":$data}""")
        for (data in listOf(
            """{"msg_count":8,"mention_count":1}""",
            """{"msg_count_root":4,"last_viewed_at":42}""",
            """{"msg_count":8,"mention_count":1,"msg_count_root":4,"last_viewed_at":42}""",
            """{"msg_count":8,"mention_count":-1,"last_viewed_at":42}""",
        )) assertEquals(LiveEvent.Change(channel), parse(data))
        assertEquals(LiveEvent.Change(channel, unread = UnreadEvent(null, 42, msgCountRoot = 4, mentionCountRoot = 1)),
            parse("""{"msg_count_root":4,"mention_count_root":1,"last_viewed_at":42}"""))
    }

    @Test fun unrelatedChannelTrafficDoesNotReloadAnOpenThread() {
        val channel = "a".repeat(26)
        val root = "b".repeat(26)
        val post = org.json.JSONObject().put("channel_id", channel).put("root_id", root)
        val frame = org.json.JSONObject().put("event", "posted")
            .put("data", org.json.JSONObject().put("post", post.toString()))
        val event = liveEvent(frame.toString()) as LiveEvent.Change
        assertEquals(channel, event.channelId)
        val detail = ThreadState(true, channel, root)
        assertTrue(event.affects(detail))
        assertFalse(event.affects(detail.copy(channelId = "another")))
        assertFalse(event.affects(detail.copy(rootId = "another")))
        assertFalse(event.affects(detail.copy(visible = false)))
        val followed = ThreadState(visible = true)
        assertFalse(event.affects(followed))
        assertTrue(event.affects(followed.copy(entries = listOf(ThreadEntry(ChatPost(root, channel, "me", "", 1))))))
    }

    @Test fun initialHandshakeClosesGapAfterFirstRestResponse() = runTest {
        val db = TestChats()
        var reads = 0
        db.fetch = { _, _ -> reads++; PostPage(emptyList(), null) }
        val stream = MutableSharedFlow<LiveEvent>(extraBufferCapacity = 4)
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), stream)
        reader.resume()
        runCurrent()
        reader.open(db.first)
        runCurrent()
        assertEquals(1, reads)
        stream.emit(LiveEvent.Ready)
        advanceTimeBy(200)
        assertEquals(2, reads)
        reader.stop()
    }

    @Test fun typedChangesIgnoreBodiesNoiseAndBrokenFrames() {
        val channel = "a".repeat(26)
        assertEquals(LiveEvent.Ready, liveEvent("""{"event":"hello"}"""))
        val change = liveEvent("""{"event":"posted","broadcast":{"channel_id":"$channel"},"data":{"post":"private"}}""")
        assertEquals(LiveEvent.Change(channel, posts = true, threads = true), change)
        assertEquals(LiveEvent.Change(null, folders = true), liveEvent("""{"event":"sidebar_category_updated"}"""))
        assertNull(liveEvent("""{"event":"typing"}"""))
        assertNull(liveEvent("not json"))
    }

    @Test fun reconnectBacksOffResetsAndStopsOnExpiry() = runTest {
        val times = mutableListOf<Long>()
        val events = reconnecting(flow {
            times.add(testScheduler.currentTime)
            if (times.size == 3) emit(LiveEvent.Ready)
            if (times.size == 4) emit(LiveEvent.Expired)
        }).toList()
        assertEquals(listOf(0L, 1000L, 3000L, 4000L), times)
        assertEquals(listOf(LiveEvent.Offline, LiveEvent.Offline, LiveEvent.Ready, LiveEvent.Offline, LiveEvent.Expired), events)
    }

    @Test fun quietPeriodCoalescesButDoesNotDropTrailingChanges() = runTest {
        val db = TestChats()
        val stream = MutableSharedFlow<LiveEvent>(extraBufferCapacity = 16)
        var reads = 0
        db.remote = { reads++; db.saved }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), stream)
        reader.resume()
        runCurrent()
        stream.emit(LiveEvent.Ready)
        advanceTimeBy(2_501)
        assertEquals(2, reads)
        repeat(10) { stream.emit(LiveEvent.Change("two")) }
        advanceTimeBy(10_000)
        assertEquals(2, reads)
        advanceTimeBy(2_000)
        assertEquals(3, reads)
        stream.emit(LiveEvent.Change("two"))
        advanceTimeBy(100)
        stream.emit(LiveEvent.Change("two", folders = true))
        advanceTimeBy(2_501)
        assertEquals(4, reads)
        reader.stop()
    }

    @Test fun coalescesBurstReconcilesAfterInFlightAndDisconnectThenStops() = runTest {
        val db = TestChats()
        val stream = MutableSharedFlow<LiveEvent>(extraBufferCapacity = 32)
        val initial = CompletableDeferred<Unit>()
        var reads = 0
        var folders = 0
        var expired = false
        db.remote = { folders++; db.saved }
        db.fetch = { _, _ -> reads++; initial.await(); PostPage(emptyList(), null) }
        val reader = ChatController(backgroundScope, db.source, db, { expired = true },
            StandardTestDispatcher(testScheduler), events = stream)
        reader.resume()
        runCurrent()
        stream.emit(LiveEvent.Ready)
        reader.open(db.first)
        runCurrent()
        assertTrue(reader.state.value.connected)
        repeat(15) { stream.emit(LiveEvent.Change("one", posts = true)) }
        advanceTimeBy(300)
        assertEquals(1, reads)
        initial.complete(Unit)
        runCurrent()
        assertEquals(2, reads)
        stream.emit(LiveEvent.Change("two", posts = true))
        advanceTimeBy(3_000)
        assertEquals(2, reads)
        assertEquals(2, folders)
        stream.emit(LiveEvent.Offline)
        runCurrent()
        assertFalse(reader.state.value.connected)
        stream.emit(LiveEvent.Ready)
        advanceTimeBy(3_000)
        assertTrue(reader.state.value.connected)
        assertEquals(3, reads)
        assertEquals(3, folders)
        stream.emit(LiveEvent.Change("one", posts = true))
        runCurrent()
        reader.pause()
        advanceTimeBy(90_000)
        assertEquals(3, reads)
        assertEquals(3, folders)
        reader.resume()
        runCurrent()
        stream.emit(LiveEvent.Expired)
        runCurrent()
        assertTrue(expired)
        reader.stop()
    }

    @Test fun metadataAdmitsOnlyAttachedImagesAndNeverEphemeralMedia() = runTest {
        val channel = "a".repeat(26)
        val root = "b".repeat(26)
        val file = "c".repeat(26)
        val elsewhere = "d".repeat(26)
        val body = """{"id":"$root","channel_id":"$channel","create_at":1,"reply_count":3,
            "file_ids":["$file","not-an-id"],"metadata":{"files":[
             {"id":"$file","mime_type":"image/png"},{"id":"$elsewhere","mime_type":"image/png"}]}}"""
        val post = org.json.JSONObject(body)
        val parsed = post.toPost(root, channel)
        assertEquals(listOf(file), parsed.imageIds)
        assertEquals(3, parsed.replyCount)
        assertTrue(post.put("type", "burn_on_read").toPost(root, channel).imageIds.isEmpty())
        assertTrue(post.put("type", "").put("delete_at", 1).toPost(root, channel).imageIds.isEmpty())
    }

    @Test fun originalContextIsOrderedAndNeverOverwritesLatest() = runTest {
        val channel = "a".repeat(26)
        val root = "b".repeat(26)
        val newer = "c".repeat(26)
        val older = "d".repeat(26)
        fun post(id: String, time: Int) = """{"id":"$id","channel_id":"$channel","create_at":$time,"message":"$time"}"""
        fun response(id: String, time: Int) = """{"order":["$id"],"posts":{"$id":${post(id, time)}}}"""
        val http = ChatApi { path, _ ->
            when {
                path.startsWith("/posts/$root?") -> post(root, 2)
                path.endsWith("&before=$root") -> response(older, 1)
                path.endsWith("&after=$root") -> response(newer, 3)
                else -> error("Unexpected URL")
            }
        }
        val original = ChatPost(root, channel, "author", "2", 2)
        assertEquals(listOf(newer, root, older), http.around(channel, original).map { it.id })
        val db = TestChats()
        val old = original.copy(id = "old", channelId = db.first.id)
        val current = old.copy(id = "current")
        db.fetch = { _, _ -> PostPage(listOf(current), null) }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.open(db.first)
        runCurrent()
        reader.original(old, emptyMap(), 10)
        assertEquals(old.id, reader.state.value.focusPost)
        assertEquals(old, reader.state.value.timeline.posts.single())
        runCurrent()
        assertTrue(reader.state.value.contextView)
        reader.open(db.first)
        assertFalse(reader.state.value.contextView)
        assertEquals(current, reader.state.value.timeline.posts.single())
        reader.stop()
    }
}
