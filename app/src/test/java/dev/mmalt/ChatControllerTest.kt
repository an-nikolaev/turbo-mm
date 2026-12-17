package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

internal class TestChats : ChatCache {
    val first = ChatChannel("one", ChannelKind.Public, "First", 20)
    val second = ChatChannel("two", ChannelKind.Direct, "Second", 10, peerId = "peer")
    var saved = Directory(listOf(first, second), "me", 1)
    val history = mutableMapOf<String, Timeline>()
    var remote: suspend () -> Directory = { saved }
    var fetch: suspend (String, String?) -> PostPage = { _, _ -> PostPage(emptyList(), null) }
    var profiles: suspend (List<String>) -> Map<String, String> = { emptyMap() }
    var failNames = false
    val source = object : ChatSource {
        override suspend fun directory() = remote()
        override suspend fun posts(channelId: String, before: String?) = fetch(channelId, before)
        override suspend fun names(userIds: List<String>) = profiles(userIds)
    }

    override suspend fun directory() = saved
    override suspend fun timeline(channelId: String) = history[channelId] ?: Timeline()
    override suspend fun replaceDirectory(directory: Directory) {
        saved = directory
        history.keys.retainAll(directory.channels.map { it.id }.toSet())
    }
    override suspend fun savePage(channelId: String, page: PostPage, before: String?, fetchedAt: Long) {
        val old = timeline(channelId)
        history[channelId] = if (before == null) Timeline(page.posts, fetchedAt, page.before)
            else old.copy(posts = old.posts + page.posts, before = page.before)
    }
    override suspend fun revalidatePage(channelId: String, page: PostPage, before: String) {
        val old = timeline(channelId)
        val start = old.posts.indexOfFirst { it.id == before } + 1
        check(start > 0)
        history[channelId] = old.copy(posts = old.posts.take(start) + page.posts, before = page.before)
    }
    override suspend fun saveNames(names: Map<String, String>) {
        if (failNames) throw IOException()
        saved = saved.copy(names = saved.names + names)
    }
    override suspend fun removeChannel(channelId: String) {
        history.remove(channelId)
        saved = saved.copy(channels = saved.channels.filterNot { it.id == channelId })
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatControllerTest {
    private val db = TestChats()
    private val one = ChatPost("p1", "one", "me", "First", 1)
    private val two = ChatPost("p2", "two", "peer", "Second", 2)

    @Test fun confirmedLeaveCancelsStaleDirectoryAndOnlyClosesThatConversation() = runTest {
        for (selected in listOf(db.first, db.second)) {
            val original = Directory(listOf(db.first, db.second), "me", 1)
            db.saved = original
            db.history["one"] = Timeline(listOf(one), 10)
            db.history["two"] = Timeline(listOf(two), 20)
            val pending = CompletableDeferred<Directory>()
            db.remote = { pending.await() }
            db.fetch = { _, _ -> awaitCancellation() }
            val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler))
            reader.resume()
            runCurrent()
            reader.open(selected)
            runCurrent()
            reader.channelLeft("one")
            pending.complete(original)
            runCurrent()
            assertEquals(listOf(db.second), reader.state.value.directory.channels)
            assertEquals(listOf(db.second), db.saved.channels)
            assertNull(reader.state.value.directorySync.issue)
            assertEquals(selected.takeUnless { it == db.first }, reader.state.value.selected)
            assertFalse("one" in db.history)
            assertTrue("two" in db.history)
            reader.stop()
        }
    }

    @Test fun newerSearchResultOverridesStaleCachedBodyWithoutLosingAdjacentPosts() = runTest {
        val neighbor = one.copy(id = "neighbor", createdAt = 0)
        db.history["one"] = Timeline(listOf(one, neighbor), 10)
        db.fetch = { _, _ -> throw IOException() }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.open(db.first)
        runCurrent()
        reader.back()
        val fresh = one.copy(text = "Found by search", edited = true)
        reader.original(fresh, mapOf("peer" to "Found user"), 20)
        val seed = reader.state.value.displayed
        assertEquals(listOf(fresh, neighbor), seed.posts)
        assertEquals("Found user", seed.names["peer"])
        reader.back()
        reader.original(fresh, emptyMap(), 9)
        assertEquals(listOf(one, neighbor), reader.state.value.displayed.posts)
        reader.stop()
    }

