package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
class ReactionFeedTest {
    @Test fun excerptKeepsRichTextAcrossBlocksAndDoesNotChangeTheOriginal() {
        val text = "# Title\n\n> **Bold** _italic_ ~~gone~~ `:D` :D\n\n" +
            "1. [label](https://example.org) ~team\n2. @alex :custom_wave:\n\n" +
            "| A | B |\n|---|---|\n| a | b |\n\n```\nx **y**\n```"
        val doc = readMarkdown(text)
        val spans = reactionExcerpt(doc.blocks)
        assertEquals("Title ❯ Bold italic gone :D 😄 1. label ~team 2. @alex :custom_wave: A · B a · b x **y**",
            spans.joinToString("") { it.text })
        assertEquals(listOf("Title", "Bold"), spans.filter { it.bold }.map { it.text })
        assertEquals("italic", spans.single { it.italic }.text)
        assertEquals("gone", spans.single { it.strike }.text)
        assertEquals(listOf(":D", "x **y**"), spans.filter { it.code }.map { it.text })
        assertEquals("label", spans.single { it.link != null }.text)
        assertEquals("~team", spans.single { it.chatLink != null }.text)
        assertEquals("@alex", spans.single { it.mention }.text)
        assertEquals("custom_wave", spans.single { it.customEmoji != null }.customEmoji)
        assertSame(doc, cachedMarkdown(text))
    }

    @Test fun excerptMarksOnlyMissingContentAndDoesNotSplitEmojiAtTheLimit() {
        fun preview(vararg parts: MarkdownSpan) =
            reactionExcerpt(listOf(MarkdownBlock.Body(parts.toList()))).joinToString("") { it.text }
        val full = "a".repeat(512)
        assertEquals(full, preview(MarkdownSpan(full + " \n  ")))
        assertEquals("$full…", preview(MarkdownSpan(full), MarkdownSpan(" new", bold = true)))
        val prefix = full.dropLast(1)
        assertEquals("$prefix…", preview(MarkdownSpan(prefix + "😄")))
        assertEquals("$prefix…", preview(MarkdownSpan(prefix), MarkdownSpan(":wave:", customEmoji = "wave")))
        assertEquals("a b", preview(MarkdownSpan("a" + " ".repeat(600) + "b")))
        assertEquals("", preview(MarkdownSpan(" \n ")))
    }

    private val me = "m".repeat(26)
    private val other = "a".repeat(26)
    private val channel = "c".repeat(26)
    private val dm = "d".repeat(26)
    private val post = "p".repeat(26)
    private val reply = "r".repeat(26)
    private val directory = Directory(listOf(
        ChatChannel(channel, ChannelKind.Public, "Test", 5, teamId = "team"),
        ChatChannel(dm, ChannelKind.Direct, "DM", 5, peerId = other),
    ), me, username = "tester")
    private val cache = object : FeatureCache {
        var data: String? = null
        override suspend fun read(key: String) = data
        override suspend fun write(key: String, data: String) { this.data = data }
        override suspend fun remove(key: String) { data = null }
    }

    private fun emoji(id: String, time: Long, name: String = "heart", actor: String = other) =
        JSONObject().put("post_id", id).put("user_id", actor).put("emoji_name", name).put("create_at", time)

    private fun message(id: String, vararg reactions: JSONObject, room: String = channel, author: String = me) =
        JSONObject().put("id", id).put("channel_id", room).put("user_id", author)
            .put("root_id", if (id == reply) post else "").put("message", "Message $id").put("create_at", 1)
            .put("metadata", JSONObject().put("reactions", JSONArray(reactions.toList())))

    private fun page(vararg rows: JSONObject): String {
        val order = JSONArray()
        val posts = JSONObject()
        rows.forEach { order.put(it.getString("id")); posts.put(it.getString("id"), it) }
        return JSONObject().put("order", order).put("posts", posts).toString()
    }

    private fun change(row: JSONObject, add: Boolean = true): LiveEvent.Change {
        val name = if (add) "reaction_added" else "reaction_removed"
        val data = JSONObject().put("reaction", row.toString())
        return liveEvent("""{"event":"$name","broadcast":{"channel_id":"$channel"},"data":$data}""") as LiveEvent.Change
    }

    private fun TestScope.reader(http: ChatHttp, rooms: Directory = directory, expired: () -> Unit = {}) =
        ReactionFeed(backgroundScope, http, cache, expired, StandardTestDispatcher(testScheduler)) {
            10_000L + testScheduler.currentTime
        }.also { it.updateDirectory(rooms); it.resume() }

