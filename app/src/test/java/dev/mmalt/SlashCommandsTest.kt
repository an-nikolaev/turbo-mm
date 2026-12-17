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
import java.net.SocketTimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class SlashCommandsTest {
    private val team = "t".repeat(26)
    private val room = MessageTarget("c".repeat(26))
    private val thread = room.copy(rootId = "r".repeat(26))
    private val saved = mutableMapOf<String, String>()
    private var rejectPending = false
    private var skipPending = false
    private val store = object : FeatureCache, OutboxStore {
        override suspend fun read(key: String) = saved[key]
        override suspend fun write(key: String, data: String) {
            if (rejectPending && JSONObject(data).has("pending")) throw java.io.IOException("No space")
            if (skipPending && JSONObject(data).has("pending")) return
            saved[key] = data
        }
        override suspend fun remove(key: String) { saved.remove(key) }
        override suspend fun queued() = emptyList<Outgoing>()
        override suspend fun storeOutgoing(item: Outgoing, moveDraft: Boolean) = fail("Command entered outbox")
        override suspend fun discard(item: Outgoing) = fail("Command entered outbox")
    }
    private val noPost = MessageSender { _, _, _ -> throw AssertionError("Command became a post") }

    @Test fun commandAndPriorityNeverRunTogetherRegardlessOfInputOrder() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val commands = SlashCommands(AccountApi("test") { throw AssertionError("Command executed") }, {}, io) { team }
        val composer = MessageComposer(backgroundScope, store, noPost, {}, io, commands)
        val draft = composer.open(room)
        runCurrent()
        composer.setPriority(room, MessagePriority.Important)
        composer.edit(room, "/echo hello")
        assertFalse(draft.value.canRunCommand())
        composer.send(room)
        runCurrent()
        assertEquals(SendIssue.Rejected, draft.value.issue)
        composer.setPriority(room, null)
        composer.setPriority(room, MessagePriority.Urgent)
        assertNull(draft.value.priority)
        assertTrue(draft.value.canRunCommand())
    }

    @Test fun failedPendingWriteBlocksExecutionAndLeavesThePreviouslySavedDraftIntact() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val commands = SlashCommands(AccountApi("test") { throw AssertionError("Command executed") }, {}, io) { team }
        fun create() = MessageComposer(backgroundScope, store, noPost, {}, io, commands)
        val first = create()
        val draft = first.open(room)
        runCurrent()
        first.edit(room, "/test")
        first.flush(room)
        runCurrent()
        rejectPending = true
        first.send(room)
        runCurrent()
        assertEquals(MessageDraft("/test", storageError = true), draft.value)
        rejectPending = false
        skipPending = true
        first.send(room)
        runCurrent()
        assertEquals(MessageDraft("/test", storageError = true), draft.value)
        val restored = create().open(room)
        runCurrent()
        assertEquals(MessageDraft("/test"), restored.value)
    }

    @Test fun catalogIsPerWorkspaceAndTypingDoesNotPublishArguments() = runTest {
        val paths = mutableListOf<String>()
        val api = AccountApi("test") { request ->
            assertEquals("GET", request.method)
            paths += request.url.encodedPath
            assertNull(request.url.query)
            """[{"trigger":"poll","auto_complete_hint":"[question]","auto_complete_desc":"Ask"},
                {"trigger":"poll"},{"trigger":"POLL"},{"trigger":"one extra"},{"trigger":"//"},
                {"trigger":"archive","delete_at":12},{"trigger":"abc/report"}]"""
        }
        val commands = SlashCommands(api, {}, StandardTestDispatcher(testScheduler)) { team }
        val rows = commands.catalog(team).commands
        assertEquals(listOf("abc/report", "poll"), rows.map { it.trigger })
        assertEquals(SlashSuggestion("poll", "[question]", "Ask"), rows.last())
        val inserted = rows.last().insert("/po")
        assertEquals("/poll ", inserted.text)
        assertEquals(inserted.text.length, inserted.selection.start)
        assertEquals("/poll аргумент", rows.last().insert("/po аргумент").text)
        commands.catalog(team)
        val other = "d".repeat(26)
        commands.catalog(other)
        assertTrue(commands.catalog("../").failed)
        assertEquals(listOf(team, other).map { "/api/v4/teams/$it/commands/autocomplete" }, paths)
        assertFalse("//literal".isSlashCommand())
        assertFalse("some /text".isSlashCommand())
        assertFalse(" /poll".isSlashCommand())
        assertFalse(MessageDraft("/").canRunCommand())
    }

    @Test fun executionIsOneShotAndRepliesRemainPrivateAndScopedToTheExactTarget() = runTest {
        val submitted = mutableListOf<JSONObject>()
        val api = AccountApi("test") { request ->
            assertEquals("POST", request.method)
            assertEquals("/api/v4/commands/execute", request.url.encodedPath)
            assertTrue(request.body!!.isOneShot())
            submitted += JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            """{"response_type":"ephemeral","text":"Only me","attachments":[{"title":"Result",
                "actions":[{"integration":{"url":"secret"}}]}],
                "extra_responses":[{"response_type":"in_channel","text":"Public"},
                {"text":"Details"},{"text":"Elsewhere","channel_id":"elsewhere"}]}"""
        }
        val io = StandardTestDispatcher(testScheduler)
        val commands = SlashCommands(api, {}, io) { team }
        val composer = MessageComposer(backgroundScope, store, noPost, {}, io, commands)
        val draft = composer.open(thread)
        composer.open(room)
        runCurrent()
        val input = "/poll @me тест\nстрока"
        composer.edit(thread, input)
        composer.flush(thread)
        runCurrent()
        assertTrue(submitted.isEmpty())
        repeat(2) { composer.send(thread) }
        runCurrent()
        val body = submitted.single()
        assertEquals(team, body.getString("team_id"))
        assertEquals(room.channelId, body.getString("channel_id"))
        assertEquals(thread.rootId, body.getString("root_id"))
        assertEquals(input, body.getString("command"))
        assertEquals(4, body.length())
        assertEquals("Only me\n\nResult\n\nDetails", commands.reply(thread)?.text)
        assertNull(commands.reply(room))
        assertTrue(saved.isEmpty())
        assertEquals(MessageDraft(), draft.value)
        composer.edit(room, "/help")
        composer.send(room)
        runCurrent()
        assertFalse(submitted.last().has("root_id"))
        assertTrue(composer.outbox!!.items.value.isEmpty())
        composer.forget(room.channelId)
        assertNull(commands.reply(thread))
        assertNull(commands.reply(room))
    }

    @Test fun timeoutIsNeverReplayedAfterReconnectOrRestoreUntilConfirmed() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        var calls = 0
        val api = AccountApi("test") {
            calls++
            if (calls == 1) throw SocketTimeoutException()
            """{"response_type":"in_channel","text":"Posted by bot"}"""
        }
        val commands = SlashCommands(api, {}, io) { team }
        fun create() = MessageComposer(backgroundScope, store, noPost, {}, io, commands)
        val first = create()
        val draft = first.open(room)
        runCurrent()
        first.edit(room, "/example")
        first.send(room)
        runCurrent()
        assertEquals(SendIssue.Unconfirmed, draft.value.issue)
        val other = create()
        val restored = other.open(room)
        other.outbox!!.directory(setOf(room.channelId), true)
        runCurrent()
        assertEquals(SendIssue.Unconfirmed, restored.value.issue)
        val pending = restored.value.pendingId
        val extra = Attachment("x".repeat(26), "picture.png")
        assertTrue(other.attach(room, extra))
        other.detach(room, extra.id)
        runCurrent()
        assertEquals(SendIssue.Unconfirmed, restored.value.issue)
        assertEquals(pending, restored.value.pendingId)
        other.send(room)
        runCurrent()
        assertEquals(1, calls)
        other.send(room, confirmRetry = true)
        runCurrent()
        assertEquals(2, calls)
        assertTrue(saved.isEmpty())
        assertEquals("", commands.reply(room)?.text)
    }

    @Test fun deniedOrMalformedResponsesPreserveDraftAndNoCommandCanBeScheduledOrCarryFiles() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        var code = 403
        var expired = false
        val api = AccountApi("test") {
            if (code == 200) return@AccountApi """{"unrelated":true}"""
            throw ChatHttpException(code)
        }
        val commands = SlashCommands(api, { expired = true }, io) { team }
        val composer = MessageComposer(backgroundScope, store, noPost, {}, io, commands)
        val draft = composer.open(room)
        runCurrent()
        composer.edit(room, "/status")
        val scheduled = ScheduledReader(backgroundScope, ScheduledApi("test") { throw AssertionError("Scheduled") }, {}, io)
        composer.schedule(room, scheduled, 1000L)
        runCurrent()
        assertEquals(MessageDraft("/status"), draft.value)
        val file = Attachment("f".repeat(26), "picture.png")
        assertTrue(composer.attach(room, file))
        composer.send(room)
        runCurrent()
        assertEquals(listOf(file), draft.value.files)
        assertEquals(SendIssue.Rejected, draft.value.issue)
        composer.detach(room, file.id)
        composer.send(room)
        runCurrent()
        assertEquals(MessageDraft("/status", issue = SendIssue.NoAccess), draft.value)
        code = 404
        composer.send(room)
        runCurrent()
        assertEquals(SendIssue.Rejected, draft.value.issue)
        code = 200
        composer.send(room)
        runCurrent()
        assertEquals(SendIssue.Unconfirmed, draft.value.issue)
        code = 401
        composer.send(room, confirmRetry = true)
        runCurrent()
        assertTrue(expired)
    }

    @Test fun delayedSocketReplyIsTransientAndCannotCrossTargetsOrAccessLoss() = runTest {
        val commands = SlashCommands(AccountApi("test") { """{"text":""}""" },
            {}, StandardTestDispatcher(testScheduler)) { team }
        val post = JSONObject().put("channel_id", room.channelId).put("root_id", thread.rootId)
            .put("message", "Delayed")
        val event = JSONObject().put("event", "ephemeral_message").put("data", JSONObject().put("post", post.toString()))
        val frame = liveEvent(event.toString()) as LiveEvent.Ephemeral
        commands.receive(frame)
        assertNull(commands.reply(thread))
        commands.run(thread, team, "/query")
        commands.receive(frame)
        assertEquals("Delayed", commands.reply(thread)?.text)
        assertNull(commands.reply(room))
        commands.forget(room.channelId)
        commands.receive(frame)
        assertNull(commands.reply(thread))
        event.put("broadcast", JSONObject().put("channel_id", "z".repeat(26)))
        assertNull(liveEvent(event.toString()))
    }

    @Test fun earlyDialogRequiresAnExactTriggerAndAccessLossCancelsAnInFlightCommand() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val response = CompletableDeferred<String>()
        val commands = SlashCommands(AccountApi("test") { response.await() }, {}, io) { team }
        val forms = BotActionReader(backgroundScope, BotActionTransport { _, _, _ -> error("Button") }, {},
            BotFormTransport { _, _, _ -> error("Form") }, io)
        commands.dialogs = forms
        val editor = MessageComposer(backgroundScope, store, noPost, {}, io, commands)
        editor.open(room)
        editor.open(thread)
        runCurrent()
        for (target in listOf(room, thread)) {
            editor.edit(target, "/test")
            editor.send(target)
        }
        runCurrent()
        val dialog = BotForm("trigger", room.channelId, "/plugins/example", "Example")
        forms.receive(dialog)
        assertNull(forms.prompt.value)
        response.complete("""{"trigger_id":"trigger","text":"Output"}""")
        editor.forget(room.channelId)
        runCurrent()
        assertNull(forms.prompt.value)
        assertNull(commands.reply(room))
        assertNull(commands.reply(thread))
        editor.open(room)
        runCurrent()
        editor.edit(room, "/test2")
        editor.send(room)
        runCurrent()
        assertNull(forms.prompt.value)
        forms.receive(dialog.copy(trigger = "other"))
        assertNull(forms.prompt.value)
        forms.receive(dialog)
        assertEquals(dialog, forms.prompt.value?.form)
    }
}
