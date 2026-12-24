package dev.mmalt

import android.Manifest
import android.app.NotificationManager
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.text.DateFormat
import java.util.Date

private enum class NotificationIssue { Blocked, Failed }

@Composable
internal fun BackgroundSettings() {
    val activityContext = LocalContext.current
    val context = currentAccountContext()
    val ui = LocalStrings.current
    var checked by remember(context) { mutableStateOf(BackgroundChecks.enabled(context)) }
    var minutes by remember(context) { mutableIntStateOf(BackgroundChecks.options(context).intervalMinutes) }
    var waiting by rememberSaveable { mutableStateOf(false) }
    var details by rememberSaveable { mutableStateOf(false) }
    var issue by rememberSaveable { mutableStateOf<NotificationIssue?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, context) {
        val store = BackgroundChecks.prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, name ->
            checked = BackgroundChecks.enabled(context)
            if (name == "interval" || !checked) minutes = BackgroundChecks.options(context).intervalMinutes
            if (!checked) details = false
        }
        store.registerOnSharedPreferenceChangeListener(listener)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                // Returning from Android settings must never opt a user in.
                checked = BackgroundChecks.enabled(context)
                if (checked || issue == NotificationIssue.Blocked) {
                    issue = if (BackgroundChecks.allowed(context)) null else NotificationIssue.Blocked
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            store.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    fun enable() {
        checked = BackgroundChecks.enable(context)
        issue = when {
            checked -> null
            !BackgroundChecks.allowed(context) -> NotificationIssue.Blocked
            else -> NotificationIssue.Failed
        }
    }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (waiting) {
            waiting = false
            if (granted) enable() else issue = NotificationIssue.Blocked
        }
    }
    fun toggle(value: Boolean) {
        if (!value) {
            BackgroundChecks.disable(context, keepOptions = true)
            checked = false
            issue = null
        } else if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            waiting = true
            try {
                request.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (_: RuntimeException) {
                waiting = false
                issue = NotificationIssue.Blocked
            }
        } else enable()
    }

    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("background-checks")
        .toggleable(checked, enabled = !waiting, role = Role.Switch, onValueChange = ::toggle)
        .padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(ui.channelText("Фоновая проверка", "Background checks"))
            Text(ui.channelText(
                "Личные сообщения и упоминания этого аккаунта примерно раз в $minutes минут. В спящем режиме возможны задержки. Проверки расходуют заряд батареи.",
                "Check this account’s DMs and mentions about every $minutes minutes. Android may delay checks during sleep. Uses extra battery.",
            ), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        Switch(checked, onCheckedChange = null, enabled = !waiting)
    }
    if (checked) {
        TextButton(onClick = { details = true }, modifier = Modifier.padding(horizontal = 12.dp)
            .testTag("notification-options")) {
            Text(ui.channelText("Интервал, уведомления и тихие часы", "Interval, alerts & quiet hours"))
        }
        if (details) NotificationDetails { details = false }
    }
    val problem = issue ?: return
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        Text(when (problem) {
            NotificationIssue.Blocked -> ui.channelText(
                "Уведомления запрещены в настройках Android.", "Android is blocking notifications.")
            NotificationIssue.Failed -> ui.channelText(
                "Не удалось включить проверку. Повторите попытку.", "Could not enable background checks. Try again.")
        }, style = MaterialTheme.typography.bodySmall, color = colors.error)
        if (problem == NotificationIssue.Blocked) {
            TextButton(modifier = Modifier.testTag("notification-settings"), onClick = {
                if (!openNotificationSettings(activityContext)) Toast.makeText(context, ui.channelText(
                    "Не удалось открыть настройки Android", "Could not open Android settings"), Toast.LENGTH_SHORT).show()
            }) { Text(ui.channelText("Настройки уведомлений Android", "Android notification settings")) }
        }
    }
}

