package dev.mmalt

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SearchSuggestionsTest {
    private val self = "s".repeat(26)
    private val peer = "u".repeat(26)
    private val room = "r".repeat(26)
    private val other = "v".repeat(26)
    private val dm = "d".repeat(26)
    private val first = ChatChannel(room, ChannelKind.Public, "Mobile", 3, slug = "mobile", teamName = "A")
    private val channels = listOf(first, ChatChannel(dm, ChannelKind.Direct, "", 2, peerId = peer),
        first.copy(id = other, updatedAt = 1, teamName = "B"))
    private val directory = Directory(channels, self, names = mapOf(peer to "@alex"), username = "sam")
    private val ui = UiStrings.English

    @Test fun filtersPreserveWordsToBothSidesOfTheCaret() {
        fun value(text: String, at: Int = text.length) = TextFieldValue(text, TextRange(at))
        val text = "ping from:@al.old in:room"
        val token = value(text, 13).searchFilter()!!
        assertEquals("@al", token.prefix)
        val replaced = token.complete(text, "alex")
        assertEquals("ping from:alex in:room", replaced.text)
        assertEquals(TextRange(15), replaced.selection)
        val next = replaced.addFilter("before")
        assertEquals("ping from:alex before: in:room", next.text)
        assertEquals("ping from:alex before:2026-12-16 in:room",
            next.searchFilter()!!.complete(next.text, "2026-12-16").text)
        assertEquals("one after: two", value("one two", 2).addFilter("after").text)
        assertEquals("in:@alex ", value("in: @al").searchFilter()!!.complete("in: @al", "@alex").text)
        assertEquals("from: ", value("from:").searchFilter()!!.complete("from:", "").text)
        assertNull(value("testfrom:mail").searchFilter())
        assertNull(value("https://example.org/in:room").searchFilter())
        assertNull(value("\"quoted from:me").searchFilter())
        assertNull(value("from:a/path").searchFilter())
        assertNull(TextFieldValue("in:a", TextRange(2, 4)).searchFilter())
    }

    @Test fun manualDirectLookupCannotCreateANewConversationOnTheServer() = runTest {
        val calls = mutableListOf<String>()
        val api = MattermostSearch("fake") { request ->
            calls += JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).getString("terms")
            """{"order":[],"posts":{}}"""
        }
        val reader = MessageSearch(this, api, {}, StandardTestDispatcher(testScheduler))
        reader.updateDirectory(directory)
        for (text in listOf("in:@alex", "notes in: @unknown", "test -channel:~@unknown")) {
            reader.edit(text)
            reader.submit()
            reader.retry()
            runCurrent()
            assertEquals(SearchIssue.DirectChoice, reader.state.value.issue)
        }
        assertTrue(calls.isEmpty())
        assertTrue(reader.recent.value.isEmpty())
        reader.edit("in:@alex \"literal in:@other\"", "in:@alex" to dm)
        reader.submit()
        runCurrent()
        assertEquals("in:$dm \"literal in:@other\"", calls.single())
    }

    @Test fun usersStartWithSelfThenRecentPeersAndChannelsKeepTheirTeam() {
        val users = directory.searchAuthors(channels, null, "", false, emptyList(), ui)
        assertEquals(listOf("sam", "alex"), users.map { it.token })
        val remote = Person(other, "Alexa", "alexa")
        val typed = directory.searchAuthors(channels, null, "al", false, listOf(remote), ui)
        assertEquals(listOf("alex", "alexa"), typed.map { it.token })
        val chats = directory.searchChannels(channels, null, "", false, ui)
        assertEquals(listOf("mobile", "@alex", "mobile"), chats.map { it.token })
        assertEquals(listOf("A", "B"), chats.filter { it.token == "mobile" }.map { it.subtitle.substringAfterLast(" · ") })
        val noHandles = directory.copy(names = mapOf(peer to "Alex"))
        assertEquals(peer, noHandles.searchAuthors(channels, null, "Alex", true, emptyList(), ui).single().id)
        assertTrue(noHandles.searchAuthors(channels, null, "Alex", false, emptyList(), ui).isEmpty())
    }

    @Test fun chosenChannelAndAuthorSurviveEditingAndReplayWithoutChangingQuotedText() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val values = mutableListOf<String>()
        val remote = MattermostSearch("fake") { request ->
            values += JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).getString("terms")
            """{"order":[],"posts":{}}"""
        }
        val reader = MessageSearch(this, remote, {}, dispatcher, localSearch = { query, _ ->
            values += "local $query"
            LocalMatches(emptyList(), emptyMap())
        })
        reader.updateDirectory(directory)
        reader.edit("in:mobile ", "in:mobile" to other)
        reader.edit("in:mobile from:alex ", "from:alex" to peer)
        val text = "in:mobile from:alex \"from:alex in:mobile\" in:mobile2"
        reader.edit(text)
        assertTrue(reader.recent.value.isEmpty())
        reader.submit()
        runCurrent()
        val expected = "in:$other from:alex \"from:alex in:mobile\" in:mobile2"
        assertEquals(expected, values.single())
        reader.useLocal(true)
        runCurrent()
        assertEquals("local in:$other from:$peer \"from:alex in:mobile\" in:mobile2", values.last())
        reader.clear()
        reader.replay(reader.recent.value.last())
        runCurrent()
        assertEquals(expected, values.last())
        assertEquals(text, reader.state.value.query)
        assertFalse(reader.state.value.local)
        reader.edit("in:mob")
        reader.edit("in:mobile")
        reader.submit()
        runCurrent()
        assertEquals("in:mobile", values.last())
    }

    @Test fun historyIsScopedCappedAndClearedEvenWhenRestoreIsSlow() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val saved = mutableMapOf<String, String>()
        var hold: CompletableDeferred<Unit>? = null
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? {
                val value = saved[key]
                hold?.await()
                return value
            }
            override suspend fun write(key: String, data: String) { saved[key] = data }
            override suspend fun remove(key: String) { saved.remove(key) }
        }
        val history = SearchHistory(this, cache, dispatcher)
        history.select(self)
        repeat(15) { history.record(RecentSearch("query $it", false, emptyMap())) }
        val chosen = RecentSearch("in:mobile", true, mapOf("in:mobile" to other))
        history.record(chosen)
        history.record(chosen)
        runCurrent()
        assertEquals(12, history.recent.value.size)
        assertEquals("query 4", history.recent.value.last().query)
        assertEquals(setOf("search-history:$self"), saved.keys)
        history.select(peer)
        runCurrent()
        assertTrue(history.recent.value.isEmpty())
        history.select(self)
        runCurrent()
        assertEquals(chosen, history.recent.value.first())
        hold = CompletableDeferred()
        history.select(self)
        runCurrent()
        history.clear()
        hold.complete(Unit)
        runCurrent()
        assertTrue(history.recent.value.isEmpty())
        assertTrue(saved.isEmpty())
    }
}
