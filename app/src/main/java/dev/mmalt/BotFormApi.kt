package dev.mmalt

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

private const val MAX_FIELDS = 32
private const val MAX_OPTIONS = 100

// A plugin callback can be a path local to Mattermost. The client never dereferences it.
private fun String.validCallback(): Boolean {
    if (length !in 1..4096 || any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return false
    return safeUrl(this) != null || removePrefix("/").startsWith("plugins/")
}

private fun JSONObject.formString(key: String, limit: Int): String? {
    if (isNull(key)) return ""
    return (opt(key) as? String)?.takeIf { it.length <= limit }
}

private fun JSONObject.formLength(key: String): Int? {
    if (isNull(key)) return 0
    val n = opt(key) as? Number ?: return null
    return n.toInt().takeIf { it in 0..3000 && it.toDouble() == n.toDouble() }
}

private fun JSONObject.formField(): BotFormField? {
    val name = formString("name", 300)?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) } ?: return null
    val label = formString("display_name", 256)?.takeIf(String::isNotBlank) ?: return null
    val type = formString("type", 16) ?: return null
    val limit = when (type) {
        "text", "bool" -> 150
        "textarea", "select" -> 3000
        else -> return null
    }
    val subtype = formString("subtype", 16) ?: return null
    if (subtype.isNotEmpty() && !(subtype == "text" && (type == "text" || type == "textarea"))) return null
    if (formString("data_source", 0) == null || formString("data_source_url", 0) == null) return null
    for (key in listOf("multiselect", "allow_multiple", "refresh")) {
        if (!isNull(key) && opt(key) != false) return null
    }
    val optional = if (isNull("optional")) false else opt("optional") as? Boolean ?: return null
    val min = formLength("min_length") ?: return null
    val specifiedMax = formLength("max_length") ?: return null
    val max = if (specifiedMax == 0) limit else specifiedMax
    if (max !in min..limit) return null
    val initial = formString("default", max) ?: return null
    val rows = if (isNull("options")) JSONArray() else optJSONArray("options") ?: return null
    if (rows.length() > MAX_OPTIONS || (type == "select") != (rows.length() > 0)) return null
    val options = mutableListOf<BotOption>()
    val values = hashSetOf<String>()
    for (i in 0 until rows.length()) {
        val row = rows.optJSONObject(i) ?: return null
        val text = row.formString("text", 256)?.takeIf(String::isNotBlank) ?: return null
        val value = row.formString("value", 3000)?.takeIf(String::isNotBlank) ?: return null
        if (!values.add(value)) return null
        options += BotOption(text, value)
    }
    if (initial.isNotEmpty() && (type == "select" && initial !in values ||
            type == "bool" && initial.toBooleanStrictOrNull() == null)) return null
    return BotFormField(
        name, label, type, if (type == "bool" && initial.isEmpty()) "false" else initial, optional,
        hint = formString("placeholder", limit) ?: return null,
        help = formString("help_text", 1024) ?: return null,
        min = min, max = max, options = options,
    )
}

private fun JSONObject.formFields(): List<BotFormField>? {
    if (formString("source_url", 0) == null) return null
    if (isNull("elements")) return emptyList()
    val rows = optJSONArray("elements") ?: return null
    if (rows.length() > MAX_FIELDS) return null
    val fields = mutableListOf<BotFormField>()
    val names = hashSetOf<String>()
    for (i in 0 until rows.length()) {
        val field = rows.optJSONObject(i)?.formField() ?: return null
        if (!names.add(field.name)) return null
        fields += field
    }
    return fields
}

// open_dialog.data.dialog contains a JSON-encoded OpenDialogRequest, including its own dialog object.
internal fun JSONObject.botForm(): BotForm? {
    val raw = opt("dialog") as? String ?: return null
    if (raw.length > 65_536) return null
    val request = try { JSONObject(raw) } catch (_: JSONException) { return null }
    val trigger = request.formString("trigger_id", 4096)?.takeIf(String::isNotBlank) ?: return null
    val channel = request.formString("channel_id", 26) ?: return null
    if (channel.isNotEmpty() && !threadIdPattern.matches(channel)) return null
    val url = request.formString("url", 4096)?.takeIf { it.validCallback() } ?: return null
    val dialog = request.optJSONObject("dialog") ?: return null
    val fields = dialog.formFields()
    return BotForm(
        trigger, channel, url,
        title = dialog.formString("title", 256)?.takeIf(String::isNotBlank) ?: return null,
        callback = dialog.formString("callback_id", 1024) ?: return null,
        state = dialog.formString("state", 16_384) ?: return null,
        introduction = dialog.formString("introduction_text", 4096) ?: return null,
        submitLabel = dialog.formString("submit_label", 128) ?: return null,
        fields = fields.orEmpty(), supported = fields != null,
    )
}

