package dev.mmalt

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

// Never consume the word after the caret when a suggestion is chosen.
internal fun TextFieldValue.insertMention(): TextFieldValue {
    val start = selection.min
    val end = selection.max
    val before = text.getOrNull(start - 1)
    val after = text.getOrNull(end)
    val marker = if (before == null || before.isWhitespace()) "@" else " @"
    val tail = if (after != null && (after.isLetterOrDigit() || after in "_.-")) " " else ""
    return TextFieldValue(text.replaceRange(start, end, marker + tail), TextRange(start + marker.length))
}

private fun MessagePriority?.title(ui: UiStrings) = when (this) {
    MessagePriority.Important -> ui.channelText("Важно", "Important")
    MessagePriority.Urgent -> ui.channelText("Срочно", "Urgent")
    null -> ui.channelText("Обычный", "Standard")
}

@Composable
internal fun PriorityLabel(priority: MessagePriority) {
    val colors = MaterialTheme.colorScheme
    val tint = if (priority == MessagePriority.Urgent) colors.error else colors.primary
    Text(priority.title(LocalStrings.current), Modifier.testTag("priority-label")
        .background(tint.copy(alpha = .12f), MaterialTheme.shapes.extraSmall)
        .padding(horizontal = 6.dp, vertical = 1.dp),
        color = tint, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
}

@Composable
internal fun PriorityButton(current: MessagePriority?, enabled: Boolean, available: Boolean, choose: (MessagePriority?) -> Unit) {
    val ui = LocalStrings.current
    var open by remember { mutableStateOf(false) }
    val label = ui.channelText("Приоритет", "Priority") + " · " + current.title(ui)
    Box {
        IconButton({ open = true }, enabled = enabled,
            modifier = Modifier.testTag("message-priority").semantics { contentDescription = label }) {
            val tint = when {
                !enabled || current == null -> LocalContentColor.current
                current == MessagePriority.Urgent -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.primary
            }
            Canvas(Modifier.size(24.dp)) {
                drawCircle(tint, 10.dp.toPx(), style = Stroke(1.8.dp.toPx()))
                drawLine(tint, Offset(center.x, 7.dp.toPx()), Offset(center.x, 12.dp.toPx()), 2.dp.toPx(), StrokeCap.Round)
                drawCircle(tint, 1.25.dp.toPx(), Offset(center.x, 16.dp.toPx()))
            }
        }
        DropdownMenu(expanded = open && enabled, onDismissRequest = { open = false }) {
            for (value in listOf(null, MessagePriority.Important, MessagePriority.Urgent)) {
                DropdownMenuItem(
                    modifier = Modifier.testTag("priority-${value?.name ?: "Standard"}"),
                    enabled = value == null || available,
                    text = { Text(value.title(ui)) },
                    trailingIcon = { if (value == current) Text("✓") },
                    onClick = { open = false; choose(value) },
                )
            }
        }
    }
}

@Composable
internal fun ScheduleButton(enabled: Boolean, open: () -> Unit) {
    val ui = LocalStrings.current
    IconButton(open, enabled = enabled,
        modifier = Modifier.testTag("message-schedule").semantics { contentDescription = ui.scheduleTitle }) {
        val tint = LocalContentColor.current
        Canvas(Modifier.size(24.dp)) {
            drawCircle(tint, 10.dp.toPx(), style = Stroke(1.8.dp.toPx()))
            drawLine(tint, center, center - Offset(0f, 5.dp.toPx()), 1.8.dp.toPx(), StrokeCap.Round)
            drawLine(tint, center, center + Offset(4.dp.toPx(), 2.dp.toPx()), 1.8.dp.toPx(), StrokeCap.Round)
        }
    }
}
