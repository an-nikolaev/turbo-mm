package dev.mmalt

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// Only the displayable subset of a Mattermost message attachment belongs in the cache.
// In particular, action integrations can include private URLs, context and tokens.
internal data class BotCard(
    val pretext: String = "",
    val author: String = "",
    val authorLink: String = "",
    val title: String = "",
    val titleLink: String = "",
    val text: String = "",
    val fields: List<BotField> = emptyList(),
    val color: String = "",
    val footer: String = "",
    val fallback: String = "",
    val imageUrl: String = "",
    val thumbUrl: String = "",
    val authorIcon: String = "",
    val footerIcon: String = "",
    val actions: List<BotAction> = emptyList(),
)

internal data class BotField(val title: String = "", val value: String = "", val short: Boolean = false)

private const val MAX_CARD_JSON = 32_768
private const val MAX_CARDS = 10
private const val MAX_FIELDS = 20
private val channelLink = Regex("~$CHANNEL_SLUG", RegexOption.IGNORE_CASE)
private val hexColor = Regex("#?([0-9a-f]{3}|[0-9a-f]{6})")
private val statuses = setOf("good", "success", "warning", "danger", "primary", "default")

private fun cardColor(value: String): String {
    val color = value.trim().lowercase()
    if (color in statuses) return color
    val hex = hexColor.matchEntire(color)?.groupValues?.get(1) ?: return ""
    return if (hex.length == 6) "#$hex" else buildString {
        append('#')
        for (digit in hex) append(digit).append(digit)
    }
}

private fun absoluteLink(value: String): String? {
    if (value.isBlank() || value.length > 4096) return null
    val link = value.trim()
    if (link.startsWith("//")) return null
    val url = safeUrl(if (link.startsWith('/')) SERVER + link else link) ?: return null
    return url.toString().takeIf { it.length <= 4096 }
}

internal fun webhookIconUrl(value: String): String? = absoluteLink(value)?.takeIf { it.startsWith("https://") }

private fun JSONObject.link(name: String): String {
    val raw = opt(name) as? String ?: return ""
    return if (channelLink.matches(raw)) raw.lowercase() else absoluteLink(raw).orEmpty()
}

private fun String.limited(limit: Int): String {
    if (length <= limit) return this
    val end = if (this[limit - 2].isHighSurrogate()) limit - 2 else limit - 1
    return take(end) + "…"
}

private fun JSONObject.label(key: String, limit: Int): String =
    (opt(key) as? String).orEmpty().limited(limit).trim()

private fun JSONObject.picture(key: String) = (opt(key) as? String)?.let(::webhookIconUrl)?.substringBefore('#').orEmpty()

private fun JSONObject.card(duplicates: Set<String>): BotCard? {
    val rows = optJSONArray("fields")
    val fields = buildList {
        if (rows != null) for (index in 0 until minOf(rows.length(), MAX_FIELDS)) {
            val row = rows.optJSONObject(index) ?: continue
            val title = row.label("title", 512)
            val value = when (val raw = row.opt("value")) {
                is Number, is Boolean -> raw.toString()
                is String -> raw.limited(2048).trim()
                else -> ""
            }
            if (title.isNotEmpty() || value.isNotEmpty()) add(BotField(title, value, row.optBoolean("short")))
        }
    }
    val pretext = label("pretext", 2048)
    val author = label("author_name", 256)
    val title = label("title", 2048)
    val body = label("text", 12_288)
    val footer = label("footer", 1024)
    val image = picture("image_url")
    val thumb = picture("thumb_url")
    val actions = optJSONArray("actions")?.botActions(duplicates).orEmpty()
    val fallback = if (author.isEmpty() && title.isEmpty() && body.isEmpty() && fields.isEmpty() && footer.isEmpty())
        label("fallback", 2048).takeUnless { it == pretext }.orEmpty() else ""
    if (pretext.isEmpty() && author.isEmpty() && title.isEmpty() && body.isEmpty() &&
        fields.isEmpty() && footer.isEmpty() && fallback.isEmpty() && image.isEmpty() &&
        thumb.isEmpty() && actions.isEmpty()) return null
    return BotCard(
        pretext, author, if (author.isEmpty()) "" else link("author_link"),
        title, if (title.isEmpty()) "" else link("title_link"), body, fields,
        cardColor(label("color", 16)), footer, fallback, image, thumb,
        if (author.isNotEmpty()) picture("author_icon") else "",
        if (footer.isNotEmpty()) picture("footer_icon") else "", actions,
    )
}

private fun BotCard.encode(): JSONObject = JSONObject().apply {
    fun field(key: String, value: String) { if (value.isNotEmpty()) put(key, value) }
    field("pretext", pretext)
    field("author_name", author)
    field("author_link", authorLink)
    field("title", title)
    field("title_link", titleLink)
    field("text", text)
    field("color", color)
    field("footer", footer)
    field("fallback", fallback)
    field("image_url", imageUrl)
    field("thumb_url", thumbUrl)
    field("author_icon", authorIcon)
    field("footer_icon", footerIcon)
    if (actions.isNotEmpty()) put("actions", JSONArray(actions.map { it.encode() }))
    if (fields.isNotEmpty()) put("fields", JSONArray(fields.map {
        JSONObject().put("title", it.title).put("value", it.value).put("short", it.short)
    }))
}

internal fun JSONArray.botCardsJson(): String? {
    val output = StringBuilder("[")
    val duplicates = duplicateActions(MAX_CARDS)
    for (index in 0 until minOf(length(), MAX_CARDS)) {
        val card = optJSONObject(index)?.card(duplicates) ?: continue
        var encoded = card.encode().toString()
        if (output.length + encoded.length + 2 > MAX_CARD_JSON) {
            // An unusually large field set or escaped body should still leave a readable summary.
            val summary = card.asText().limited(4096)
            if (summary.isEmpty()) continue
            encoded = JSONObject().put("text", summary).toString()
            if (output.length + encoded.length + 2 > MAX_CARD_JSON) break
        }
        if (output.length > 1) output.append(',')
        output.append(encoded)
    }
    return if (output.length == 1) null else output.append(']').toString()
}

internal val ChatPost.hasBotCards: Boolean get() =
    !deleted && caption != PostCaption.Disappearing && !cardsJson.isNullOrEmpty()

internal fun ChatPost.botCards(): List<BotCard> {
    if (!hasBotCards || cardsJson == null || cardsJson.length > MAX_CARD_JSON) return emptyList()
    val rows = try { JSONArray(cardsJson) } catch (_: JSONException) { return emptyList() }
    val duplicates = rows.duplicateActions(MAX_CARDS)
    return (0 until minOf(rows.length(), MAX_CARDS)).mapNotNull { rows.optJSONObject(it)?.card(duplicates) }
}

private fun BotCard.asText(): String = buildList<String> {
    add(pretext)
    add(author)
    add(title)
    add(text)
    fields.forEach { add(it.title); add(it.value) }
    add(footer)
    add(fallback)
    if (none { it.isNotBlank() }) actions.forEach { add(it.name) }
}.filter(String::isNotBlank).joinToString("\n")

internal fun ChatPost.botCardText(): String = botCards().joinToString("\n") { it.asText() }

internal fun JSONArray.commandCardText(): String = (0 until minOf(length(), MAX_CARDS))
    .mapNotNull { optJSONObject(it)?.card(emptySet())?.asText() }.joinToString("\n")
