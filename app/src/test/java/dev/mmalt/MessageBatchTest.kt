package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MessageBatchTest {
    private val me = "m".repeat(26)
    private val channel = "c".repeat(26)
    private val first = ChatPost("a".repeat(26), channel, me, "First", 100, edited = true)
    private val second = first.copy(id = "b".repeat(26), text = "Second", createdAt = 101)
    private val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Room", 1)), me)

    @Test fun selectionResolvesLatestRowsInReadingOrderAndForgetsDeletedContent() {
        val selection = MessageSelection()
        selection.toggle(second, "Alice")
        selection.toggle(first, "Bob")
        val changed = first.copy(text = "New text")
        val result = selection.rows(listOf(second, changed), null, thread = false)
        assertEquals(listOf(changed, second), result.map { it.post })
        assertEquals(result, selection.rows(listOf(second), changed, thread = true))
        val quote = ToolRequest(changed, "Bob", PostTool.Forward, result.drop(1)).quotation(UiStrings.English) {
            "https://chat.example.org/pl/${it.id}"
        }
        assertTrue(quote.contains("New text"))
        assertTrue(quote.indexOf(first.id) < quote.indexOf(second.id))
        assertTrue(quote.contains("Second"))
        assertFalse(quote.contains("First"))
        val remaining = selection.rows(listOf(second.copy(deleted = true), changed), null, thread = false)
        assertEquals(listOf(changed), remaining.map { it.post })
        selection.retain(remaining)
        selection.toggle(changed, "Bob")
        selection.toggle(first.copy(caption = PostCaption.Disappearing), "Bob")
        selection.toggle(first.copy(system = true), "Bob")
        assertEquals(0, selection.size)
    }

    @Test fun bulkSaveUsesOneRequestAndWaitsForConfirmation() = runTest {
        val result = CompletableDeferred<String>()
        val writes = mutableListOf<List<String>>()
        val reader = BookmarkReader(backgroundScope, MattermostBookmarks("fake") { request ->
            if (request.method == "GET") "[]" else {
                assertEquals("PUT", request.method)
                assertEquals("/api/v4/users/me/preferences", request.url.encodedPath)
                val payload = JSONArray(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                writes += List(payload.length()) { i ->
                    val value = payload.getJSONObject(i)
                    assertEquals("flagged_post", value.getString("category"))
                    assertEquals(me, value.getString("user_id"))
                    value.getString("name")
                }
                result.await()
            }
        }, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        runCurrent()
        assertFalse(reader.saveAll(listOf(first, second.copy(channelId = "unknown"))))
        assertTrue(reader.saveAll(listOf(first, second, first)))
        runCurrent()
        assertFalse(reader.saveAll(listOf(first)))
        assertEquals(listOf(listOf(first.id, second.id)), writes)
        assertEquals(setOf(first.id, second.id), reader.state.value.pending)
        assertTrue(reader.state.value.posts.isEmpty())
        result.complete("""{"status":"OK"}""")
        runCurrent()
        assertTrue(reader.state.value.pending.isEmpty())
        assertEquals(setOf(first.id, second.id), reader.state.value.ids)
        assertEquals(listOf(second, first), reader.state.value.posts)
    }

    @Test fun bulkWriteDoesNotRestoreDeletedContentOrUndoEditsWhileInFlight() = runTest {
        val result = CompletableDeferred<String>()
        val reader = BookmarkReader(backgroundScope, MattermostBookmarks("fake") { request ->
            if (request.method == "GET") "[]" else result.await()
        }, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        runCurrent()
        assertTrue(reader.saveAll(listOf(first, second)))
        runCurrent()
        reader.hidePost(first.id)
        reader.updateText(channel, second.id, "Changed")
        result.complete("""{"status":"OK"}""")
        runCurrent()
        assertEquals(listOf(second.copy(text = "Changed")), reader.state.value.posts)
    }

    @Test fun quotingCannotTurnSelectedMessagesIntoSlashCommandArguments() = runTest {
        val target = MessageTarget(channel)
        val cache = object : FeatureCache {
            override suspend fun read(key: String) = """{"text":"/poll question"}"""
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        val composer = MessageComposer(backgroundScope, cache, MessageSender { _, _, _ -> error("Unexpected send") },
            {}, StandardTestDispatcher(testScheduler))
        assertFalse(composer.appendText(target, "> Excerpt"))
        assertEquals("/poll question", composer.open(target).value.text)
        composer.edit(target, "//literal")
        assertTrue(composer.appendText(target, "> Excerpt"))
        assertEquals("//literal\n\n> Excerpt", composer.open(target).value.text)
    }

    @Test fun rejectedBulkWriteLeavesPreviouslySavedPostsAlone() = runTest {
        val reader = BookmarkReader(backgroundScope, MattermostBookmarks("fake") { request ->
            if (request.method == "GET") """[{"category":"flagged_post","name":"${first.id}"}]"""
            else """{"status":"FAIL"}"""
        }, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        runCurrent()
        assertTrue(reader.saveAll(listOf(first, second)))
        runCurrent()
        assertEquals(setOf(first.id), reader.state.value.ids)
        assertTrue(reader.state.value.pending.isEmpty())
        assertTrue(reader.state.value.posts.isEmpty())
    }

    @Test fun historyIsAuthorOnlyAndAcceptsArchivedRowsButNotAnotherPostsVersions() = runTest {
        var original = first.id
        var calls = 0
        val api = AccountApi("fake") { request ->
            calls++
            assertEquals("GET", request.method)
            assertEquals("/api/v4/posts/${first.id}/edit_history", request.url.encodedPath)
            assertEquals("no-store", request.header("Cache-Control"))
            """[{"id":"${second.id}","original_id":"$original","user_id":"$me","channel_id":"$channel",
                "message":"orig","delete_at":120,"create_at":100},
                {"original_id":"$original","user_id":"$me","channel_id":"$channel",
                "message":"v2","edit_at":110,"create_at":100,"metadata":{"files":[{"name":"notes.txt"}]}}]"""
        }
        assertTrue(runCatching { api.editHistory(first.copy(userId = channel), me) }.isFailure)
        assertTrue(runCatching { api.editHistory(first.copy(edited = false), me) }.isFailure)
        assertEquals(0, calls)
        assertEquals(listOf(PostRevision(110, "v2", listOf("notes.txt")), PostRevision(100, "orig", emptyList())),
            api.editHistory(first, me))
        original = second.id
        assertTrue(runCatching { api.editHistory(first, me) }.isFailure)
    }
}
