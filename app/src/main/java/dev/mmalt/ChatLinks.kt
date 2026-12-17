package dev.mmalt

import androidx.compose.runtime.staticCompositionLocalOf
import okhttp3.HttpUrl

internal sealed interface ChatLink {
    data class Channel(val slug: String, val team: String? = null) : ChatLink
    data class Post(val id: String) : ChatLink
}

internal val LocalChatLink = staticCompositionLocalOf<(ChatLink) -> Unit> { {} }

internal const val CHANNEL_SLUG = "[a-z0-9][a-z0-9_-]{0,63}"
private val slug = Regex(CHANNEL_SLUG, RegexOption.IGNORE_CASE)
private val postId = Regex("[a-zA-Z0-9]{26}")

// Inspect the parsed origin and complete path. A hostname prefix or a permalink in
// an external site's query string must never trigger a lookup in this account.
internal fun HttpUrl.chatLink(): ChatLink? {
    if (!belongsTo(serverOrigin)) return null
    val parts = pathSegments.let { if (it.last().isEmpty()) it.dropLast(1) else it }
    if (parts.size !in 2..3) return null
    val team = if (parts.size == 3) parts.first().lowercase() else null
    if (team != null && team != "_redirect" && !slug.matches(team)) return null
    val target = parts.last()
    return when (parts[parts.size - 2]) {
        "pl" -> target.takeIf(postId::matches)?.let { ChatLink.Post(it) }
        "channels" -> target.takeIf(slug::matches)?.let {
            ChatLink.Channel(it.lowercase(), team?.takeUnless { name -> name == "_redirect" })
        }
        else -> null
    }
}
