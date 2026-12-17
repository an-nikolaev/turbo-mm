package dev.mmalt

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal fun UiStrings.delivery(item: Outgoing) = when (item.delivery) {
    Delivery.Waiting -> scheduleText("В очереди", "Queued")
    Delivery.Sending -> sending
    Delivery.Unconfirmed -> unconfirmed
    Delivery.Rejected -> rejected
}

@Composable
private fun queueItems(target: MessageTarget, outbox: Outbox): List<Outgoing> {
    val all by outbox.items.collectAsStateWithLifecycle()
    return remember(all, target) { all.filter { it.target == target } }
}

@Composable
internal fun pendingMessages(target: MessageTarget): List<Outgoing> {
    val outbox = LocalComposer.current?.outbox ?: return emptyList()
    return queueItems(target, outbox)
}

@Composable
internal fun FollowPending(list: LazyListState, newest: Outgoing?, reverse: Boolean) {
    var previous by remember(list) { mutableStateOf(newest?.sequence) }
    // Sample the old layout before a stable key anchors the reader above a new row.
    val atEnd = remember(list, newest?.id) {
        if (reverse) !list.canScrollBackward else !list.canScrollForward
    }
    LaunchedEffect(list, newest?.id) {
        val prior = previous
        previous = newest?.sequence
        if (newest != null && (prior == null || newest.sequence > prior) &&
            atEnd && !list.isScrollInProgress) {
            list.scrollToItem(if (reverse) 0 else (list.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
        }
    }
}

@Composable
internal fun OutgoingPost(item: Outgoing) {
    val outbox = LocalComposer.current?.outbox ?: return
    var selected by remember(item.id) { mutableStateOf(false) }
    PendingRow(item, Modifier.padding(vertical = 4.dp).testTag("pending-${item.id}")) { selected = true }
    if (selected) DeliveryDialog(outbox, item) { selected = false }
}

@Composable
private fun PendingRow(item: Outgoing, modifier: Modifier, open: () -> Unit) {
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val issue = item.delivery == Delivery.Rejected || item.delivery == Delivery.Unconfirmed
    Surface(onClick = open, modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        color = colors.surfaceContainerLow) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(ui.you, style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.width(12.dp))
                Surface(color = if (issue) colors.errorContainer else colors.secondaryContainer,
                    shape = MaterialTheme.shapes.small) {
                    Text(ui.delivery(item), Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelMedium)
                }
            }
            item.priority?.let { PriorityLabel(it) }
            val body = listOf(item.text, item.files.joinToString { it.name.ifBlank { ui.attachment } })
                .filter { it.isNotBlank() }.joinToString("\n")
            Text(body, Modifier.padding(top = 4.dp), color = colors.onSurfaceVariant.copy(alpha = .82f),
                maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun OutgoingStatus(target: MessageTarget, outbox: Outbox) {
    val queue = queueItems(target, outbox)
    val first = queue.firstOrNull() ?: return
    var showQueue by remember(target) { mutableStateOf(false) }
    var selectedId by remember(target) { mutableStateOf<String?>(null) }
    val ui = LocalStrings.current
    val colors = MaterialTheme.colorScheme
    val label = ui.scheduleText("В очереди", "Queued") + " · " + queue.size
    Row(Modifier.fillMaxWidth().testTag("outgoing").clickable {
        if (queue.size == 1) selectedId = first.id else showQueue = true
    }.padding(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(if (queue.size == 1) ui.delivery(first) else label,
            color = if (first.delivery == Delivery.Rejected || first.delivery == Delivery.Unconfirmed) colors.error else colors.primary,
            style = MaterialTheme.typography.labelMedium, modifier = Modifier.widthIn(max = 168.dp), maxLines = 2)
        Text(first.text.ifBlank { first.files.firstOrNull()?.name.orEmpty().ifBlank { ui.attachment } },
            Modifier.weight(1f).padding(start = 12.dp),
            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
    }
    val selected = queue.firstOrNull { it.id == selectedId }
    if (selected != null) DeliveryDialog(outbox, selected) { selectedId = null }
    else if (showQueue) AlertDialog(onDismissRequest = { showQueue = false }, title = { Text(label) }, text = {
        LazyColumn(Modifier.testTag("queue-list"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(queue, key = { it.id }) { item ->
                PendingRow(item, Modifier.testTag("queue-${item.id}")) { selectedId = item.id }
            }
        }
    }, confirmButton = { TextButton(onClick = { showQueue = false }) { Text(ui.close) } })
}

@Composable
internal fun DeliveryDialog(outbox: Outbox, item: Outgoing, dismiss: () -> Unit) {
    val ui = LocalStrings.current
    var confirming by remember(item) { mutableStateOf(false) }
    val retry = item.delivery == Delivery.Unconfirmed || item.delivery == Delivery.Rejected
    AlertDialog(onDismissRequest = dismiss, title = {
        Text(if (confirming) ui.sendAgain else ui.delivery(item), style = MaterialTheme.typography.titleMedium)
    }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (confirming) Text(ui.duplicateWarning, color = MaterialTheme.colorScheme.error)
            item.priority?.let { PriorityLabel(it) }
            SelectionContainer { Text(item.text) }
            item.files.forEach { Text(it.name.ifBlank { ui.attachment }) }
        }
    }, confirmButton = {
        Row {
            if (retry) TextButton(onClick = {
                if (item.delivery == Delivery.Unconfirmed && !confirming) confirming = true
                else { outbox.change(item, retry = true); dismiss() }
            }) { Text(ui.retry) }
            TextButton(onClick = dismiss) { Text(ui.close) }
        }
    }, dismissButton = {
        if (item.delivery != Delivery.Sending && !confirming) TextButton(onClick = {
            outbox.change(item, retry = false)
            dismiss()
        }) { Text(ui.scheduleText("Убрать из очереди", "Discard"), color = MaterialTheme.colorScheme.error) }
    })
}
