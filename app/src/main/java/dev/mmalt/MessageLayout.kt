package dev.mmalt

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class MessageSpacing(val first: Int, val grouped: Int, val bottom: Int) {
    Compact(6, 1, 1), Regular(12, 8, 2), Relaxed(18, 8, 4)
}

internal enum class RightSwipe { Off, Quote, Menu, Thread }

internal data class MessageLayout(
    val scale: Int = 100,
    val spacing: MessageSpacing = MessageSpacing.Regular,
    val swipe: RightSwipe = RightSwipe.Off,
    val expandFirst: Boolean = true,
)

internal val fontSizes = listOf(85, 100, 115, 130)
internal val UiStrings.messageLayoutTitle get() = channelText("Размер текста и интервалы", "Text size and spacing")
internal val UiStrings.chatGesturesTitle get() = channelText("Жесты в чате", "Chat gestures")

@Composable
internal fun MessageScale(content: @Composable () -> Unit) {
    val scale = LocalThemePreferences.current?.layout?.scale ?: 100
    val system = LocalDensity.current
    if (scale == 100) content() else {
        val density = remember(system, scale) { Density(system.density, system.fontScale * scale / 100f) }
        CompositionLocalProvider(LocalDensity provides density, content = content)
    }
}

@Composable
internal fun MessageLayoutDialog(prefs: ThemePreferences, close: () -> Unit) {
    val ui = LocalStrings.current
    val value = prefs.layout
    MessageOptionsDialog(ui.messageLayoutTitle, close) {
        MessageScale {
            Text(ui.channelText("Так выглядит сообщение", "This is how a message looks"),
                style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(bottom = 12.dp))
        }
        Options(ui.channelText("Размер текста", "Text size"), fontSizes.map { "$it%" },
            fontSizes.indexOf(value.scale), "size") { prefs.messages(value.copy(scale = fontSizes[it])) }
        Options(ui.channelText("Интервалы", "Spacing"), listOf(
            ui.channelText("Компактные", "Compact"), ui.channelText("Обычные", "Standard"),
            ui.channelText("Широкие", "Relaxed")
        ), value.spacing.ordinal, "spacing") { prefs.messages(value.copy(spacing = MessageSpacing.entries[it])) }
    }
}

@Composable
internal fun ChatGesturesDialog(prefs: ThemePreferences, close: () -> Unit) {
    val ui = LocalStrings.current
    val value = prefs.layout
    MessageOptionsDialog(ui.chatGesturesTitle, close) {
        Options(ui.channelText("Свайп вправо по сообщению", "Swipe right on a message"), listOf(
            ui.channelText("Выключен", "Off"), ui.channelText("Цитировать", "Quote"), ui.messageActions, ui.openThread
        ), value.swipe.ordinal, "swipe") { prefs.messages(value.copy(swipe = RightSwipe.entries[it])) }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("layout-expand-first")
            .toggleable(value.expandFirst, role = Role.Switch) { prefs.messages(value.copy(expandFirst = it)) },
            verticalAlignment = Alignment.CenterVertically) {
            Text(ui.channelText("Первый тап раскрывает длинное сообщение, второй открывает тред",
                "Tap once to expand a long message, then again to open its thread"),
                modifier = Modifier.weight(1f).padding(end = 8.dp))
            Switch(checked = value.expandFirst, onCheckedChange = null)
        }
    }
}

@Composable
private fun MessageOptionsDialog(title: String, close: () -> Unit, content: @Composable () -> Unit) {
    val ui = LocalStrings.current
    AlertDialog(onDismissRequest = close,
        title = { Text(title) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) { content() }
        },
        confirmButton = { TextButton(onClick = close, modifier = Modifier.testTag("layout-close")) { Text(ui.close) } })
}

@Composable
private fun Options(title: String, labels: List<String>, selected: Int, tag: String, change: (Int) -> Unit) {
    Text(title, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelLarge)
    Column(Modifier.selectableGroup()) {
        labels.forEachIndexed { i, label ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("layout-$tag-$i")
                .selectable(i == selected, role = Role.RadioButton, onClick = { change(i) }),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(i == selected, onClick = null)
                Text(label, Modifier.padding(start = 12.dp))
            }
        }
    }
}

// Wait for a deliberate rightward drag. Children (e.g. scrollable code) get first
// refusal. Do not consume a vertical gesture, click, or a drag already handled below.
@Composable
internal fun messageSwipe(id: String, action: RightSwipe, onSwipe: () -> Unit): Modifier {
    if (action == RightSwipe.Off) return Modifier
    val perform by rememberUpdatedState(onSwipe)
    val feedback = LocalHapticFeedback.current
    // The row already exposes the menu and thread as long-click and click actions.
    val accessible = if (action == RightSwipe.Quote) {
        val label = LocalStrings.current.quote
        Modifier.semantics { customActions = listOf(CustomAccessibilityAction(label) { perform(); true }) }
    } else Modifier
    val animateBack = navigationAnimationsEnabled()
    val scope = rememberCoroutineScope()
    var shift by remember(id, action, animateBack) { mutableFloatStateOf(0f) }
    return accessible.offset { IntOffset(shift.roundToInt(), 0) }.pointerInput(id, action, animateBack) {
        val threshold = 64.dp.toPx()
        var settling: Job? = null
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            settling?.cancel()
            shift = 0f
            var active = false
            var signalled = false
            // Use the unshifted pointer coordinates even while the row moves.
            var distance = 0f
            var vertical = 0f
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    distance += change.position.x - change.previousPosition.x
                    vertical += change.position.y - change.previousPosition.y
                    // A drag that turned into a scroll, or returned to its origin, is a cancellation.
                    if (active && abs(vertical) > maxOf(distance, viewConfiguration.touchSlop)) break
                    if (!change.pressed) {
                        if (active && distance >= threshold) perform()
                        break
                    }
                    if (!active) {
                        val slop = viewConfiguration.touchSlop
                        if (abs(vertical) >= slop || distance < -slop) break
                        if (distance < slop) continue
                        active = true
                    }
                    change.consume()
                    shift = distance.coerceIn(0f, threshold) * .55f
                    if (!signalled && distance >= threshold) {
                        feedback.performHapticFeedback(HapticFeedbackType.LongPress)
                        signalled = true
                    }
                }
            } finally {
                if (animateBack && shift > 0f) {
                    settling = scope.launch {
                        animate(shift, 0f, animationSpec = tween(105)) { value, _ -> shift = value }
                    }
                } else shift = 0f
            }
        }
    }
}
