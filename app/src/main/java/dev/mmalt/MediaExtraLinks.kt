package dev.mmalt

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONException
import org.json.JSONObject

internal fun UiStrings.mediaLabel(english: String, russian: String) =
    if (this == UiStrings.English) english else russian

private fun JSONObject.bounded(name: String, max: Int) = (opt(name) as? String).orEmpty()
    .take(max).replace('\n', ' ').replace('\r', ' ').trim()

// Store one short server-provided OpenGraph summary. Do not retain images, tracking metadata
// or HTML. Neither parsing nor rendering the card contacts the destination.
internal fun JSONObject.linkPreviewJson(): String? {
    val embeds = optJSONObject("metadata")?.optJSONArray("embeds") ?: return null
    for (index in 0 until minOf(embeds.length(), 10)) {
        val embed = embeds.optJSONObject(index) ?: continue
        if (embed.optString("type") != "opengraph") continue
        val value = (embed.opt("url") as? String)?.takeIf { it.length <= 4096 } ?: continue
        val url = safeUrl(value) ?: continue
        val data = embed.optJSONObject("data") ?: continue
        val title = data.bounded("title", 200)
        val description = data.bounded("description", 480)
        if (title.isEmpty() && description.isEmpty()) continue
        return JSONObject().put("url", url.toString()).put("title", title)
            .put("description", description).toString()
    }
    return null
}

@Composable
internal fun LinkPreviewCard(json: String) {
    val data = remember(json) { try { JSONObject(json) } catch (_: JSONException) { null } } ?: return
    val url = remember(data) { safeUrl(data.optString("url")) } ?: return
    val follow = LocalChatLink.current
    val open = rememberExternalLink()
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(10.dp))
        .background(colors.surfaceContainerHigh).testTag("link-preview").clickable {
            val chat = url.chatLink()
            if (chat != null) follow(chat) else open(url.toString())
        }.padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(url.host, style = type.labelSmall, color = colors.onSurfaceVariant, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
        val title = data.optString("title")
        val description = data.optString("description")
        if (title.isNotBlank()) Text(title, style = type.titleSmall, color = colors.primary,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (description.isNotBlank()) Text(description, style = type.bodySmall, color = colors.onSurface,
            maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}
