package dev.mmalt

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

// Older cache entries have the webhook name but no explicit flag.
internal val ChatPost.fromIntegration get() = webhook || authorOverride.isNotBlank()

// Keep raw integration names in storage and in bot action identity comparisons.
internal inline fun ChatPost.displayAuthor(fallback: () -> String): String =
    authorOverride.withoutBidiControls().ifBlank { fallback().withoutBidiControls() }

@Composable
internal fun BotBadge() {
    val colors = MaterialTheme.colorScheme
    Text("BOT", Modifier.padding(start = 6.dp).testTag("bot-badge")
        .background(colors.surfaceVariant, MaterialTheme.shapes.extraSmall)
        .padding(horizontal = 5.dp, vertical = 1.dp), color = colors.onSurfaceVariant,
        maxLines = 1, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelSmall)
}

@Composable
internal fun PostAvatar(post: ChatPost, author: String, active: Boolean = true) {
    if (!post.fromIntegration) {
        PersonAvatar(post.userId, author)
        return
    }
    val size = 38.dp
    val url = post.iconUrl
    val media = LocalMedia.current
    if (active && media != null && url != null) {
        // use_user_icon requests just the photo. Never make the webhook a link to the owner.
        if (threadIdPattern.matches(post.userId) && url == "$SERVER/api/v4/users/${post.userId}/image") {
            AvatarPhoto(post.userId, author, size)
            return
        }
        val revision by media.revision.collectAsStateWithLifecycle()
        var bitmap by remember(media, url) { mutableStateOf(media.cachedIcon(url)) }
        LaunchedEffect(media, url, revision) { bitmap = media.webhookIcon(url) }
        bitmap?.let {
            Image(it.asImageBitmap(), LocalStrings.current.profilePhoto, Modifier.size(size)
                .clip(CircleShape).testTag("webhook-icon"), contentScale = ContentScale.Crop)
            return
        }
    }
    val colors = MaterialTheme.colorScheme
    Canvas(Modifier.size(size).testTag("webhook-avatar").background(colors.secondaryContainer, CircleShape)) {
        val u = this.size.width / 38
        val ink = colors.onSecondaryContainer
        drawLine(ink, Offset(19 * u, 9 * u), Offset(19 * u, 14 * u), strokeWidth = 2 * u)
        drawCircle(ink, 2 * u, Offset(19 * u, 9 * u))
        drawRoundRect(ink, Offset(7 * u, 13 * u), Size(24 * u, 15 * u), CornerRadius(5 * u))
        for (x in 14..24 step 10) drawCircle(colors.secondaryContainer, 2 * u, Offset(x * u, 20 * u))
    }
}
