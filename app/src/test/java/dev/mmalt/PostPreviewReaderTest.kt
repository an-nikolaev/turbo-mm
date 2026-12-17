package dev.mmalt

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PostPreviewReaderTest {
    private val db = TestChats()
    private val post = ChatPost("target", db.first.id, "author", "Message", 100)
    private val reads = mutableListOf<String>()
    private var expired = 0
    private var load: suspend (String) -> ChatPost = { post.copy(id = it) }
    private val source = object : ChatSource by db.source {
        override suspend fun post(id: String): ChatPost {
            reads += id
            return load(id)
        }
    }
    private fun TestScope.reader() = PostPreviewReader(
        backgroundScope, source, StandardTestDispatcher(testScheduler), { expired++ }, { testScheduler.currentTime }
    ).apply { updateDirectory(db.saved) }

    @Test fun duplicateSubscribersShareOneRequestAndCancelWhenLastRowLeaves() = runTest {
        val previews = reader()
        var cancelled = false
        load = { try { awaitCancellation() } finally { cancelled = true } }
        val first = backgroundScope.launch { previews.watch(post.id).collect() }
        val second = backgroundScope.launch { previews.watch(post.id).collect() }
        val fling = backgroundScope.launch { previews.watch("fleeting").collect() }
        advanceTimeBy(80)
        fling.cancel()
        advanceTimeBy(200)
        assertEquals(listOf(post.id), reads)
        first.cancel()
        runCurrent()
        assertTrue(!cancelled)
        second.cancel()
        runCurrent()
        assertTrue(cancelled)
    }

    @Test fun freshPageAvoidsPostRequestAndDoesNotOpenTheTargetChannel() = runTest {
        db.fetch = { channel, _ ->
            if (channel == db.first.id) PostPage(listOf(post), null) else throw IOException()
        }
        val reader = ChatController(backgroundScope, source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        reader.open(db.first)
        runCurrent()
        reader.open(db.second)
        val before = reader.state.value.positions
        val observer = backgroundScope.launch { reader.postPreviews.watch(post.id).collect() }
        advanceTimeBy(300)
        assertEquals(post, reader.postPreviews.cached(post.id)?.post)
        assertTrue(reads.isEmpty())
        assertEquals(db.second, reader.state.value.selected)
        assertEquals(before, reader.state.value.positions)
        observer.cancel()
        reader.stop()
        assertNull(reader.postPreviews.cached(post.id))
    }

    @Test fun expiredAndClearedEntriesCannotBypassTheServer() = runTest {
        db.profiles = { mapOf("author" to "Name") }
        val previews = reader()
        var view: PostPreview? = null
        fun subscribe() = backgroundScope.launch { previews.watch(post.id).collect { view = it } }
        val first = subscribe()
        advanceTimeBy(200)
        assertEquals(PostPreview(post, "Name"), view)
        first.cancel()
        runCurrent()
        view = null
        val second = subscribe()
        runCurrent()
        assertEquals(post, view?.post)
        assertEquals(1, reads.size)
        second.cancel()
        advanceTimeBy(121_000)
        load = { throw ChatHttpException(403) }
        subscribe()
        runCurrent()
        assertNull(view)
        advanceTimeBy(200)
        assertEquals(2, reads.size)
        assertNull(view)
        assertTrue(previews.needsValidation(post.id))
        load = { post }
        previews.clear()
        advanceTimeBy(200)
        assertEquals(post, view?.post)
    }

    @Test fun disappearingDeletedForeignAndMismatchedMessagesHaveNoContent() = runTest {
        val previews = reader()
        val variants = mapOf(
            "burn" to post.copy(id = "burn", caption = PostCaption.Disappearing),
            "deleted" to post.copy(id = "deleted", deleted = true),
            "foreign" to post.copy(id = "foreign", channelId = "other"),
            "mismatch" to post,
        )
        val shown = mutableListOf<PostPreview>()
        load = { variants.getValue(it) }
        variants.keys.forEach { id ->
            backgroundScope.launch { previews.watch(id).collect { if (it != null) shown += it } }
        }
        advanceTimeBy(300)
        assertEquals(variants.keys, reads.toSet())
        assertTrue(shown.isEmpty())
    }

    @Test fun editInvalidatesOlderPageAndDeleteHidesEvenWhileRequestIsPending() = runTest {
        val previews = reader()
        val old = previews.generation
        var view: PostPreview? = null
        backgroundScope.launch { previews.watch(post.id).collect { view = it } }
        advanceTimeBy(200)
        assertEquals(post, view?.post)
        load = { post.copy(text = "Revised") }
        previews.invalidate(post.id, deleted = false)
        previews.seed(listOf(post), old)
        runCurrent()
        assertNull(view)
        advanceTimeBy(200)
        assertEquals("Revised", view?.post?.text)
        load = { delay(1_000); post }
        previews.invalidate(post.id, deleted = false)
        advanceTimeBy(250)
        previews.invalidate(post.id, deleted = true)
        advanceTimeBy(2_000)
        assertNull(view)
        assertNull(previews.cached(post.id))
        assertEquals(3, reads.size)
    }

    @Test fun permissionAndAccountChangesInvalidateVisibleAndDormantEntries() = runTest {
        val previews = reader()
        var view: PostPreview? = null
        backgroundScope.launch { previews.watch(post.id).collect { view = it } }
        advanceTimeBy(200)
        assertEquals(post, view?.post)
        previews.updateDirectory(db.saved.copy(channels = listOf(db.second)))
        runCurrent()
        assertNull(view)
        advanceTimeBy(200)
        assertNull(view)
        previews.updateDirectory(db.saved)
        advanceTimeBy(200)
        assertEquals(post, view?.post)
        previews.updateDirectory(db.saved.copy(selfId = "other"))
        assertNull(previews.cached(post.id))
        previews.updateDirectory(Directory())
        advanceTimeBy(500)
        assertNull(view)
    }

    @Test fun laterPageWinsOverSlowReadButCannotOverrideAccessDenial() = runTest {
        val previews = reader()
        load = { id ->
            delay(700)
            if (id == "private") throw ChatHttpException(403)
            post
        }
        val private = post.copy(id = "private")
        for (id in listOf(post.id, private.id)) {
            backgroundScope.launch { previews.watch(id).collect() }
        }
        advanceTimeBy(250)
        val latest = post.copy(text = "Latest")
        previews.seed(listOf(latest, private), previews.generation)
        advanceTimeBy(900)
        assertEquals(latest, previews.cached(post.id)?.post)
        assertNull(previews.cached(private.id))
        assertNull(previews.open(private.id))
        assertEquals(2, reads.size)
    }

    @Test fun earlyTapJoinsPreviewAndDoesNotResurrectDeletedRoomRow() = runTest {
        val cache = object : ChatCache by db {
            override suspend fun cachedPost(id: String) = post.copy(text = "Stale")
        }
        val reader = ChatController(backgroundScope, source, cache, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        load = { delay(500); post }
        backgroundScope.launch { reader.postPreviews.watch(post.id).collect() }
        advanceTimeBy(20)
        val opening = async { reader.linkPost(post.id) }
        advanceTimeBy(300)
        assertEquals(listOf(post.id), reads)
        reader.postPreviews.invalidate(post.id, deleted = true)
        assertNull(opening.await())
        assertNull(reader.linkPost(post.id))
        reader.stop()
    }

    @Test fun fullContextNotFoundDropsThePreviewWhenReturning() = runTest {
        val backend = object : ChatSource by source {
            override suspend fun around(channelId: String, root: ChatPost): List<ChatPost> = throw ChatHttpException(404)
        }
        val reader = ChatController(backgroundScope, backend, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        backgroundScope.launch { reader.postPreviews.watch(post.id).collect() }
        advanceTimeBy(200)
        assertEquals(post, reader.linkPost(post.id))
        reader.original(post, emptyMap(), 1)
        runCurrent()
        assertNull(reader.postPreviews.cached(post.id))
        reader.stop()
    }

    @Test fun activeRowSurvivesEvictionAndDenialSurvivesReconnect() = runTest {
        val previews = reader()
        val job = backgroundScope.launch { previews.watch(post.id).collect() }
        advanceTimeBy(200)
        repeat(90) { previews.invalidate("unrelated$it", true) }
        assertEquals(post, previews.open(post.id))
        assertEquals(1, reads.size)
        job.cancel()
        runCurrent()
        previews.invalidate(post.id, deleted = true)
        previews.clear()
        repeat(90) { previews.invalidate("another$it", true) }
        assertTrue(previews.needsValidation(post.id))
        load = { throw ChatHttpException(404) }
        assertNull(previews.open(post.id))
    }

    @Test fun transientFailureRetriesOnTapAndLogoutUnblocksPendingNavigation() = runTest {
        val reader = ChatController(backgroundScope, source, db, {}, StandardTestDispatcher(testScheduler))
        reader.resume()
        runCurrent()
        load = { throw IOException() }
        backgroundScope.launch { reader.postPreviews.watch(post.id).collect() }
        advanceTimeBy(200)
        load = { post }
        assertEquals(post, reader.linkPost(post.id))
        assertEquals(2, reads.size)
        load = { awaitCancellation() }
        val opening = async { reader.linkPost("other") }
        advanceTimeBy(300)
        reader.stop()
        assertNull(opening.await())
    }

    @Test fun optionalProfileFailureKeepsTextAndRevokedSessionExpires() = runTest {
        val previews = reader()
        db.profiles = { throw IOException() }
        backgroundScope.launch { previews.watch(post.id).collect() }
        advanceTimeBy(200)
        assertEquals(post, previews.cached(post.id)?.post)
        load = { throw ChatHttpException(401) }
        previews.clear()
        advanceTimeBy(200)
        assertEquals(1, expired)
        assertNull(previews.cached(post.id))
    }

    @Test fun atMostTwoLookupsAndNoPersistenceWhenServerIsOffline() = runTest {
        val previews = reader()
        var active = 0
        var peak = 0
        load = {
            peak = maxOf(peak, ++active)
            try { delay(500); throw IOException() } finally { active-- }
        }
        repeat(10) { index -> backgroundScope.launch { previews.watch(index.toString()).collect() } }
        advanceTimeBy(3_000)
        assertEquals(2, peak)
        assertEquals(10, reads.size)
        assertTrue(db.history.isEmpty())
    }
}