    @Test fun interleavedReactionsGroupByExactReplyAndSortByLatestReaction() {
        val second = "b".repeat(26)
        val root = ChatPost(post, channel, me, "Root", 1)
        val first = root.copy(id = reply, reply = true, rootId = post, text = "First")
        val sibling = first.copy(id = "s".repeat(26), text = "Second")
        val feed = ReactionFeedState(entries = listOf(
            ReceivedReaction(root, "heart:$other", 25, false, 60),
            ReceivedReaction(first, "heart:$second", 10, true, 60),
            ReceivedReaction(sibling, "heart:$other", 45, false, 60),
            ReceivedReaction(first, "fire:$other", 40, true, 60),
            ReceivedReaction(first, "heart:$other", 50, false, 60),
        ), names = mapOf(other to "Alice", second to "Bob"))

        val groups = feed.entries.groupByPost()
        assertEquals(listOf(first, sibling, root), groups.map { it.post })
        val group = groups.first()
        assertEquals(50L, group.latest.at)
        assertEquals(listOf("heart:$other", "fire:$other", "heart:$second"), group.keys)
        assertEquals(mapOf("heart" to 2, "fire" to 1), group.counts)
        assertEquals(listOf("Alice", "Bob"), group.actors.map { feed.names[it] })
        assertEquals(listOf(true, false, false), groups.map { it.unread })
        assertEquals(2, feed.unread)
    }

    @Test fun markAllSeenIncludesDirectChatsAndPersistsWithoutHidingFutureReactions() = runTest {
        val foreign = "f".repeat(26)
        val group = "g".repeat(26)
        val rooms = directory.copy(channels = directory.channels + listOf(
            ChatChannel(foreign, ChannelKind.Private, "Elsewhere", 5, teamId = "another"),
            ChatChannel(group, ChannelKind.Group, "Group", 5),
        ))
        var recent = page()
        val online = reader(ChatHttp { _, _ -> recent }, rooms)
        advanceTimeBy(1_501)
        recent = page(
            message(post, emoji(post, 12_000), emoji(post, 12_004, "wave")),
            message(dm, emoji(dm, 12_001), room = dm),
            message(group, emoji(group, 12_002), room = group),
            message(foreign, emoji(foreign, 12_003), room = foreign),
        )
        online.refresh(force = true)
        runCurrent()
        val before = online.state.value
        assertEquals(4, before.unread(rooms, "team"))
        online.markAllSeen(rooms.copy(selfId = other), "team")
        assertEquals(before, online.state.value)
        repeat(2) { online.markAllSeen(rooms, "team") }
        assertEquals(0, online.state.value.unread(rooms, "team"))
        assertEquals(foreign, online.state.value.entries.single { it.unread }.post.channelId)
        runCurrent()
        online.pause()

        val restored = reader(ChatHttp { _, _ -> throw IOException("offline") }, rooms)
        runCurrent()
        assertEquals(before.entries.map { it.id }, restored.state.value.entries.map { it.id })
        restored.onChange(change(emoji(post, 12_004, "wave")))
        assertEquals(foreign, restored.state.value.entries.single { it.unread }.post.channelId)
        restored.onChange(change(emoji(post, 12_005, "fire")))
        assertEquals(1, restored.state.value.unread(rooms, "team"))
        assertEquals(2, restored.state.value.unread)
        restored.markAllSeen(rooms, null)
        assertEquals(0, restored.state.value.unread)
        assertEquals(6, restored.state.value.entries.size)
    }

    @Test fun silentHistoryReconcilesNewRepliesAndOnlyCountsTheWorkspaceAndDirectMessages() = runTest {
        var recent = page(message(post, emoji(post, 6), emoji(post, 7, actor = me), emoji(reply, 8)),
            message(reply, emoji(reply, 9, "vzhuh"), room = dm),
            message(other, emoji(other, 10), author = other),
            message(dm, emoji(dm, 11), room = "z".repeat(26)))
        var requests = 0
        val reader = reader(ChatHttp { path, json ->
            assertEquals("/posts/search", path)
            val body = JSONObject(json!!)
            assertEquals("from:tester", body.getString("terms"))
            assertEquals(60, body.getInt("per_page"))
            requests++
            recent
        })
        advanceTimeBy(1_501)
        val initial = reader.state.value
        assertEquals(listOf("vzhuh", "heart"), initial.entries.map { it.name })
        assertEquals(0, initial.unread)
        assertTrue(initial.entries.first().post.reply)
        repeat(12) { reader.refresh() }
        advanceTimeBy(2_000)
        assertEquals(1, requests)
        recent = page(message(post, emoji(post, 13_000, "rocket")),
            message(reply, emoji(reply, 9, "vzhuh"), emoji(reply, 13_200, "rocket"), room = dm))
        reader.refresh(force = true)
        runCurrent()
        val added = reader.state.value
        assertEquals(2, added.unread(directory, "team"))
        assertEquals(1, added.unread(directory, "elsewhere"))
        assertEquals(3, added.entries.size)
        reader.markSeen(setOf(added.entries.first().id))
        reader.refresh(force = true)
        runCurrent()
        assertEquals(1, reader.state.value.unread)
        assertEquals(0, reader.state.value.unread(directory, "elsewhere"))
    }

