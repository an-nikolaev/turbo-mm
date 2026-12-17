package dev.mmalt

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal data class SelectedMessage(val post: ChatPost, val author: String)

@Composable
internal fun MessageFragment(source: String, copy: (String) -> Unit, close: () -> Unit) {
    val ui = LocalStrings.current
    var field by remember(source) { mutableStateOf(TextFieldValue(source)) }
    AlertDialog(onDismissRequest = close,
        title = { Text(ui.channelText("Выделите фрагмент", "Select part of the message")) },
        text = {
            OutlinedTextField(field, { field = it }, readOnly = true, maxLines = 12,
                modifier = Modifier.fillMaxWidth().testTag("fragment-text"))
        },
        confirmButton = {
            TextButton(enabled = !field.selection.collapsed, modifier = Modifier.testTag("fragment-copy"),
                onClick = { copy(source.substring(field.selection.min, field.selection.max)) }) {
                Text(ui.channelText("Копировать", "Copy"))
            }
        },
        dismissButton = { TextButton(onClick = close) { Text(ui.cancel) } })
}

internal fun ChatPost.selectableMessage() =
    !deleted && !system && caption != PostCaption.Disappearing && threadIdPattern.matches(id)

// Owned by one visible list. The selected IDs are resolved against the latest rows for
// each action so edits are reflected and a removed message cannot be copied from a snapshot.
internal class MessageSelection {
    private var authors by mutableStateOf(emptyMap<String, String>())
    val size get() = authors.size
    fun contains(id: String) = id in authors

    fun toggle(post: ChatPost, author: String) {
        if (post.selectableMessage()) authors = if (contains(post.id)) authors - post.id else authors + (post.id to author)
    }

    fun clear() { authors = emptyMap() }

    fun rows(posts: List<ChatPost>, root: ChatPost?, thread: Boolean): List<SelectedMessage> {
        fun selected(post: ChatPost) = authors[post.id]?.takeIf { post.selectableMessage() }?.let { SelectedMessage(post, it) }
        return buildList {
            if (thread && root != null) selected(root)?.let(::add)
            (if (thread) posts else posts.asReversed()).mapNotNullTo(this, ::selected)
        }
    }

    fun retain(rows: List<SelectedMessage>) {
        val live = rows.mapTo(hashSetOf()) { it.post.id }
        authors = authors.filterKeys { it in live }
    }
}

@Composable
internal fun SelectablePost(
    selection: MessageSelection?, post: ChatPost, author: String, content: @Composable () -> Unit,
) {
    val selecting = selection != null && selection.size > 0 && post.selectableMessage()
    val chosen = selecting && selection?.contains(post.id) == true
    val toggle: () -> Unit = { selection?.toggle(post, author) }
    // Shield all nested links, reactions and attachments while selecting. The parent
    // LazyColumn still owns vertical scroll gestures.
    val modifier = if (!selecting) Modifier else {
        val ui = LocalStrings.current
        Modifier.testTag("selection-${post.id}").clearAndSetSemantics {
            contentDescription = "$author, ${post.displayText(ui).ifBlank { ui.attachment }}"
            role = Role.Checkbox
            toggleableState = ToggleableState(chosen)
            onClick { toggle(); true }
        }
    }
    // Keep the same composition slot for the message and its expansion state.
    Box(modifier, propagateMinConstraints = true) {
        content()
        if (selecting) Box(Modifier.matchParentSize()
            .then(if (chosen) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = .13f)) else Modifier)
            .clickable(onClick = toggle)) {
            Checkbox(checked = chosen, onCheckedChange = null, modifier = Modifier.align(Alignment.TopStart)
                .padding(top = 4.dp).background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.small)
                .padding(4.dp))
        }
    }
}

@Composable
internal fun SelectionBar(
    selection: MessageSelection, posts: List<ChatPost>, root: ChatPost? = null, thread: Boolean = false,
) {
    if (selection.size == 0) return
    val actions = LocalPostActions.current ?: return
    val bookmarks = LocalBookmarks.current
    val ui = LocalStrings.current
    val focus = LocalFocusManager.current
    LaunchedEffect(selection) { focus.clearFocus(force = true) }
    BackHandler { selection.clear() }
    val rows = selection.rows(posts, root, thread)
    if (selection.size != rows.size) SideEffect { selection.retain(rows) }
    if (rows.isEmpty()) return
    val context = LocalContext.current
    val appName = stringResource(R.string.app_name)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = selection::clear, modifier = Modifier.testTag("selection-cancel")
                .semantics { contentDescription = "${ui.cancel} · ${rows.size}" }) {
                Text("× ${rows.size}")
            }
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                TextButton(modifier = Modifier.testTag("selection-copy"), onClick = {
                    val text = rows.joinToString("\n\n") {
                        it.post.copyableText().ifBlank { actions.link(it.post) }
                    }
                    // Keep a bulk copy comfortably below Android's shared Binder limit.
                    if (text.length > 128_000) {
                        Toast.makeText(context, ui.channelText("Выберите меньше сообщений", "Select fewer messages"),
                            Toast.LENGTH_SHORT).show()
                    } else {
                        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(appName, text))
                        if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, ui.copied, Toast.LENGTH_SHORT).show()
                        selection.clear()
                    }
                }) { Text(ui.channelText("Копировать", "Copy")) }
                if (rows.all { actions.tools.canCompose(it.post) }) TextButton(
                    modifier = Modifier.testTag("selection-forward"), onClick = {
                        actions.tools.forward(rows)
                        selection.clear()
                    }
                ) { Text(ui.forward) }
                if (bookmarks != null) {
                    val state by bookmarks.state.collectAsStateWithLifecycle()
                    TextButton(modifier = Modifier.testTag("selection-bookmark"),
                        enabled = rows.none { it.post.id in state.pending },
                        onClick = {
                            if (bookmarks.saveAll(rows.map { it.post })) selection.clear()
                            else Toast.makeText(context, Notice.BookmarkFailed.text(ui), Toast.LENGTH_SHORT).show()
                        }) { Text(ui.channelText("В закладки", "Bookmark")) }
                }
            }
        }
    }
}
