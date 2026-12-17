package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MessageSearchFiltersTest {
    private val self = "s".repeat(26)
    private val peer = "p".repeat(26)
    private val channel = "c".repeat(26)
    private val root = "r".repeat(26)
    private val reply = "b".repeat(26)
    private val file = "f".repeat(26)
    private val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Room", 1, slug = "room")), self)
    private fun post(id: String, message: String) = JSONObject().put("id", id).put("channel_id", channel)
        .put("create_at", 5).put("user_id", peer).put("message", message)
    private fun page(posts: List<JSONObject>): String {
        val rows = JSONObject().put(root, post(root, "Match unflagged parent"))
        val order = JSONArray()
        for (post in posts) {
            val id = post.getString("id")
            rows.put(id, post)
            order.put(id)
        }
        return JSONObject().put("order", order).put("posts", rows).toString()
    }

    @Test fun savedFiltersSurviveClearingRecentsAndOnlyRunForTheSameAccount() = runTest {
        val files = mutableMapOf<String, String>()
        val cache = object : FeatureCache {
            override suspend fun read(key: String) = files[key]
            override suspend fun write(key: String, data: String) { files[key] = data }
            override suspend fun remove(key: String) { files.remove(key) }
        }
        val received = mutableListOf<String>()
        val search = MessageSearch(this, MattermostSearch("fake") { error("Offline only") }, {},
            StandardTestDispatcher(testScheduler), history = cache, localSearch = { query, source ->
                received += query
                assertEquals(SearchScope.Replies, source.filters.scope)
                LocalMatches(emptyList(), emptyMap())
            })
        search.updateDirectory(directory)
        runCurrent()
        search.useLocal(true)
        search.filter(SearchFilters(scope = SearchScope.Replies))
        search.edit("test in:room", "in:room" to channel)
        val pin = search.entry()
        search.saved.toggle(pin)
        search.submit()
        runCurrent()
        search.clearHistory()
        search.updateDirectory(directory.copy(selfId = peer))
        runCurrent()
        assertTrue(search.saved.state.value.entries.isEmpty())
        search.replay(pin)
        runCurrent()
        assertEquals(1, received.size)
        search.updateDirectory(directory)
        runCurrent()
        assertTrue(search.recent.value.isEmpty())
        assertEquals(pin, search.saved.state.value.entries.single())
        search.replay(pin)
        runCurrent()
        assertEquals(List(2) { "test in:$channel" }, received)
        search.saved.toggle(pin)
        runCurrent()
        assertFalse(files.containsKey("saved-searches:$self"))
    }

    @Test fun scopeFiltersServerPageAndSkipsEmptyPagesWithoutSendingAdditionalTerms() = runTest {
        val first = List(60) { post(it.toString().padStart(26, 'a'), "plain") }
        var requests = 0
        val reader = MessageSearch(this, MattermostSearch("fake") { request ->
            val json = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            assertEquals("test", json.getString("terms"))
            assertEquals(requests++, json.getInt("page"))
            if (requests == 1) page(first) else page(listOf(post(reply, "https://example.org").put("root_id", root)))
        }, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        reader.edit("test")
        reader.filter(SearchFilters(scope = SearchScope.Links))
        reader.submit()
        runCurrent()
        assertEquals(2, requests)
        val result = reader.state.value.posts.single()
        assertEquals(reply, result.id)
        val room = directory.channels.single()
        assertTrue(SearchScope.Channels.accepts(result, room))
        assertFalse(SearchScope.Direct.accepts(result, room))
        assertTrue(SearchScope.Direct.accepts(result, room.copy(kind = ChannelKind.Group)))
        assertTrue(SearchScope.Replies.accepts(result, room))
        assertFalse(SearchScope.TopLevel.accepts(result, room))
        reader.updateText(channel, reply, "no link")
        assertTrue(reader.state.value.posts.isEmpty())
    }

    @Test fun savedReplyAfterEmptyPageMatchesLocallyAndUnbookmarkPurgesBothModes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = List(POSTS_PER_PAGE) { post(it.toString().padStart(26, 'a'), "Other") }
        val second = listOf(post(reply, "Match reply").put("root_id", root),
            post(channel, "Match hidden").put("channel_id", peer), post(self, "Match gone").put("delete_at", 1))
        val pages = mutableListOf<Int>()
        val api = MattermostBookmarks("fake") { request ->
            when (request.url.encodedPath) {
                "/api/v4/users/me/preferences/flagged_post" -> JSONArray((first + second).map {
                    JSONObject().put("category", "flagged_post").put("name", it.getString("id"))
                }).toString()
                "/api/v4/users/me/preferences/delete" -> """{"status":"OK"}"""
                "/api/v4/users/me/posts/flagged" -> {
                    val number = request.url.queryParameter("page")!!.toInt()
                    pages += number
                    assertEquals("GET", request.method)
                    assertFalse(request.url.toString().contains("Match"))
                    page(if (number == 0) first else second)
                }
                else -> error("Unexpected request")
            }
        }
        val bookmarks = BookmarkReader(this, api, {}, dispatcher)
        val search = MessageSearch(backgroundScope, MattermostSearch("fake") { error("No server terms") }, {},
            dispatcher, bookmarks = bookmarks, localSearch = { _, source ->
                assertTrue(source.filters.bookmarked)
                assertTrue(reply in source.bookmarkIds)
                LocalMatches(source.bookmarks.filter { it.id == reply }, emptyMap())
            })
        bookmarks.updateDirectory(directory)
        search.updateDirectory(directory)
        runCurrent()
        search.filter(SearchFilters(bookmarked = true))
        search.edit("in:room from:sam Match", "from:sam" to peer)
        search.submit()
        runCurrent()
        assertEquals(listOf(0, 1), pages)
        val hit = search.state.value.posts.single()
        assertEquals(reply, hit.id)
        assertEquals(root, hit.rootId)
        assertNull(search.state.value.nextPage)
        assertTrue(bookmarks.state.value.posts.isEmpty())
        search.useLocal(true)
        runCurrent()
        assertEquals(listOf(hit), search.state.value.posts)
        bookmarks.change(hit, false)
        runCurrent()
        assertTrue(search.state.value.posts.isEmpty())
        search.useLocal(false)
        assertTrue(search.state.value.posts.isEmpty())
        assertEquals(listOf(0, 1), pages)
        search.filter(SearchFilters())
        assertFalse(search.state.value.filters.bookmarked)
        assertTrue(search.state.value.posts.isEmpty())
    }

    @Test fun emptyBookmarkedFileQueryUsesFlaggedEndpointAndReplayPreservesMode() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val image = post(reply, "Picture").put("file_ids", JSONArray().put(file))
            .put("metadata", JSONObject("""{"files":[{"id":"$file","mime_type":"image/png","name":"photo.png"}]}"""))
        val bookmarks = BookmarkReader(this, MattermostBookmarks("fake") { request ->
            assertEquals("/api/v4/users/me/posts/flagged", request.url.encodedPath)
            page(listOf(image, post(peer, "Picture text only")))
        }, {}, dispatcher)
        val search = MessageSearch(backgroundScope, MattermostSearch("fake") { error("No file search") }, {},
            dispatcher, bookmarks = bookmarks)
        search.updateDirectory(directory)
        val filters = SearchFilters(true, SearchFileType.Images)
        search.filter(filters)
        search.submit()
        runCurrent()
        assertEquals(reply, search.state.value.posts.single().id)
        assertTrue(search.recent.value.isEmpty())
        search.edit("photo")
        search.submit()
        runCurrent()
        search.clear()
        search.replay(search.recent.value.single())
        runCurrent()
        assertEquals(filters, search.state.value.filters)
        assertEquals(reply, search.state.value.posts.single().id)
        assertEquals("photo.png", search.state.value.fileNames[reply])
    }

    @Test fun confirmedRemovalWinsEvenWithoutPreferences() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bookmarks = BookmarkReader(this, MattermostBookmarks("fake") { request ->
            when (request.url.encodedPath) {
                "/api/v4/users/me/preferences/flagged_post" -> throw java.io.IOException()
                "/api/v4/users/me/preferences/delete" -> """{"status":"OK"}"""
                else -> page(listOf(post(reply, "Match")))
            }
        }, {}, dispatcher)
        val search = MessageSearch(backgroundScope, MattermostSearch("fake") { error("Unexpected request") }, {},
            dispatcher, bookmarks = bookmarks)
        bookmarks.updateDirectory(directory)
        search.updateDirectory(directory)
        search.filter(SearchFilters(bookmarked = true))
        search.submit()
        runCurrent()
        assertNull(bookmarks.state.value.ids)
        bookmarks.change(search.state.value.posts.single(), false)
        runCurrent()
        assertTrue(search.state.value.posts.isEmpty())
        search.submit()
        runCurrent()
        assertTrue(search.state.value.posts.isEmpty())
    }

    @Test fun onlineFileHitsAreJoinedToTheirOwnPostAndCanOpenAReply() = runTest {
        val requests = mutableListOf<String>()
        val api = MattermostSearch("fake") { request ->
            val json = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            requests += request.url.encodedPath
            when (request.url.encodedPath) {
                "/api/v4/files/search" -> {
                    assertEquals("report", JSONObject(json).getString("terms"))
                    """{"order":["$peer","$file","$root"],"file_infos":{
                        "$peer":{"id":"$peer","name":"report.mp4","post_id":"$peer"},
                        "$file":{"id":"$file","name":"Report.PDF","post_id":"$reply","channel_id":"$channel"},
                        "$root":{"id":"$root","name":"Detached.pdf","post_id":"$root"}}}"""
                }
                "/api/v4/posts/ids" -> {
                    assertEquals(JSONArray(listOf(reply, root)).toString(), json)
                    JSONArray(listOf(post(root, "Detached"), post(reply, "Report").put("root_id", root)
                        .put("file_ids", JSONArray().put(file)))).toString()
                }
                else -> error("Unexpected request")
            }
        }
        val search = MessageSearch(this, api, {}, StandardTestDispatcher(testScheduler))
        search.updateDirectory(directory)
        search.filter(SearchFilters(type = SearchFileType.Documents))
        search.edit("report")
        search.submit()
        runCurrent()
        assertEquals(listOf("/api/v4/files/search", "/api/v4/posts/ids"), requests)
        assertEquals(mapOf(reply to "Report.PDF"), search.state.value.fileNames)
        assertEquals(root, search.state.value.posts.single().rootId)
        search.hidePost(reply)
        assertTrue(search.state.value.fileNames.isEmpty())
    }

    @Test fun deleteWhileBookmarkPageIsInFlightCannotRestoreThePost() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val response = CompletableDeferred<String>()
        val bookmarks = BookmarkReader(this, MattermostBookmarks("fake") { response.await() }, {}, dispatcher)
        val search = MessageSearch(backgroundScope, MattermostSearch("fake") { error("Unexpected request") }, {},
            dispatcher, bookmarks = bookmarks)
        search.updateDirectory(directory)
        search.filter(SearchFilters(bookmarked = true))
        search.submit()
        runCurrent()
        assertTrue(search.state.value.loading)
        search.hidePost(reply)
        response.complete(page(listOf(post(reply, "Deleted"), post(peer, "Still here"))))
        runCurrent()
        assertEquals(peer, search.state.value.posts.single().id)
    }

    @Test fun cachedFileFilterMatchesNamesAndCaptionsOnlyForRequestedKind() {
        val doc = ChatPost(reply, channel, peer, "status", 1, files = listOf(Attachment(file, "File.PDF"),
            Attachment(root, "Movie.mp4")))
        assertTrue(LocalQuery("file", directory, type = SearchFileType.Documents).matches(doc, null))
        assertFalse(LocalQuery("movie", directory, type = SearchFileType.Documents).matches(doc, null))
        assertTrue(LocalQuery("status", directory, type = SearchFileType.Video).matches(doc, null))
        assertFalse(LocalQuery("", directory, type = SearchFileType.Images).matches(doc, null))
        assertTrue(LocalQuery("", directory, type = SearchFileType.Images).matches(doc.copy(imageIds = listOf(file)), null))
        val documents = doc.copy(files = listOf(Attachment(file, "Plan.pdf"), Attachment(root, "Report.pdf")))
        assertEquals("Report.pdf", SearchFileType.Documents.filename(documents, "report"))
    }
}
