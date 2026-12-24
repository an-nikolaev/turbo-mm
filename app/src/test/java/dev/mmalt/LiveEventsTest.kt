package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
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
import java.io.IOException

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
        advanceTimeBy(501)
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
        advanceTimeBy(499)
        assertEquals(1, reads)
        advanceTimeBy(2)
        assertEquals(2, reads)
        reader.stop()
    }

    @Test fun fastHandoverReplacesPendingInvalidationsWithOneSnapshotAndPauseCancelsFallback() = runTest {
        val db = TestChats()
        val stream = MutableSharedFlow<LiveEvent>()
        var lists = 0
        var pages = 0
        db.remote = { lists++; db.saved }
        db.fetch = { _, _ -> pages++; PostPage(emptyList(), null) }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), stream)
        reader.resume()
        runCurrent()
        stream.emit(LiveEvent.Route(true))
        reader.open(db.first)
        runCurrent()
        stream.emit(LiveEvent.Change("one", posts = true))
        advanceTimeBy(100)
        stream.emit(LiveEvent.Route(true)) // Wi-Fi to cellular without a preceding loss.
        advanceTimeBy(250)
        assertEquals(1, pages)
        stream.emit(LiveEvent.Ready)
        advanceTimeBy(3_000)
        assertEquals(2, pages)
        assertEquals(2, lists)
        assertTrue(reader.state.value.connected)
        stream.emit(LiveEvent.Route(false))
        stream.emit(LiveEvent.Route(true))
        advanceTimeBy(250)
        reader.pause()
        advanceTimeBy(60_000)
        assertEquals(2, pages)
        assertEquals(2, lists)
        assertFalse(reader.state.value.connected)
        reader.stop()
    }

    @Test fun alreadyLoadedOwnPostSkipsOnlyAnIsolatedEcho() = runTest {
        val db = TestChats()
        val stream = MutableSharedFlow<LiveEvent>()
        val own = ChatPost("post", "one", "me", "hello", 1)
        var pages = 0
        db.fetch = { _, _ -> pages++; PostPage(listOf(own), null) }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), stream)
        reader.resume()
        runCurrent()
        reader.open(db.first)
        val echo = LiveEvent.Change("one", posts = true, postChange = FeedPostChange("post", "me", false, false))
        stream.emit(echo)
        advanceTimeBy(300)
        assertEquals(1, pages)
        stream.emit(echo)
        stream.emit(LiveEvent.Change("one", posts = true))
        advanceTimeBy(300)
        assertEquals(2, pages)
        stream.emit(echo.copy(postChange = FeedPostChange("post", "me", false, true)))
        advanceTimeBy(300)
        assertEquals(3, pages)
        stream.emit(echo.copy(postChange = FeedPostChange("new", "me", false, false)))
        advanceTimeBy(300)
        assertEquals(4, pages)
        reader.stop()
    }

    @Test fun delayedUpdatesFollowTheirOwnChatAndNeverSwallowAnotherChatsEvent() = runTest {
        val db = TestChats()
        val stream = MutableSharedFlow<LiveEvent>()
        val pages = mutableListOf<String>()
        db.fetch = { channel, _ -> pages += channel; PostPage(emptyList(), null) }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), stream)
        reader.resume()
        runCurrent()
        reader.open(db.first)
        stream.emit(LiveEvent.Change("one", posts = true))
        advanceTimeBy(100)
        reader.open(db.second)
        advanceTimeBy(200)
        assertEquals(listOf("one", "two"), pages)
        stream.emit(LiveEvent.Change("two", posts = true))
        advanceTimeBy(100)
        reader.open(db.first)
        stream.emit(LiveEvent.Change("one", posts = true))
        advanceTimeBy(200)
        assertEquals(listOf("one", "two", "one", "one"), pages)
        reader.stop()
    }

    @Test fun blockedSocketAfterRouteChangeRetriesOnlyStaleInFlightReads() = runTest {
        val db = TestChats()
        val oldDirectory = CompletableDeferred<Unit>()
        val oldPage = CompletableDeferred<Unit>()
        val stream = MutableSharedFlow<LiveEvent>()
        val missed = ChatPost("p", "one", "me", "Arrived while offline", 1)
        var lists = 0
        var pages = 0
        db.remote = {
            if (++lists == 1) oldDirectory.await()
            db.saved
        }
        db.fetch = { _, _ ->
            if (++pages == 1) {
                oldPage.await()
                PostPage(emptyList(), null)
            } else PostPage(listOf(missed), null)
        }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler), stream)
        reader.resume()
        runCurrent()
        reader.open(db.first)
        runCurrent()
        stream.emit(LiveEvent.Route(false))
        stream.emit(LiveEvent.Route(true))
        advanceTimeBy(501)
        assertEquals(1, lists)
        assertEquals(1, pages)
        oldPage.complete(Unit)
        runCurrent()
        assertEquals(listOf(missed), reader.state.value.timeline.posts)
        assertEquals(1, lists)
        oldDirectory.complete(Unit)
        advanceTimeBy(3_000)
        assertEquals(2, lists)
        assertEquals(2, pages)
        reader.stop()
    }

    @Test fun handoverRetriesAnInFlightOriginalWithoutRefreshingItOnOrdinaryPosts() = runTest {
        for (fastHello in listOf(true, false)) {
            val db = TestChats()
            val stream = MutableSharedFlow<LiveEvent>()
            val old = CompletableDeferred<List<ChatPost>>()
            val focus = ChatPost("focus", "one", "me", "Original", 1)
            val neighbor = focus.copy(id = "newer", createdAt = 2)
            var calls = 0
            val source = object : ChatSource by db.source {
                override suspend fun around(channelId: String, root: ChatPost): List<ChatPost> =
                    if (++calls == 1) old.await() else listOf(neighbor, root)
            }
            val reader = ChatController(backgroundScope, source, db, {}, StandardTestDispatcher(testScheduler), stream)
            reader.resume()
            runCurrent()
            reader.original(focus, emptyMap(), 1)
            runCurrent()
            stream.emit(LiveEvent.Route(false))
            stream.emit(LiveEvent.Route(true))
            if (fastHello) stream.emit(LiveEvent.Ready)
            advanceTimeBy(501)
            assertEquals(1, calls)
            old.completeExceptionally(IOException())
            runCurrent()
            assertEquals(listOf(neighbor, focus), reader.state.value.timeline.posts)
            assertEquals(SyncState(), reader.state.value.timelineSync)
            stream.emit(LiveEvent.Change("one", posts = true))
            advanceTimeBy(200)
            assertEquals(2, calls)
            // A deleted focus leaves its neighbors visible but cannot seed another /around.
            stream.emit(LiveEvent.Change("one", posts = true,
                postChange = FeedPostChange(focus.id, "me", deleted = true, edited = false)))
            stream.emit(LiveEvent.Route(true))
            advanceTimeBy(501)
            assertEquals(listOf(neighbor), reader.state.value.timeline.posts)
            assertFalse(reader.state.value.timelineSync.refreshing)
            assertEquals(2, calls)
            reader.stop()
        }
    }

    @Test fun handoverDoesNotRetryAMissingOriginal() = runTest {
        val db = TestChats()
        val stream = MutableSharedFlow<LiveEvent>()
        val old = CompletableDeferred<List<ChatPost>>()
        var calls = 0
        val source = object : ChatSource by db.source {
            override suspend fun around(channelId: String, root: ChatPost): List<ChatPost> {
                calls++
                return old.await()
            }
        }
        val reader = ChatController(backgroundScope, source, db, {}, StandardTestDispatcher(testScheduler), stream)
        reader.resume()
        runCurrent()
        reader.original(ChatPost("focus", "one", "me", "Original", 1), emptyMap(), 1)
        runCurrent()
        stream.emit(LiveEvent.Route(false))
        stream.emit(LiveEvent.Route(true))
        advanceTimeBy(501)
        old.completeExceptionally(ChatHttpException(404))
        runCurrent()
        assertEquals(1, calls)
        assertTrue(reader.state.value.timeline.posts.isEmpty())
        assertEquals(SyncState(issue = SyncIssue.Missing), reader.state.value.timelineSync)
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

    @Test fun repeatedShortHandshakesBackOffUntilAStableConnectionAndIgnoreDuplicateHello() = runTest {
        val times = mutableListOf<Long>()
        val events = reconnecting(flow {
            times += testScheduler.currentTime
            if (times.size == 9) emit(LiveEvent.Expired)
            else {
                emit(LiveEvent.Ready)
                emit(LiveEvent.Ready)
                if (times.size == 8) delay(25_000)
            }
        }) { testScheduler.currentTime }.toList()
        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L, 15_000L, 31_000L, 61_000L, 91_000L, 117_000L), times)
        assertEquals(8, events.count { it == LiveEvent.Ready })
        assertEquals(LiveEvent.Expired, events.last())
    }

    @Test fun routeChangeInterruptsBackoffAndLossAndPauseStopRetries() = runTest {
        val path = MutableStateFlow<Long?>(1)
        val times = mutableListOf<Long>()
        val job = backgroundScope.launch {
            reconnecting(flow { times += testScheduler.currentTime }).onRoutes(path).collect { }
        }
        advanceTimeBy(4_000)
        path.value = 2
        advanceTimeBy(100)
        path.value = null
        advanceTimeBy(60_000)
        assertEquals(listOf(0L, 1_000L, 3_000L, 4_000L), times)
        path.value = 3
        runCurrent()
        job.cancel()
        advanceTimeBy(60_000)
        assertEquals(listOf(0L, 1_000L, 3_000L, 4_000L, 64_100L), times)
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
