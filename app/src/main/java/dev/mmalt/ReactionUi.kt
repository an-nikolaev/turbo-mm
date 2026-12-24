package dev.mmalt

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

internal val LocalReactions = staticCompositionLocalOf<ReactionReader?> { null }
internal val LocalReactionUser = compositionLocalOf { "" }

@Composable
internal fun emojiCatalog(): EmojiCatalog? {
    val catalog by produceState<EmojiCatalog?>(null) {
        value = withContext(Dispatchers.Default) { EmojiCatalog }
    }
    return catalog
}

@Composable
internal fun EmojiPicker(onDismiss: () -> Unit, onPick: (String) -> Unit) {
    EmojiSelection(LocalStrings.current.emoji, onDismiss) { onPick(it.unicode) }
}

@Composable
internal fun QuickReactionBar(post: ChatPost, choose: () -> Unit, close: () -> Unit) {
    val ui = LocalStrings.current
    val reader = LocalReactions.current ?: return
    val user = LocalReactionUser.current
    if (user.isBlank() || post.deleted || post.system) return
    val names by reader.frequent.names.collectAsState()
    val changes by reader.state.collectAsState()
    val writes = changes[post.id].orEmpty()
    val current = post.withReactions(writes)
    val catalog = emojiCatalog()
    val custom = LocalCustomEmoji.current
    // The conversation can be using all of its GIF slots behind the menu.
    val animations = remember { Semaphore(6) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        names.forEach { name ->
            val mine = "$name:$user" in current
            val label = catalog?.label(name) ?: quickEmoji.firstOrNull { it.name == name }?.unicode ?: ":$name:"
            Surface(
                onClick = { reader.toggle(post, user, name); close() },
                enabled = writes["$name:$user"]?.pending != true,
                shape = RoundedCornerShape(14.dp),
                color = if (mine) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("frequent-$name")
                    .semantics { selected = mine; contentDescription = name },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    EmojiGlyph(name, label, custom[name], 25.dp, animations)
                }
            }
        }
        FilledTonalIconButton(onClick = choose, modifier = Modifier.weight(1f).testTag("message-react")
            .semantics { contentDescription = ui.allReactions }) {
            Text("＋", fontSize = 23.sp)
        }
    }
}

@Composable
internal fun ReactionPicker(post: ChatPost, onDismiss: () -> Unit) {
    val reader = LocalReactions.current
    val user = LocalReactionUser.current
    EmojiSelection(LocalStrings.current.chooseReaction, onDismiss) {
        reader?.toggle(post, user, it.name)
        onDismiss()
    }
}

@Composable
internal fun ReactionCloseButton(dismiss: () -> Unit, modifier: Modifier = Modifier) {
    val ui = LocalStrings.current
    if (LocalDensity.current.fontScale > 1.2f) {
        IconButton(onClick = dismiss, modifier = modifier.semantics { contentDescription = ui.close }) {
            Text("×", style = MaterialTheme.typography.titleLarge)
        }
    } else TextButton(onClick = dismiss, modifier = modifier) { Text(ui.close) }
}

