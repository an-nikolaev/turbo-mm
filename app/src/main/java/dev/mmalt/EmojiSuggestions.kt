package dev.mmalt

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal data class EmojiPrefix(val query: String, val start: Int, val end: Int) {
    fun replace(text: String, emoji: String) =
        TextFieldValue(text.replaceRange(start, end, emoji), TextRange(start + emoji.length))
}

// Only inspect a bounded token around the caret. Keep the rest of a long draft intact,
// including punctuation, on selection of an emoji in the middle of the message.
internal fun emojiPrefix(value: TextFieldValue): EmojiPrefix? {
    if (!value.selection.collapsed) return null
    fun valid(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' ||
        c in 'А'..'я' || c in "Ёё_+-"
    val text = value.text
    val cursor = value.selection.start
    var start = cursor
    while (start > 0 && cursor - start < 128 && valid(text[start - 1])) start--
    if (start == cursor || start == 0 || text[start - 1] != ':') return null
    val before = text.getOrNull(start - 2)
    if (before != null && (before.isLetterOrDigit() || before in "_/\\`")) return null
    var end = cursor
    while (end < text.length && end - start < 128 && valid(text[end])) end++
    if (end < text.length && valid(text[end])) return null
    if (text.getOrNull(end) == ':') end++
    return EmojiPrefix(text.substring(start, cursor), start - 1, end)
}

@Composable
internal fun emojiResults(query: String, limit: Int = Int.MAX_VALUE): List<EmojiChoice>? {
    val index = LocalCustomEmoji.current
    // A new query must immediately invalidate old tap targets, even during a cold index load.
    return key(index, query, limit) {
        val results by produceState<List<EmojiChoice>?>(null) {
            value = withContext(Dispatchers.Default) { index.search(query, limit) }
        }
        results
    }
}

@Composable
internal fun emojiImage(id: String?, onUnavailable: (() -> Unit)? = null): ImageBitmap? {
    if (id == null) return null
    if (id == MATTERMOST_EMOJI_ID) return ImageBitmap.imageResource(R.drawable.emoji_mattermost)
    val media = LocalMedia.current ?: return null
    var image by remember(media, id) { mutableStateOf(media.cached(id, MediaSize.Emoji)?.asImageBitmap()) }
    if (image == null) LaunchedEffect(media, id) {
        image = media.load(id, MediaSize.Emoji)?.asImageBitmap()
        if (image == null) onUnavailable?.invoke()
    }
    return image
}

@Composable
internal fun MessageEmoji(id: String, image: ImageBitmap, modifier: Modifier, animations: Semaphore? = null) {
    val media = LocalMedia.current
    if (id == MATTERMOST_EMOJI_ID || !LocalAnimatedEmoji.current || media == null || !media.animatedEmoji(id)) {
        Image(image, null, modifier)
        return
    }
    key(media, id, image, animations) {
        var visible by remember { mutableStateOf(false) }
        var animation by remember { mutableStateOf<GifImage?>(null) }
        if (visible) LaunchedEffect(Unit) {
            // Do not decode invisible rows or those that flash by during a fling.
            delay(120)
            (animations ?: media.emojiAnimations).withPermit {
                val result = media.animation(id, MediaSize.Emoji) ?: return@withPermit
                animation = result
                try { awaitCancellation() } finally { animation = null }
            }
        }
        Box(modifier.onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }) {
            val playing = animation
            if (visible && playing != null) PlayingGif(playing, Modifier.fillMaxSize(), emoji = true)
            else Image(image, null, Modifier.fillMaxSize())
        }
    }
}

@Composable
internal fun EmojiGlyph(name: String, unicode: String, customId: String?, size: Dp, animations: Semaphore? = null) {
    val image = emojiImage(customId)
    if (image != null) {
        val modifier = Modifier.size(size).testTag("custom-emoji-$name")
        if (animations != null && customId != null) MessageEmoji(customId, image, modifier, animations)
        else Image(image, null, modifier)
    } else {
        Text(unicode, fontSize = if (unicode.startsWith(':')) 12.sp else size.value.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun EmojiSuggestions(value: TextFieldValue, onChange: (TextFieldValue) -> Unit) {
    val prefix = remember(value) { emojiPrefix(value) } ?: return
    val results = emojiResults(prefix.query, limit = 12)
    if (results != null && results.isEmpty()) return
    key(prefix.query) {
        LazyRow(Modifier.fillMaxWidth().height(48.dp).testTag("emoji-suggestions"),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            items(results.orEmpty(), key = { it.name }) { emoji ->
                AssistChip(
                    onClick = { onChange(prefix.replace(value.text, emoji.unicode)) },
                    modifier = Modifier.testTag("suggest-${emoji.name}"),
                    label = { Text(":${emoji.name}:", Modifier.widthIn(max = 180.dp),
                        maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = {
                        if (emoji.customId == null) Text(emoji.unicode, fontSize = 18.sp)
                        else emojiImage(emoji.customId)?.let { Image(it, null, Modifier.size(22.dp)) }
                    },
                )
            }
        }
    }
}
