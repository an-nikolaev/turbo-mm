package dev.mmalt

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecentChatsTest {
    private val chat = ChatChannel("r".repeat(26), ChannelKind.Private, "team", 10)
    private val other = chat.copy(id = "t".repeat(26))
    private val directory = Directory(listOf(chat, other), "self", 10)
    private val anchor = LinkAnchor(chat.id, "p".repeat(26), 17, 41)
    private val data = mutableMapOf<String, String>()
    private val disk = object : FeatureCache {
        override suspend fun read(key: String) = data[key]
        override suspend fun write(key: String, data: String) { this@RecentChatsTest.data[key] = data }
        override suspend fun remove(key: String) { data.remove(key) }
    }

    @Test fun historyAndRowOffsetsAreScopedToAccountAndMembership() = runTest {
        fun history() = RecentChats(backgroundScope, disk, StandardTestDispatcher(testScheduler))
        val first = history()
        first.update(directory)
        first.opened(chat.id)
        first.rememberPlace(chat.id, anchor)
        first.opened(other.id)
        first.opened(chat.id)
        runCurrent()
        assertEquals(listOf(Visit(chat.id, anchor), Visit(other.id)), first.visits.value)
        assertFalse(data.values.single().contains("team"))
        val next = history()
        next.update(directory)
        next.opened(chat.id) // The user tapped while Room was still reading history.
        runCurrent()
        assertEquals(first.visits.value, next.visits.value)
        next.update(directory.copy(channels = listOf(other)))
        runCurrent()
        assertNull(next.anchor(chat.id))
        next.update(directory.copy(selfId = "different"))
        runCurrent()
        assertTrue(next.visits.value.isEmpty())
        next.update(directory)
        next.clear()
        runCurrent()
        assertTrue(next.visits.value.isEmpty())
        assertTrue(data.isEmpty())
    }

    @Test fun userScrollDuringRestoreWinsEvenWhenReturningToBottom() = runTest {
        fun history() = RecentChats(backgroundScope, disk, StandardTestDispatcher(testScheduler))
        val first = history()
        first.update(directory)
        first.opened(chat.id)
        first.rememberPlace(chat.id, anchor)
        runCurrent()
        val next = history()
        next.update(directory)
        next.opened(chat.id)
        next.rememberPlace(chat.id, anchor.copy(index = 0, pixels = 0))
        next.awaitInitialRead()
        runCurrent()
        assertEquals(listOf(Visit(chat.id)), next.visits.value)
    }

    @Test fun latestResetsTheAnchorAndStaleCapturesAreIgnored() = runTest {
        val rows = RecentChats(backgroundScope, null, StandardTestDispatcher(testScheduler))
        rows.update(directory)
        rows.opened(chat.id)
        rows.rememberPlace(chat.id, anchor)
        rows.rememberPlace(chat.id, anchor.copy(source = other.id, pixels = 123))
        assertEquals(anchor, rows.anchor(chat.id))
        rows.rememberPlace(chat.id, anchor.copy(index = 0, pixels = 0))
        assertNull(rows.anchor(chat.id))
    }

    @Test fun largeWarmChatAvailableInSameTurnWithoutDiskOrNetwork() = runTest {
        val db = TestChats()
        val posts = List(260) { ChatPost(it.toString(), "one", "me", "row", 500L - it) }
        db.history["one"] = Timeline(posts, 10)
        db.fetch = { _, _ -> awaitCancellation() }
        val reader = ChatController(backgroundScope, db.source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.open(db.first)
        runCurrent()
        reader.open(db.second)
        reader.open(db.first)
        assertSame(posts, reader.state.value.timeline.posts)
        assertEquals(listOf("one", "two"), reader.visits.visits.value.map { it.channel })
        reader.stop()
    }
}
