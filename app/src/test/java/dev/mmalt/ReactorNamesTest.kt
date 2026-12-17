package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ReactorNamesTest {
    private val me = "m".repeat(26)
    private val author = "a".repeat(26)
    private val peer = "p".repeat(26)
    private val ids = List(55) { it.toString().padStart(26, '0') }
    private val directory = Directory(selfId = me, names = mapOf(peer to "Peer"))
    private fun person(id: String) = JSONObject().put("id", id).put("username", "user${id.takeLast(2)}")

    @Test fun resolvesOnlyUnknownUsersAndShowsPartialBatchesImmediately() = runTest {
        val batches = mutableListOf<List<String>>()
        val wait = CompletableDeferred<Unit>()
        val api = AccountApi("test") { request ->
            assertEquals("/api/v4/users/ids", request.url.encodedPath)
            val rows = JSONArray(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            val batch = List(rows.length(), rows::getString)
            batches += batch
            if (batches.size == 2) wait.await()
            JSONArray(batch.filterNot { it == ids.first() }.map(::person))
                .put(person(ids.first()).put("delete_at", 1)).put(person(me)).toString()
        }
        val people = PeopleReader(backgroundScope, api, TypingSender(), {}, StandardTestDispatcher(testScheduler))
        people.update(directory, null)
        val selected = listOf(me, peer, author, "bad-id") + ids + ids.take(2)
        val names = knownReactors(selected, mapOf(author to "Author"), people).toMutableMap()
        assertEquals(mapOf(author to "Author", peer to "Peer"), names)
        assertTrue(batches.isEmpty())
        val work = launch { people.resolveReactors(selected, me, names) }
        runCurrent()
        assertEquals(ids.chunked(25).take(2), batches)
        assertEquals("@user01", names[ids[1]])
        assertNull(names[ids.first()])
        assertNull(names[ids.last()])
        wait.complete(Unit)
        work.join()
        assertEquals(ids.chunked(25), batches)
        assertEquals("@user54", names[ids.last()])
        assertNull(names[me])
        val cached = knownReactors(ids.drop(1), emptyMap(), people).toMutableMap()
        people.resolveReactors(ids.drop(1), me, cached)
        assertEquals(54, cached.size)
        assertEquals(3, batches.size)
    }

    @Test fun unavailableServerKeepsLocalNamesAndStopsAfterOneRequest() = runTest {
        for (error in listOf(IOException(), ChatHttpException(401))) {
            var attempts = 0
            var expired = 0
            val api = AccountApi("test") { attempts++; throw error }
            val people = PeopleReader(backgroundScope, api, TypingSender(), { expired++ }, StandardTestDispatcher(testScheduler))
            people.update(directory, null)
            val names = mutableMapOf(author to "Author")
            people.resolveReactors(ids, me, names)
            assertEquals(mapOf(author to "Author"), names)
            assertEquals(1, attempts)
            assertEquals(if (error is ChatHttpException) 1 else 0, expired)
        }
    }

    @Test fun cancelledTabIgnoresTheLateResponseAndDoesNotRequestItsRemainingBatches() = runTest {
        val wait = CompletableDeferred<Unit>()
        var count = 0
        val api = AccountApi("test") {
            if (++count == 1) {
                withContext(NonCancellable) { wait.await() }
                JSONArray().put(person(ids.first())).toString()
            } else JSONArray().put(person(author)).toString()
        }
        val people = PeopleReader(backgroundScope, api, TypingSender(), {}, StandardTestDispatcher(testScheduler))
        people.update(directory, null)
        val old = mutableMapOf<String, String>()
        val fresh = mutableMapOf<String, String>()
        val work = launch { people.resolveReactors(ids, me, old) }
        runCurrent()
        work.cancel()
        people.resolveReactors(listOf(author), me, fresh)
        assertEquals(mapOf(author to "@useraa"), fresh)
        wait.complete(Unit)
        work.join()
        assertEquals(2, count)
        assertTrue(old.isEmpty())
        assertNull(people.cached(ids.first()))
    }

    @Test fun lateBatchCannotLeakAcrossAccounts() = runTest {
        val wait = CompletableDeferred<Unit>()
        val api = AccountApi("test") { wait.await(); JSONArray().put(person(author)).toString() }
        val people = PeopleReader(backgroundScope, api, TypingSender(), {}, StandardTestDispatcher(testScheduler))
        people.update(directory, null)
        val names = mutableMapOf<String, String>()
        val work = launch { people.resolveReactors(listOf(author), me, names) }
        runCurrent()
        people.update(Directory(selfId = peer), null)
        wait.complete(Unit)
        work.join()
        assertTrue(names.isEmpty())
        assertNull(people.cached(author))
    }
}
