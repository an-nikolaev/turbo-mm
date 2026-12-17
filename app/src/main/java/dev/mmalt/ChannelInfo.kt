package dev.mmalt

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal data class ChannelBanner(val text: String, val backgroundColor: String)

internal data class ChannelBookmark(
    val id: String,
    val displayName: String,
    val linkUrl: String? = null,
    val file: Attachment? = null,
    val emoji: String = "",
)

internal data class ChannelInfo(
    val channelId: String? = null,
    val bookmarks: List<ChannelBookmark> = emptyList(),
    val banner: ChannelBanner? = null,
    val memberCount: Int? = null,
)

internal val channelTarget = Regex("~$CHANNEL_SLUG", RegexOption.IGNORE_CASE)
private val bannerColor = Regex("#[0-9a-fA-F]{6}")

private fun JSONObject.label(key: String) = (opt(key) as? String).orEmpty().trim()

internal fun JSONObject.channelBanner(): ChannelBanner? {
    val banner = optJSONObject("banner_info") ?: return null
    if (banner.opt("enabled") != true) return null
    val text = banner.label("text").takeIf(String::isNotEmpty) ?: return null
    val color = banner.label("background_color").takeIf(bannerColor::matches) ?: "#3D5A80"
    return ChannelBanner(text, color)
}

// No key means this response omitted the field. A present null explicitly clears a saved banner.
internal fun JSONArray.channelBanners(): Map<String, ChannelBanner?> = buildMap {
    for (i in 0 until length()) {
        val row = optJSONObject(i) ?: continue
        if (!row.has("banner_info") || row.optLong("delete_at") != 0L) continue
        val id = row.label("id").takeIf(threadIdPattern::matches) ?: continue
        put(id, row.channelBanner())
    }
}

private fun JSONObject.channelBookmark(channel: String): ChannelBookmark? {
    if (label("channel_id") != channel || optLong("delete_at") != 0L) return null
    val id = label("id").takeIf(threadIdPattern::matches) ?: return null
    val title = label("display_name")
    val emoji = label("emoji")
    return when (label("type")) {
        "link" -> {
            val raw = label("link_url")
            val target = if (raw.startsWith('/') && !raw.startsWith("//")) {
                (SERVER + raw).takeIf { it.toHttpUrlOrNull()?.chatLink() != null } ?: return null
            } else raw
            if (!channelTarget.matches(target) && safeUrl(target) == null) return null
            ChannelBookmark(id, title.ifBlank { target }, linkUrl = target, emoji = emoji)
        }
        "file" -> {
            val fileId = label("file_id").takeIf(threadIdPattern::matches) ?: return null
            val metadata = optJSONObject("file")?.toAttachment()
            if (metadata != null && metadata.id != fileId) return null
            // The bookmark title may be an alias. Let the viewer fetch the actual name and type on tap.
            val file = metadata ?: Attachment(fileId, "")
            ChannelBookmark(id, title.ifBlank { file.name.ifBlank { fileId } }, file = file, emoji = emoji)
        }
        else -> null
    }
}

internal fun JSONArray.channelBookmarks(channel: String): List<ChannelBookmark> =
    (0 until length()).mapNotNull { optJSONObject(it) }.sortedBy { it.optLong("sort_order") }
        .mapNotNull { it.channelBookmark(channel) }.distinctBy { it.id }

// Reuse the REST decoder on disk, retaining only the fields rendered by the client.
internal fun ChannelInfo.serialize(): String {
    val rows = JSONArray()
    for (item in bookmarks) {
        rows.put(JSONObject().put("id", item.id).put("channel_id", channelId)
            .put("type", if (item.file == null) "link" else "file")
            .put("display_name", item.displayName).put("emoji", item.emoji)
            .put("link_url", item.linkUrl).put("file_id", item.file?.id).put("file", item.file?.toJson()))
    }
    val info = banner?.let {
        JSONObject().put("enabled", true).put("text", it.text).put("background_color", it.backgroundColor)
    }
    return JSONObject().put("id", channelId).put("bookmarks", rows).put("banner_info", info).toString()
}

internal fun parseCachedChannelInfo(channel: String, data: String): ChannelInfo? {
    val row = JSONObject(data)
    if (row.label("id") != channel) return null
    return ChannelInfo(channel, row.getJSONArray("bookmarks").channelBookmarks(channel), row.channelBanner())
}