@Composable
internal fun EmojiSelection(title: String, onDismiss: () -> Unit, onPick: (EmojiChoice) -> Unit) {
    val prompt = LocalStrings.current.emojiQuery
    var query by remember { mutableStateOf("") }
    val filtered = emojiResults(query)
    // Keep the previous frame while filtering, but never allow a tap on an outdated result.
    var previous by remember(LocalCustomEmoji.current) { mutableStateOf<List<EmojiChoice>>(emptyList()) }
    if (filtered != null) SideEffect { previous = filtered }
    val visible = filtered ?: previous
    val animations = remember { Semaphore(8) }
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.fillMaxWidth().heightIn(max = 510.dp).padding(horizontal = 12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f).padding(start = 4.dp).semantics { heading() },
                        style = MaterialTheme.typography.titleMedium)
                    ReactionCloseButton(onDismiss)
                }
                OutlinedTextField(query, { query = it }, singleLine = true,
                    placeholder = { Text(prompt, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    modifier = Modifier.fillMaxWidth().testTag("emoji-search").semantics { contentDescription = prompt })
                if (query.isBlank()) Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    quickEmoji.forEach { item -> EmojiButton(item, Modifier.weight(1f), "quick", animations, onPick) }
                }
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    if (visible.isNotEmpty()) {
                        val grid = rememberLazyGridState()
                        LaunchedEffect(query, filtered != null) {
                            if (filtered != null) grid.requestScrollToItem(0)
                        }
                        LazyVerticalGrid(GridCells.Adaptive(46.dp), Modifier.fillMaxSize().testTag("emoji-grid"),
                            state = grid, contentPadding = PaddingValues(bottom = 12.dp)) {
                            items(visible, key = { it.name }) { item ->
                                EmojiButton(item, Modifier, "emoji", animations, onPick, enabled = filtered != null)
                            }
                        }
                    } else if (filtered != null) {
                        Text(LocalStrings.current.noEmoji, Modifier.padding(16.dp))
                    }
                    if (filtered == null) {
                        var showProgress by remember { mutableStateOf(false) }
                        LaunchedEffect(Unit) {
                            delay(150)
                            showProgress = true
                        }
                        if (showProgress) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

@Composable
private fun EmojiButton(
    emoji: EmojiChoice, modifier: Modifier, tag: String, animations: Semaphore, onPick: (EmojiChoice) -> Unit,
    enabled: Boolean = true,
) {
    Box(modifier.heightIn(min = 48.dp).testTag("$tag-${emoji.name}")
        .semantics { contentDescription = emoji.name }.clickable(enabled = enabled, role = Role.Button) { onPick(emoji) },
        contentAlignment = Alignment.Center) {
        EmojiGlyph(emoji.name, emoji.unicode, emoji.customId, 26.dp, animations)
    }
}

private val reactionShape = RoundedCornerShape(7.dp)

@Composable
internal fun reactionGlyphSize() = with(LocalDensity.current) { 20.sp.toDp() }

@Composable
internal fun ReactionChip(
    name: String, count: Int, catalog: EmojiCatalog?, modifier: Modifier, mine: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier = modifier.minimumInteractiveComponentSize(),
        shape = reactionShape,
        border = if (mine) BorderStroke(1.dp, colors.primary) else null,
        color = if (mine) colors.primary.copy(alpha = .12f) else colors.onSurface.copy(alpha = .075f),
        contentColor = if (mine) colors.primary else colors.onSurfaceVariant) {
        Box(Modifier.testTag("reaction-frame-$name").padding(horizontal = 9.dp, vertical = 5.dp)) {
            ReactionLabel(name, count, catalog, LocalMedia.current?.emojiAnimations, mine)
        }
    }
}

@Composable
internal fun PostReactions(post: ChatPost) {
    val ui = LocalStrings.current
    if (post.system || post.deleted) return
    val reader = LocalReactions.current ?: return
    val user = LocalReactionUser.current
    val updates by reader.state.collectAsState()
    val writes = updates[post.id].orEmpty()
    if (post.reactions.isEmpty() && writes.isEmpty()) return
    if (writes.isNotEmpty()) LaunchedEffect(post.reactions, writes) { reader.reconcile(post) }
    val keys = remember(post.reactions, writes) { post.withReactions(writes) }
    val counts = remember(keys) { keys.groupingBy { it.substringBefore(':') }.eachCount() }
    val catalog = emojiCatalog()
    var choosing by remember(post.id) { mutableStateOf(false) }
    var inspecting by remember(post.id) { mutableStateOf<String?>(null) }
    if (choosing) ReactionPicker(post) { choosing = false }
    inspecting?.let { name ->
        if (counts.isEmpty()) LaunchedEffect(Unit) { inspecting = null }
        else ReactorDialog(name, keys, counts, catalog, user, { inspecting = it }, { inspecting = null })
    }
    if (counts.isNotEmpty() || writes.values.any { it.pending }) {
        val colors = MaterialTheme.colorScheme
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((name, count) in counts) {
                val key = "$name:$user"
                val mine = key in keys
                ReactionChip(name, count, catalog, mine = mine, modifier = Modifier
                    .testTag("reaction-${post.id}-$name").semantics { selected = mine }.combinedClickable(
                        role = Role.Button,
                        onClickLabel = if (mine) ui.channelText("Убрать реакцию", "Remove reaction") else ui.addReaction,
                        onLongClickLabel = ui.channelText("Кто отреагировал", "See who reacted"),
                        onLongClick = { inspecting = name },
                        onClick = {
                            if (user.isNotBlank() && writes[key]?.pending != true) reader.toggle(post, user, name)
                        },
                    ))
            }
            if (user.isNotBlank()) Surface(shape = reactionShape,
                color = colors.onSurface.copy(alpha = .075f), modifier = Modifier.testTag("add-reaction-${post.id}")
                    .semantics { contentDescription = ui.addReaction }.clickable(role = Role.Button) { choosing = true }
                    .minimumInteractiveComponentSize()) {
                Canvas(Modifier.padding(horizontal = 8.dp, vertical = 5.dp).size(reactionGlyphSize())) {
                    val unit = size.minDimension / 24f
                    val ink = colors.onSurfaceVariant
                    val line = Stroke(2 * unit, cap = StrokeCap.Round)
                    fun at(x: Int, y: Int) = Offset(x * unit, y * unit)
                    drawArc(ink, -15f, 300f, false, at(2, 4), Size(18 * unit, 18 * unit), style = line)
                    drawCircle(ink, 1.1f * unit, at(8, 11))
                    drawCircle(ink, 1.1f * unit, at(14, 11))
                    drawArc(ink, 35f, 110f, false, at(7, 9), Size(8 * unit, 8 * unit), style = line)
                    drawLine(ink, at(16, 5), at(22, 5), line.width, StrokeCap.Round)
                    drawLine(ink, at(19, 2), at(19, 8), line.width, StrokeCap.Round)
                }
            }
        }
    }
    if (writes.values.any { it.failed }) {
        Text(ui.reactionFailed, Modifier.testTag("reaction-error-${post.id}")
            .clickable { reader.dismissFailure(post) }.padding(vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
    }
}
