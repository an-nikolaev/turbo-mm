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
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ChannelInfoReaderTest {
    private val channel = "c".repeat(26)
    private val other = "d".repeat(26)
    private val fileId = "f".repeat(26)
    private val directory = Directory(listOf(channel, other).map { ChatChannel(it, ChannelKind.Public, it, 1) })
    private val banner = ChannelBanner("Visit [docs](https://example.org/) or ~test", "#475089")
    private val details = JSONObject().put("id", channel).put("banner_info", JSONObject()
        .put("enabled", true).put("text", banner.text).put("background_color", banner.backgroundColor))
    private val bookmarkPath = "/channels/$channel/bookmarks?bookmarks_since=0"
    private val key = "thread:$channel:info"
    private val rows = mutableMapOf<String, String>()
    private val cache = object : FeatureCache {
        override suspend fun read(key: String) = rows[key]
        override suspend fun write(key: String, data: String) { rows[key] = data }
        override suspend fun remove(key: String) { rows.remove(key) }
    }
    private val requests = mutableListOf<String>()
    private var expired = 0

    @Test fun memberCountsYieldToTimelineAndStayScopedAndCached() = runTest {
        val http = ChatHttp { path, _ ->
            requests += path
            if (path.endsWith("/stats")) """{"channel_id":"$channel","member_count":53}""" else "[]"
        }
        val info = ChannelInfoReader(backgroundScope, http, cache, {}, StandardTestDispatcher(testScheduler),
            showMembers = true)
        val chats = directory.copy(banners = mapOf(channel to null, other to null))
        info.open(channel, chats)
        advanceTimeBy(800)
        info.open(other, chats)
        advanceTimeBy(1000)
        assertNull(info.state.value.memberCount)
        assertEquals(listOf("/channels/$other/stats"), requests.filter { it.endsWith("/stats") })
        info.open(channel, chats)
        advanceTimeBy(1000)
        assertEquals(53, info.state.value.memberCount)
        info.open(channel, chats)
        assertEquals(53, info.state.value.memberCount)
        advanceTimeBy(1000)
        assertEquals(1, requests.count { it == "/channels/$channel/stats" })
        info.open(other, Directory(listOf(ChatChannel(other, ChannelKind.Direct, "DM", 1)), banners = chats.banners))
        advanceTimeBy(1000)
        assertNull(info.state.value.memberCount)
        assertEquals(1, requests.count { it == "/channels/$other/stats" })
    }

    private fun TestScope.reader(request: suspend (String) -> String): ChannelInfoReader {
        val http = ChatHttp { path, body ->
            assertNull(body)
            requests += path
            request(path)
        }
        return ChannelInfoReader(backgroundScope, http, cache, { expired++ }, StandardTestDispatcher(testScheduler))
    }

    private fun link(order: Int, target: String = "~test") = JSONObject().put("id", order.toString().padStart(26, '0'))
        .put("channel_id", channel).put("sort_order", order).put("type", "link")
        .put("display_name", "Label $order").put("link_url", target)

    @Test fun linksAndFilesAreSortedScopedFilteredAndCachedWithoutOtherFields() = runTest {
        val file = link(2).put("type", "file").put("file_id", fileId).put("file",
            JSONObject().put("id", fileId).put("name", "a.txt").put("size", 21).put("private", "unneeded"))
        val data = JSONArray().put(link(3, "https://example.org/")).put(file).put(link(1).put("emoji", "paperclip"))
            .put(link(4).put("delete_at", 12)).put(link(5, "javascript:alert(1)"))
            .put(link(6).put("channel_id", other)).put(link(7, "https://account:secret@example.org/"))
            .put(link(8).put("type", "file").put("file_id", "../a"))
            .put(link(9).put("type", "file").put("file_id", other).put("file", file.getJSONObject("file")))
        val reader = reader { path -> assertEquals(bookmarkPath, path); data.toString() }
        val fresh = directory.copy(banners = JSONArray().put(details).channelBanners())
        reader.open(channel, fresh)
        assertEquals(banner, reader.state.value.banner)
        advanceTimeBy(200)
        assertTrue(requests.isEmpty())
        advanceTimeBy(100)
        assertEquals(listOf(bookmarkPath), requests)
        val bookmarks = reader.state.value.bookmarks
        assertEquals(listOf("Label 1", "Label 2", "Label 3"), bookmarks.map { it.displayName })
        assertEquals("~test", bookmarks.first().linkUrl)
        assertEquals("paperclip", bookmarks.first().emoji)
        assertNull(bookmarks[1].linkUrl)
        assertEquals(Attachment(fileId, "a.txt", 21), bookmarks[1].file)
        assertEquals("https://example.org/", bookmarks.last().linkUrl)
        assertFalse(rows.getValue(key).contains("unneeded"))
        val offline = reader { throw IOException() }
        offline.open(channel, directory)
        runCurrent()
        assertEquals(reader.state.value, offline.state.value)
        advanceTimeBy(500)
        assertEquals(reader.state.value, offline.state.value)
    }

    @Test fun fileAliasDoesNotReplaceItsFilenameAndRelativeLinksStayOnThisServer() {
        val data = JSONArray().put(link(1, "/team/channels/ops")).put(link(2, "//example.org"))
            .put(link(3).put("type", "file").put("file_id", fileId).put("display_name", "Manual"))
            .put(link(4, "/admin")).put(link(5, "https:example.org"))
        val rows = data.channelBookmarks(channel)
        assertEquals(2, rows.size)
        assertEquals("$SERVER/team/channels/ops", rows.first().linkUrl)
        assertEquals("Manual", rows.last().displayName)
        assertEquals(Attachment(fileId, ""), rows.last().file)
        val cached = ChannelInfo(channel, rows)
        assertEquals(cached, parseCachedChannelInfo(channel, cached.serialize()))
        val body = readMarkdown("[Team](~ops)").blocks.single() as MarkdownBlock.Body
        assertEquals(ChatLink.Channel("ops"), body.spans.single().chatLink)
    }

    @Test fun omissionRequiresDetailButExplicitNullAndDisabledClearTheCachedBanner() = runTest {
        val missing = JSONArray("""[{"id":"$channel"}]""").channelBanners()
        assertFalse(channel in missing)
        val cleared = JSONArray("""[{"id":"$channel","banner_info":null}]""").channelBanners()
        assertTrue(channel in cleared)
        val disabled = JSONArray("""[{"id":"$channel","banner_info":{"enabled":false,"text":"hidden"}}]""")
        assertEquals(cleared, disabled.channelBanners())
        val reader = reader { if (it == bookmarkPath) "[]" else { assertEquals("/channels/$channel", it); details.toString() } }
        reader.open(channel, directory)
        advanceTimeBy(300)
        assertEquals(banner, reader.state.value.banner)
        assertTrue(key in rows)
        reader.open(channel, directory.copy(banners = cleared))
        runCurrent()
        assertNull(reader.state.value.banner)
        assertFalse(key in rows)
        advanceTimeBy(300)
        assertEquals(1, requests.count { it == "/channels/$channel" })
    }

    @Test fun newDirectoryWinsWhileSlowDetailIsInFlightAndBookmarkEventsAreCoalesced() = runTest {
        val detail = CompletableDeferred<String>()
        var page = JSONArray().put(link(1)).toString()
        val reader = reader { if (it == bookmarkPath) page else detail.await() }
        reader.open(channel, directory)
        advanceTimeBy(300)
        assertEquals(1, reader.state.value.bookmarks.size)
        val changed = banner.copy(text = "Changed")
        reader.directory(directory.copy(banners = mapOf(channel to changed)))
        repeat(5) { reader.refresh(channel) }
        page = "[]"
        detail.complete(details.toString())
        advanceTimeBy(300)
        assertEquals(ChannelInfo(channel, banner = changed), reader.state.value)
        assertEquals(2, requests.count { it == bookmarkPath })
        reader.refresh(other)
        advanceTimeBy(300)
        assertEquals(2, requests.count { it == bookmarkPath })
        assertEquals(reader.state.value, parseCachedChannelInfo(channel, rows.getValue(key)))
    }

    @Test fun switchingAndClosingCancelRequestsAndNeverExposeThePreviousChannel() = runTest {
        var cancelled = 0
        val reader = reader { try { awaitCancellation() } finally { cancelled++ } }
        reader.open(channel, directory.copy(banners = mapOf(channel to banner)))
        advanceTimeBy(300)
        reader.open(other, directory)
        assertEquals(ChannelInfo(other), reader.state.value)
        advanceTimeBy(300)
        assertEquals(1, cancelled)
        reader.pause()
        runCurrent()
        assertEquals(3, cancelled)
        reader.refresh()
        advanceTimeBy(300)
        reader.close()
        runCurrent()
        assertEquals(5, cancelled)
        assertEquals(ChannelInfo(), reader.state.value)
        reader.open("invalid", directory)
        advanceTimeBy(300)
        assertEquals(5, requests.size)
    }

    @Test fun unsupportedBookmarksDoNotHideBannersButAccessLossPurgesTheChannel() = runTest {
        var status = 501
        val reader = reader { throw ChatHttpException(status) }
        val fresh = directory.copy(banners = mapOf(channel to banner))
        reader.open(channel, fresh)
        advanceTimeBy(300)
        assertEquals(banner, reader.state.value.banner)
        assertTrue(key in rows)
        status = 403
        reader.refresh()
        advanceTimeBy(300)
        assertEquals(ChannelInfo(), reader.state.value)
        assertFalse(key in rows)
        assertEquals(0, expired)
        status = 401
        reader.open(channel, fresh)
        advanceTimeBy(300)
        assertEquals(1, expired)
    }
}
