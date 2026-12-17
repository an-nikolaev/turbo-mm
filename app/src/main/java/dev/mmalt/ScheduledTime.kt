package dev.mmalt

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters

// Zero stands for tomorrow. 1–7 are ISO weekdays, strictly after today even before the preset hour.
internal data class SchedulePreset(val weekday: Int, val time: LocalTime) {
    fun next(today: LocalDate): LocalDateTime {
        val day = if (weekday == 0) today.plusDays(1) else today.with(TemporalAdjusters.next(DayOfWeek.of(weekday)))
        return day.atTime(time)
    }

    val encoded get() = weekday * 1440 + time.toSecondOfDay() / 60
    companion object {
        fun decode(value: Int, slot: Int): SchedulePreset {
            if (value !in 0 until 8 * 1440) return SchedulePreset(slot, LocalTime.of(9, 0))
            return SchedulePreset(value / 1440, LocalTime.ofSecondOfDay((value % 1440) * 60L))
        }
    }
}

internal fun LocalDateTime.scheduleTime(zone: ZoneId): Long? {
    val offset = zone.rules.getValidOffsets(this).firstOrNull() ?: return null
    return toInstant(offset).toEpochMilli()
}

internal fun UiStrings.scheduleText(ru: String, en: String) = if (this === UiStrings.Russian) ru else en
internal val UiStrings.scheduledLabel get() = scheduleText("Запланированные", "Scheduled")
internal val UiStrings.scheduleTitle get() = scheduleText("Отложить отправку", "Schedule message")
internal val UiStrings.scheduleUnknown get() = scheduleText("Сервер не подтвердил отложенную отправку. Проверьте список запланированных сообщений.", "Scheduling not confirmed. Check Scheduled before trying again.")
internal val UiStrings.scheduleRejected get() = scheduleText("Не удалось запланировать отправку. Проверьте время и доступность функции на сервере.", "Could not schedule. Check the time and server availability.")
internal val UiStrings.checkSchedule get() = scheduleText("Проверить", "Check status")
internal val UiStrings.customize get() = scheduleText("Настроить варианты", "Customize presets")
internal val UiStrings.reschedule get() = scheduleText("Изменить время", "Reschedule")
internal fun UiStrings.scheduledDate(at: Long): String =
    Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("EEE, d MMM yyyy · HH:mm", locale))

private fun UiStrings.presetDay(day: Int): String {
    if (day == 0) return scheduleText("Завтра", "Tomorrow")
    val name = DayOfWeek.of(day).getDisplayName(TextStyle.FULL_STANDALONE, locale)
    return scheduleText(name.replaceFirstChar { it.uppercase() }, "Next $name")
}

@Composable
internal fun ScheduleCheckDialog(onDismiss: () -> Unit, onKeep: () -> Unit, onCheck: () -> Unit) {
    val ui = LocalStrings.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(ui.scheduledLabel) },
        text = { Text(ui.scheduleUnknown) },
        confirmButton = { TextButton(onClick = onCheck) { Text(ui.checkSchedule) } },
        dismissButton = { TextButton(onClick = onKeep) { Text(ui.scheduleText("Оставить черновик", "Keep as draft")) } },
    )
}

@Composable
internal fun pickerContext(): Context {
    val context = LocalContext.current
    val locale = LocalStrings.current.locale
    val light = MaterialTheme.colorScheme.surface.luminance() > .5f
    return remember(context, locale, light) {
        val theme = if (light) android.R.style.Theme_Material_Light_Dialog_Alert else android.R.style.Theme_Material_Dialog_Alert
        ContextThemeWrapper(context, theme).apply {
            applyOverrideConfiguration(Configuration().apply { setLocale(locale) })
        }
    }
}

@Composable
internal fun PickTime(initial: LocalTime, onDismiss: () -> Unit, onPick: (LocalTime) -> Unit) {
    val context = pickerContext()
    DisposableEffect(context) {
        val dialog = TimePickerDialog(context, { _, h, m -> onPick(LocalTime.of(h, m)) },
            initial.hour, initial.minute, true)
        dialog.setOnCancelListener { onDismiss() }
        dialog.show()
        onDispose { dialog.dismiss() }
    }
}

@Composable
internal fun PickDate(initial: LocalDate, onDismiss: () -> Unit, onPick: (LocalDate) -> Unit) {
    val context = pickerContext()
    DisposableEffect(context) {
        val dialog = DatePickerDialog(context, { _, y, m, d -> onPick(LocalDate.of(y, m + 1, d)) },
            initial.year, initial.monthValue - 1, initial.dayOfMonth)
        dialog.datePicker.minDate = System.currentTimeMillis()
        dialog.setOnCancelListener { onDismiss() }
        dialog.show()
        onDispose { dialog.dismiss() }
    }
}

