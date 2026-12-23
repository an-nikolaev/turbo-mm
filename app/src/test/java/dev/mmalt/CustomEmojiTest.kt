package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class CustomEmojiTest {
    private val id = "e".repeat(26)
    private val one = """[{"id":"$id","name":"vzhuh"}]"""
    private val page = (1..200).joinToString(",", "[", "]") {
        """{"id":"${it.toString().padStart(26, 'x')}","name":"test-$it"}"""
    }
    private class Cache(var value: String? = null) : FeatureCache {
        override suspend fun read(key: String) = value
        override suspend fun write(key: String, data: String) { value = data }
        override suspend fun remove(key: String) { value = null }
    }

    @Test fun combinedSearchSupportsShortcodesTransliterationAndOriginalAliases() {
        val index = CustomEmojiIndex(mapOf("after-vzhu" to id, "vzhuh" to id, "heart" to id,
            "bad/name" to id, "invalid" to "../bad", "rocket-custom" to id))
        for (query in listOf(":vzhu", ":взху", "ВЖУХ", ":vzhuh:")) {
            val first = index.search(query, limit = 1).single()
            assertEquals("vzhuh", first.name)
            assertEquals(":vzhuh:", first.unicode)
            assertEquals(id, first.customId)
        }
        assertEquals(id, index["VZHUH"])
        assertNull(index["heart"])
        assertNull(index["bad/name"])
        assertNull(index["invalid"])
        assertNull(index.search("rocket").first().customId)
        assertTrue(index.search("rocket").any { it.name == "rocket-custom" })
        assertEquals("heart", EmojiCatalog.search("хеарт").first().name)
        assertEquals("rocket", index.search("ракета").single().name)
        val picker = index.search("")
        assertNotNull(picker.first().customId)
        assertEquals(picker.size, picker.distinctBy { it.name }.size)
    }

    @Test fun mattermostNamesAndAliasesResolveToOneSelectableReactionEach() {
        val all = EmojiCatalog.all
        assertEquals(3301, all.size)
        assertEquals(all.size, all.distinctBy { it.name }.size)
        val names = mutableSetOf<String>()
        checkNotNull(javaClass.getResourceAsStream("/dev/mmalt/reaction-names.txt")).bufferedReader().forEachLine {
            val fields = it.split(' ')
            for (name in fields.drop(1)) {
                assertTrue(name, names.add(name))
                assertEquals(name, fields.first(), EmojiCatalog.label(name))
            }
        }
        assertEquals(4457, names.size)
        assertEquals("🥲", EmojiCatalog.label("smiling_face_with_tear"))
        assertEquals("🪲", EmojiCatalog.label("beetle"))
        assertEquals("🐞", EmojiCatalog.label("ladybug"))
        assertEquals("🥷🏽", EmojiCatalog.label("ninja_medium_skin_tone"))
        assertEquals("🧑🏾‍🎨", EmojiCatalog.label("artist_medium_dark_skin_tone"))
        assertEquals("star-struck", EmojiCatalog.search("grinning_face_with_star_eyes").single().name)
        assertEquals("ninja", EmojiCatalog.search("ниндзя").first().name)
        assertEquals("smiling_face_with_tear", EmojiCatalog.search("🥲").first().name)
        assertEquals(MATTERMOST_EMOJI_ID, EmojiCatalog.search("mattermost").first().customId)
    }

    @Test fun legacySearchTermsCannotReplaceACustomEmojiInAMessage() {
        val index = CustomEmojiIndex(mapOf("alpaca" to id))
        assertEquals(id, index.search("alpaca").first().customId)
        val body = readMarkdown(":alpaca:").blocks.single() as MarkdownBlock.Body
        assertEquals("alpaca", body.spans.single().customEmoji)
    }

    @Test fun readsAllPagesIntoOneSnapshotAndRestoresOffline() = runTest {
        val cache = Cache()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val paths = mutableListOf<String>()
        val api = ChatHttp { path, body ->
            assertNull(body)
            paths += path
            if (paths.size == 1) page else one
        }
        val reader = CustomEmojiReader(this, api, cache, {}, dispatcher)
        reader.refresh()
        reader.refresh()
        runCurrent()
        assertEquals(201, reader.index.value.byName.size)
        assertEquals(id, reader.index.value["vzhuh"])
        reader.refresh()
        runCurrent()
        assertEquals(listOf("/emoji?page=0&per_page=200&sort=name", "/emoji?page=1&per_page=200&sort=name"), paths)
        val offline = CustomEmojiReader(this, ChatHttp { _, _ -> throw IOException() }, cache, {}, dispatcher)
        offline.refresh()
        runCurrent()
        assertEquals(reader.index.value.byName, offline.index.value.byName)
    }

    @Test fun liveCatalogSkipsFullScansButHandlesEventsAndRestFallback() = runTest {
        var calls = 0
        val reader = CustomEmojiReader(this, ChatHttp { _, _ ->
            if (++calls == 3) "[]" else one
        }, Cache(), {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        reader.refresh(live = true)
        runCurrent()
        reader.refresh(live = true)
        repeat(59) {
            advanceTimeBy(60_000)
            reader.refresh(live = true)
            runCurrent()
        }
        assertEquals(1, calls)
        advanceTimeBy(60_000)
        reader.refresh(live = true)
        runCurrent()
        assertEquals(2, calls)
        reader.refresh(force = true)
        runCurrent()
        assertNull(reader.index.value["vzhuh"])
        reader.pause()
        reader.refresh()
        reader.refresh(live = true)
        runCurrent()
        assertEquals(3, calls)
        advanceTimeBy(600_000)
        reader.refresh()
        runCurrent()
        assertEquals(4, calls)
        assertEquals(id, reader.index.value["vzhuh"])
    }

    @Test fun coldOfflineStartLetsTheLocalReadFinishWithoutStartingHttp() = runTest {
        val saved = CompletableDeferred<String>()
        var reads = 0
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String { reads++; return saved.await() }
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) {}
        }
        var calls = 0
        val reader = CustomEmojiReader(this, ChatHttp { _, _ -> calls++; "[]" },
            cache, {}, StandardTestDispatcher(testScheduler))
        reader.refresh()
        runCurrent()
        reader.disconnected()
        saved.complete("""{"vzhuh":"$id"}""")
        runCurrent()
        assertEquals(1, reads)
        assertEquals(0, calls)
        assertEquals(id, reader.index.value["vzhuh"])
        reader.refresh()
        runCurrent()
        assertEquals(1, calls)
        assertNull(reader.index.value["vzhuh"])
    }

    @Test fun quickReturnKeepsTheShortDeadlineUntilATrulyLiveScan() = runTest {
        for (pause in listOf(true, false)) {
            var calls = 0
            val reader = CustomEmojiReader(this, ChatHttp { _, _ -> if (++calls == 1) "[]" else one },
                Cache(), {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
            reader.refresh(live = true)
            runCurrent()
            advanceTimeBy(60_000)
            if (pause) reader.pause() else reader.disconnected(noNetwork = false)
            advanceTimeBy(120_000)
            reader.refresh()
            reader.refresh(live = true)
            runCurrent()
            assertEquals(1, calls)
            advanceTimeBy(420_000)
            reader.refresh(live = true)
            runCurrent()
            assertEquals(2, calls)
            assertEquals(id, reader.index.value["vzhuh"])
            advanceTimeBy(600_000)
            reader.refresh(live = true)
            runCurrent()
            assertEquals(2, calls)
        }
    }

    @Test fun invalidIndividualRowsDoNotBlockFollowingPagesOrForceMinuteRescans() = runTest {
        val cache = Cache()
        var calls = 0
        val rows = org.json.JSONArray(page).put(0, JSONObject().put("id", id).put("name", "a".repeat(65)))
            .put(1, "invalid").put(2, JSONObject().put("id", id).put("name", JSONObject.NULL))
        val api = ChatHttp { _, _ -> if (++calls == 1) rows.toString() else one }
        val reader = CustomEmojiReader(this, api, cache, {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        reader.refresh()
        runCurrent()
        assertEquals(198, reader.index.value.byName.size)
        assertEquals(id, reader.index.value["vzhuh"])
        assertNull(reader.index.value["null"])
        assertEquals(198, JSONObject(cache.value!!).length())
        advanceTimeBy(60_000)
        reader.refresh()
        runCurrent()
        assertEquals(2, calls)
    }

    @Test fun partialOrRepeatedPagesCannotDisplaceWorkingCatalog() = runTest {
        val cached = """{"vzhuh":"$id"}"""
        val cache = Cache(cached)
        var calls = 0
        val api = ChatHttp { _, _ ->
            calls++
            if (calls == 2) throw IOException()
            if (calls > 4) error("Unbounded pagination")
            page
        }
        val reader = CustomEmojiReader(this, api, cache, {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        reader.refresh()
        runCurrent()
        assertEquals(2, calls)
        assertEquals(mapOf("vzhuh" to id), reader.index.value.byName)
        advanceTimeBy(60_000)
        reader.refresh()
        runCurrent()
        assertEquals(2, calls)
        advanceTimeBy(60_000)
        reader.refresh()
        runCurrent()
        assertEquals(4, calls)
        advanceTimeBy(180_000)
        reader.refresh()
        runCurrent()
        assertEquals(4, calls)
        assertEquals(cached, cache.value)
        assertEquals(id, reader.index.value["vzhuh"])
    }

    @Test fun invalidationsCoalesceAndRemovedEmojiDisappearFromDisk() = runTest {
        val cache = Cache("broken")
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val api = ChatHttp { _, _ ->
            calls++
            gate.await()
            if (calls == 1) one else """[{"name":"vzhuh","id":"$id","delete_at":1}]"""
        }
        val reader = CustomEmojiReader(this, api, cache, {}, StandardTestDispatcher(testScheduler))
        reader.refresh()
        runCurrent()
        repeat(4) { reader.refresh(force = true) }
        gate.complete(Unit)
        runCurrent()
        assertEquals(2, calls)
        assertTrue(reader.index.value.byName.isEmpty())
        assertEquals(0, JSONObject(cache.value!!).length())
    }

    @Test fun failedSocketRefreshDoesNotSuppressRetriesAndInterruptedSaveIsRetried() = runTest {
        var writes = 0
        var calls = 0
        val firstSave = CompletableDeferred<Unit>()
        val cache = object : FeatureCache {
            override suspend fun read(key: String) = null
            override suspend fun write(key: String, data: String) {
                if (++writes == 1) firstSave.await()
            }
            override suspend fun remove(key: String) {}
        }
        val api = ChatHttp { _, _ ->
            when (++calls) {
                1, 2 -> one
                3 -> throw IOException()
                else -> "[]"
            }
        }
        val reader = CustomEmojiReader(this, api, cache, {}, StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        reader.refresh()
        runCurrent()
        assertEquals(1, writes)
        reader.pause()
        reader.refresh()
        runCurrent()
        assertEquals(2, writes)
        reader.refresh(force = true)
        runCurrent()
        assertEquals(id, reader.index.value["vzhuh"])
        advanceTimeBy(120_000)
        reader.refresh()
        runCurrent()
        assertEquals(4, calls)
        assertNull(reader.index.value["vzhuh"])
    }

    @Test fun pauseCancelsLoadAndAuthFailuresAreDistinctFromDisabledFeature() = runTest {
        var expired = false
        val gate = CompletableDeferred<Unit>()
        var status = 401
        val api = ChatHttp { _, _ -> gate.await(); throw ChatHttpException(status) }
        val cache = Cache("""{"vzhuh":"$id"}""")
        val reader = CustomEmojiReader(this, api, cache, { expired = true }, StandardTestDispatcher(testScheduler))
        reader.refresh()
        runCurrent()
        reader.pause()
        gate.complete(Unit)
        runCurrent()
        assertFalse(expired)
        assertEquals(id, reader.index.value["vzhuh"])
        status = 501
        reader.refresh()
        runCurrent()
        assertFalse(expired)
        assertNull(reader.index.value["vzhuh"])
        status = 401
        reader.refresh(force = true)
        runCurrent()
        assertTrue(expired)
    }

    @Test fun imageIsResolvedByServerIdWithBoundedDecoding() {
        assertEquals("/emoji/$id/image", MediaSize.Emoji.path(id))
        assertEquals(1, MediaSize.Emoji.sample(128, 32))
        assertEquals(2, MediaSize.Emoji.sample(256, 128))
        assertNotEquals(MediaSize.Avatar.path(id), MediaSize.Emoji.path(id))
    }
}
