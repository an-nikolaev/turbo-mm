package dev.mmalt

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val LocalBotActions = staticCompositionLocalOf<BotActionReader?> { null }
internal val LocalBotDirectory = compositionLocalOf { Directory() }

internal enum class BotActionResult { Success, Changed, Rejected, Unconfirmed, Offline, Expired }
internal data class BotActionReceipt(val result: BotActionResult, val trigger: String = "", val location: String = "")
internal data class BotActionState(val actionId: String, val result: BotActionResult? = null)

internal fun interface BotActionTransport {
    suspend fun submit(post: ChatPost, action: BotAction, option: String?): BotActionResult
    suspend fun perform(post: ChatPost, action: BotAction, option: String?): BotActionReceipt =
        BotActionReceipt(submit(post, action, option))
}

internal data class BotForm(
    val trigger: String, val channel: String, val url: String, val title: String,
    val callback: String = "", val state: String = "", val introduction: String = "",
    val submitLabel: String = "", val fields: List<BotFormField> = emptyList(), val supported: Boolean = true,
)
internal data class BotFormField(
    val name: String, val label: String, val type: String, val initial: String = "",
    val optional: Boolean = false, val hint: String = "", val help: String = "",
    val min: Int = 0, val max: Int = 150, val options: List<BotOption> = emptyList(),
)
internal data class BotFormResult(
    val result: BotActionResult, val error: String = "", val errors: Map<String, String> = emptyMap(),
    val attempt: Int = 0,
)
internal fun interface BotFormTransport {
    suspend fun submit(form: BotForm, teamId: String, values: Map<String, String>): BotFormResult
}

internal data class BotActionTarget(val post: String, val channel: String, val action: BotAction)
internal data class BotPrompt(
    val target: BotActionTarget, val form: BotForm? = null, val location: String? = null,
    val busy: Boolean = false, val feedback: BotFormResult? = null,
)

// Owned by the signed-in session. A user action is never persisted or retried in the outbox.
internal class BotActionReader(
    private val scope: CoroutineScope,
    private val transport: BotActionTransport,
    private val expired: () -> Unit,
    private val forms: BotFormTransport? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val active: (String) -> Boolean = { true },
    private val refresh: (BotActionTarget) -> Unit = {},
) {
    private val updates = MutableStateFlow<Map<String, BotActionState>>(emptyMap())
    val state = updates.asStateFlow()
    private val prompts = MutableStateFlow<BotPrompt?>(null)
    val prompt = prompts.asStateFlow()
    private val pendingPrompts = ArrayDeque<BotPrompt>()
    private val waiting = mutableMapOf<String, BotActionTarget>()
    private val early = mutableMapOf<String, BotForm>()
    private var commandsInFlight = 0

    private fun awaitingResponse() = commandsInFlight > 0 || updates.value.values.any { it.result == null }

    fun startCommand() { commandsInFlight++ }

    fun finishCommand(channel: String, name: String, receipt: BotActionReceipt?) {
        commandsInFlight--
        if (receipt != null && active(channel)) {
            accepted(BotActionTarget("", channel, BotAction("slash", name)), receipt)
        }
        if (!awaitingResponse()) early.clear()
    }

    private fun publish(post: String, value: BotActionState) {
        updates.value = updates.value + (post to value)
        if (value.result != null) scope.launch {
            delay(if (value.result == BotActionResult.Success) 5_000 else 30_000)
            if (updates.value[post] === value) updates.value = updates.value - post
        }
    }

    fun submit(post: ChatPost, action: BotAction, option: String? = null) {
        val previous = state.value[post.id]
        if (previous != null && previous.result == null || !active(post.channelId) || prompt.value != null) return
        if (post.deleted || post.system || post.caption == PostCaption.Disappearing || !action.allows(option)) return
        val target = BotActionTarget(post.id, post.channelId, action)
        publish(post.id, BotActionState(action.id))
        scope.launch {
            val receipt = try {
                withContext(io) { transport.perform(post, action, option) }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                BotActionReceipt(BotActionResult.Unconfirmed)
            }
            publish(post.id, BotActionState(action.id, receipt.result))
            if (receipt.result == BotActionResult.Expired) { expired(); return@launch }
            if (active(target.channel)) {
                if (receipt.result == BotActionResult.Success) accepted(target, receipt)
                if (receipt.result in listOf(BotActionResult.Success, BotActionResult.Changed, BotActionResult.Unconfirmed))
                    refresh(target)
            }
            if (!awaitingResponse()) early.clear()
        }
    }

    // open_dialog is broadcast to every client signed in as this user. Only show a form
    // when this device initiated the request and this particular response confirms its trigger.
    private fun accepted(target: BotActionTarget, receipt: BotActionReceipt) {
        val location = receipt.location
        if (location.isNotBlank() && location.length <= 4096) {
            val url = if (location.startsWith('/') && !location.startsWith("//")) SERVER + location else location
            val link = safeUrl(url)?.takeIf { it.isHttps }
            if (link != null) present(BotPrompt(target, location = link.toString()))
        }
        val id = receipt.trigger
        if (id.isBlank() || id.length > 4096 || forms == null) return
        waiting[id] = target
        early.remove(id)?.let(::show)
        scope.launch {
            delay(30_000)
            if (waiting[id] === target) waiting.remove(id)
        }
    }

    fun receive(form: BotForm) {
        if (forms == null || form.trigger.isBlank() || form.trigger.length > 4096) return
        if (form.trigger in waiting) show(form)
        else if (early.size < 8 && awaitingResponse())
            early.putIfAbsent(form.trigger, form)
    }

    private fun show(form: BotForm) {
        val target = waiting[form.trigger] ?: return
        if (form.channel.isNotEmpty() && form.channel != target.channel) return
        waiting.remove(form.trigger)
        if (active(target.channel)) present(BotPrompt(target, form = form.copy(channel = target.channel)))
    }

    // Requests for different posts can finish while the first dialog is already visible.
    private fun present(next: BotPrompt) {
        if (prompt.value == null) prompts.value = next else pendingPrompts.addLast(next)
    }

    fun dismiss() {
        while (pendingPrompts.isNotEmpty()) {
            val next = pendingPrompts.removeFirst()
            if (active(next.target.channel)) {
                prompts.value = next
                return
            }
        }
        prompts.value = null
    }

    fun sendForm(source: BotPrompt, teamId: String, values: Map<String, String>) {
        val api = forms ?: return
        val form = source.form ?: return
        if (source !== prompt.value || !form.supported || source.busy || !active(form.channel) ||
            source.feedback?.result == BotActionResult.Unconfirmed) return
        val pending = source.copy(busy = true, feedback = null)
        prompts.value = pending
        val input = values.toMap()
        scope.launch {
            val status = try {
                withContext(io) { api.submit(form, teamId, input) }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                BotFormResult(BotActionResult.Unconfirmed)
            }
            if (status.result == BotActionResult.Expired) { expired(); return@launch }
            if (prompts.value !== pending) return@launch
            if (status.result == BotActionResult.Success || !active(form.channel)) {
                dismiss()
                if (active(form.channel)) refresh(source.target)
            } else {
                // A fast response may skip the busy frame. Equal validation errors must still
                // produce a new prompt so the next submit targets the latest attempt.
                val feedback = status.copy(attempt = (source.feedback?.attempt ?: 0) + 1)
                prompts.value = pending.copy(busy = false, feedback = feedback)
            }
        }
    }
}
