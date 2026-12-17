package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ThreadFollowingTest {
    private val channel = "c".repeat(26)
    private val team = "t".repeat(26)
    private val root = "a".repeat(26)
    private val user = "u".repeat(26)
    private val post = ChatPost(root, channel, user, "Root", 1, replyCount = 2)
    private val reply = post.copy(id = "r".repeat(26), reply = true, rootId = root, replyCount = 0)
    private val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Chat", 2, teamId = team)), user)
    private val rows = mutableMapOf<String, String>()
    private val cache = object : FeatureCache {
        override suspend fun read(key: String) = rows[key]
        override suspend fun write(key: String, data: String) { rows[key] = data }
        override suspend fun remove(key: String) { rows.remove(key) }
    }
    private var expired = false
    private var reads = 0
    private var response: suspend () -> String = { throw ChatHttpException(404) }
    private val writes = mutableListOf<Request>()
    private val ok = """{"status":"OK"}"""
    private var send: suspend () -> String = { ok }
    private fun TestScope.reader() = ThreadReader(
        backgroundScope, ChatHttp { _, _ -> reads++; response() }, cache, { expired = true },
        StandardTestDispatcher(testScheduler), following = MattermostFollowing("fake") {
            writes += it
            send()
        },
    ).also { it.updateDirectory(directory) }

    @Test fun preservesOptionalServerStateOnlyForLiveRoots() {
        val raw = JSONObject().put("create_at", 5L)
        for (value in listOf(null, false, true)) {
            val parsed = raw.put("is_following", value).toPost(root, channel)
            assertEquals(value, parsed.following)
            val page = ThreadPage(listOf(ThreadEntry(parsed)))
            assertEquals(page, parseCachedThread(page.serialize(), setOf(channel), root))
        }
        assertNull(raw.put("root_id", root).toPost(reply.id, channel).following)
        assertNull(raw.put("root_id", "").put("delete_at", 10).toPost(root, channel).following)
    }

    @Test fun subscribeAndUnsubscribeTargetTheRootOnceAndRemoveItFromCachedList() = runTest {
        val reader = reader()
        reader.setFollowing(reply, true)
        reader.setFollowing(reply, true)
        assertTrue(reader.follows.value.getValue(root).pending)
        runCurrent()
        assertEquals(ThreadFollow(true), reader.follows.value[root])
        val key = "thread:list:$team"
        rows[key] = ThreadPage(listOf(ThreadEntry(post, teamId = team))).serialize()
        reader.setFollowing(post, false)
        runCurrent()
        assertEquals(ThreadFollow(false), reader.follows.value[root])
        assertTrue(parseCachedThread(rows.getValue(key), setOf(channel), null).rows.isEmpty())
        assertEquals(0, reads)
        assertEquals(listOf("PUT", "DELETE"), writes.map { it.method })
        for (call in writes) {
            assertEquals("$SERVER/api/v4/users/me/teams/$team/threads/$root/following", call.url.toString())
            assertEquals("Bearer fake", call.header("Authorization"))
        }
    }

    @Test fun newerSocketEventWinsOverDelayedRestSuccess() = runTest {
        val reader = reader()
        val gate = CompletableDeferred<Unit>()
        send = { gate.await(); ok }
        reader.setFollowing(post, true)
        runCurrent()
        reader.followEvent(root, false)
        gate.complete(Unit)
        runCurrent()
        assertEquals(ThreadFollow(false), reader.follows.value[root])
        reader.reconcileFollow(post.copy(following = false))
        assertFalse(reader.follows.value.containsKey(root))
    }

    @Test fun failedWritePreservesOldStatusAndCanBeRetried() = runTest {
        val reader = reader()
        send = { "{}" }
        reader.setFollowing(post, false)
        runCurrent()
        assertEquals(ThreadFollow(true, failed = true), reader.follows.value[root])
        send = { ok }
        reader.setFollowing(post, false)
        runCurrent()
        assertEquals(ThreadFollow(false), reader.follows.value[root])
        send = { throw ChatHttpException(401) }
        reader.setFollowing(post, true)
        runCurrent()
        assertTrue(expired)
    }

    @Test fun invalidTargetsDoNotWriteAndOnlyMissingMembershipMeansUnfollowed() = runTest {
        val reader = reader()
        reader.setFollowing(reply.copy(rootId = "../"), true)
        reader.setFollowing(post.copy(channelId = "x".repeat(26)), false)
        reader.setFollowing(post.copy(deleted = true), false)
        runCurrent()
        assertTrue(writes.isEmpty())
        response = { throw IOException() }
        reader.checkFollowing(post)
        assertNull(reader.follows.value[root])
        response = { throw ChatHttpException(404) }
        reader.checkFollowing(post)
        reader.checkFollowing(reply)
        assertEquals(2, reads)
        assertEquals(ThreadFollow(false), reader.follows.value[root])
    }

    @Test fun editingReplyUpdatesTheOpenThreadAndSavedPageWithoutTouchingRoot() = runTest {
        val reader = reader()
        val key = "thread:$channel:$root"
        rows[key] = ThreadPage(listOf(ThreadEntry(post), ThreadEntry(reply))).serialize()
        response = { throw IOException() }
        reader.open(channel, root)
        runCurrent()
        reader.updateText(channel, reply.id, "New")
        runCurrent()
        val updated = reply.copy(edited = true, text = "New")
        assertEquals(updated, reader.state.value.replies.single())
        assertEquals(post, reader.state.value.root)
        assertEquals(updated, parseCachedThread(rows.getValue(key), setOf(channel), root).rows.last().post)
    }

    @Test fun staleDetailCacheCannotUndoSubscriptionFromChannelWhileOffline() = runTest {
        val key = "thread:$channel:$root"
        rows[key] = ThreadPage(listOf(ThreadEntry(post.copy(following = false))), fetchedAt = 100).serialize()
        val reader = reader()
        response = { throw IOException() }
        reader.openFromTimeline(channel, root, Timeline(listOf(post.copy(following = true)), 50))
        runCurrent()
        assertEquals(true, reader.state.value.root?.following)
        assertEquals(true, parseCachedThread(rows.getValue(key), setOf(channel), root).rows.first().post.following)
    }

    @Test fun membershipArrivingAfterDetailStillUpdatesTheSavedRoot() = runTest {
        val gate = CompletableDeferred<Unit>()
        val raw = """{"id":"$root","channel_id":"$channel","user_id":"$user","create_at":1}"""
        val http = ChatHttp { path, _ ->
            if (path.startsWith("/posts/")) """{"order":["$root"],"posts":{"$root":$raw}}"""
            else {
                gate.await()
                """{"id":"$root","post":$raw,"last_viewed_at":0,"last_reply_at":1,"unread_replies":0}"""
            }
        }
        val reader = ThreadReader(backgroundScope, http, cache, {}, StandardTestDispatcher(testScheduler),
            following = MattermostFollowing("fake") { error("Unexpected write") })
        reader.updateDirectory(directory)
        reader.open(channel, root)
        runCurrent()
        assertNull(reader.state.value.root?.following)
        gate.complete(Unit)
        runCurrent()
        assertEquals(true, reader.state.value.root?.following)
        val page = parseCachedThread(rows.getValue("thread:$channel:$root"), setOf(channel), root)
        assertEquals(true, page.rows.first().post.following)
    }

    @Test fun editingInChannelUpdatesClosedDetailAndFollowedListBeforeOfflineReopen() = runTest {
        val detail = "thread:$channel:$root"
        val list = "thread:list:$team"
        val saved = ThreadEntry(post.copy(edited = true), teamId = team, unread = 3)
        rows[detail] = ThreadPage(listOf(saved, ThreadEntry(reply)), fetchedAt = 100).serialize()
        rows[list] = ThreadPage(listOf(saved)).serialize()
        response = { throw IOException() }
        val reader = reader()
        reader.open(channel, root)
        runCurrent()
        reader.close()
        reader.updateText(channel, root, "Revision 2")
        val edited = post.copy(text = "Revision 2", edited = true)
        reader.openFromTimeline(channel, root, Timeline(listOf(edited), fetchedAt = 20))
        runCurrent()
        assertEquals(edited, reader.state.value.root)
        assertEquals(listOf(reply), reader.state.value.replies)
        reader.close()
        reader.updateText(channel, reply.id, "Reply edit", root)
        runCurrent()
        val restarted = this.reader()
        restarted.showList(directory)
        runCurrent()
        assertEquals(saved.copy(post = edited), restarted.state.value.entries.single())
        restarted.open(channel, root)
        runCurrent()
        assertEquals(edited, restarted.state.value.root)
        assertEquals(reply.copy(text = "Reply edit", edited = true), restarted.state.value.replies.single())
    }

    @Test fun unfollowSurvivesAnotherTeamsRefreshWhenOriginIsOfflineAndWhenTailIsReattached() = runTest {
        val other = "o".repeat(26)
        val both = directory.copy(channels = directory.channels +
            directory.channels.single().copy(id = "d".repeat(26), teamId = other))
        val entries = (250 downTo 1).map {
            val id = if (it == 10) root else it.toString().padStart(26, '0')
            ThreadEntry(post.copy(id = id, createdAt = it.toLong()), teamId = team)
        }
        val key = "thread:list:$team"
        rows[key] = ThreadPage(entries).serialize()
        val head = JSONArray()
        for (item in entries.take(200)) {
            val raw = JSONObject().put("id", item.post.id).put("channel_id", channel)
                .put("create_at", item.post.createdAt).put("user_id", user)
            head.put(JSONObject().put("id", item.post.id).put("post", raw))
        }
        var offline = false
        val http = ChatHttp { path, _ ->
            if (path.contains("/$other/")) """{"threads":[]}"""
            else if (offline) throw IOException()
            else JSONObject().put("threads", head).toString()
        }
        val reader = ThreadReader(backgroundScope, http, cache, {}, StandardTestDispatcher(testScheduler))
        reader.showList(both)
        runCurrent()
        assertEquals(250, reader.state.value.entries.size)
        offline = true
        reader.followEvent(root, false)
        runCurrent()
        assertEquals(249, reader.state.value.entries.size)
        assertTrue(reader.state.value.entries.none { it.post.id == root })
        offline = false
        reader.refresh()
        runCurrent()
        assertEquals(249, reader.state.value.entries.size)
        val saved = parseCachedThread(rows.getValue(key), setOf(channel), null)
        assertEquals(249, saved.rows.size)
        assertTrue(saved.rows.none { it.post.id == root })
    }
}
