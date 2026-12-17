package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ReactionsTest {
    private val channel = "c".repeat(26)
    private val id = "p".repeat(26)
    private val me = "u".repeat(26)
    private val other = "v".repeat(26)
    private val post = ChatPost(id, channel, other, "Test", 1, reactions = listOf("heart:$other"))

    @Test fun frequentReactionsPersistAcrossSessionsAndUseRecencyForTies() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cache = object : FeatureCache {
            var data: String? = null
            override suspend fun read(key: String) = data
            override suspend fun write(key: String, data: String) { this.data = data }
            override suspend fun remove(key: String) { data = null }
        }
        val frequent = FrequentReactions(this, cache, dispatcher)
        assertEquals(quickEmoji.map { it.name }, frequent.names.value)
        listOf("rocket", "rocket", "wave", "clap").forEach(frequent::record)
        runCurrent()
        assertEquals(listOf("rocket", "clap", "wave", "+1", "heart", "joy"), frequent.names.value)
        val restored = FrequentReactions(this, cache, dispatcher)
        restored.record("wave")
        runCurrent()
        assertEquals(listOf("wave", "rocket", "clap", "+1", "heart", "joy"), restored.names.value)
    }

    @Test fun onlyConfirmedAdditionsCountTowardsTheQuickBar() = runTest {
        val api = MattermostReactions("fake") { request ->
            if (request.method == "DELETE") """{"status":"OK"}"""
            else Buffer().also { request.body!!.writeTo(it) }.readUtf8().also {
                if ("clap" in it) throw IOException()
            }
        }
        val reader = ReactionReader(this, api, {}, io = StandardTestDispatcher(testScheduler))
        for (name in listOf("rocket", "wave", "rocket", "clap")) {
            reader.toggle(post, me, name)
            runCurrent()
        }
        assertEquals(listOf("wave", "rocket"), reader.frequent.names.value.take(2))
        assertFalse("clap" in reader.frequent.names.value)
    }

    @Test fun metadataDeduplicatesPerUserAndRejectsForeignOrDeletedReactions() {
        val raw = JSONObject("""{"id":"$id","channel_id":"$channel","create_at":5,"metadata":{"reactions":[
            {"user_id":"$me","post_id":"$id","emoji_name":"+1"},
            {"user_id":"$me","post_id":"$id","emoji_name":"+1"},
            {"user_id":"$other","post_id":"$id","emoji_name":"+1"},
            {"user_id":"$me","post_id":"$id","emoji_name":"company-custom"},
            {"user_id":"$other","post_id":"$id","emoji_name":"heart","delete_at":10},
            {"user_id":"$me","post_id":"$me","emoji_name":"heart"},
            {"user_id":"$me","emoji_name":"a,b"},
            {"user_id":"bad","emoji_name":"heart"}
        ]}}""")
        val parsed = raw.toPost(id, channel)
        assertEquals(listOf("+1:$me", "+1:$other", "company-custom:$me"), parsed.reactions)
        val thread = ThreadPage(listOf(ThreadEntry(parsed)))
        assertEquals(thread, parseCachedThread(thread.serialize(), setOf(channel), id))
        val old = JSONObject(thread.serialize())
        old.getJSONArray("posts").getJSONObject(0).remove("reactions")
        assertTrue(parseCachedThread(old.toString(), setOf(channel), id).rows.single().post.reactions.isEmpty())
        assertTrue(raw.put("delete_at", 2).toPost(id, channel).reactions.isEmpty())
    }

    @Test fun onlyExactReactionIsChangedAndAckChecked() = runTest {
        var calls = 0
        val api = MattermostReactions("fake") { req ->
            calls++
            assertEquals("Bearer fake", req.header("Authorization"))
            if (req.method == "POST") {
                assertEquals("/api/v4/reactions", req.url.encodedPath)
                val text = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
                val sent = JSONObject(text)
                assertEquals(3, sent.length())
                assertEquals(me, sent.getString("user_id"))
                assertEquals(id, sent.getString("post_id"))
                assertEquals("+1", sent.getString("emoji_name"))
                text
            } else {
                assertEquals("DELETE", req.method)
                assertEquals("/api/v4/users/$me/posts/$id/reactions/+1", req.url.encodedPath)
                """{"status":"OK"}"""
            }
        }
        api.change(id, me, "+1", true)
        api.change(id, me, "+1", false)
        assertTrue(runCatching { api.change(id, me, "x/../y", false) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(2, calls)
        val malformed = MattermostReactions("fake") { """{"post_id":"$id","user_id":"$other","emoji_name":"+1"}""" }
        for (add in listOf(true, false)) {
            assertTrue(runCatching { malformed.change(id, me, "+1", add) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun togglesDeduplicateReconcileAndRestoreOnlyOwnReactionOnFailure() = runTest {
        val waiting = CompletableDeferred<Unit>()
        val methods = mutableListOf<String>()
        var expired = false
        var failure: IOException? = null
        val api = MattermostReactions("fake") { req ->
            methods += req.method
            waiting.await()
            failure?.let { throw it }
            if (req.method == "POST") Buffer().also { req.body!!.writeTo(it) }.readUtf8() else """{"status":"OK"}"""
        }
        val reader = ReactionReader(backgroundScope, api, { expired = true }, io = StandardTestDispatcher(testScheduler))
        fun seen() = post.withReactions(reader.state.value[id].orEmpty())
        val both = listOf("heart:$other", "heart:$me")
        repeat(2) { reader.toggle(post, me, "heart") }
        assertEquals(both, seen())
        runCurrent()
        assertEquals(listOf("POST"), methods)
        waiting.complete(Unit)
        runCurrent()
        failure = IOException()
        reader.toggle(post, me, "heart")
        assertEquals(post.reactions, seen())
        runCurrent()
        assertEquals(both, seen())
        assertTrue(reader.state.value.getValue(id).values.single().failed)
        reader.dismissFailure(post)
        val confirmed = post.copy(reactions = both)
        reader.reconcile(confirmed)
        assertTrue(reader.state.value.isEmpty())
        failure = null
        reader.toggle(confirmed, me, "heart")
        runCurrent()
        assertEquals(post.reactions, confirmed.withReactions(reader.state.value[id].orEmpty()))
        reader.reconcile(post)
        assertTrue(reader.state.value.isEmpty())
        failure = ChatHttpException(401)
        reader.toggle(post, me, "+1")
        runCurrent()
        assertTrue(expired)
        assertEquals(listOf("POST", "DELETE", "DELETE", "POST"), methods)
    }

    @Test fun websocketChangesInvalidateBothChannelAndThread() {
        for (event in listOf("reaction_added", "reaction_removed")) {
            val change = liveEvent("""{"event":"$event","broadcast":{"channel_id":"$channel"}}""")
            assertEquals(LiveEvent.Change(channel, posts = true, threads = true), change)
        }
    }

    @Test fun emojiCatalogHandlesMattermostNamesAndCustomFallback() {
        assertTrue(EmojiCatalog.all.size > 1400)
        assertEquals("+1", EmojiCatalog.search("thumbsup").first().name)
        assertEquals("rocket", EmojiCatalog.search("ракета").single().name)
        assertEquals("🇷🇺", EmojiCatalog.label("flag-ru"))
        assertEquals("ru", EmojiCatalog.search("🇷🇺").first().name)
        assertEquals("🏴‍☠️", EmojiCatalog.label("pirate_flag"))
        assertEquals("🤔", EmojiCatalog.label("thinking_face"))
        assertEquals(":company-custom:", EmojiCatalog.label("company-custom"))
        assertEquals("heart", EmojiCatalog.search(":heart:").first().name)
        assertTrue(EmojiCatalog.search("🚀").any { it.name == "rocket" })
    }
}