    @Test fun cachedReplyAvailableOfflineAndPurgedOnLosingAccess() = runTest {
        val online = reader(ChatHttp { _, _ -> page(message(reply, emoji(reply, 50))) })
        advanceTimeBy(1_501)
        val event = change(emoji(reply, 11_501, "wave"))
        online.onChange(event)
        online.onChange(event)
        online.onChange(change(emoji(reply, 11_503, actor = me)))
        assertEquals(1, online.state.value.unread)
        online.updateText(channel, reply, "Edit")
        runCurrent()
        online.pause()
        val offline = reader(ChatHttp { _, _ -> throw IOException("offline") })
        runCurrent()
        val received = offline.state.value.entries.first()
        assertEquals(post, received.post.rootId)
        assertEquals("Edit", received.post.text)
        assertEquals(1, offline.state.value.unread)
        offline.markSeen(setOf(received.id))
        offline.onChange(event)
        assertEquals(0, offline.state.value.unread)
        advanceTimeBy(1_501)
        assertEquals(SyncIssue.Offline, offline.state.value.sync.issue)
        offline.onChange(change(emoji(reply, 0, "wave"), add = false))
        assertEquals("heart", offline.state.value.entries.single().name)
        offline.updateDirectory(directory.copy(channels = emptyList()))
        runCurrent()
        assertTrue(offline.state.value.entries.isEmpty())
        assertTrue(decodeFeed(cache.data!!, me, setOf(channel)).entries.isEmpty())
    }

    @Test fun burstsBatchOnlyUnknownPostsAndDoNotTreatUnrelatedOldReactionsAsNew() = runTest {
        var batches = 0
        val reader = reader(ChatHttp { path, body ->
            if (path == "/posts/search") page(message(post))
            else {
                assertEquals("/posts/ids", path)
                batches++
                val ids = JSONArray(body!!)
                assertEquals(1, ids.length())
                assertEquals(reply, ids.getString(0))
                JSONArray().put(message(reply, emoji(reply, 1), emoji(reply, 12_000, "fire"))).toString()
            }
        })
        advanceTimeBy(1_501)
        val posted = message(other, author = other)
        reader.onChange(liveEvent("""{"event":"posted","data":{"post":$posted}}""") as LiveEvent.Change)
        repeat(30) {
            reader.onChange(change(emoji(other, 12_000)))
            reader.onChange(change(emoji(reply, 12_000, "fire")))
            reader.onChange(change(emoji(post, 12_000, "rocket")))
        }
        assertEquals(1, reader.state.value.unread)
        advanceTimeBy(1_501)
        assertEquals(1, batches)
        assertEquals(3, reader.state.value.entries.size)
        assertEquals(2, reader.state.value.unread)
        reader.onChange(liveEvent("""{"event":"post_deleted","data":{"post":${message(post)}}}""") as LiveEvent.Change)
        assertTrue(reader.state.value.entries.isEmpty())
    }

    @Test fun inFlightSearchCannotResurrectRemovedReactionsAndExpiryIsReported() = runTest {
        val slow = CompletableDeferred<String>()
        var calls = 0
        var expired = false
        val recent = page(message(post, emoji(post, 5)))
        val reader = reader(ChatHttp { _, _ ->
            when (++calls) {
                1 -> recent
                2 -> slow.await()
                else -> throw ChatHttpException(401)
            }
        }) { expired = true }
        advanceTimeBy(1_501)
        reader.refresh(force = true)
        runCurrent()
        reader.onChange(change(emoji(post, 0), add = false))
        slow.complete(recent)
        runCurrent()
        assertTrue(reader.state.value.entries.isEmpty())
        reader.refresh(force = true)
        runCurrent()
        assertTrue(expired)
    }

