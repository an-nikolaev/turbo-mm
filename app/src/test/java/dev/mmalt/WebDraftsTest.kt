package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class WebDraftsTest {
    private val self = "m".repeat(26)
    private val peer = "u".repeat(26)
    private val team = "t".repeat(26)
    private val other = "o".repeat(26)
    private val first = MessageTarget("a".repeat(26))
    private val second = MessageTarget("b".repeat(26), "r".repeat(26))
    private val file = Attachment("f".repeat(26), "note.md", 48L)
    private val directory = Directory(listOf(
        ChatChannel(first.channelId, ChannelKind.Public, "Room", 2, teamId = team),
        ChatChannel(second.channelId, ChannelKind.Private, "Lab", 1, teamId = other)), self)

    private class Cache : FeatureCache, OutboxStore {
        val data = mutableMapOf<String, String>()
        var writeGate: CompletableDeferred<Unit>? = null
        var queueGate: CompletableDeferred<List<Outgoing>>? = null
        override suspend fun read(key: String) = data[key]
        override suspend fun draftKeys() = data.keys.toList()
        override suspend fun write(key: String, data: String) {
            writeGate?.await()
            this.data[key] = data
        }
        override suspend fun remove(key: String) { data.remove(key) }
        override suspend fun queued() = queueGate?.await().orEmpty()
        override suspend fun storeOutgoing(item: Outgoing, moveDraft: Boolean) = error("Unexpected outgoing")
        override suspend fun discard(item: Outgoing) = error("Unexpected discard")
    }

    private fun row(target: MessageTarget, text: String = "Web", revision: Long = 42L) =
        JSONObject().put("user_id", self).put("channel_id", target.channelId).put("root_id", target.rootId)
            .put("update_at", revision).put("message", text)

    @Test fun webComparisonNeverOverwritesOrUploadsPriorityDraft() = runTest {
        val fixture = Fixture(this)
        val draft = fixture.composer.open(first)
        runCurrent()
        fixture.composer.edit(first, "local")
        fixture.composer.setPriority(first, MessagePriority.Important)
        fixture.remote += row(first)
        fixture.sync.refresh()
        runCurrent()
        assertEquals(1, fixture.sync.state.value.skipped)
        assertTrue(fixture.sync.state.value.differences.isEmpty())
        assertEquals(MessagePriority.Important, draft.value.priority)
        fixture.composer.setPriority(first, null)
        fixture.sync.refresh()
        runCurrent()
        val changed = fixture.sync.state.value.differences.single()
        fixture.composer.setPriority(first, MessagePriority.Urgent)
        fixture.sync.process(listOf(changed to true))
        runCurrent()
        assertEquals(WebIssue.Changed, fixture.sync.state.value.issue)
        assertTrue(fixture.posts.isEmpty())
    }

    private inner class Fixture(test: TestScope) {
        val cache = Cache()
        val dispatcher = StandardTestDispatcher(test.testScheduler)
        val composer = MessageComposer(test.backgroundScope, cache, MessageSender { _, _, _ -> error("Sent") }, {}, dispatcher)
        val remote = mutableListOf<JSONObject>()
        val responses = mutableMapOf<String, () -> String>()
        val gets = mutableListOf<String>()
        val posts = mutableListOf<JSONObject>()
        var getGate: CompletableDeferred<Unit>? = null
        var failure: Int? = null
        var expired = false
        val api = DraftApi(AccountApi("test") { request ->
            failure?.let { throw ChatHttpException(it) }
            val path = request.url.encodedPath.removePrefix("/api/v4")
            if (request.method == "POST") {
                assertEquals("/drafts", path)
                val data = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                posts += data
                data.put("user_id", self).put("update_at", 98).toString()
            } else {
                assertEquals("GET", request.method)
                val ownerTeam = path.substringBeforeLast("/drafts").substringAfterLast('/')
                gets += ownerTeam
                getGate?.await()
                responses[ownerTeam]?.invoke() ?: JSONArray(remote.filter { row ->
                    directory.channels.first { it.id == row.getString("channel_id") }.teamId == ownerTeam
                }).toString()
            }
        })
        val sync = WebDrafts(test.backgroundScope, api, composer, { expired = true }, dispatcher)
        init {
            val ids = directory.channels.mapTo(hashSetOf()) { it.id }
            composer.outbox!!.directory(ids, false)
            composer.loadDrafts(ids)
            sync.updateDirectory(directory)
        }
    }

    private fun TestScope.fixture() = Fixture(this).also { runCurrent() }

    @Test fun comparisonDoesNotWriteAndOnlyOneConfirmedTargetMayUpload() = runTest {
        val f = fixture()
        f.composer.open(first)
        f.composer.open(second)
        runCurrent()
        f.composer.edit(first, "Hello")
        f.composer.edit(second, "Reply")
        f.composer.attach(second, file)
        f.sync.refresh()
        runCurrent()
        assertEquals(listOf(team, other), f.gets)
        assertTrue(f.posts.isEmpty())
        val choices = f.sync.state.value.differences.map { it to true }
        assertEquals(2, choices.size)
        f.sync.process(choices)
        runCurrent()
        assertTrue(f.posts.isEmpty())
        assertEquals(WebIssue.Changed, f.sync.state.value.issue)
        f.sync.refresh()
        runCurrent()
        f.sync.process(listOf(choices.single { it.first.target == second }))
        runCurrent()
        assertEquals(listOf(team, other, team, other, other), f.gets)
        val post = f.posts.single()
        assertEquals(second.channelId, post.getString("channel_id"))
        assertEquals(second.rootId, post.getString("root_id"))
        assertEquals("Reply", post.getString("message"))
        assertEquals(file.id, post.getJSONArray("file_ids").getString(0))
        assertEquals(first, f.sync.state.value.differences.single().target)
    }

    @Test fun attachmentOnlyDraftCannotTriggerAnEmptyMessageDelete() = runTest {
        val f = fixture()
        f.composer.open(first)
        runCurrent()
        f.composer.attach(first, file)
        f.sync.refresh()
        runCurrent()
        assertEquals(1, f.sync.state.value.skipped)
        assertTrue(f.sync.state.value.differences.isEmpty())
        f.remote += row(first)
        f.sync.refresh()
        runCurrent()
        val item = f.sync.state.value.differences.single()
        f.sync.process(listOf(item to true))
        runCurrent()
        assertEquals(WebIssue.Changed, f.sync.state.value.issue)
        val error = runCatching { f.api.upload(first, item.local!!, self) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(f.posts.isEmpty())
        assertEquals(listOf(file), f.composer.open(first).value.files)
    }

    @Test fun aNewRemoteDraftOrRevisionChangeSinceConfirmationMustNotBeOverwritten() = runTest {
        val f = fixture()
        f.composer.open(first)
        runCurrent()
        f.composer.edit(first, "Device")
        for (revision in listOf(15L, 16L)) {
            f.sync.refresh()
            runCurrent()
            val entry = f.sync.state.value.differences.single()
            f.remote.clear()
            f.remote += row(first, revision = revision)
            f.sync.process(listOf(entry to true))
            runCurrent()
            assertEquals(WebIssue.Changed, f.sync.state.value.issue)
            assertTrue(f.posts.isEmpty())
        }
        f.sync.refresh()
        runCurrent()
        val entry = f.sync.state.value.differences.single()
        assertEquals(16L, entry.web?.updated)
        val gate = CompletableDeferred<Unit>()
        f.getGate = gate
        f.sync.process(listOf(entry to true))
        runCurrent()
        f.composer.edit(first, "Changed while fetching")
        gate.complete(Unit)
        runCurrent()
        assertEquals(WebIssue.Changed, f.sync.state.value.issue)
        assertTrue(f.posts.isEmpty())
    }

    @Test fun selectedWebDraftCanDisappearBeforeDownload() = runTest {
        val f = fixture()
        f.remote += row(first)
        f.sync.refresh()
        runCurrent()
        val choice = f.sync.state.value.differences.single()
        f.remote.clear()
        f.sync.process(listOf(choice to false))
        runCurrent()
        assertEquals(WebIssue.Changed, f.sync.state.value.issue)
        assertTrue(f.posts.isEmpty())
        assertTrue(f.composer.drafts.value.items.isEmpty())
    }

    @Test fun confirmedDownloadPersistsEvenIfAnotherChannelDisappearsDuringRoomWrite() = runTest {
        val f = fixture()
        f.remote += row(first).put("file_ids", JSONArray(listOf(file.id)))
            .put("metadata", JSONObject().put("files", JSONArray().put(file.toJson())))
        f.sync.refresh()
        runCurrent()
        val diff = f.sync.state.value.differences.single()
        assertEquals(listOf(file), diff.web!!.contents.files)
        assertTrue(f.cache.data.isEmpty())
        val gate = CompletableDeferred<Unit>()
        f.cache.writeGate = gate
        f.sync.process(listOf(diff to false))
        runCurrent()
        assertEquals("Web", f.composer.open(first).value.text)
        assertTrue(f.cache.data.isEmpty())
        f.sync.updateDirectory(directory.copy(channels = directory.channels.take(1)))
        gate.complete(Unit)
        runCurrent()
        val saved = f.cache.readDraft(first)!!.draft
        assertEquals("Web", saved.text)
        assertEquals(listOf(file), saved.files)
        assertTrue(f.posts.isEmpty())
        assertEquals(WebDraftState(), f.sync.state.value)
    }

    @Test fun waitForPendingDeliveriesBeforeOfferingDraftImport() = runTest {
        val f = Fixture(this)
        val gate = CompletableDeferred<List<Outgoing>>()
        f.cache.queueGate = gate
        f.remote += row(first)
        f.sync.refresh()
        runCurrent()
        assertTrue(f.sync.state.value.busy)
        gate.complete(listOf(Outgoing("pending", first, "Queued", emptyList(), 20)))
        runCurrent()
        assertEquals(1, f.sync.state.value.skipped)
        assertTrue(f.sync.state.value.differences.isEmpty())
        assertTrue(f.cache.data.isEmpty())
    }

    @Test fun accountChangeDropsStaleSelectionAndAnUnexpectedOwnerIsNeverImported() = runTest {
        val f = fixture()
        f.remote += row(first)
        f.sync.refresh()
        runCurrent()
        val diff = f.sync.state.value.differences.single()
        f.sync.updateDirectory(directory.copy(selfId = peer))
        assertEquals(WebDraftState(), f.sync.state.value)
        f.sync.process(listOf(diff to false))
        runCurrent()
        assertEquals(WebIssue.Changed, f.sync.state.value.issue)
        f.sync.refresh()
        runCurrent()
        assertEquals(WebIssue.InvalidResponse, f.sync.state.value.issue)
        assertEquals("user_id", f.sync.state.value.problems.single().field)
        assertTrue(f.cache.data.isEmpty())
        assertTrue(f.posts.isEmpty())
        f.failure = 501
        f.sync.refresh()
        runCurrent()
        assertEquals(WebIssue.Unsupported, f.sync.state.value.issue)
        f.failure = 401
        f.sync.refresh()
        runCurrent()
        assertTrue(f.expired)
    }

    @Test fun unreadableWorkspaceDoesNotHideOtherDraftsOrOfferToOverwriteUnknownValues() = runTest {
        val f = fixture()
        f.composer.open(second)
        runCurrent()
        f.composer.edit(second, "Device only")
        f.remote += row(first)
        f.responses[other] = { throw ChatHttpException(403) }
        f.sync.refresh()
        runCurrent()
        val state = f.sync.state.value
        assertEquals(listOf(DraftProblem(WebIssue.Access, 403)), state.problems)
        assertEquals(1, state.teamsChecked)
        assertEquals(first, state.differences.single().target)
        f.sync.process(listOf(state.differences.single() to false))
        runCurrent()
        assertEquals("Web", f.composer.open(first).value.text)
        assertEquals("Device only", f.composer.open(second).value.text)
        assertTrue(f.posts.isEmpty())
        f.responses.clear()
        f.sync.refresh()
        runCurrent()
        assertTrue(f.sync.state.value.problems.isEmpty())
        assertEquals(second, f.sync.state.value.differences.single().target)
    }

    @Test fun emptySlicesAndNullableOptionalFieldsWorkWithExplicitUserAddress() = runTest {
        val api = DraftApi(AccountApi("test") { request ->
            when (request.url.encodedPath) {
                "/api/v4/users/$self/teams/$team/drafts" -> " null\n"
                "/api/v4/users/$self/teams/$other/drafts" -> JSONArray().put(row(second)
                    .put("root_id", JSONObject.NULL).put("type", JSONObject.NULL).put("file_ids", JSONObject.NULL)).toString()
                else -> error("Unexpected path")
            }
        })
        val snapshot = api.list(directory)
        assertEquals(setOf(team, other), snapshot.checked)
        assertTrue(snapshot.problems.isEmpty())
        val draft = snapshot.rows.values.single()
        assertEquals(second.copy(rootId = ""), draft.target)
        assertFalse(draft.extra)
    }

    @Test fun diagnosesCorruptFieldsAndHttpWithoutEchoingPayloadOrException() = runTest {
        val f = fixture()
        val secret = "not-for-logs"
        f.responses[team] = { JSONArray().put(row(first)).put(row(first, secret, 0)).toString() }
        f.responses[other] = { throw ChatHttpException(500) }
        f.sync.refresh()
        runCurrent()
        val state = f.sync.state.value
        assertTrue(state.differences.isEmpty())
        assertEquals(0, state.teamsChecked)
        assertEquals(listOf(DraftProblem(WebIssue.InvalidResponse, field = "update_at"),
            DraftProblem(WebIssue.Failed, 500)), state.problems)
        f.responses[team] = { throw IOException(secret) }
        f.responses[other] = { "<html>$secret</html>" }
        f.sync.refresh()
        runCurrent()
        val issues = f.sync.state.value.problems
        assertEquals(listOf(DraftProblem(WebIssue.Network), DraftProblem(WebIssue.InvalidResponse, field = "JSON")), issues)
        assertFalse(issues.joinToString { it.label(UiStrings.English) }.contains(secret))
        assertTrue(f.posts.isEmpty())
    }

    @Test fun failedRecheckNeverTurnsAnUploadIntoBlindOverwrite() = runTest {
        val f = fixture()
        f.composer.open(first)
        runCurrent()
        f.composer.edit(first, "Phone")
        f.sync.refresh()
        runCurrent()
        val target = f.sync.state.value.differences.single()
        f.responses[team] = { throw ChatHttpException(403) }
        f.sync.process(listOf(target to true))
        runCurrent()
        assertEquals(WebIssue.Access, f.sync.state.value.issue)
        assertTrue(f.posts.isEmpty())
    }

    @Test fun corruptAndAdvancedDraftsCannotBeSilentlyFlattened() = runTest {
        val f = fixture()
        f.remote += row(first).put("props", JSONObject().put("special", true))
        f.remote += row(second).put("priority", JSONObject().put("priority", "urgent"))
        f.sync.refresh()
        runCurrent()
        assertEquals(2, f.sync.state.value.skipped)
        f.remote.clear()
        f.remote += row(first, revision = 0)
        assertTrue(runCatching { f.api.list(directory) }.exceptionOrNull() is IOException)
        f.remote.clear()
        f.remote += row(first).put("file_ids", file.id)
        assertTrue(runCatching { f.api.list(directory) }.isFailure)
    }
}
