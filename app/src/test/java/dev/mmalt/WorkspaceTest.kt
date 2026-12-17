package dev.mmalt

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceTest {
    private val a = "a".repeat(26)
    private val b = "b".repeat(26)
    private val me = "m".repeat(26)
    private val channel = ChatChannel("c".repeat(26), ChannelKind.Public, "common", 3,
        teamName = "alpha", teamSlug = "projects", teamId = a)
    private val other = channel.copy(id = "d".repeat(26), teamName = "Beta", teamSlug = "beta", teamId = b)
    private val dm = ChatChannel("p".repeat(26), ChannelKind.Direct, "DM", 2)
    private val directory = Directory(listOf(other, channel, dm), me, 123)
    private val rows = mutableMapOf<String, String>()
    private val cache = object : FeatureCache {
        override suspend fun read(key: String) = rows[key]
        override suspend fun write(key: String, data: String) { rows[key] = data }
        override suspend fun remove(key: String) { rows.remove(key) }
    }

    @Test fun teamOnlyTotalsSurviveOfflineAndSwitchWithoutMixingSharedDirects() = runTest {
        val calls = mutableListOf<String>()
        var offline = false
        val http = ChatHttp { path, body ->
            assertNull(body)
            calls += path
            if (offline) throw IOException()
            JSONObject().put("total_unread_threads", if (a in path) 8 else 3)
                .put("total_unread_mentions", 1).toString()
        }
        val io = StandardTestDispatcher(testScheduler)
        fun reader() = WorkspaceReader(this, http, cache, { fail() }, io).also {
            it.resume()
            it.updateDirectory(directory)
        }
        val first = reader()
        advanceUntilIdle()
        assertEquals(a, first.state.value.selected)
        assertEquals(ChatBadge(8, 1), first.state.value.threads)
        assertEquals(listOf("/users/me/teams/$a/threads?totalsOnly=true&unread=true"), calls)
        first.select(b)
        assertEquals(ChatBadge(), first.state.value.threads)
        assertEquals(listOf(other, dm), directory.inWorkspace(b).channels)
        assertEquals(listOf(channel, dm), directory.inWorkspace(a).channels)
        advanceUntilIdle()
        assertEquals(ChatBadge(3, 1), first.state.value.threads)
        first.pause()
        offline = true
        val second = reader()
        advanceUntilIdle()
        assertEquals(b, second.state.value.selected)
        assertEquals(ChatBadge(3, 1), second.state.value.threads)
        second.updateDirectory(directory.inWorkspace(a))
        advanceUntilIdle()
        assertEquals(a, second.state.value.selected)
        assertEquals(ChatBadge(8, 1), second.state.value.threads)
    }

    @Test fun burstDoesNotFetchThreadsAndSwitchIgnoresStaleResponses() = runTest {
        val calls = mutableListOf<String>()
        val http = ChatHttp { path, _ ->
            calls += path
            if (a in path) kotlinx.coroutines.awaitCancellation()
            """{"total_unread_threads":21,"total_unread_mentions":5}"""
        }
        val reader = WorkspaceReader(this, http, cache, { fail() }, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        reader.resume()
        runCurrent()
        reader.select(b)
        runCurrent()
        repeat(25) { reader.refresh(coalesce = true) }
        advanceUntilIdle()
        assertEquals(3, calls.size)
        assertEquals(b, reader.state.value.selected)
        assertEquals(ChatBadge(21, 5), reader.state.value.threads)
        reader.pause()
        reader.refresh()
        advanceUntilIdle()
        assertEquals(3, calls.size)
    }

    @Test fun threadListRequestsOnlySelectedWorkspace() = runTest {
        val calls = mutableListOf<String>()
        val reader = ThreadReader(this, ChatHttp { path, _ ->
            calls += path
            """{"threads":[]}"""
        }, cache, { fail() }, StandardTestDispatcher(testScheduler))
        reader.showList(directory, b)
        advanceUntilIdle()
        assertTrue(calls.single().contains("/teams/$b/threads?"))
    }

    @Test fun directLinksUseSelectedTeamAndExplicitTeamOrOriginWins() {
        val one = channel.copy(slug = "news")
        val two = other.copy(slug = "news")
        val all = directory.copy(channels = listOf(one, two, dm))
        assertEquals(two, all.destination(ChatLink.Channel("news"), dm.id, b))
        assertEquals(one, all.destination(ChatLink.Channel("news"), one.id, b))
        assertEquals(one, all.destination(ChatLink.Channel("news", "projects"), dm.id, b))
        assertNull(all.destination(ChatLink.Channel("news"), dm.id))
        assertNull(all.destination(ChatLink.Channel("news"), dm.id, ""))
        assertNull(all.destination(ChatLink.Channel("news"), dm.id, "no-longer-available"))
        assertEquals(one, all.inWorkspace(a).destination(ChatLink.Channel("news"), dm.id))
    }

    @Test fun freshTeamNamesAndEarlyTapDoNotLoseCachedSelectionOrBadges() = runTest {
        val saved = JSONObject().put("selected", b)
            .put(a, JSONObject().put("unread", 6)).put(b, JSONObject().put("unread", 7))
        val io = StandardTestDispatcher(testScheduler)
        for (tap in listOf(false, true)) {
            rows["workspace:$me"] = saved.toString()
            val calls = mutableListOf<String>()
            val reader = WorkspaceReader(this, ChatHttp { path, _ ->
                calls += path
                throw IOException()
            }, cache, { fail() }, io)
            reader.updateDirectory(directory)
            reader.resume()
            reader.updateDirectory(directory.copy(channels = listOf(channel, other.copy(teamName = "Updated"), dm)))
            if (tap) reader.select(a)
            reader.refresh(coalesce = true)
            advanceUntilIdle()
            val expected = if (tap) a else b
            assertEquals(expected, reader.state.value.selected)
            assertEquals(if (tap) 6L else 7L, reader.state.value.threads.unread)
            assertEquals(expected, JSONObject(rows.getValue("workspace:$me")).getString("selected"))
            assertTrue(calls.single().contains("/teams/$expected/"))
        }
    }

    @Test fun keepsThreeMostRecentDistinctParticipantsAndOnlyLinkedFiles() {
        val id = "g".repeat(26)
        val image = "i".repeat(26)
        val data = JSONObject().put("user_id", me).put("create_at", 100).put("reply_count", 18)
            .put("participants", JSONArray(listOf(a, b, id, "bad", a, me).map { JSONObject().put("id", it) }))
            .put("file_ids", JSONArray(listOf(image, b)))
            .put("metadata", JSONObject().put("files", JSONArray()
                .put(JSONObject().put("id", b).put("name", "x.pdf").put("size", 50).put("mime_type", "application/pdf").put("has_preview_image", true))
                .put(JSONObject().put("id", image).put("mime_type", "image/jpeg"))
                .put(JSONObject().put("id", a).put("name", "unrelated.txt"))))
        val post = data.toPost(id, channel.id)
        assertEquals(listOf(me, a, id), post.participantIds)
        assertEquals(4, post.participantCount)
        assertEquals(listOf(image), post.imageIds)
        assertEquals(listOf(Attachment(b, "x.pdf", 50)), post.files)
        val page = ThreadPage(listOf(ThreadEntry(post)))
        assertEquals(page, parseCachedThread(page.serialize(), setOf(channel.id), null))
        val hidden = data.put("type", "burn_on_read").toPost(id, channel.id)
        assertTrue(hidden.files.isEmpty() && hidden.imageIds.isEmpty() && hidden.participantIds.isEmpty())
    }
}