    @Test fun scheduledChangesAreIndependentAndInvalidReactionsDoNotStartLookups() {
        for (kind in listOf("created", "updated", "deleted")) {
            assertEquals(LiveEvent.Change(null, scheduled = true), liveEvent("""{"event":"scheduled_post_$kind"}"""))
        }
        assertNull(change(emoji("bad", 1)).reaction)
        assertNull(change(emoji(post, 1, "bad:name")).reaction)
        assertNull(change(emoji(post, 0)).reaction)
        assertFalse(change(emoji(post, 0), add = false).reaction!!.added)
    }

    @Test fun openingChecksPostsMissingFromRecentSearchBeforeDiscardingTheCachedCopy() = runTest {
        var searches = 0
        var batches = 0
        val reader = reader(ChatHttp { path, body ->
            if (path == "/posts/search") {
                if (++searches == 1) page(message(post, emoji(post, 5))) else page()
            } else if (path == "/users/ids") {
                assertEquals(other, JSONArray(body!!).getString(0))
                """[{"id":"$other","username":"alice"}]"""
            } else {
                assertEquals("/posts/ids", path)
                assertEquals(post, JSONArray(body!!).getString(0))
                when (++batches) {
                    1 -> throw IOException("offline")
                    2 -> JSONArray().put(message(post, emoji(post, 5))).toString()
                    else -> "[]"
                }
            }
        })
        advanceTimeBy(1_501)
        reader.pause()
        advanceTimeBy(300_001)
        reader.resume()
        advanceTimeBy(1_501)
        assertEquals(2, searches)
        assertEquals(0, batches)
        assertEquals(1, reader.state.value.entries.size)
        reader.show()
        runCurrent()
        assertEquals(2, searches)
        assertEquals(1, batches)
        assertEquals(SyncIssue.Offline, reader.state.value.sync.issue)
        assertEquals("@alice", reader.state.value.names[other])
        assertEquals(1, reader.state.value.entries.size)
        reader.refresh(force = true)
        runCurrent()
        assertEquals(1, reader.state.value.entries.size)
        assertEquals(0, reader.state.value.unread)
        reader.refresh(force = true)
        runCurrent()
        assertTrue(reader.state.value.entries.isEmpty())
        assertTrue(reader.state.value.names.isEmpty())
        assertTrue(decodeFeed(cache.data!!, me, setOf(channel)).entries.isEmpty())
        reader.onChange(change(emoji(post, 312_000, "wave")))
        assertTrue(reader.state.value.entries.isEmpty())
    }

    @Test fun oldPostMissingFromNewerSearchStillReportsReactionAddedOffline() = runTest {
        var first = true
        val reader = reader(ChatHttp { path, _ ->
            when (path) {
                "/posts/search" -> if (first) {
                    first = false
                    page(message(post, emoji(post, 12)))
                } else page()
                "/posts/ids" -> JSONArray().put(message(post, emoji(post, 12), emoji(post, 19_000, "wave"))).toString()
                else -> error("Unexpected request")
            }
        })
        advanceTimeBy(1_501)
        assertEquals(0, reader.state.value.unread)
        reader.pause()
        advanceTimeBy(300_001)
        reader.resume()
        advanceTimeBy(1_501)
        reader.refresh(force = true)
        runCurrent()
        assertEquals("wave", reader.state.value.entries.single { it.unread }.name)
    }

    @Test fun slowVerificationCannotOverrideALiveAdditionOrResurrectADeletedPost() = runTest {
        val batch = CompletableDeferred<String>()
        val original = message(post, emoji(post, 12))
        val second = message(other, emoji(other, 13))
        var first = true
        val reader = reader(ChatHttp { path, _ ->
            if (path == "/posts/ids") batch.await()
            else if (first) { first = false; page(original, second) }
            else page()
        })
        advanceTimeBy(1_501)
        reader.refresh(force = true)
        runCurrent()
        reader.onChange(change(emoji(post, 12_000, "wave")))
        reader.onChange(liveEvent("""{"event":"post_deleted","data":{"post":$second}}""") as LiveEvent.Change)
        batch.complete(JSONArray().put(second).toString())
        runCurrent()
        assertEquals(listOf("wave", "heart"), reader.state.value.entries.map { it.name })
        assertEquals(1, reader.state.value.unread)
        assertEquals(reader.state.value.entries, decodeFeed(cache.data!!, me, setOf(channel)).entries)
    }
}
