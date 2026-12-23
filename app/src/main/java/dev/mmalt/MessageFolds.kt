package dev.mmalt

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** The row's measured height determines read progress in both folded and expanded states. */
internal class MessageFolds(private val list: LazyListState) {
    val selection = MessageSelection()
    private val expanders = mutableMapOf<String, () -> Boolean>()
    private var paddedFor: String? = null
    var extraTopPx by mutableIntStateOf(0)
        private set

    fun expand(id: String) = expanders[id]?.invoke() == true

    fun register(id: String, expand: () -> Boolean): () -> Unit {
        expanders[id] = expand
        return { expanders.remove(id, expand) }
    }

    fun retainThreadAnchor(root: ChatPost?, replies: List<ChatPost>) {
        val id = paddedFor ?: return
        val post = root?.takeIf { it.id == id } ?: replies.firstOrNull { it.id == id }
        if (post == null || post.deleted || post.text.isEmpty() && !post.hasBotCards) releaseAnchor(id)
    }

    fun releaseAnchor(id: String) {
        if (paddedFor != id) return
        paddedFor = null
        extraTopPx = 0
    }

    fun anchor(id: String, delta: Int) {
        val layout = list.layoutInfo
        val item = layout.visibleItemsInfo.firstOrNull { it.key == id } ?: return
        // A short, bottom-aligned conversation would push the start of the text up.
        // Reserve its free space above the first row while the message is expanded.
        if (delta > 0 && !list.canScrollForward && !list.canScrollBackward) {
            val free = if (layout.reverseLayout) {
                val last = layout.visibleItemsInfo.last()
                layout.viewportEndOffset - layout.afterContentPadding - last.offset - last.size
            } else layout.visibleItemsInfo.first().offset
            if (free > 0) {
                paddedFor = id
                extraTopPx = free
            }
        } else if (delta < 0) {
            releaseAnchor(id)
        }
        if (!layout.reverseLayout) {
            if (delta < 0 && item.offset < 0) list.requestScrollToItem(item.index)
            return
        }
        val offset = delta - item.offset
        val top = item.size + delta - layout.viewportEndOffset + layout.afterContentPadding
        // Apply the new anchor in the same measure pass as the text change, not one frame later.
        list.requestScrollToItem(item.index, if (delta > 0) offset else maxOf(offset, top))
    }
}

private class MessageMeasure {
    var hidden by mutableIntStateOf(-1)
    var clipped by mutableStateOf(false)
    var fullDelta by mutableIntStateOf(-1)
}

private val foldMask = Brush.verticalGradient(.87f to Color.Transparent, 1f to Color.Black)

// Fade the content itself so the chat background, including a highlighted row, shows through.
// Only a folded preview needs a separate buffer, bounded by the ten visible lines.
private fun Modifier.foldEdge(measured: MessageMeasure) = graphicsLayer {
    clip = true
    compositingStrategy = if (measured.clipped) CompositingStrategy.Offscreen else CompositingStrategy.Auto
}.drawWithContent {
    drawContent()
    if (measured.clipped) drawRect(foldMask, blendMode = BlendMode.DstOut)
}

@Composable
internal fun CollapsibleMessage(post: ChatPost, folds: MessageFolds) {
    var expanded by rememberSaveable(post.id) { mutableStateOf(false) }
    val ui = LocalStrings.current
    val measured = remember(post.id) { MessageMeasure() }
    val large = post.text.length > FOLD_CHARS
    var preparing by remember(post.id, post.text) { mutableStateOf(false) }
    var needsFullMeasure by remember(post.id, post.text) { mutableStateOf(false) }
    val preview = large && !expanded && !preparing && !needsFullMeasure
    // Reverse lists need the exact increase in height before moving the anchor.
    // Pay for that measurement on demand, while still drawing the clipped row.
    fun expand(): Boolean {
        if (expanded || preparing || measured.hidden <= 0) return false
        if (large) {
            measured.fullDelta = -1
            preparing = true
        } else {
            folds.anchor(post.id, measured.hidden)
            expanded = true
        }
        return true
    }
    if (preparing && measured.fullDelta >= 0) LaunchedEffect(post.id, post.text) {
        folds.anchor(post.id, measured.fullDelta)
        expanded = true
        preparing = false
    }
    // Changing list padding inside a child's measure pass leaves the old offset in that
    // layout. Release it after measurement, only when the expanded text actually fits.
    if (expanded && measured.hidden == 0) SideEffect { folds.releaseAnchor(post.id) }
    DisposableEffect(folds, post.id, post.text) {
        val unregister = folds.register(post.id, ::expand)
        onDispose { unregister() }
    }
    val lineHeight = MaterialTheme.typography.bodyLarge.lineHeight
    val label = if (expanded) ui.collapse else ui.showMore
    // Always parse the intact source, including closing fences and link destinations.
    Layout(content = {
        Column(Modifier.foldEdge(measured).layout { measurable, constraints ->
            val body = measurable.measure(constraints)
            val limit = lineHeight.roundToPx() * 10
            // A wide display or many zero-width characters can fit the whole prefix.
            // Verify overflow on the full document before hiding the expand control.
            if (preview && body.height <= limit) needsFullMeasure = true
            measured.hidden = (body.height - limit).coerceAtLeast(0)
            if (preparing) measured.fullDelta = measured.hidden
            measured.clipped = !expanded && measured.hidden > 0
            layout(body.width, if (expanded) body.height else minOf(body.height, limit)) {
                body.placeRelative(0, 0)
            }
        }) { MessageContents(post, preview = preview) }
        Text(
            label,
            Modifier.testTag("fold-${post.id}")
                .semantics { stateDescription = if (expanded) ui.expanded else ui.collapsed }
                .clickable(role = Role.Button) {
                    if (expanded) {
                        folds.anchor(post.id, -measured.hidden)
                        expanded = false
                    } else expand()
                }
                .padding(vertical = 14.dp),
            style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
        )
    }) { children, constraints ->
        val body = children[0].measure(constraints)
        val control = if (measured.hidden > 0) children[1].measure(constraints) else null
        layout(maxOf(body.width, control?.width ?: 0), body.height + (control?.height ?: 0)) {
            body.placeRelative(0, 0)
            control?.placeRelative(0, body.height)
        }
    }
}

@Composable
internal fun MessageContents(post: ChatPost, preview: Boolean = false) {
    val text = post.messageText(LocalStrings.current)
    if (text.isNotEmpty() || post.edited) MarkdownMessage(text, post.edited, preview)
    if (post.hasBotCards) BotCards(post)
}