internal fun BotFormField.validInput(value: String): Boolean {
    if (value.isBlank() && !optional) return false
    return when (type) {
        "bool" -> value.toBooleanStrictOrNull() != null
        "text", "textarea" -> value.isEmpty() || value.length in min..max
        "select" -> value.isEmpty() || options.count { it.value == value } == 1
        else -> false
    }
}

private fun BotForm.submission(values: Map<String, String>): JSONObject? {
    if (!supported || !url.validCallback() || !threadIdPattern.matches(channel) ||
        trigger.isBlank() || trigger.length > 4096 || fields.size > MAX_FIELDS) return null
    val submission = JSONObject()
    val names = hashSetOf<String>()
    for (field in fields) {
        if (!names.add(field.name) || field.name.isBlank()) return null
        val value = values[field.name] ?: if (field.optional) continue else return null
        if (!field.validInput(value)) return null
        if (field.type == "bool") submission.put(field.name, value.toBooleanStrict())
        else submission.put(field.name, value)
    }
    return submission.takeIf { names.containsAll(values.keys) }
}

internal class BotFormApi(
    private val token: String,
    private val execute: suspend (Request) -> String,
) : BotFormTransport {
    private val endpoint = "$SERVER/api/v4/actions/dialogs/submit"
    private val active = ConcurrentHashMap.newKeySet<String>()

    override suspend fun submit(form: BotForm, teamId: String, values: Map<String, String>): BotFormResult {
        if (teamId.isNotEmpty() && !threadIdPattern.matches(teamId)) return BotFormResult(BotActionResult.Rejected)
        val submission = form.submission(values) ?: return BotFormResult(BotActionResult.Rejected)
        if (!active.add(form.trigger)) return BotFormResult(BotActionResult.Rejected)
        try {
            val body = JSONObject().put("type", "dialog_submission").put("url", form.url)
                .put("channel_id", form.channel).put("team_id", teamId)
                .put("callback_id", form.callback).put("state", form.state)
                .put("submission", submission).put("cancelled", false)
            val request = Request.Builder().url(endpoint)
                .header("Authorization", "Bearer $token").header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .post(body.toString().toRequestBody("application/json".toMediaType()).oneShot()).build()
            currentCoroutineContext().ensureActive()
            return JSONObject(execute(request)).formResult(form)
        } catch (e: ChatHttpException) {
            return BotFormResult(when (e.status) {
                401 -> BotActionResult.Expired
                403 -> BotActionResult.Rejected
                else -> BotActionResult.Unconfirmed
            })
        } catch (_: IOException) {
            return BotFormResult(BotActionResult.Unconfirmed)
        } catch (_: JSONException) {
            return BotFormResult(BotActionResult.Unconfirmed)
        } finally {
            active.remove(form.trigger)
        }
    }
}

private fun JSONObject.formResult(form: BotForm): BotFormResult {
    val uncertain = BotFormResult(BotActionResult.Unconfirmed)
    val error = formString("error", 4096) ?: return uncertain
    val fields = if (isNull("errors")) null else optJSONObject("errors") ?: return uncertain
    if (error.isNotEmpty() || fields != null && fields.length() > 0) {
        val errors = mutableMapOf<String, String>()
        for (field in form.fields) {
            val message = fields?.formString(field.name, 1024)
            if (!message.isNullOrBlank()) errors[field.name] = message
        }
        return BotFormResult(BotActionResult.Rejected, error, errors)
    }
    // Multi-step dialogs (form/navigate) may still need input. Never report them as complete.
    if (!isNull("form") || formString("type", 16) !in listOf("", "ok")) return uncertain
    if (keys().asSequence().any { it !in setOf("error", "errors", "type") }) return uncertain
    return BotFormResult(BotActionResult.Success)
}
