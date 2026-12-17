package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ThreadReaderTest {
    private val channel = "c".repeat(26)
    private val team = "t".repeat(26)
    private val root = "a".repeat(26)
    private val user = "u".repeat(26)
    private val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Channel", 1, teamId = team)), user, 1)
    private val original = ChatPost(root, channel, user, "Original", 1)
    private val rows = mutableMapOf<String, String>()
    private val cache = object : FeatureCache {
        override suspend fun read(key: String) = rows[key]
        override suspend fun write(key: String, data: String) { rows[key] = data }
        override suspend fun remove(key: String) { rows.remove(key) }
    }
    private var expired = false
    private var totalRefreshes = 0
    private var network: suspend (String) -> String = { throw IOException() }
    private val calls = mutableListOf<String>()

    private fun TestScope.reader(receipts: ReadReceipts? = null, storage: FeatureCache = cache): ThreadReader {
        val http = ChatHttp { path, body ->
            assertNull(body)
            calls += path
            network(path)
        }
        return ThreadReader(backgroundScope, http, storage, { expired = true }, StandardTestDispatcher(testScheduler), receipts,
            onTotalsChanged = { totalRefreshes++ })
            .also { it.updateDirectory(directory) }
    }

    private fun id(index: Int) = index.toString().padStart(26, '0')
    private fun raw(id: String, parent: String = "", timestamp: Long = 1L): JSONObject = JSONObject()
        .put("id", id).put("channel_id", channel).put("user_id", user).put("root_id", parent)
        .put("create_at", timestamp).put("message", "Body-$id").put("props", JSONObject().put("private", "omitted"))

    private fun detail(vararg replies: Int, more: Boolean = false): String {
        val posts = JSONObject().put(root, raw(root))
        val order = JSONArray().put(root)
        for (index in replies) {
            posts.put(id(index), raw(id(index), root, index.toLong()))
            order.put(id(index))
        }
        return JSONObject().put("order", order).put("posts", posts).put("has_next", more).toString()
    }

    private val marked = mutableListOf<Triple<String, String, Long>>()
    private val tracking = object : ReadReceipts {
        override suspend fun channel(channelId: String): Long = error("A thread must not mark its channel")
        override suspend fun thread(teamId: String, rootId: String, through: Long) {
            marked += Triple(teamId, rootId, through)
        }
    }

    private fun membership(viewed: Long, unread: Int, latest: Long = 5) = JSONObject()
        .put("post", raw(root)).put("id", root).put("last_viewed_at", viewed)
        .put("unread_replies", unread).put("unread_mentions", if (unread > 0) 1 else 0)
        .put("last_reply_at", latest)

    @Test fun focusedSearchHitSurvivesOfflineAndPartialPagesWithoutPollutingTheCursor() = runTest {
        val hit = ChatPost(id(2), channel, user, "Known text", 2, reply = true, rootId = root)
        val key = "thread:$channel:$root"
        val recent = hit.copy(id = id(5), text = "Recent", createdAt = 5)
        rows[key] = ThreadPage(listOf(ThreadEntry(original), ThreadEntry(recent)), fetchedAt = 10).serialize()
        val reader = reader(tracking)
        reader.openFromTimeline(channel, root, Timeline(listOf(hit), 20, names = mapOf(user to "Known")), focusReply = hit.id)
        runCurrent()
        assertEquals(SyncIssue.Offline, reader.state.value.issue)
        assertEquals(listOf(hit), reader.state.value.replies)
        reader.updateDirectory(directory.copy(channels = directory.channels + directory.channels.single().copy(id = id(10))))
        runCurrent()
        assertEquals(listOf(hit), reader.state.value.replies)

        network = { path -> if ("fromPost=" in path) throw IOException() else detail(5, 4, more = true) }
        reader.refresh()
        runCurrent()
        assertEquals(SyncIssue.Offline, reader.state.value.issue)
        assertEquals(listOf(hit), reader.state.value.replies)
        assertEquals("Known", reader.state.value.names[user])
        val saved = parseCachedThread(rows.getValue(key), setOf(channel), root)
        assertEquals(listOf(root, id(5), id(4)), saved.rows.map { it.post.id })
        assertEquals(id(4), saved.next)

        network = { path -> if ("fromPost=" in path) detail(3, 2) else detail(5, 4, more = true) }
        reader.refresh()
        runCurrent()
        assertTrue(calls.last().contains("fromPost=${id(4)}"))
        assertEquals(listOf(id(2), id(3), id(4), id(5)), reader.state.value.replies.map { it.id })
        assertEquals("Body-${hit.id}", reader.state.value.replies.first().text)
        assertNull(reader.state.value.issue)
        assertNull(reader.state.value.readThrough)
        assertTrue(marked.isEmpty())
    }

    @Test fun newerFocusedReplyWinsOverCacheButIsClearedOnDeletionOrDenial() = runTest {
        val hit = ChatPost(id(2), channel, user, "Edited", 2, reply = true, rootId = root)
        val key = "thread:$channel:$root"
        rows[key] = ThreadPage(listOf(ThreadEntry(original), ThreadEntry(hit.copy(text = "Old"))), fetchedAt = 10).serialize()
        val reader = reader()
        reader.openFromTimeline(channel, root, Timeline(listOf(hit), 20), focusReply = hit.id)
        runCurrent()
        assertEquals(hit, reader.state.value.replies.single())
        assertEquals(root, reader.state.value.root?.id)
        network = { detail(6, 5) }
        reader.refresh()
        runCurrent()
        assertEquals(SyncIssue.Missing, reader.state.value.issue)
        assertEquals(listOf(id(5), id(6)), reader.state.value.replies.map { it.id })

        network = { throw ChatHttpException(403) }
        reader.openFromTimeline(channel, root, Timeline(listOf(hit), 20), focusReply = hit.id)
        runCurrent()
        assertEquals(SyncIssue.NoAccess, reader.state.value.issue)
        assertNull(reader.state.value.root)
        assertTrue(reader.state.value.replies.isEmpty())
        assertFalse(key in rows)
    }

    @Test fun marksOnlyFreshVisibleFollowedThreadAndPatchesListWithoutMarkingTheChannel() = runTest {
        network = { path ->
            val status = if (marked.isEmpty()) membership(3, 2) else membership(marked.single().third, 0)
            when {
                path.contains("threads?") -> JSONObject().put("threads", JSONArray().put(status)).toString()
                path == "/users/me/teams/$team/threads/$root" -> status.toString()
                else -> detail(5, 4, 3, 2)
            }
        }
        val reader = reader(tracking)
        reader.showList(directory)
        runCurrent()
        reader.read(root)
        assertTrue(marked.isEmpty())
        reader.open(channel, root)
        runCurrent()
        assertEquals(id(4), reader.state.value.firstUnreadId)
        assertEquals(5L, reader.state.value.readThrough)
        reader.visibleRows(2..3)
        reader.read(root)
        runCurrent()
        assertTrue(marked.isEmpty())
        reader.visibleRows(0..2)
        reader.read(root)
        reader.read(root)
        runCurrent()
        assertEquals(listOf(Triple(team, root, 6L)), marked)
        assertNull(reader.state.value.readThrough)
        network = { throw IOException() }
        reader.showList(directory)
        runCurrent()
        val saved = reader.state.value.entries.single()
        assertEquals(0, saved.unread)
        assertEquals(0, saved.mentions)
        assertEquals(6L, saved.viewedAt)
    }

    @Test fun completeEditedReplyCanAcknowledgeItsExactEditButNotAnUnknownLaterActivity() = runTest {
        var activity = 10L
        val edited = JSONObject(detail(5))
        edited.getJSONObject("posts").getJSONObject(id(5)).put("edit_at", 9L).put("message", "Thanks!")
        network = { path ->
            when {
                path.startsWith("/posts/") -> edited.toString()
                marked.isEmpty() -> membership(6, 1, activity).put("reply_count", 1).toString()
                else -> membership(9, 0, activity).put("reply_count", 1).toString()
            }
        }
        val reader = reader(tracking)
        reader.open(channel, root)
        runCurrent()
        assertNull(reader.state.value.readThrough)
        activity = 9L
        reader.refresh()
        runCurrent()
        assertEquals(id(5), reader.state.value.firstUnreadId)
        reader.read(root)
        assertTrue(marked.isEmpty())
        reader.visibleRows(0..0)
        reader.read(root)
        runCurrent()
        assertEquals(listOf(Triple(team, root, 9L)), marked)
    }

    // Both bot cards have been replaced with text. The older reply was edited last.
    private fun editedPair(tied: Boolean = false, more: Boolean = false): String {
        val data = JSONObject(detail(5, 4, more = more))
        val posts = data.getJSONObject("posts")
        posts.getJSONObject(root).put("reply_count", 2)
        posts.getJSONObject(id(4)).put("create_at", if (tied) 5L else 4L)
            .put("edit_at", 9L).put("message", "First action accepted")
        posts.getJSONObject(id(5)).put("edit_at", 8L).put("message", "Second action accepted")
        return data.toString()
    }

    private fun mentionOnly(viewed: Long, count: Int = 2, latest: Long = 5L) =
        membership(viewed, 0, latest).put("reply_count", count).put("unread_mentions", 1)

    private fun directDirectory(): Directory {
        val source = directory.channels.single()
        return directory.copy(channels = listOf(
            source.copy(teamId = "", kind = ChannelKind.Direct), source.copy(id = id(88)),
        ))
    }

    // In a DM every incoming reply counts as a mention, including the exact read millisecond.
    private fun directStatus(vararg incoming: Long): JSONObject {
        val viewed = marked.lastOrNull()?.third ?: 5L
        return membership(viewed, incoming.count { it > viewed }, incoming.max())
            .put("reply_count", incoming.size).put("unread_mentions", incoming.count { it >= viewed })
    }

    @Test fun residualDmMentionWithoutEditsClearsOnlyAfterFullExposureAndStaysClearOnRefresh() = runTest {
        var confirmed = false
        network = { path ->
            val status = directStatus(4, 5)
            when {
                path.contains("threads?") -> JSONObject().put("threads", JSONArray().put(status)).toString()
                path.startsWith("/posts/") -> detail(5, 4)
                else -> {
                    if (marked.isNotEmpty()) confirmed = true
                    status.toString()
                }
            }
        }
        val reader = reader(tracking)
        reader.showList(directDirectory())
        runCurrent()
        val row = reader.state.value.entries.single()
        assertEquals(0, row.unread)
        assertEquals(1, row.mentions)
        reader.open(channel, root)
        runCurrent()
        reader.visibleRows(0..0)
        reader.read(root)
        runCurrent()
        assertTrue(marked.isEmpty())
        reader.visibleRows(0..1)
        reader.read(root)
        runCurrent()
        assertEquals(listOf(Triple(team, root, 6L)), marked)
        assertTrue(confirmed)
        assertFalse(reader.state.value.readFailed)
        reader.showList(directDirectory())
        runCurrent()
        assertEquals(0, reader.state.value.entries.single().mentions)
        assertEquals(6L, reader.state.value.entries.single().viewedAt)
    }

    @Test fun residualMentionWaitsForCompleteHistoryAndAllVisibleRepliesAfterPaging() = runTest {
        network = { path ->
            when {
                "fromPost=" in path -> detail(4)
                path.startsWith("/posts/") -> detail(5, more = true)
                else -> directStatus(4, 5).toString()
            }
        }
        val reader = reader(tracking)
        reader.open(channel, root)
        runCurrent()
        assertNull(reader.state.value.readThrough)
        reader.loadMore()
        runCurrent()
        assertFalse(reader.state.value.hasMore)
        assertEquals(5L, reader.state.value.readThrough)
        reader.visibleRows(1..1)
        reader.read(root)
        runCurrent()
        assertTrue(marked.isEmpty())
        reader.visibleRows(0..0)
        reader.read(root)
        runCurrent()
        assertEquals(listOf(Triple(team, root, 6L)), marked)
        assertFalse(reader.state.value.readFailed)
    }

    @Test fun manualReadAfterDesktopClearedMentionRefreshesTotalsWithoutAnotherWrite() = runTest {
        network = { path ->
            if (path.contains("threads?")) JSONObject().put("threads", JSONArray().put(directStatus(4, 5))).toString()
            else membership(8, 0).put("reply_count", 2).toString()
        }
        val reader = reader(tracking)
        reader.showList(directDirectory())
        runCurrent()
        reader.markRead(reader.state.value.entries.single())
        runCurrent()
        assertTrue(marked.isEmpty())
        assertEquals(1, totalRefreshes)
        assertEquals(0, reader.state.value.entries.single().mentions)
        assertEquals(8L, reader.state.value.entries.single().viewedAt)
    }

    @Test fun manualDmReadKeepsTheReplyArrivingDuringTheWriteOnlineAndOffline() = runTest {
        network = { path ->
            val status = if (marked.isEmpty()) directStatus(4, 5) else directStatus(4, 5, 8)
            if (path.contains("threads?")) JSONObject().put("threads", JSONArray().put(status)).toString()
            else status.toString()
        }
        val reader = reader(tracking)
        reader.showList(directDirectory())
        runCurrent()
        reader.markRead(reader.state.value.entries.single())
        runCurrent()
        assertEquals(listOf(Triple(team, root, 6L)), marked)
        val row = reader.state.value.entries.single()
        assertEquals(8L, row.activity)
        assertEquals(6L, row.viewedAt)
        assertEquals(3, row.post.replyCount)
        assertEquals(1, row.unread)
        assertEquals(1, row.mentions)
        assertFalse(reader.state.value.readFailed)
        network = { throw IOException() }
        reader.showList(directDirectory())
        runCurrent()
        assertEquals(row, reader.state.value.entries.single())
    }

    @Test fun manualDmReadCannotInventAZeroIfConfirmationFails() = runTest {
        network = { path ->
            when {
                path.contains("threads?") -> JSONObject().put("threads", JSONArray().put(directStatus(4, 5))).toString()
                marked.isEmpty() -> directStatus(4, 5).toString()
                else -> throw IOException()
            }
        }
        val reader = reader(tracking)
        reader.showList(directDirectory())
        runCurrent()
        reader.markRead(reader.state.value.entries.single())
        runCurrent()
        assertEquals(listOf(Triple(team, root, 6L)), marked)
        assertTrue(reader.state.value.readFailed)
        assertEquals(1, reader.state.value.entries.single().mentions)
        network = { throw IOException() }
        reader.showList(directDirectory())
        runCurrent()
        assertEquals(1, reader.state.value.entries.single().mentions)
    }

    @Test fun mentionOnlyAtLastViewedTimeNeedsBothTiedEditedRepliesAndConfirmsTheServerResult() = runTest {
        val status = mentionOnly(5)
        var before = 0
        var after = 0
        network = { path ->
            when {
                path.contains("threads?") -> JSONObject().put("threads", JSONArray().put(status)).toString()
                path.startsWith("/posts/") -> editedPair(tied = true)
                marked.isEmpty() -> { before++; status.toString() }
                else -> { after++; membership(9, 0).put("reply_count", 2).toString() }
            }
        }
        val reader = reader(tracking)
        reader.showList(directory)
        runCurrent()
        val row = reader.state.value.entries.single()
        assertEquals(0, row.unread)
        assertEquals(1, row.mentions)
        reader.open(channel, root)
        runCurrent()
        assertEquals(5L, reader.state.value.readThrough)
        reader.visibleRows(0..0)
        reader.read(root)
        runCurrent()
        assertTrue(marked.isEmpty())
        reader.visibleRows(0..1)
        reader.read(root)
        reader.read(root)
        runCurrent()
        assertEquals(listOf(Triple(team, root, 9L)), marked)
        assertTrue(before >= 2)
        assertTrue(after > 0)
        assertNull(reader.state.value.readThrough)
        network = { throw IOException() }
        reader.showList(directory)
        runCurrent()
        val cached = reader.state.value.entries.single()
        assertEquals(0, cached.mentions)
        assertEquals(9L, cached.viewedAt)
    }

    @Test fun editedPairNeverRewindsANewerDesktopCursorEvenForTheFirstVisibleReply() = runTest {
        network = { path ->
            when {
                path.startsWith("/posts/") -> editedPair()
                marked.isEmpty() -> mentionOnly(20).toString()
                else -> membership(20, 0).put("reply_count", 2).toString()
            }
        }
        val reader = reader(tracking)
        reader.open(channel, root)
        runCurrent()
        reader.visibleRows(1..1)
        reader.read(root)
        runCurrent()
        assertTrue(marked.isEmpty())
        reader.visibleRows(0..1)
        reader.read(root)
        runCurrent()
        assertEquals(listOf(Triple(team, root, 20L)), marked)
    }

    @Test fun changedReplyCountAtTheSameMillisecondBlocksAcknowledgingAnUnseenThirdReply() = runTest {
        var count = 2
        network = { path ->
            if (path.startsWith("/posts/")) editedPair(tied = true)
            else mentionOnly(5, count).toString()
        }
        val reader = reader(tracking)
        reader.open(channel, root)
        runCurrent()
        assertEquals(5L, reader.state.value.readThrough)
        count = 3
        reader.visibleRows(0..1)
        reader.read(root)
        runCurrent()
        assertTrue(marked.isEmpty())
    }

    @Test fun mentionClearedOnDesktopWhileViewingEditedRepliesNeedsNoWrite() = runTest {
        var cleared = false
        network = { path ->
            when {
                path.startsWith("/posts/") -> editedPair()
                cleared -> membership(30, 0).put("reply_count", 2).toString()
                else -> mentionOnly(5).toString()
            }
        }
        val reader = reader(tracking)
        reader.open(channel, root)
        runCurrent()
        assertEquals(5L, reader.state.value.readThrough)
        cleared = true
        reader.visibleRows(0..1)
        reader.read(root)
        runCurrent()
        assertTrue(marked.isEmpty())
    }

    @Test fun incompleteHistoryAndUnexplainedNewerActivityCannotClearAnEditedMention() = runTest {
        var incomplete = true
        network = { path ->
            when {
                "fromPost=" in path -> throw IOException()
                path.startsWith("/posts/") -> editedPair(more = incomplete)
                incomplete -> mentionOnly(5).toString()
                else -> mentionOnly(5, latest = 10).toString()
            }
        }
        val reader = reader(tracking)
        reader.open(channel, root)
        runCurrent()
        assertTrue(reader.state.value.hasMore)
        reader.visibleRows(0..1)
        reader.read(root)
        runCurrent()
        assertTrue(marked.isEmpty())
        incomplete = false
        reader.refresh()
        runCurrent()
        assertFalse(reader.state.value.hasMore)
        reader.visibleRows(0..1)
        reader.read(root)
        runCurrent()
        assertTrue(marked.isEmpty())
    }

    @Test fun aNewMentionArrivingDuringTheEditedReceiptSurvivesInTheOfflineList() = runTest {
        network = { path ->
            when {
                path.contains("threads?") -> JSONObject().put("threads", JSONArray().put(mentionOnly(5))).toString()
                path.startsWith("/posts/") -> editedPair()
                marked.isEmpty() -> mentionOnly(5).toString()
                else -> membership(9, 1, latest = 12).put("reply_count", 3).toString()
            }
        }
        val reader = reader(tracking)
        reader.showList(directory)
        runCurrent()
        reader.open(channel, root)
        runCurrent()
        reader.visibleRows(0..1)
        reader.read(root)
        runCurrent()
        assertEquals(listOf(Triple(team, root, 9L)), marked)
        network = { throw IOException() }
        reader.showList(directory)
        runCurrent()
        val cached = reader.state.value.entries.single()
        assertEquals(12L, cached.activity)
        assertEquals(3, cached.post.replyCount)
        assertEquals(9L, cached.viewedAt)
        assertEquals(1, cached.unread)
        assertEquals(1, cached.mentions)
    }

    @Test fun newerViewedTimeAloneDoesNotProveAnEditedMentionWasCleared() = runTest {
        network = { path ->
            if (path.startsWith("/posts/")) editedPair()
            else mentionOnly(if (marked.isEmpty()) 5 else 9).toString()
        }
        val reader = reader(tracking)
        reader.open(channel, root)
        runCurrent()
        reader.visibleRows(0..1)
        reader.read(root)
        runCurrent()
        assertEquals(1, marked.size)
        assertTrue(reader.state.value.readFailed)
    }

    @Test fun editingTheEarlierReplyDuringPreflightRequiresSeeingItsNewText() = runTest {
        val oldCheck = CompletableDeferred<Unit>()
        var changed = false
        var holdNextCheck = false
        network = { path ->
            when {
                path.startsWith("/posts/") -> {
                    val page = JSONObject(editedPair())
                    if (changed) page.getJSONObject("posts").getJSONObject(id(4))
                        .put("edit_at", 11L).put("message", "New result")
                    page.toString()
                }
                holdNextCheck -> {
                    holdNextCheck = false
                    oldCheck.await()
                    mentionOnly(5).toString()
                }
                marked.isEmpty() -> mentionOnly(5).toString()
                else -> membership(11, 0).put("reply_count", 2).toString()
            }
        }
        val reader = reader(tracking)
        reader.open(channel, root)
        runCurrent()
        holdNextCheck = true
        reader.visibleRows(0..1)
        reader.read(root)
        runCurrent()
        assertFalse(holdNextCheck)
        changed = true
        reader.visibleRows(IntRange.EMPTY)
        reader.refresh()
        runCurrent()
        assertEquals("New result", reader.state.value.replies.first().text)
        reader.visibleRows(0..0)
        reader.read(root)
        oldCheck.complete(Unit)
        runCurrent()
        assertTrue(marked.isEmpty())
        reader.visibleRows(0..1)
        reader.read(root)
        runCurrent()
        assertEquals(listOf(Triple(team, root, 11L)), marked)
    }

    @Test fun staleCountRequiresOneEditedReplyAndFullHistory() {
        val entry = ThreadEntry(original.copy(replyCount = 1), activity = 5, unread = 2, viewedAt = 2)
        val reply = original.copy(id = id(5), edited = true, reply = true, createdAt = 5, rootId = root)
        assertEquals(2L, entry.readCursor(listOf(reply), true, 9))
        assertNull(entry.readCursor(listOf(reply), false, 9))
        assertNull(entry.readCursor(listOf(reply.copy(edited = false)), true, 9))
        assertNull(entry.copy(post = original.copy(replyCount = 2)).readCursor(listOf(reply), true, 9))
    }

    @Test fun listActionChecksTheCurrentThreadBeforeMarkingAndPatchesTheOfflineList() = runTest {
        var latest = 6L
        network = { path ->
            when {
                path.contains("threads?") -> JSONObject().put("threads", JSONArray().put(membership(3, 2))).toString()
                marked.isEmpty() -> membership(3, 2, latest).toString()
                else -> membership(marked.single().third, 0, latest).toString()
            }
        }
        val reader = reader(tracking)
        reader.showList(directory)
        runCurrent()
        val row = reader.state.value.entries.single()
        reader.markRead(row)
        runCurrent()
        assertTrue(marked.isEmpty())
        latest = 5L
        reader.markRead(row)
        reader.markRead(row)
        runCurrent()
        assertEquals(listOf(Triple(team, root, 6L)), marked)
        assertEquals(0, reader.state.value.entries.single().unread)
        network = { throw IOException() }
        reader.showList(directory)
        runCurrent()
        assertEquals(0, reader.state.value.entries.single().mentions)
    }

    @Test fun markReadDuringARefreshDoesNotDropANewThread() = runTest {
        val response = CompletableDeferred<Unit>()
        var requests = 0
        val unread = membership(3, 2).put("unread_mentions", 0)
        network = { path ->
            if (path.contains("threads?")) {
                val number = ++requests
                if (number == 2) response.await()
                val entries = JSONArray().put(if (number < 3) unread else membership(5, 0))
                if (number >= 2) entries.put(membership(0, 1, 9).put("post", raw(id(9))).put("id", id(9)))
                JSONObject().put("threads", entries).toString()
            } else if (marked.isEmpty()) unread.toString() else membership(5, 0).toString()
        }
        val reader = reader(tracking)
        reader.showList(directory)
        runCurrent()
        reader.refresh()
        runCurrent()
        reader.markRead(reader.state.value.entries.single())
        runCurrent()
        response.complete(Unit)
        runCurrent()
        assertEquals(listOf(Triple(team, root, 5L)), marked)
        assertEquals(3, requests)
        assertEquals(listOf(id(9), root), reader.state.value.entries.map { it.post.id })
        assertEquals(0, reader.state.value.entries.last().unread)
    }

    @Test fun partialViewsRequireContinuousCoverageAndKeepRemainingUnreadAndMentions() = runTest {
        val reader = reader(tracking)
        network = { path ->
            val viewed = marked.lastOrNull()?.third ?: 1L
            val status = membership(viewed, (5 - viewed).coerceAtLeast(0).toInt())
            when {
                path.contains("threads?") -> JSONObject().put("threads", JSONArray().put(status)).toString()
                path.startsWith("/users/") -> status.toString()
                else -> detail(5, 4, 3, 2)
            }
        }
        reader.showList(directory)
        runCurrent()
        reader.open(channel, root)
        runCurrent()
        reader.visibleRows(0..0)
        reader.read(root)
        runCurrent()
        assertTrue(marked.isEmpty())
        reader.visibleRows(2..3)
        reader.read(root)
        runCurrent()
        assertEquals(listOf(Triple(team, root, 3L)), marked)
        val status = parseCachedThread(rows.getValue("thread:list:$team"), setOf(channel), null).rows.single()
        assertEquals(2, status.unread)
        assertEquals(1, status.mentions)
        reader.close()
        reader.open(channel, root)
        runCurrent()
        assertEquals(id(4), reader.state.value.firstUnreadId)
        reader.visibleRows(0..1)
        reader.read(root)
        runCurrent()
        assertEquals(listOf(3L, 6L), marked.map { it.third })
    }

    @Test fun exposureRequiresWholeReplyAndDoesNotSplitTimestampTies() {
        val exposure = ThreadExposure()
        assertFalse(exposure.visible("long", 300, 120, 0, 120))
        assertFalse(exposure.visible("long", 300, 120, 180, 300))
        assertFalse(exposure.visible("long", 300, 120, 100, 220))
        assertTrue(exposure.visible("long", 300, 120, 180, 300))
        assertFalse(exposure.visible("short", 80, 120, 1, 121))
        assertTrue(exposure.visible("short", 80, 120, -20, 100))
        val replies = listOf(original, original.copy(id = "second"))
        assertNull(threadProgress(replies, 0, setOf(root)))
        assertEquals(1L, threadProgress(replies, 0, setOf(root, "second")))
    }

    @Test fun linkedReplyOnOlderPageDoesNotAcknowledgeTheThreadEvenAfterRefresh() = runTest {
        val reader = reader(tracking)
        network = { path ->
            assertTrue(path.startsWith("/posts/"))
            if (path.contains("&fromPost=")) detail(3, 2) else detail(5, 4, more = true)
        }
        reader.openReply(channel, root, id(2))
        runCurrent()
        assertEquals(id(2), reader.state.value.replies.first().id)
        assertEquals(id(2), reader.state.value.focusReply)
        reader.refresh()
        runCurrent()
        reader.visibleRows(0..3)
        reader.read(root)
        runCurrent()
        assertNull(reader.state.value.readThrough)
        assertTrue(marked.isEmpty())
        reader.openReply(channel, root, id(99))
        runCurrent()
        assertEquals(SyncIssue.Missing, reader.state.value.issue)
    }

    @Test fun freshMembershipCheckDoesNotRewindDesktopOrAcknowledgeAfterUnfollow() = runTest {
        val reader = reader(tracking)
        network = { if (it.startsWith("/users/")) membership(3, 2).toString() else detail(5, 4) }
        reader.open(channel, root)
        runCurrent()
        reader.visibleRows(0..1)
        network = { membership(100, 0).toString() }
        reader.read(root)
        runCurrent()
        assertNull(reader.state.value.readThrough)
        assertTrue(marked.isEmpty())
        network = { if (it.startsWith("/users/")) throw ChatHttpException(404) else detail(5, 4) }
        reader.refresh()
        runCurrent()
        reader.read(root)
        runCurrent()
        assertEquals(2, reader.state.value.replies.size)
        assertNull(reader.state.value.readThrough)
        assertTrue(marked.isEmpty())
    }

    @Test fun cachedThreadAndBackgroundingMidPreflightDoNotMarkAnything() = runTest {
        val reader = reader(tracking)
        network = { if (it.startsWith("/users/")) membership(3, 2).toString() else detail(5, 4) }
        reader.open(channel, root)
        runCurrent()
        reader.visibleRows(0..1)
        val block = CompletableDeferred<Unit>()
        network = { block.await(); membership(3, 2).toString() }
        reader.read(root)
        runCurrent()
        reader.pause()
        block.complete(Unit)
        runCurrent()
        assertTrue(marked.isEmpty())
        network = { if (it.startsWith("/users/")) membership(3, 2).toString() else throw IOException() }
        reader.open(channel, root)
        runCurrent()
        assertEquals(2, reader.state.value.replies.size)
        assertNull(reader.state.value.readThrough)
        reader.visibleRows(0..1)
        reader.read(root)
        runCurrent()
        assertTrue(marked.isEmpty())
    }

    @Test fun unreadBeyondFirstPageLoadsBoundaryAndUsesFirstWorkspaceForTeamlessChat() = runTest {
        val reader = reader(tracking)
        val dm = directory.channels.single().copy(teamId = "", kind = ChannelKind.Direct)
        val primaryChannel = dm.copy(id = id(88), kind = ChannelKind.Public, teamId = team, teamSlug = "alpha")
        val other = primaryChannel.copy(id = id(89), teamId = id(90), teamSlug = "elsewhere")
        reader.updateDirectory(directory.copy(channels = listOf(dm, other, primaryChannel)))
        network = { path ->
            when {
                path.startsWith("/users/") -> {
                    assertEquals("/users/me/teams/$team/threads/$root", path)
                    if (marked.isEmpty()) membership(1, 4).toString() else membership(6, 0).toString()
                }
                path.contains("&fromPost=") -> detail(3, 2)
                else -> detail(5, 4, more = true)
            }
        }
        reader.open(channel, root)
        runCurrent()
        assertEquals(id(2), reader.state.value.firstUnreadId)
        reader.visibleRows(0..3)
        reader.read(root)
        runCurrent()
        assertEquals(listOf(Triple(team, root, 6L)), marked)
    }

    @Test fun teamlessThreadUsesSelectedWorkspaceUnlessAnOriginIsProvided() = runTest {
        val reader = reader(tracking)
        val dm = directory.channels.single().copy(teamId = "", kind = ChannelKind.Direct)
        val first = directory.channels.single().copy(id = id(88), teamSlug = "alpha")
        val second = first.copy(id = id(89), teamId = id(90), teamSlug = "beta")
        reader.updateDirectory(directory.copy(channels = listOf(dm, first, second)))
        reader.syncListTeam(second.teamId)
        network = { if (it.startsWith("/users/")) membership(3, 2).toString() else detail(5, 4) }
        reader.open(channel, root)
        runCurrent()
        assertTrue("/users/me/teams/${second.teamId}/threads/$root" in calls)
        calls.clear()
        reader.openFromTimeline(channel, root, Timeline(), fromTeam = first.teamId)
        runCurrent()
        assertTrue("/users/me/teams/${first.teamId}/threads/$root" in calls)
    }

    @Test fun followedUsesPerTeamCursorsAndOmitsOtherChannelsAndUnusedProps() = runTest {
        val team2 = "z".repeat(26)
        val channels = directory.channels + directory.channels.single().copy(id = "d".repeat(26), teamId = team2)
        fun row(key: String) = JSONObject().put("id", key).put("post", raw(key)).put("reply_count", 8)
            .put("last_reply_at", 99).put("unread_replies", 3).put("unread_mentions", 1)
        network = { path ->
            assertTrue(path.startsWith("/users/me/teams/") && path.contains("/threads?per_page=50&threadsOnly=true"))
            val foreign = row(id(7)).put("post", raw(id(7)).put("channel_id", "x".repeat(26)))
            JSONObject().put("threads", JSONArray().put(row(root)).put(foreign)).toString()
        }
        val reader = reader()
        reader.showList(directory.copy(channels = channels))
        runCurrent()
        val entry = reader.state.value.entries.single()
        assertEquals(8, entry.post.replyCount)
        assertEquals(3, entry.unread)
        assertEquals(1, entry.mentions)
        assertEquals(99L, entry.activity)
        assertEquals(setOf("thread:list:$team", "thread:list:$team2"), rows.keys)
        assertTrue(rows.values.none { "omitted" in it || id(7) in it })
        network = { throw IOException() }
        reader.showList(directory.copy(channels = channels))
        runCurrent()
        assertEquals(entry, reader.state.value.entries.single())
        assertEquals(SyncIssue.Offline, reader.state.value.issue)
    }

    @Test fun detailHasOneRootAndPaginatesRepliesByOldestTimestampAndPostId() = runTest {
        network = { path ->
            assertTrue(path.startsWith("/posts/$root/thread?collapsedThreads=true&direction=up&perPage=50"))
            if (path.contains("&fromPost=")) {
                assertTrue(path.endsWith("&fromPost=${id(4)}&fromCreateAt=4"))
                detail(3, 2)
            } else detail(5, 4, more = true)
        }
        val reader = reader()
        reader.open(channel, root)
        runCurrent()
        assertEquals(root, reader.state.value.root?.id)
        assertEquals(listOf(id(4), id(5)), reader.state.value.replies.map { it.id })
        assertTrue(reader.state.value.hasMore)
        reader.loadMore()
        runCurrent()
        assertEquals((2..5).map(::id), reader.state.value.replies.map { it.id })
        assertFalse(reader.state.value.hasMore)
        network = { awaitCancellation() }
        reader.open(channel, root)
        runCurrent()
        assertTrue(reader.state.value.refreshing)
        assertEquals((2..5).map(::id), reader.state.value.replies.map { it.id })
        reader.refresh()
        runCurrent()
        assertEquals(3, calls.size)
        reader.close()
        reader.refresh()
        runCurrent()
        assertEquals(3, calls.size)
        assertEquals(ThreadState(), reader.state.value)
    }

    @Test fun threadDenialPurgesSnapshotAndMembershipLossHidesCachedSeed() = runTest {
        val reader = reader()
        network = { detail(3, 2) }
        reader.open(channel, root)
        runCurrent()
        assertTrue("thread:$channel:$root" in rows)
        network = { throw ChatHttpException(403) }
        reader.refresh()
        runCurrent()
        assertNull(reader.state.value.root)
        assertTrue(reader.state.value.replies.isEmpty())
        assertTrue(rows.isEmpty())
        network = { awaitCancellation() }
        reader.openFromTimeline(channel, root, Timeline(listOf(original)))
        assertEquals(original, reader.state.value.root)
        runCurrent()
        reader.updateDirectory(directory.copy(channels = emptyList()))
        runCurrent()
        assertNull(reader.state.value.root)
        assertEquals(SyncIssue.NoAccess, reader.state.value.issue)
    }

    @Test fun eventsDuringARequestTriggerOneTrailingRefreshAndDeletedRootsDisappear() = runTest {
        val ready = CompletableDeferred<Unit>()
        network = {
            if (calls.size == 1) { ready.await(); detail(2) } else detail(3, 2)
        }
        val reader = reader()
        reader.open(channel, root)
        runCurrent()
        repeat(10) { reader.refresh() }
        assertEquals(1, calls.size)
        ready.complete(Unit)
        runCurrent()
        assertEquals(2, calls.size)
        assertEquals(listOf(id(2), id(3)), reader.state.value.replies.map { it.id })
        network = { throw ChatHttpException(404) }
        reader.refresh()
        runCurrent()
        assertEquals(SyncIssue.Missing, reader.state.value.issue)
        assertNull(reader.state.value.root)
        assertTrue(rows.isEmpty())
    }

    @Test fun listUsesTheLastRawIdEvenWhenItsChannelIsInaccessible() = runTest {
        network = { url ->
            if (calls.size == 1) {
                val entries = JSONArray()
                for (i in 1..50) {
                    val post = raw(id(i))
                    if (i == 50) post.put("channel_id", "x".repeat(26))
                    entries.put(JSONObject().put("id", id(i)).put("post", post))
                }
                JSONObject().put("threads", entries).toString()
            } else {
                assertTrue(url.endsWith("&before=${id(50)}"))
                JSONObject().put("threads", JSONArray()).toString()
            }
        }
        val reader = reader()
        reader.showList(directory)
        runCurrent()
        assertEquals(49, reader.state.value.entries.size)
        assertTrue(reader.state.value.hasMore)
        reader.loadMore()
        runCurrent()
        assertEquals(49, reader.state.value.entries.size)
        assertFalse(reader.state.value.hasMore)
    }

    @Test fun foreignReplyNeverContaminatesLocalThreadAndUnauthorizedExpiresSession() = runTest {
        val reader = reader()
        network = { detail(5).replace("\"root_id\":\"$root\"", "\"root_id\":\"${id(11)}\"") }
        reader.openFromTimeline(channel, root, Timeline(listOf(original)))
        runCurrent()
        assertEquals(SyncIssue.Server, reader.state.value.issue)
        assertEquals(original, reader.state.value.root)
        assertTrue(reader.state.value.replies.isEmpty())
        assertTrue(rows.isEmpty())
        network = { throw ChatHttpException(401) }
        reader.refresh()
        runCurrent()
        assertTrue(expired)
    }

    @Test fun refreshingTheHeadKeepsHundredsOfRepliesOnlyWhileContiguous() {
        val saved = List(250) { ThreadEntry(original.copy(id = id(it))) }
        val end = ThreadPage(saved, id(249))
        val head = ThreadPage(saved.take(200), id(199))
        assertEquals(saved, end.refreshWith(head).rows)
        assertEquals(id(249), end.refreshWith(head).next)
        val fresh = ThreadPage(listOf(ThreadEntry(original)), root)
        assertEquals(fresh, end.refreshWith(fresh))
        assertEquals(2, end.refreshWith(ThreadPage(saved.take(2))).rows.size)
    }

    @Test fun optionalNamesImagesAndEmptyUnreadCountsSurviveDiskRoundTrip() {
        val photo = original.copy(imageIds = listOf(id(3)), text = "", edited = true)
        val page = ThreadPage(listOf(ThreadEntry(photo)), names = mapOf(user to "Name"))
        assertEquals(page, parseCachedThread(page.serialize(), setOf(channel), root))
        assertTrue(parseCachedThread(page.serialize(), emptySet(), null).rows.isEmpty())
    }

    @Test fun offlineReplyDraftCanOpenFromChannelCacheUntilDetailIsDeniedOrDeleted() = runTest {
        val target = MessageTarget(channel, root)
        rows[target.key] = JSONObject().put("text", "Unsent reply").toString()
        val room = object : FeatureCache by cache, ChatCache by TestChats() {
            override suspend fun cachedPost(id: String) = original.takeIf { it.id == id }
        }
        val reader = reader(storage = room)
        val key = "thread:$channel:$root"
        for ((code, issue) in listOf(403 to SyncIssue.NoAccess, 404 to SyncIssue.Missing)) {
            network = { throw IOException() }
            reader.open(channel, root)
            runCurrent()
            assertEquals(SyncIssue.Offline, reader.state.value.issue)
            assertEquals(original, reader.state.value.root)
            assertFalse(key in rows)

            network = { throw ChatHttpException(code) }
            reader.refresh()
            runCurrent()
            assertEquals(issue, reader.state.value.issue)
            assertNull(reader.state.value.root)
            assertEquals("Unsent reply", room.readDraft(target)?.draft?.text)
            reader.close()
            network = { throw IOException() }
            reader.open(channel, root)
            runCurrent()
            assertNull(reader.state.value.root)

            network = { detail(2) }
            reader.refresh()
            runCurrent()
            assertEquals("Body-$root", reader.state.value.root?.text)
            assertEquals(id(2), reader.state.value.replies.single().id)
            reader.close()
            rows.remove(key)
        }
    }

    @Test fun draftSeedRejectsForeignDeletedOrReplyPostsAndPreservesExplicitPreviews() = runTest {
        var seed = original
        val room = object : FeatureCache by cache, ChatCache by TestChats() {
            override suspend fun cachedPost(id: String) = seed
        }
        val reader = reader(storage = room)
        for (invalid in listOf(original.copy(channelId = id(3)), original.copy(id = id(3)),
            original.copy(deleted = true), original.copy(reply = true, rootId = id(3)))) {
            seed = invalid
            reader.open(channel, root)
            runCurrent()
            assertNull(reader.state.value.root)
        }
        seed = original
        val preview = original.copy(text = "Newer channel preview")
        reader.openFromTimeline(channel, root, Timeline(listOf(preview), 42))
        runCurrent()
        assertEquals(preview, reader.state.value.root)
        reader.openReply(channel, root, id(2))
        runCurrent()
        assertNull(reader.state.value.root)
    }

    @Test fun newerTimelineRootSurvivesOlderCachedRepliesOffline() = runTest {
        val reply = original.copy(id = id(2), text = "Reply", reply = true, rootId = root)
        rows["thread:$channel:$root"] = ThreadPage(
            listOf(ThreadEntry(original), ThreadEntry(reply)), fetchedAt = 5,
        ).serialize()
        val reader = reader()
        val edited = original.copy(text = "Edited root")
        reader.openFromTimeline(channel, root, Timeline(listOf(edited), 10))
        runCurrent()
        assertEquals(SyncIssue.Offline, reader.state.value.issue)
        assertEquals(edited, reader.state.value.root)
        assertEquals(listOf(reply), reader.state.value.replies)
    }

    @Test fun oldVisibleReplyIsRecheckedAfterAnEventWithoutRefetchingAllPages() = runTest {
        val saved = (250 downTo 1).map {
            ThreadEntry(original.copy(id = id(it), reply = true, rootId = root, createdAt = it.toLong()))
        }
        rows["thread:$channel:$root"] = ThreadPage(listOf(ThreadEntry(original)) + saved).serialize()
        var deleted = false
        network = { path ->
            if ("&fromPost=" in path) {
                assertTrue(path.endsWith("&fromPost=${id(51)}&fromCreateAt=51"))
                detail(*(50 downTo 1).filterNot { deleted && it == 25 }.toIntArray())
            } else detail(*(250 downTo 51).toList().toIntArray(), more = true)
        }
        val reader = reader()
        reader.open(channel, root)
        runCurrent()
        assertEquals("Original", reader.state.value.replies.single { it.id == id(25) }.text)
        reader.visibleRows(220..230)
        advanceTimeBy(301)
        assertEquals("Body-${id(25)}", reader.state.value.replies.single { it.id == id(25) }.text)
        deleted = true
        reader.refresh()
        advanceTimeBy(301)
        assertEquals(249, reader.state.value.replies.size)
        assertTrue(reader.state.value.replies.none { it.id == id(25) })
        reader.visibleRows(0..10)
        reader.refresh()
        advanceTimeBy(301)
        assertEquals(5, calls.size)
    }

    @Test fun focusedReplyBeyondTheFirstTwoHundredCanDisappearDuringWindowRefresh() = runTest {
        val saved = (250 downTo 1).map {
            ThreadEntry(original.copy(id = id(it), reply = true, rootId = root, createdAt = it.toLong()))
        }
        rows["thread:$channel:$root"] = ThreadPage(listOf(ThreadEntry(original)) + saved, fetchedAt = 1).serialize()
        val hit = saved.single { it.post.id == id(25) }.post.copy(text = "Newer")
        network = { path ->
            if ("&fromPost=" in path) detail(*(50 downTo 1).filterNot { it == 25 }.toIntArray())
            else detail(*(250 downTo 51).toList().toIntArray(), more = true)
        }
        val reader = reader()
        reader.openFromTimeline(channel, root, Timeline(listOf(hit), 2), focusReply = hit.id)
        runCurrent()
        assertEquals(hit, reader.state.value.replies.single { it.id == hit.id })
        reader.visibleRows(220..230)
        advanceTimeBy(301)
        assertTrue(reader.state.value.replies.none { it.id == hit.id })
        assertEquals(SyncIssue.Missing, reader.state.value.issue)
    }

    @Test fun visibleOlderFollowedThreadCanDisappearOnServer() = runTest {
        val saved = (250 downTo 1).map { ThreadEntry(original.copy(id = id(it), createdAt = it.toLong())) }
        rows["thread:list:$team"] = ThreadPage(saved).serialize()
        network = { path ->
            val entries = JSONArray()
            val range = if ("&before=" in path) {
                assertTrue(path.endsWith("&before=${id(51)}"))
                50 downTo 1
            } else 250 downTo 51
            for (i in range) if (i != 25) {
                entries.put(JSONObject().put("id", id(i)).put("post", raw(id(i), timestamp = i.toLong())))
            }
            JSONObject().put("threads", entries).toString()
        }
        val reader = reader()
        reader.showList(directory)
        runCurrent()
        assertEquals(250, reader.state.value.entries.size)
        reader.visibleRows(220..230)
        advanceTimeBy(301)
        assertEquals(249, reader.state.value.entries.size)
        assertTrue(reader.state.value.entries.none { it.post.id == id(25) })
    }
}
