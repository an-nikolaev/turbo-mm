package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class UnreadHistoryTest {
    private val db = TestChats()
    private fun rows(newest: Int, oldest: Int) = (newest downTo oldest).map {
        ChatPost("p$it", "one", "peer", "Post $it", it.toLong())
    }

    @Test fun historyUsesTheDisplayedCursorAndSurvivesForwardJoinEvenWhenTheOlderRequestIsSlower() = runTest {
        val history = CompletableDeferred<Unit>()
        db.profiles = { awaitCancellation() }
        val cursors = mutableListOf<String?>()
        db.fetch = { _, before ->
            cursors += before
            when (before) {
                null -> PostPage(rows(194, 145), "p145")
                "p101" -> { history.await(); PostPage(rows(100, 51), "p51") }
                "p51" -> PostPage(rows(50, 1), null)
                else -> error("Wrong cursor $before")
            }
        }
        val source = object : ChatSource by db.source {
            override suspend fun unread(channelId: String, after: String?) = when (after) {
                null -> rows(130, 101)
                "p130" -> rows(180, 131)
                else -> error("Wrong cursor $after")
            }
        }
        val reader = ChatController(backgroundScope, source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.open(db.first)
        reader.initialBadge("one", ChatBadge(94, 0, 100))
        runCurrent()
        val state = reader.state.value
        assertEquals("p101", state.displayed.before)
        assertEquals("p145", state.timeline.before)
        reader.loadOlder()
        reader.progress(rows(105, 101))
        assertEquals(5L, reader.state.value.positions["one"]?.seen)
        reader.loadOlder()
        runCurrent()
        reader.continueUnread()
        runCurrent()
        assertTrue(reader.state.value.locatingUnread)
        history.complete(Unit)
        runCurrent()
        val joined = reader.state.value
        assertNull(joined.unreadWindow)
        assertFalse(joined.loadingOlder)
        assertEquals(rows(194, 51), joined.timeline.posts)
        assertEquals("p51", joined.timeline.before)
        assertEquals("p101", joined.timeline.posts[joined.timeline.firstUnread(joined.unreadStart)].id)
        reader.loadOlder()
        runCurrent()
        reader.loadOlder()
        runCurrent()
        assertEquals(listOf(null, "p101", "p51"), cursors)
        assertEquals(rows(194, 1), reader.state.value.displayed.posts)
        assertNull(reader.state.value.displayed.before)
        reader.stop()
    }

    @Test fun historyErrorRetriesSeparatelyAndDoesNotOverwriteTheHeadOrReappearAfterJump() = runTest {
        db.profiles = { awaitCancellation() }
        var attempt = 0
        val delayed = CompletableDeferred<Unit>()
        db.fetch = { _, before ->
            when (before) {
                null -> PostPage(rows(200, 151), "p151")
                "p101" -> if (++attempt == 1) throw IOException() else PostPage(rows(100, 51), "p51")
                "p51" -> { delayed.await(); PostPage(rows(50, 1), null) }
                else -> error("Wrong history cursor")
            }
        }
        val source = object : ChatSource by db.source {
            override suspend fun unread(channelId: String, after: String?) = rows(140, 101)
        }
        val reader = ChatController(backgroundScope, source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.open(db.first)
        reader.initialBadge("one", ChatBadge(100, 0, 100))
        runCurrent()
        reader.loadOlder()
        runCurrent()
        assertTrue(reader.state.value.olderFailed)
        assertFalse(reader.state.value.unreadIssue)
        reader.loadOlder()
        runCurrent()
        assertFalse(reader.state.value.olderFailed)
        assertEquals(rows(140, 51), reader.state.value.displayed.posts)
        assertEquals(rows(200, 151), db.timeline("one").posts)
        reader.loadOlder()
        runCurrent()
        assertTrue(reader.state.value.loadingOlder)
        reader.latestMessages()
        delayed.complete(Unit)
        runCurrent()
        assertFalse(reader.state.value.loadingOlder)
        assertNull(reader.state.value.unreadWindow)
        assertEquals(rows(200, 151), reader.state.value.displayed.posts)
        reader.stop()
    }

    @Test fun botUpdatePreservesConcurrentHistoryAndCannotReopenAClosedUnreadWindow() = runTest {
        db.profiles = { awaitCancellation() }
        db.fetch = { _, before ->
            if (before == null) PostPage(rows(200, 151), "p151") else PostPage(rows(100, 51), "p51")
        }
        var response = CompletableDeferred<ChatPost>()
        val source = object : ChatSource by db.source {
            override suspend fun unread(channelId: String, after: String?) = rows(140, 101)
            override suspend fun post(id: String) = response.await()
        }
        val reader = ChatController(backgroundScope, source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.open(db.first)
        reader.initialBadge("one", ChatBadge(100, 0, 100))
        runCurrent()
        val target = BotActionTarget("p120", "one", BotAction("review", "Review"))
        reader.refreshCardChannel(target)
        reader.loadOlder()
        runCurrent()
        val updated = rows(120, 120).single().copy(cardsJson = """[{"text":"Done"}]""")
        response.complete(updated)
        runCurrent()
        val window = reader.state.value.displayed
        assertEquals(updated, window.posts.single { it.id == target.post })
        assertEquals("p51", window.before)
        assertEquals("p151", reader.state.value.timeline.before)
        assertEquals(90, window.posts.size)
        response = CompletableDeferred()
        reader.refreshCardChannel(target)
        runCurrent()
        reader.latestMessages()
        response.complete(updated)
        runCurrent()
        assertNull(reader.state.value.unreadWindow)
        assertEquals(rows(200, 151), reader.state.value.displayed.posts)
        reader.stop()
    }

    @Test fun channelAndReplyRewindHaveDistinctTargetsAndValidateTheMembership() = runTest {
        val channel = "c".repeat(26)
        val root = "r".repeat(26)
        val reply = "p".repeat(26)
        val team = "t".repeat(26)
        val post = ChatPost(root, channel, "peer", "Hello", 45)
        val paths = mutableListOf<String>()
        val api = MattermostUnread("fake") { request ->
            assertEquals("Bearer fake", request.header("Authorization"))
            assertEquals("POST", request.method)
            paths += request.url.encodedPath
            if (paths.size == 1) {
                val buffer = Buffer()
                request.body!!.writeTo(buffer)
                assertTrue(JSONObject(buffer.readUtf8()).getBoolean("collapsed_threads_supported"))
                """{"channel_id":"$channel","user_id":"me","msg_count_root":4,"mention_count_root":1,"last_viewed_at":44}"""
            } else ""
        }
        assertEquals(UnreadEvent("me", 44, msgCountRoot = 4, mentionCountRoot = 1), api.channel(post, "me"))
        api.thread(post.copy(id = reply, rootId = root, reply = true), team)
        assertEquals(listOf("/api/v4/users/me/posts/$root/set_unread",
            "/api/v4/users/me/teams/$team/threads/$root/set_unread/$reply"), paths)
        val invalid = MattermostUnread("fake") { """{"channel_id":"wrong","user_id":"me"}""" }
        assertTrue(runCatching { invalid.channel(post, "me") }.exceptionOrNull() is IOException)
    }
}
