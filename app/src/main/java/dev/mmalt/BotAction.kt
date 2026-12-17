package dev.mmalt

import org.json.JSONArray
import org.json.JSONObject

internal data class BotAction(
    val id: String,
    val name: String,
    val style: String = "",
    val options: List<BotOption> = emptyList(),
    val disabled: Boolean = false,
    val select: Boolean = false,
    val defaultOption: String = "",
    val dataSource: String = "",
) {
    fun allows(option: String?): Boolean = when {
        disabled || !actionId.matches(id) || name.isBlank() -> false
        !select -> option == null
        option.isNullOrBlank() -> false
        dataSource == "users" || dataSource == "channels" -> threadIdPattern.matches(option)
        else -> dataSource.isEmpty() && options.count { it.value == option } == 1
    }

    // Cookie and integration context never leave the live response used to perform a confirmed action.
    fun encode(): JSONObject = JSONObject().put("id", id).put("name", name).apply {
        if (style.isNotEmpty()) put("style", style)
        if (disabled) put("disabled", true)
        if (select) {
            put("type", "select")
            if (dataSource.isNotEmpty()) put("data_source", dataSource)
            if (defaultOption.isNotEmpty()) put("default_option", defaultOption)
            if (options.isNotEmpty()) put("options", JSONArray(options.map {
                JSONObject().put("text", it.text).put("value", it.value)
            }))
        }
    }
}

internal data class BotOption(val text: String, val value: String)

private const val MAX_ACTIONS = 12
private const val MAX_OPTIONS = 100
private val actionId = Regex("[A-Za-z0-9_-]{1,128}")

private fun JSONObject.exact(key: String, size: Int): String? =
    (opt(key) as? String)?.takeIf { it.length <= size && it.isNotBlank() && it.none(Char::isISOControl) }

// Action IDs belong to the whole post. Two controls with the same route must not be actionable.
internal fun JSONArray.duplicateActions(limit: Int): Set<String> {
    val seen = hashSetOf<String>()
    val repeated = hashSetOf<String>()
    for (i in 0 until minOf(length(), limit)) {
        val rows = optJSONObject(i)?.optJSONArray("actions") ?: continue
        for (j in 0 until minOf(rows.length(), MAX_ACTIONS)) {
            val id = rows.optJSONObject(j)?.exact("id", 128) ?: continue
            if (!seen.add(id)) repeated.add(id)
        }
    }
    return repeated
}

internal fun JSONArray.botActions(duplicates: Set<String>): List<BotAction> = buildList {
    for (i in 0 until minOf(length(), MAX_ACTIONS)) {
        val row = optJSONObject(i) ?: continue
        val id = row.exact("id", 128)?.takeIf(actionId::matches) ?: continue
        val name = row.exact("name", 256) ?: continue
        val type = if (row.isNull("type")) "" else row.opt("type") as? String ?: continue
        val select = type == "select"
        if (!select && type != "" && type != "button") continue
        val style = row.exact("style", 32).orEmpty().lowercase()
        var disabled = id in duplicates || (!row.isNull("disabled") && row.optBoolean("disabled", true))
        if (!select) {
            add(BotAction(id, name, style, disabled = disabled))
            continue
        }
        val source = row.exact("data_source", 32).orEmpty()
        val list = row.optJSONArray("options")
        val options = mutableListOf<BotOption>()
        if (source.isEmpty()) {
            if (list == null || list.length() !in 1..MAX_OPTIONS) disabled = true
            else {
                val values = hashSetOf<String>()
                for (j in 0 until list.length()) {
                    val item = list.optJSONObject(j)
                    val text = item?.exact("text", 256)
                    val value = item?.exact("value", 1024)
                    if (text == null || value == null || !values.add(value)) {
                        disabled = true
                        break
                    }
                    options += BotOption(text, value)
                }
            }
        } else if (source != "users" && source != "channels") disabled = true
        add(BotAction(id, name, style, options, disabled, true, row.exact("default_option", 1024).orEmpty(), source))
    }
}
