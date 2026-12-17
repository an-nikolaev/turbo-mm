package dev.mmalt

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

// A double slash is literal text. Unknown or malformed single-slash commands must never
// fall through to posting the command and its arguments in the channel.
internal fun String.isSlashCommand() = startsWith('/') && !startsWith("//")

private val triggerPattern = Regex("[a-zA-Z0-9_.-][a-zA-Z0-9_./-]{0,127}")
internal fun String.slashTrigger() = drop(1).takeWhile { !it.isWhitespace() }
internal fun MessageDraft.canRunCommand() =
    priority == null && files.isEmpty() && text.isSlashCommand() && triggerPattern.matches(text.slashTrigger())

internal data class SlashSuggestion(val trigger: String, val hint: String, val description: String)
internal data class SlashCatalog(val commands: List<SlashSuggestion> = emptyList(), val failed: Boolean = false)
internal data class SlashReply(val text: String)
private data class SlashResult(val text: String, val prompt: BotActionReceipt)

private fun JSONArray.suggestions(): List<SlashSuggestion> = buildList<SlashSuggestion> {
    for (i in 0 until minOf(length(), 2048)) {
        val entry = optJSONObject(i) ?: continue
        val trigger = entry.opt("trigger") as? String ?: continue
        if (!triggerPattern.matches(trigger) || entry.optLong("delete_at") != 0L) continue
        fun label(name: String) = (entry.opt(name) as? String).orEmpty().trim().take(512)
        add(SlashSuggestion(trigger, label("auto_complete_hint"),
            label("auto_complete_desc").ifBlank { label("display_name") }))
    }
}.distinctBy { it.trigger.lowercase() }.sortedBy { it.trigger.lowercase() }

private fun replyText(message: String?, attachments: JSONArray?): String = listOfNotNull(
    message?.takeIf { it.isNotBlank() },
    attachments?.commandCardText()?.takeIf { it.isNotBlank() },
).joinToString("\n\n").take(16_384)

private fun JSONObject.result(target: MessageTarget): SlashResult {
    val type = opt("response_type") as? String
    require(type == "in_channel" || type == "ephemeral" || type.isNullOrEmpty())
    require(type != null || opt("text") is String || opt("trigger_id") is String ||
        opt("goto_location") is String || optJSONArray("attachments") != null || optJSONArray("extra_responses") != null)
    val texts = buildList<String> {
        fun append(row: JSONObject) {
            val channel = row.opt("channel_id") as? String
            if (!channel.isNullOrEmpty() && channel != target.channelId) return
            if (row.optString("response_type") !in listOf("", "ephemeral")) return
            val text = replyText(row.opt("text") as? String, row.optJSONArray("attachments"))
            if (text.isNotBlank()) add(text)
        }
        append(this@result)
        optJSONArray("extra_responses")?.let { extra ->
            for (i in 0 until minOf(extra.length(), 8)) extra.optJSONObject(i)?.let(::append)
        }
    }
    return SlashResult(texts.joinToString("\n\n").take(16_384), BotActionReceipt(BotActionResult.Success,
        (opt("trigger_id") as? String).orEmpty(), (opt("goto_location") as? String).orEmpty()))
}

internal fun JSONObject.ephemeralReply(channel: String?, recipient: String?): LiveEvent.Ephemeral? {
    val id = optString("channel_id").takeIf(threadIdPattern::matches) ?: return null
    if (channel != null && id != channel) return null
    val root = (opt("root_id") as? String).orEmpty()
    if (root.isNotEmpty() && !threadIdPattern.matches(root)) return null
    val text = replyText(opt("message") as? String, optJSONObject("props")?.optJSONArray("attachments"))
    if (text.isBlank()) return null
    return LiveEvent.Ephemeral(MessageTarget(id, root), recipient, text)
}

// Per-session, accessed on Main. The catalog request contains no command arguments.
// Replies never enter the timeline, Room or search.
internal class SlashCommands(
    private val api: AccountApi,
    private val expired: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val lookupTeam: (String) -> String?,
) {
    var dialogs: BotActionReader? = null
    private val catalogs = linkedMapOf<String, Pair<Long, SlashCatalog>>()
    private val replies = mutableStateMapOf<MessageTarget, SlashReply>()
    private val recent = linkedMapOf<MessageTarget, Long>()
    private fun now() = System.nanoTime() / 1_000_000L

    fun team(channel: String) = lookupTeam(channel)?.takeIf(threadIdPattern::matches)
    fun reply(target: MessageTarget) = replies[target]
    fun dismiss(target: MessageTarget) {
        // Don't let a late socket echo reopen a deliberately dismissed reply. An empty
        // acknowledgement auto-hides, but can still be followed by a delayed response.
        if (replies.remove(target)?.text?.isNotEmpty() == true) recent.remove(target)
    }

    fun forget(channel: String) {
        recent.keys.filter { it.channelId == channel }.forEach { recent.remove(it); dismiss(it) }
    }

    fun receive(event: LiveEvent.Ephemeral) {
        val sent = recent[event.target] ?: return
        if (now() - sent < 300_000L) replies[event.target] = SlashReply(event.text)
    }

    suspend fun catalog(team: String): SlashCatalog {
        if (!threadIdPattern.matches(team)) return SlashCatalog(failed = true)
        catalogs[team]?.let { (at, catalog) -> if (now() - at < 300_000L) return catalog }
        return try {
            val rows = withContext(io) { JSONArray(api.get("/teams/$team/commands/autocomplete")).suggestions() }
            if (catalogs.size >= 8) catalogs.remove(catalogs.keys.first())
            SlashCatalog(rows).also { catalogs[team] = now() to it }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is ChatHttpException && e.status == 401) expired()
            SlashCatalog(failed = true)
        }
    }

    suspend fun run(target: MessageTarget, team: String, command: String): SendIssue? {
        if (team != this.team(target.channelId) || !threadIdPattern.matches(target.channelId) ||
            target.rootId.isNotEmpty() && !threadIdPattern.matches(target.rootId) ||
            !command.isSlashCommand() || !triggerPattern.matches(command.slashTrigger())) return SendIssue.Rejected
        recent.remove(target)
        if (recent.size >= 12) {
            val oldest = recent.keys.first()
            recent.remove(oldest)
            dismiss(oldest)
        }
        dismiss(target)
        recent[target] = now()
        val forms = dialogs
        forms?.startCommand()
        var result: SlashResult? = null
        try {
            val response = withContext(io) {
                val body = JSONObject().put("team_id", team).put("channel_id", target.channelId).put("command", command)
                if (target.rootId.isNotEmpty()) body.put("root_id", target.rootId)
                JSONObject(api.postOnce("/commands/execute", body.toString())).result(target)
            }
            currentCoroutineContext().ensureActive()
            result = response
            // A command can also send the same text over the socket, or reply later.
            if (target in recent && (response.text.isNotBlank() || replies[target] == null))
                replies[target] = SlashReply(response.text)
            return null
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            return when ((e as? ChatHttpException)?.status) {
                401 -> { expired(); SendIssue.NoAccess }
                403 -> SendIssue.NoAccess
                400, 404, 422, 429, 501 -> SendIssue.Rejected
                413 -> SendIssue.TooLong
                else -> SendIssue.Unconfirmed
            }
        } finally {
            forms?.finishCommand(target.channelId, "/" + command.slashTrigger(), result?.prompt)
        }
    }
}
