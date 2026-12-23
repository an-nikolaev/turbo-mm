package dev.mmalt

import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Compose delegates to Android's external ACTION_VIEW handler, with no account credentials.
@Composable
internal fun rememberExternalLink(): (String) -> Unit {
    val handler = LocalUriHandler.current
    val context = LocalContext.current
    val ui = LocalStrings.current
    return remember(handler, context, ui) {
        { url ->
            try {
                handler.openUri(url)
            } catch (_: IllegalArgumentException) {
                Toast.makeText(context, ui.linkFailed, Toast.LENGTH_SHORT).show()
            } catch (_: SecurityException) {
                Toast.makeText(context, ui.linkFailed, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

@Composable
internal fun ChannelInfoBar(info: ChannelInfo) {
    if (info.bookmarks.isNotEmpty()) BookmarkStrip(info.bookmarks)
    info.banner?.let { key(it.text) { Announcement(it) } }
}

@Composable
private fun BookmarkStrip(bookmarks: List<ChannelBookmark>) {
    val colors = MaterialTheme.colorScheme
    val catalog = if (bookmarks.any { it.emoji.isNotBlank() }) emojiCatalog() else null
    val visit = rememberReviewedLink(bookmarks)
    val follow = LocalChatLink.current
    val reader = LocalAttachments.current
    var selected by remember { mutableStateOf<Attachment?>(null) }
    LazyRow(
        Modifier.fillMaxWidth().testTag("channel-bookmarks"),
        contentPadding = PaddingValues(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(bookmarks, key = { it.id }) { item ->
            val url = item.linkUrl
            val chat = when {
                url == null -> null
                url.startsWith('~') -> ChatLink.Channel(url.drop(1).lowercase())
                else -> url.toHttpUrlOrNull()?.chatLink()
            }
            val inspect: (() -> Unit)? = if (url != null && chat == null) {
                { visit(url, LinkAction.Inspect) }
            } else null
            Row(
                Modifier.heightIn(min = 40.dp).widthIn(max = 240.dp)
                    .clip(RoundedCornerShape(10.dp)).testTag("channel-bookmark-${item.id}")
                    .combinedClickable(enabled = reader != null || item.file == null, role = Role.Button,
                        onLongClick = inspect) {
                        if (item.file != null) selected = item.file
                        else if (chat != null) follow(chat)
                        else if (url != null) visit(url, if (needsLinkConfirmation(item.displayName, url))
                            LinkAction.Confirm else LinkAction.Open)
                    }.padding(vertical = 4.dp)
                    .background(colors.surfaceContainerHigh, RoundedCornerShape(9.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val fallback = if (item.file == null) "↗" else "↓"
                val name = item.emoji.trim(':')
                val custom = LocalCustomEmoji.current[name]
                val glyph = when {
                    name.isEmpty() -> null
                    // Preserve literal Unicode sequences, including keycaps starting with a digit.
                    name.any { it.code > 127 } -> name
                    else -> catalog?.label(name.lowercase())?.takeUnless { it.startsWith(':') }
                }
                if (glyph == null && custom == null) {
                    Text(fallback, color = colors.primary, style = MaterialTheme.typography.titleMedium)
                } else Box(Modifier.widthIn(max = with(LocalDensity.current) { 28.sp.toDp() })) {
                    EmojiGlyph(name, glyph ?: fallback, custom, 16.dp, LocalMedia.current?.emojiAnimations)
                }
                Text(item.displayName.withoutBidiControls(), color = colors.onSurface, style = MaterialTheme.typography.labelLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    if (reader != null) selected?.let { file ->
        if (bookmarks.any { it.file?.id == file.id }) key(file.id) {
            AttachmentDialog(reader, file) { selected = null }
        }
    }
}

@Composable
private fun Announcement(banner: ChannelBanner) {
    val ui = LocalStrings.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    val background = remember(banner.backgroundColor) {
        Color(0xFF000000 or (banner.backgroundColor.removePrefix("#").toLongOrNull(16) ?: 0x3D5A80))
    }
    val ink = if (background.luminance() > .179f) Color.Black else Color.White
    // Keep Markdown link underlines, but compute contrast against the channel's own banner colour.
    MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(onBackground = ink, primary = ink, onSurfaceVariant = ink)) {
        Row(
            Modifier.fillMaxWidth().background(background).testTag("channel-banner"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f).clipToBounds()
                .clickable { expanded = !expanded }.heightIn(min = 44.dp)
                .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                contentAlignment = Alignment.CenterStart) {
                if (expanded) {
                    Column(Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())
                        .testTag("channel-banner-expanded")) { MarkdownMessage(banner.text) }
                } else MarkdownSingleLine(banner.text)
            }
            Box(Modifier.size(48.dp).testTag("channel-banner-toggle")
                .semantics { stateDescription = if (expanded) ui.expanded else ui.collapsed }
                .clickable(role = Role.Button, onClickLabel = ui.channelBanner) { expanded = !expanded },
                contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(20.dp).rotate(if (expanded) 180f else 0f)) {
                    val u = size.width / 20
                    drawLine(ink, Offset(5*u, 8*u), Offset(10*u, 13*u), 1.8f*u, StrokeCap.Round)
                    drawLine(ink, Offset(10*u, 13*u), Offset(15*u, 8*u), 1.8f*u, StrokeCap.Round)
                }
            }
        }
    }
}
