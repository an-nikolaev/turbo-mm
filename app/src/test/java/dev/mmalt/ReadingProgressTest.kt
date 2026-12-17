package dev.mmalt

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ReadingProgressTest {
    private val db = TestChats()
    private val posts = (12 downTo 1).map { ChatPost("p$it", "one", "peer", "Post $it", it.toLong()) }
    private val page = Timeline(posts, 5)
    private val marker = ChatBadge(10, 2, 2, muted = true)

    @Test fun partialProgressIsContiguousAndNeverResetsServerMentionsOrMute() {
        assertNull(page.advance(marker, null, posts.take(4)))
        val position = page.advance(marker, null, posts.slice(6..10))!!
        assertEquals("p6", position.postId)
        assertEquals(4L, position.seen)
        assertEquals("p7", posts[page.firstUnread(marker, position)].id)
        assertNull(page.advance(marker, position, posts.slice(6..10)))
        val next = page.advance(marker, position, posts.slice(4..7))!!
        assertEquals(6L, next.seen)
        val sidebar = SidebarState(badges = mapOf("one" to marker))
        val saved = mapOf("one" to next)
        assertEquals(marker.copy(unread = 4), sidebar.withProgress(saved).badges["one"])
        val fromWeb = sidebar.copy(badges = mapOf("one" to marker.copy(lastViewedAt = 9, unread = 3)))
        assertEquals(fromWeb, fromWeb.withProgress(saved))
        val reset = sidebar.copy(badges = mapOf("one" to marker.copy(lastViewedAt = 1)))
        assertEquals(reset, reset.withProgress(saved))
        assertNull(page.copy(posts = posts.take(4), before = "p9").advance(marker, null, posts.take(4)))
    }

    @Test fun membershipAdvancesTheCursorButOnlyVisibleMessagesIncreaseProgress() {
        fun event(n: Int) = posts[12 - n].copy(system = true, membership = true)
        val first = posts[8] // p4
        val middle = posts[6].copy(system = true) // p6, a non-membership system message
        val last = posts[3] // p9
        val rows = Timeline(listOf(event(10), last, event(8), event(7), middle, event(5), first, event(3)))
        val badge = ChatBadge(unread = 3, lastViewedAt = 2)
        assertNull(rows.advance(badge, null, listOf(last, middle, event(3))))
        val start = rows.advance(badge, null, listOf(first, last))!!
        assertEquals(ReadPosition("one", "p5", 5, 2, 1), start)
        assertEquals(middle, rows.posts[rows.firstUnread(badge, start)])
        assertNull(rows.advance(badge, start, listOf(last)))
        val end = rows.advance(badge, start, listOf(last, middle))!!
        assertEquals(ReadPosition("one", "p10", 10, 2, 3), end)
        assertNull(rows.advance(badge, end, rows.posts))
        assertNull(Timeline(listOf(event(5), event(4))).advance(badge, null, listOf(event(5), event(4))))
        assertNull(rows.advance(badge.copy(lastViewedAt = 1), start, listOf(last, middle)))
    }

    @Test fun partialMembershipEdgesCannotConcealAnUnloadedOrdinaryPost() {
        val rows = Timeline(posts.take(5).mapIndexed { index, post -> post.copy(membership = index % 2 == 0) },
            before = "p8")
        val badge = ChatBadge(unread = 3, lastViewedAt = 2)
        assertNull(rows.advance(badge, null, rows.posts))
        assertNull(rows.advance(ChatBadge(3), null, rows.posts))
        assertEquals(2L, rows.advance(badge, null, rows.posts, knownBoundary = true)?.seen)
        assertEquals(2L, rows.advance(badge.copy(lastViewedAt = 8), null, rows.posts)?.seen)
        val start = ReadPosition("one", "p8", 8, 2, 1)
        assertEquals(3L, rows.advance(badge, start, rows.posts)?.seen)
    }

    @Test fun tallPostRequiresEverySliceAndShortOnesHaveToFit() {
        val frames = MessageCoverage()
        assertFalse(frames.visible("x", 100, -1, 0, 300))
        assertTrue(frames.visible("x", 100, 0, 0, 300))
        assertFalse(frames.visible("long", 700, -400, 0, 300))
        assertFalse(frames.visible("long", 700, 0, 0, 300))
        assertFalse(frames.visible("long", 700, -200, 0, 300))
        assertTrue(frames.visible("long", 700, 0, 0, 300))
        assertFalse(frames.visible("other", 700, 0, 0, 300))
    }

    @Test fun progressSurvivesOfflineReopenButHiddenOrContextViewsCannotAdvanceIt() = runTest {
        var stored: ReadPosition? = null
        val cache = object : ChatCache by db {
            override suspend fun positions() = listOfNotNull(stored)
            override suspend fun savePosition(position: ReadPosition) { stored = position }
        }
        db.history["one"] = page
        db.fetch = { _, _ -> throw IOException() }
        fun newReader() = ChatController(backgroundScope, db.source, cache, {}, StandardTestDispatcher(testScheduler))
        val first = newReader()
        first.resume()
        runCurrent()
        first.open(db.first)
        first.initialBadge("one", marker)
        runCurrent()
        first.progress(posts.slice(5..9))
        first.back()
        runCurrent()
        assertEquals("p7", stored?.postId)
        first.stop()
        val second = newReader()
        second.resume()
        runCurrent()
        second.open(db.first)
        second.initialBadge("one", marker)
        runCurrent()
        val state = second.state.value
        assertEquals("p8", state.displayed.posts[state.displayed.firstUnread(state.unreadStart, state.openingPosition)].id)
        second.pause()
        second.progress(posts)
        second.resume()
        runCurrent()
        second.original(posts[5], emptyMap(), 5)
        runCurrent()
        second.progress(posts)
        runCurrent()
        assertEquals("p7", stored?.postId)
        second.stop()
    }

    @Test fun usesCurrentTeamForTildeAndExplicitTeamForPermalink() {
        val a = db.first.copy(teamSlug = "alpha", teamId = "a", slug = "town")
        val b = a.copy(id = "two", teamSlug = "other", teamId = "b")
        val directory = Directory(listOf(a, b))
        assertEquals(b, directory.destination(ChatLink.Channel("town"), "two"))
        assertEquals(a, directory.destination(ChatLink.Channel("town", "alpha"), "two"))
        assertNull(directory.destination(ChatLink.Channel("town", "unknown"), "two"))
        assertNull(directory.destination(ChatLink.Channel("missing"), "one"))
    }

    @Test fun opensOnlyAvailablePostsPreferringCacheToNetwork() = runTest {
        val source = object : ChatSource by db.source {
            override suspend fun post(id: String) = when (id) {
                "foreign" -> posts[0].copy(id = id, channelId = "outside")
                "reply" -> posts[1].copy(id = id, reply = true, rootId = "parent")
                else -> error("Should use cache")
            }
        }
        val cache = object : ChatCache by db {
            override suspend fun cachedPost(id: String) = posts.firstOrNull { it.id == id }
        }
        val reader = ChatController(backgroundScope, source, cache, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        assertEquals(posts[0], reader.linkPost("p12"))
        assertEquals("parent", reader.linkPost("reply")?.rootId)
        assertNull(reader.linkPost("foreign"))
        reader.stop()
    }
}