@Composable
private fun NotificationDetails(dismiss: () -> Unit) {
    val context = currentAccountContext()
    val ui = LocalStrings.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var options by remember(context) { mutableStateOf(BackgroundChecks.options(context)) }
    var status by remember(context) { mutableStateOf(BackgroundChecks.diagnostics(context)) }
    var allowed by remember(context) { mutableStateOf(BackgroundChecks.allowed(context)) }
    var selectingStart by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var requested by rememberSaveable { mutableStateOf<Long?>(null) }
    DisposableEffect(lifecycle, context) {
        fun refresh() {
            status = BackgroundChecks.diagnostics(context)
            allowed = BackgroundChecks.allowed(context)
        }
        val store = BackgroundChecks.status(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, name ->
            if (name == "attempt") refresh()
        }
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh() }
        store.registerOnSharedPreferenceChangeListener(listener)
        lifecycle.addObserver(observer)
        onDispose {
            store.unregisterOnSharedPreferenceChangeListener(listener)
            lifecycle.removeObserver(observer)
        }
    }

    fun save(value: NotificationOptions) {
        if (BackgroundChecks.update(context, value)) options = value
        else Toast.makeText(context, ui.channelText("Не удалось сохранить настройки уведомлений",
            "Could not save notification settings"), Toast.LENGTH_SHORT).show()
        status = BackgroundChecks.diagnostics(context)
    }
    fun time(minutes: Int) = String.format(ui.locale, "%02d:%02d", minutes / 60, minutes % 60)
    val result = when {
        !allowed -> ui.channelText("Уведомления запрещены в Android", "Notifications blocked by Android")
        !status.scheduled -> ui.channelText("Задача не запланирована. Выключите и включите проверки.",
            "No scheduled task. Turn background checks off and on.")
        requested == status.attemptedAt -> ui.channelText("Ожидание запуска и сети", "Waiting for Android and a connection")
        else -> when (status.result) {
            null -> ui.channelText("Ожидание первой проверки", "Waiting for the first check")
            CheckResult.Baseline -> ui.channelText("Начальные счётчики сохранены", "Initial counts saved")
            CheckResult.Updated -> ui.channelText("Счётчики обновлены", "Counts updated")
            CheckResult.Quiet -> ui.channelText("Пропущено в тихие часы", "Skipped during quiet hours")
            CheckResult.Foreground -> ui.channelText("Пропущено, приложение открыто", "Skipped while app was open")
            CheckResult.Blocked -> ui.channelText("Не было разрешения", "Permission was missing")
            CheckResult.Session -> ui.channelText("Сеанс недоступен", "Session unavailable")
            CheckResult.Network -> ui.channelText("Ошибка сети", "Network error")
            CheckResult.Server -> ui.channelText("Ошибка сервера", "Server error")
            CheckResult.Incomplete -> ui.channelText("Неполный или неподдерживаемый ответ сервера",
                "Incomplete or unsupported server response")
            CheckResult.Failed -> ui.channelText("Ошибка проверки", "Check failed")
        }
    }
    AlertDialog(
        modifier = Modifier.testTag("notification-details"), onDismissRequest = dismiss,
        title = { Text(ui.channelText("Уведомления", "Notifications")) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(ui.channelText("Интервал проверки", "Check interval"), style = MaterialTheme.typography.titleSmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (minutes in backgroundIntervals) FilterChip(options.intervalMinutes == minutes,
                        onClick = { save(options.copy(intervalMinutes = minutes)) },
                        label = { Text(ui.channelText("$minutes мин", "$minutes min")) },
                        modifier = Modifier.testTag("notice-interval-$minutes").weight(1f))
                }
                AlertToggle(ui.channelText("Личные сообщения", "Direct messages"), "notice-direct",
                    options.direct, options.mentions) { save(options.copy(direct = it)) }
                AlertToggle(ui.channelText("Упоминания", "Mentions"), "notice-mentions",
                    options.mentions, options.direct) { save(options.copy(mentions = it)) }
                if (!options.direct || !options.mentions) Text(ui.channelText(
                    "Оставьте хотя бы один тип или выключите фоновую проверку.",
                    "Keep at least one alert type or turn off background checks."), style = MaterialTheme.typography.bodySmall)
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                AlertToggle(ui.channelText("Тихие часы", "Quiet hours"), "notice-quiet", options.quiet) {
                    save(options.copy(quiet = it))
                }
                if (options.quiet) {
                    Row(Modifier.fillMaxWidth()) {
                        TextButton({ selectingStart = true }, Modifier.weight(1f).testTag("quiet-start")) {
                            Text(ui.channelText("С", "From") + " " + time(options.start))
                        }
                        TextButton({ selectingStart = false }, Modifier.weight(1f).testTag("quiet-end")) {
                            Text(ui.channelText("До", "Until") + " " + time(options.end))
                        }
                    }
                    Text(ui.channelText(
                        "Местное время. Плановые проверки приостановлены. После паузы придёт уведомление о новых непрочитанных.",
                        "Local time. Scheduled checks pause. New unread alerts can arrive after the pause."),
                        style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text(ui.channelText("Диагностика", "Diagnostics"), style = MaterialTheme.typography.titleSmall)
                Text(result, Modifier.testTag("notice-status").padding(vertical = 4.dp))
                val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, ui.locale)
                if (status.attemptedAt > status.successfulAt) Text(
                    ui.channelText("Последняя попытка", "Last attempt") + " · " + dates.format(Date(status.attemptedAt)),
                    style = MaterialTheme.typography.bodySmall)
                if (status.successfulAt > 0) Text(
                    ui.channelText("Успешно", "Last success") + " · " + dates.format(Date(status.successfulAt)),
                    style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    if (BackgroundChecks.checkNow(context)) requested = status.attemptedAt
                    else Toast.makeText(context, ui.channelText("Ошибка запуска", "Could not start check"),
                        Toast.LENGTH_SHORT).show()
                }, enabled = allowed && requested != status.attemptedAt, modifier = Modifier.testTag("notice-check")) {
                    Text(ui.channelText("Проверить сейчас", "Check now"))
                }
            }
        },
        confirmButton = { TextButton(dismiss, Modifier.testTag("notice-done")) {
            Text(ui.channelText("Готово", "Done"))
        } },
    )
    selectingStart?.let { start ->
        val picker = pickerContext()
        DisposableEffect(start, picker) {
            val initial = if (start) options.start else options.end
            val dialog = TimePickerDialog(picker, { _, hour, minute ->
                val value = hour * 60 + minute
                if (value == (if (start) options.end else options.start)) {
                    Toast.makeText(context, ui.channelText("Начало и конец должны различаться",
                        "Choose different start and end times"), Toast.LENGTH_SHORT).show()
                } else save(if (start) options.copy(start = value) else options.copy(end = value))
                selectingStart = null
            }, initial / 60, initial % 60, true)
            dialog.setOnCancelListener { selectingStart = null }
            dialog.show()
            onDispose { dialog.dismiss() }
        }
    }
}

@Composable
private fun AlertToggle(label: String, tag: String, value: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).testTag(tag)
        .toggleable(value, enabled = enabled, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).padding(end = 8.dp))
        Switch(value, onCheckedChange = null, enabled = enabled)
    }
}

private fun openNotificationSettings(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java)
    val blockedChannel = manager?.areNotificationsEnabled() == true &&
        manager.getNotificationChannel(BackgroundChecks.CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
    fun launch(intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: RuntimeException) {
        false
    }
    val app = Settings.EXTRA_APP_PACKAGE
    val pkg = context.packageName
    if (blockedChannel && launch(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(app, pkg).putExtra(Settings.EXTRA_CHANNEL_ID, BackgroundChecks.CHANNEL))) return true
    return launch(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(app, pkg)) ||
        launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)))
}