    @Test fun slowRequestsDoNotBlockTheDirectoryOrSwitchingBetweenCachedChannels() = runTest {
        db.history["one"] = Timeline(listOf(one), 10)
        db.history["two"] = Timeline(listOf(two), 20)
        db.remote = { delay(5000); throw IOException() }
        var firstCancelled = false
        db.fetch = { id, _ ->
            if (id == "one") try { awaitCancellation() } finally { firstCancelled = true }
            delay(5000)
            throw IOException()
        }
        val reader = ChatController(backgroundScope, db.source, db, { error("expired") }, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        assertEquals(2, reader.state.value.directory.channels.size)
        assertTrue(reader.state.value.directorySync.refreshing)
        reader.open(db.first)
        runCurrent()
        assertEquals(listOf(one), reader.state.value.timeline.posts)
        reader.open(db.second)
        assertTrue(reader.state.value.timeline.posts.isEmpty())
        runCurrent()
        assertTrue(firstCancelled)
        assertEquals(listOf(two), reader.state.value.timeline.posts)
        assertTrue(reader.state.value.timelineSync.refreshing)
        assertEquals(0L, testScheduler.currentTime)
        advanceTimeBy(5_001)
        assertEquals(SyncIssue.Offline, reader.state.value.timelineSync.issue)
        assertEquals(SyncIssue.Offline, reader.state.value.directorySync.issue)
        assertEquals(20L, reader.state.value.timeline.fetchedAt)
        db.fetch = { _, _ -> PostPage(listOf(two.copy(text = "Updated")), null) }
        reader.refresh()
        runCurrent()
        assertEquals("Updated", reader.state.value.timeline.posts.single().text)
        assertEquals(SyncState(), reader.state.value.timelineSync)
        reader.stop()
    }

    @Test fun missingPaginationCursorRefreshesLatestWithoutDiscardingTheChannel() = runTest {
        var latest = 0
        db.fetch = { _, before ->
            if (before != null) throw ChatHttpException(404)
            latest++
            PostPage(listOf(one), one.id)
        }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.open(db.first)
        runCurrent()
        reader.loadOlder()
        runCurrent()
        assertEquals(2, latest)
        assertEquals(db.first, reader.state.value.selected)
        assertEquals(listOf(one), reader.state.value.timeline.posts)
        reader.stop()
    }

    @Test fun recentChatOpensSynchronouslyAndCannotSurviveMembershipLoss() = runTest {
        db.history["one"] = Timeline(listOf(one), 10)
        db.fetch = { _, _ -> awaitCancellation() }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.open(db.first)
        runCurrent()
        reader.back()
        reader.open(db.first)
        assertEquals(listOf(one), reader.state.value.timeline.posts)
        val original = db.saved
        db.remote = { original.copy(channels = listOf(db.second)) }
        reader.pause()
        reader.resume()
        runCurrent()
        assertNull(reader.state.value.selected)
        db.remote = { original }
        reader.refresh()
        runCurrent()
        reader.open(db.first)
        assertTrue(reader.state.value.timeline.posts.isEmpty())
        runCurrent()
        assertTrue(reader.state.value.timeline.posts.isEmpty())
        reader.stop()
    }

    @Test fun revokedChannelClosesAndPurgesItsCache() = runTest {
        db.history["one"] = Timeline(listOf(one), 10)
        db.fetch = { _, _ -> throw ChatHttpException(403) }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.open(db.first)
        runCurrent()
        assertNull(reader.state.value.selected)
        assertTrue(reader.state.value.timeline.posts.isEmpty())
        assertFalse(db.history.containsKey("one"))
        assertEquals(listOf(db.second), reader.state.value.directory.channels)
        assertEquals(SyncIssue.NoAccess, reader.state.value.directorySync.issue)
        reader.stop()
    }

    @Test fun profilesNeverBlockRefreshOrHidePostsIfStorageFails() = runTest {
        val block = CompletableDeferred<Unit>()
        var calls = 0
        db.remote = { calls++; db.saved }
        db.profiles = { block.await(); mapOf("peer" to "Person") }
        db.failNames = true
        db.fetch = { _, _ -> PostPage(listOf(two), null) }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.refresh()
        runCurrent()
        assertEquals(2, calls)
        reader.open(db.second)
        runCurrent()
        assertEquals(listOf(two), reader.state.value.timeline.posts)
        block.complete(Unit)
        runCurrent()
        assertEquals("Person", reader.state.value.timeline.names["peer"])
        reader.stop()
    }

    @Test fun suspendedPollingResumesImmediatelyAndOnlyOnce() = runTest {
        var calls = 0
        db.fetch = { _, _ -> calls++; PostPage(listOf(one), null) }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.open(db.first)
        advanceTimeBy(15_001)
        assertEquals(2, calls)
        reader.pause()
        advanceTimeBy(60_001)
        assertEquals(2, calls)
        reader.resume()
        reader.resume()
        runCurrent()
        assertEquals(3, calls)
        reader.stop()
    }

    @Test fun resumingReplacesHungRequestsAndRestartsInterruptedCacheRead() = runTest {
        db.history["one"] = Timeline(listOf(one), 10, one.id)
        db.remote = { awaitCancellation() }
        db.fetch = { _, _ -> awaitCancellation() }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.open(db.first)
        reader.pause()
        reader.resume()
        runCurrent()
        assertEquals(listOf(one), reader.state.value.timeline.posts)
        reader.loadOlder()
        runCurrent()
        assertTrue(reader.state.value.loadingOlder)
        reader.pause()
        db.remote = { db.saved.copy(fetchedAt = 99L) }
        db.fetch = { _, before ->
            assertNull(before)
            PostPage(listOf(one.copy(text = "Online")), null)
        }
        reader.resume()
        runCurrent()
        assertFalse(reader.state.value.loadingOlder)
        assertEquals(99L, reader.state.value.directory.fetchedAt)
        assertEquals("Online", reader.state.value.timeline.posts.single().text)
        assertEquals(0L, testScheduler.currentTime)
        reader.stop()
    }

    @Test fun visibleHistoryReconcilesEditsAndDeletesAndCancelsOnScroll() = runTest {
        val posts = List(100) { one.copy(id = "post-$it") }
        var calls = 0
        db.fetch = { _, before ->
            if (before == null) PostPage(posts, null) else {
                calls++
                assertEquals("post-49", before)
                PostPage(listOf(posts[50].copy(text = "Edited")), null)
            }
        }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.open(db.first)
        runCurrent()
        reader.visibleHistory(1..1)
        advanceTimeBy(100)
        reader.visibleHistory(IntRange.EMPTY)
        advanceTimeBy(500)
        assertEquals(0, calls)
        reader.visibleHistory(1..1)
        advanceTimeBy(301)
        assertEquals(1, calls)
        assertEquals(51, reader.state.value.timeline.posts.size)
        assertEquals("Edited", reader.state.value.timeline.posts.last().text)
        assertEquals(SyncState(), reader.state.value.historySync)
        db.fetch = { _, before ->
            if (before == null) PostPage(posts, null) else throw ChatHttpException(404)
        }
        reader.refresh()
        advanceTimeBy(301)
        assertEquals(db.first, reader.state.value.selected)
        assertEquals(SyncIssue.Server, reader.state.value.historySync.issue)
        reader.visibleHistory(IntRange.EMPTY)
        assertEquals(SyncState(), reader.state.value.historySync)
        reader.stop()
    }
}
