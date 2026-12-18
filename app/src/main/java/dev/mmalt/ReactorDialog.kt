package dev.mmalt

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.sync.Semaphore

@Composable
internal fun ReactorDialog(
    selected: String, keys: List<String>, counts: Map<String, Int>, catalog: EmojiCatalog?, self: String,
    select: (String) -> Unit, dismiss: () -> Unit,
) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val tabs = remember(counts) { counts.keys.toList() }
    val current = selected.takeIf { it in counts } ?: tabs.first()
    LaunchedEffect(current) { if (current != selected) select(current) }
    // Resolve only the visible tab, and only while a dialog is open.
    val ids = remember(keys, current) {
        keys.filter { it.substringBefore(':') == current }.map { it.substringAfter(':') }.distinct()
    }
    val names = reactorNames(ids)
    val people = LocalPeople.current
    // The chat behind the dialog may already be using all its animation slots.
    val animations = remember { Semaphore(6) }
    Dialog(onDismissRequest = dismiss) {
        Surface(Modifier.fillMaxWidth().testTag("reactor-dialog"), shape = RoundedCornerShape(24.dp),
            color = colors.surfaceContainerHigh) {
            Column(Modifier.heightIn(max = 540.dp).padding(vertical = 8.dp)) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(ui.channelText("Реакции", "Reactions"), Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge)
                    if (tabs.size == 1) ReactionLabel(current, ids.size, catalog, animations)
                    TextButton(onClick = dismiss, modifier = Modifier.testTag("reactor-close")) { Text(ui.close) }
                }
                if (tabs.size > 1) {
                    val position = tabs.indexOf(current)
                    val strip = rememberLazyListState(initialFirstVisibleItemIndex = position)
                    LaunchedEffect(position, tabs) {
                        val layout = strip.layoutInfo
                        val item = layout.visibleItemsInfo.firstOrNull { it.index == position }
                        if (item == null || item.offset < 0 || item.offset + item.size > layout.viewportEndOffset)
                            strip.scrollToItem(position)
                    }
                    LazyRow(Modifier.fillMaxWidth().selectableGroup().testTag("reactor-tabs"), state = strip,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                        items(tabs, key = { it }) { name ->
                            val chosen = current == name
                            Box(Modifier.clip(RoundedCornerShape(14.dp))
                                .then(if (chosen) Modifier.background(colors.primaryContainer) else Modifier)
                                .testTag("reactor-tab-$name").selectable(chosen, role = Role.Tab) { select(name) }
                                .heightIn(min = 48.dp).padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center) {
                                CompositionLocalProvider(LocalContentColor provides
                                    if (chosen) colors.onPrimaryContainer else colors.onSurfaceVariant) {
                                    ReactionLabel(name, counts.getValue(name), catalog, animations)
                                }
                            }
                        }
                    }
                }
                key(current) {
                    Text(":$current:", Modifier.fillMaxWidth().padding(horizontal = 20.dp)
                        .horizontalScroll(rememberScrollState()).testTag("reactor-emoji-name"),
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).testTag("reactor-list")) {
                        items(ids, key = { it }) { id ->
                            val name = if (id == self) ui.you else names[id] ?: "@${id.take(6)}"
                            val profile = if (people == null) Modifier else Modifier.clickable(
                                onClickLabel = ui.channelText("Показать профиль", "View profile"),
                            ) { dismiss(); people.profile(id, name) }
                            Row(Modifier.fillMaxWidth().testTag("reactor-$id").then(profile)
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                AvatarPhoto(id, name, 36.dp)
                                Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (id == self) FontWeight.SemiBold else FontWeight.Normal)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReactionLabel(name: String, count: Int, catalog: EmojiCatalog?, animations: Semaphore?) {
    val label = catalog?.label(name) ?: quickEmoji.firstOrNull { it.name == name }?.unicode ?: ":$name:"
    Row(Modifier.semantics { contentDescription = "$name, $count" }, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.widthIn(max = 84.dp)) {
            EmojiGlyph(name, label, LocalCustomEmoji.current[name], 22.dp, animations)
        }
        Text(count.toString(), style = MaterialTheme.typography.labelLarge)
    }
}