private fun Context.presetStore() = getSharedPreferences("schedule-presets", Context.MODE_PRIVATE)
private fun Context.presets() = List(2) { slot -> SchedulePreset.decode(presetStore().getInt("slot$slot", -1), slot) }

@Composable
internal fun ScheduleSettings(onDismiss: () -> Unit) {
    val ui = LocalStrings.current
    val context = LocalContext.current
    var choices by remember { mutableStateOf(context.presets()) }
    var daySlot by remember { mutableStateOf<Int?>(null) }
    var timeSlot by remember { mutableStateOf<Int?>(null) }
    fun change(index: Int, preset: SchedulePreset) {
        choices = choices.toMutableList().apply { set(index, preset) }
    }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text(ui.customize) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                choices.forEachIndexed { index, choice ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            TextButton(onClick = { daySlot = index }, modifier = Modifier.testTag("preset-day-$index")) {
                                Text(ui.presetDay(choice.weekday))
                            }
                            DropdownMenu(expanded = daySlot == index, onDismissRequest = { daySlot = null }) {
                                for (day in 0..7) DropdownMenuItem(text = { Text(ui.presetDay(day)) }, onClick = {
                                    change(index, choice.copy(weekday = day))
                                    daySlot = null
                                }, modifier = Modifier.testTag("preset-option-$day"))
                            }
                        }
                        TextButton(onClick = { timeSlot = index }, modifier = Modifier.testTag("preset-time-$index")) {
                            Text(choice.time.toString())
                        }
                    }
                }
                Text(ZoneId.systemDefault().id, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                context.presetStore().edit {
                    choices.forEachIndexed { slot, preset -> putInt("slot$slot", preset.encoded) }
                }
                onDismiss()
            }, modifier = Modifier.testTag("presets-save")) { Text(ui.save) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(ui.cancel) } },
    )
    timeSlot?.let { slot ->
        PickTime(choices[slot].time, { timeSlot = null }) { selected ->
            change(slot, choices[slot].copy(time = selected))
            timeSlot = null
        }
    }
}

@Composable
internal fun ScheduleDialog(onDismiss: () -> Unit, initial: Long? = null, onPick: (Long) -> Unit) {
    val ui = LocalStrings.current
    val context = LocalContext.current
    var settings by remember { mutableStateOf(false) }
    if (settings) {
        ScheduleSettings { settings = false }
        return
    }
    val presets = remember { context.presets() }
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val starting = initial?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDateTime() } ?: presets[0].next(today)
    var date by remember { mutableStateOf(starting.toLocalDate().coerceAtLeast(today)) }
    var pickDate by remember { mutableStateOf(false) }
    var pickTime by remember { mutableStateOf(false) }
    var invalid by remember { mutableStateOf(false) }
    fun choose(value: LocalDateTime) {
        val at = value.scheduleTime(zone)
        if (at == null || at <= System.currentTimeMillis()) invalid = true else onPick(at)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) ui.scheduleTitle else ui.reschedule) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                presets.forEachIndexed { index, preset ->
                    val value = preset.next(today)
                    TextButton(onClick = { choose(value) },
                        modifier = Modifier.fillMaxWidth().testTag("schedule-preset-$index")) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(ui.presetDay(preset.weekday) + ui.scheduleText(" в ", " at ") + preset.time)
                            Text(value.format(DateTimeFormatter.ofPattern("EEE, d MMM", ui.locale)),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                TextButton(onClick = { pickDate = true }, modifier = Modifier.testTag("schedule-custom")) {
                    Text(ui.scheduleText("Выбрать дату и время…", "Custom date and time…"))
                }
                HorizontalDivider()
                TextButton(onClick = { settings = true }, modifier = Modifier.testTag("schedule-settings")) {
                    Text(ui.customize)
                }
                Text(zone.id, style = MaterialTheme.typography.bodySmall)
                if (invalid) Text(ui.scheduleText("Выберите время в будущем", "Choose a valid future time"),
                    color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(ui.cancel) } },
    )
    if (pickDate) PickDate(date, { pickDate = false }) {
        date = it
        pickDate = false
        pickTime = true
    }
    if (pickTime) PickTime(starting.toLocalTime(), { pickTime = false }) {
        pickTime = false
        choose(date.atTime(it))
    }
}
