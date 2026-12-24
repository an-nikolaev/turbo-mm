package dev.mmalt

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.PowerManager
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal val UiStrings.whatsNewTitle get() = channelText("Что нового", "What’s new")
internal val UiStrings.diagnosticsTitle get() = channelText("Диагностика", "Diagnostics")

@Composable
internal fun UpdateDot(tag: String, modifier: Modifier = Modifier) {
    val version = LocalUpdates.current?.available ?: return
    val label = LocalStrings.current.channelText("Доступна версия $version", "Update available, version $version")
    Box(modifier.size(12.dp).testTag(tag).semantics { contentDescription = label }
        .background(MaterialTheme.colorScheme.surface, CircleShape).padding(2.dp)
        .background(MaterialTheme.colorScheme.error, CircleShape))
}

@Composable
internal fun AutomaticUpdateOption(monitor: UpdateMonitor) {
    val ui = LocalStrings.current
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("auto-update-check")
        .toggleable(monitor.enabled, role = Role.Switch, onValueChange = monitor::enable)
        .padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(ui.channelText("Проверять обновления", "Check automatically"))
            Text(ui.channelText("Раз в 6 часов при открытом приложении. APK скачивается только по запросу.",
                "Every 6 hours while the app is open. APK downloads are always manual."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(monitor.enabled, onCheckedChange = null)
    }
}

@Composable
internal fun WhatsNewDialog(close: () -> Unit) {
    val ui = LocalStrings.current
    AlertDialog(onDismissRequest = close, modifier = Modifier.testTag("whats-new-dialog"),
        title = { Text(ui.whatsNewTitle) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ReleaseHeading("0.60.0")
                Text(ui.channelText("При выходе или отзыве сессии приложение проверяет удаление локальных вложений. Если часть файлов недоступна, оно очищает остальные данные и сохраняет возможность повторить очистку.",
                    "When you sign out or a session is revoked, Turbo MM checks that local attachments were removed. If some files are inaccessible, it clears the remaining data and allows cleanup to be retried."))
                ReleaseHeading("0.59.0")
                Text(ui.channelText("При крупном шрифте стало больше места для названия чата, времени и реакций. Переходы между вкладками показывают направление. Свайп сообщения можно отменить, вернув палец назад. Через TalkBack удобнее проверять адреса ссылок и выбирать реакции.",
                    "Larger text gets more room for chat titles, timestamps and reactions. Tab transitions show the direction of travel. Slide back to cancel a message swipe. TalkBack users can inspect links and navigate reactions more easily."))
                ReleaseHeading("0.58.0")
                Text(ui.channelText("После смены сети клиент обновляет открытый чат. Если связь оборвалась при скачивании файла, клиент попробует докачать его, когда сервер это поддерживает. Если соединение не удалось установить, очередь сама повторит отправку. При потере ответа сообщение не отправляется повторно.",
                    "After a network change, Turbo MM refreshes the open chat. Interrupted downloads can resume when the server supports it. The queue retries failed connections but never resends a message automatically if the reply was lost."))
                ReleaseHeading("0.57.0")
                Text(ui.channelText("При стабильном соединении несколько отправленных подряд сообщений обновляют список чатов одной проверкой. Фоновые проверки реже записывают данные и повторяют запросы после сбоев.",
                    "With a live connection, a burst of outgoing messages now shares one chat list refresh. Background checks write less data and avoid duplicate requests after failures."))
                ReleaseHeading("0.56.0")
                Text(ui.channelText("Новый адрес Turbo MM на GitHub — an-nikolaev/turbo-mm. Мы перенесли туда обновления и обсуждение проблем. Переустанавливать приложение не нужно.",
                    "Turbo MM has moved to an-nikolaev/turbo-mm on GitHub. Updates and the issue tracker in Settings now use the new repository. No reinstall is needed."))
                ReleaseHeading("0.55.0")
                Text(ui.channelText("В чатах и тредах достаточно увидеть свёрнутое сообщение целиком, чтобы оно стало прочитанным. Длинные сообщения отрисовываются по частям. Вход через SSO работает в браузере по умолчанию, если он поддерживает Auth Tab.",
                    "In chats and threads, a collapsed message counts as read once its entire preview is visible. Long posts defer full layout until expanded. SSO can use your default browser if it supports Auth Tab."))
                ReleaseHeading("0.54.1")
                Text(ui.channelText("Фотографии с других устройств упорядочены как на компьютере. Если адрес ссылки отличается от видимого домена, приложение запросит подтверждение. Упоминания сохраняются на экране при задержках поиска.",
                    "Photos from other devices follow desktop ordering. Links with mismatched domains ask for confirmation. Recent mentions stay visible when search is delayed."))
                ReleaseHeading("0.54.0")
                Text(ui.channelText("В настройках можно открыть список проблем на GitHub. Обсуждения публичные. Если нужен отчёт, сначала проверьте его в «Диагностике» и скопируйте вручную.",
                    "Open public GitHub issues from Settings. To include a report, review it in Diagnostics and copy it manually."))
                ReleaseHeading("0.53.0")
                Text(ui.channelText("Фоновые проверки личных сообщений и упоминаний настраиваются отдельно для каждого аккаунта. Уведомление открывает нужный аккаунт.",
                    "Choose background checks for direct messages and mentions separately for each account. A notification opens the matching account."))
                ReleaseHeading("0.52.0")
                Text(ui.channelText("В профиле можно добавить аккаунты с одного или разных серверов и переключаться между ними. Черновики и история хранятся отдельно. Выход действует только на текущий аккаунт.",
                    "Add accounts on one or more servers and switch from your profile. Each has its own drafts and history. Signing out affects only the current account."))
                ReleaseHeading("0.51.0")
                Text(ui.channelText("Можно войти через OpenID Connect, если сервер его предлагает. Если Mattermost находится в подпапке, укажите полный адрес, например https://example.org/chat.",
                    "Sign in with OpenID Connect when offered by your server. If Mattermost is hosted under a subpath, enter its full address, such as https://example.org/chat."))
                ReleaseHeading("0.50.0")
                Text(ui.channelText("Введите адрес Mattermost, чтобы увидеть доступные способы входа. Помимо SSO через SAML теперь можно войти по паролю, если сервер это разрешает.",
                    "Enter your Mattermost address to see the sign-in options. Alongside SAML SSO, you can now sign in with a password if your server allows it."))
                Text(ui.channelText("Если нужен одноразовый код, приложение запросит его после пароля. Пароль и код на устройстве не сохраняются.",
                    "If a one-time code is required, the app asks for it after your password. The app does not save your password or code."))
                ReleaseHeading("0.49.5")
                Text(ui.channelText("На Android 10 и новее кнопка «Сохранить» в просмотрщике фото кладёт оригинал в «Загрузки». Если сохранить не удалось, можно выбрать папку.",
                    "On Android 10 and later, Save in the photo viewer puts the original in Downloads. If saving fails, you can choose a folder."))
                Text(ui.channelText("Обновили набор эмодзи Mattermost, исправили значки в закладках каналов и выровняли размеры реакций под сообщениями и в ленте.",
                    "Updated the Mattermost emoji set, fixed channel bookmark icons and matched reaction sizes in chats and the reactions feed."))
                ReleaseHeading("0.49.4")
                Text(ui.channelText("В чатах и тредах сообщение подсвечивается сразу при касании. При прокрутке подсветка исчезает, а при удержании остаётся до закрытия меню.",
                    "Messages in chats and threads now highlight on touch. Scrolling clears the highlight. Touch and hold to keep it until the menu closes."))
                ReleaseHeading("0.49.3")
                Text(ui.channelText("При удержании сообщение подсвечивается. В меню видны дата и время до секунды. Исправили скачки меню при резкой прокрутке.",
                    "Touch and hold a message to highlight it and see the date and time down to the second. Fixed menu jumps on fast swipes."))
                Text(ui.channelText("Окно выбора реакций и эмодзи остаётся на месте, пока вы вводите и стираете запрос.",
                    "The reaction and emoji picker stays in place as you type or erase your search."))
                Text(ui.channelText("Прочитанные, непрочитанные и заглушённые каналы лучше различаются по цвету. Заглушённые каналы переместились в конец своих папок, кроме избранного.",
                    "Read, unread and muted channels have more distinct colors. Muted channels appear at the bottom of each folder except Favorites."))
                Text(ui.channelText("Убрали лишнюю метку «Ответ» внутри тредов. Кнопки под полем ввода лучше видны в тёмной теме.",
                    "Removed the redundant Reply label inside threads and improved toolbar contrast in dark mode."))
                ReleaseHeading("0.49.2")
                Text(ui.channelText("Исправили выбор фото при первом открытии чата или треда. После выбора снимков снова открывается предпросмотр.",
                    "Fixed photo selection when first opening a chat or thread. Selected photos now open in preview."))
                ReleaseHeading("0.49.1")
                Text(ui.channelText("Теперь после отправки фотографии на этом устройстве остаются в том порядке, в котором вы видели их в черновике.",
                    "Photos you send now keep their draft order on this device."))
                ReleaseHeading("0.49.0")
                Text(ui.channelText("Перед загрузкой фото можно обрезать, добавить стрелки, рамки, рисунки и подписи. Нажмите «Прикрепить», когда всё готово.",
                    "Preview photos before upload. Crop, draw, add arrows, frames and labels, then tap Attach."))
                Text(ui.channelText("Вставляйте картинки из совместимых клавиатур. Перед загрузкой откроется тот же предпросмотр.",
                    "Paste images from supported keyboards and review them before upload."))
                Text(ui.channelText("В списке личных сообщений нажатие на имя или аватар открывает чат.",
                    "Tap a name or avatar in the direct message list to open the conversation."))
                ReleaseHeading("0.48.0")
                Text(ui.channelText("Нажмите на @логин в сообщении, чтобы открыть профиль. Если сервер разрешает, в профиле видно, когда человек был в сети.",
                    "Tap a @username in a message to open the profile. When available, the profile shows when the person was last online."))
                Text(ui.channelText("Редактор сообщений теперь занимает весь экран. Форматирование и вложения доступны над клавиатурой.",
                    "Edit messages in full screen, with formatting and attachments above the keyboard."))
                Text(ui.channelText("В коротком треде исходное сообщение и ответы располагаются прямо над полем ввода. Плашку «Пока нет ответов» убрали.",
                    "Short threads now sit just above the reply box, including the original post. The “No replies yet” label is gone."))
                ReleaseHeading("0.47.1")
                Text(ui.channelText("При выборе нескольких фото сохраняется порядок из галереи. После загрузки зажмите миниатюру и перетащите её. Это работает и при редактировании.",
                    "Photos keep the order returned by the picker. Once uploads finish, hold and drag a thumbnail to move it, including when editing a message."))
                Text(ui.channelText("Фотографии в сообщении, галерее и редакторе идут в том же порядке, что при загрузке в Mattermost Mobile.",
                    "Photos in messages, the gallery and the editor now follow the order used when Mattermost Mobile loads a post."))
                Text(ui.channelText("В «Реакциях» фото без подписи отмечены как [Изображение] или [Фото · 3].",
                    "In Reactions, photos without captions are marked [Image] or [Photos · 3]."))
                ReleaseHeading("0.47.0")
                Text(ui.channelText("При стабильном соединении Turbo MM реже загружает весь список чатов. Новые сообщения и реакции по-прежнему приходят сразу.",
                    "On a stable connection Turbo MM reloads the full chat list less often. New messages and reactions still arrive in real time."))
                Text(ui.channelText("В настройках фоновой проверки можно выбрать 15, 30 или 60 минут. Более редкие проверки экономят трафик, но уведомления могут прийти позже.",
                    "Choose 15, 30 or 60 minutes between background checks. Less frequent checks use less data but may delay notifications."))
                ReleaseHeading("0.46.0")
                Text(ui.channelText("В «Реакциях» видны выделения, код, подписи ссылок и эмодзи. Нажмите на текст, чтобы открыть оригинал.",
                    "Reactions now shows emphasis, code, link labels and emoji. Tap the text to open the original message."))
                Text(ui.channelText("Текстовые смайлы вроде :D отображаются как 😄. В коде и адресах текст сохраняется.",
                    "Text smileys like :D appear as 😄. Code and URLs keep their original text."))
                Text(ui.channelText("В «Реакциях» у длинных сообщений появилось многоточие. В чатах и тредах конец свёрнутого текста плавно бледнеет.",
                    "Long excerpts in Reactions end with an ellipsis. Collapsed messages fade out in chats and threads."))
                ReleaseHeading("0.45.0")
                Text(ui.channelText("«Скачать и установить» открывает установщик Android после проверки APK. Можно отдельно сохранить файл.",
                    "Download and install opens the Android installer after verifying the APK. You can also save a copy."))
                Text(ui.channelText("Число непрочитанных в личных и групповых диалогах видно даже при отключённых счётчиках каналов.",
                    "Direct and group messages show unread counts even when channel counts are off."))
                Text(ui.channelText("Размер текста, интервалы и быстрый доступ настраиваются в разделе «Интерфейс». Жесты вынесены в раздел «Чаты».",
                    "Find text size, spacing and quick access under Appearance. Adjust message gestures under Chats."))
                Text(ui.channelText("В настройках можно оставить анонимный фидбек через форму в браузере.",
                    "Open the anonymous feedback form in your browser from Settings."))
                ReleaseHeading("0.44.0")
                Text(ui.channelText("Реакции на одно сообщение собраны в карточку. Нажмите на эмодзи, чтобы увидеть участников, или на текст, чтобы открыть сообщение.",
                    "Reactions to the same message appear together. Tap an emoji to see who reacted or the text to open the message."))
                Text(ui.channelText("«Прочитать все» доступно вверху ленты реакций и по удержанию «Реакций» на главном экране. Сами чаты и треды сохраняют свой статус.",
                    "Mark all as read at the top of Reactions or by holding Reactions on Home. Chats and threads keep their read status."))
                Text(ui.channelText("У каждого сообщения бота теперь есть своя шапка. В обычном режиме между сообщениями одного человека стало больше места.",
                    "Each bot message now has its own header. Regular spacing gives consecutive messages from the same person more room."))
                ReleaseHeading("0.43.0")
                Text(ui.channelText("Анимированные эмодзи движутся и в меню сообщения, и при выборе реакции. Удерживайте реакцию, чтобы увидеть её название и список участников.",
                    "Animated emoji now play in the message menu and reaction picker. Hold a reaction to see its name and who reacted."))
                Text(ui.channelText("Фотографии открываются с учётом поворота камеры. При замене вложений редактор узнаёт сохранённые файлы, даже если сервер изменил их порядок.",
                    "Photos open in the camera’s intended orientation. When you replace attachments, the editor recognizes the saved files even if the server reorders them."))
                ReleaseHeading("0.42.0")
                Text(ui.channelText("Короткий сдвиг показывает, когда вы открываете чат, тред или раздел и когда возвращаетесь. Между вкладками плавно перемещается индикатор.",
                    "A short slide shows when you open a chat, thread or section and when you go back. The indicator moves between tabs."))
                Text(ui.channelText("Отключить переходы можно в настройках в разделе «Интерфейс».",
                    "Turn off navigation animations under Appearance in Settings."))
                ReleaseHeading("0.41.0")
                Text(ui.channelText("Нажмите скрепку и выберите «Фото», «Видео» или «Файл». Можно выбрать несколько вложений сразу, в том числе при редактировании.",
                    "Tap the paperclip and choose Photo, Video or File. Select several attachments at once, even when editing."))
                Text(ui.channelText("Нажмите фото в профиле коллеги, чтобы открыть его на весь экран.",
                    "Tap a colleague’s profile picture to view it full screen."))
                Text(ui.channelText("Убрали всплывающее подтверждение отправки в чатах и тредах. Последнее сообщение остаётся видно.",
                    "Sending a message or reply no longer covers it with a confirmation pop-up."))
                ReleaseHeading("0.40.1")
                Text(ui.channelText("В разборе непрочитанных виден весь текст сообщений. Работают форматирование и ссылки.",
                    "Catch up now shows full messages with formatting and clickable links."))
                Text(ui.channelText("Исправлена отметка тредов прочитанными. Упоминание от последнего ответа могло вернуться после обновления.",
                    "Fixed a mention badge that could reappear after reading the last reply in a thread."))
                ReleaseHeading("0.40.0")
                Text(ui.channelText("Разбирайте непрочитанное по чатам. Смахните вправо, чтобы отметить чат прочитанным, или влево, чтобы пропустить. Переставляйте разделы над избранным в настройках быстрого доступа.",
                    "Catch up one chat at a time. Swipe right to mark read or left to skip. Rearrange sections above Favorites in Quick access."))
                Text(ui.channelText("В «Ещё» есть общая лента активности и задачи. Удерживайте сообщение, чтобы добавить задачу и напоминание на этом устройстве.",
                    "Find Activity and To-dos under More. Hold a message to create a task with a reminder on this device."))
                Text(ui.channelText("Через «Поделиться» можно выбрать себя или другого пользователя. Под полем ввода появились @, команды, часы и приоритет, если сервер его поддерживает.",
                    "Share to yourself or someone else. Find mentions, commands, scheduled send and supported priority labels below the message field."))
                ReleaseHeading("0.36.0")
                Text(ui.channelText("Поле ввода занимает всю ширину. Кнопки переехали под текст. Когда вы пишете ответ в несколько строк, последнее сообщение остаётся над полем.",
                    "The message field now spans the full width, with actions underneath. The latest message stays above the field as you type more lines."))
                Text(ui.channelText("До отправки фотографии видны в виде миниатюр с прогрессом загрузки. В ленте по краям карусели видно, куда листать и сколько всего фотографий.",
                    "Photo thumbnails show upload progress before you send. In the conversation, a photo count and faded edges show when there’s more to swipe through."))
                ReleaseHeading("0.35.0")
                Text(ui.channelText("Листайте фотографии в сообщении по горизонтали. В галерее коснитесь фото, чтобы убрать кнопки, или смахните вниз для выхода.",
                    "Swipe through photos within a message. Tap a photo in the viewer to hide controls or swipe down to close."))
                Text(ui.channelText("В редакторе можно менять вложения. Удерживайте сообщение, чтобы выбрать несколько сообщений сразу.",
                    "Edit message attachments. Long press a message to start selecting several at once."))
                Text(ui.channelText("Первый тап раскрывает длинное сообщение, следующий открывает тред. Это можно изменить в разделе «Чаты» в настройках жестов.",
                    "Tap a long message to expand it, then tap to open its thread. Change this in the gesture settings under Chats."))
                Text(ui.channelText("Новые ответы появляются внизу открытого треда. Если вы читаете историю, кнопка покажет, сколько пришло новых сообщений.",
                    "Threads follow incoming replies at the bottom. While reading history, look for the new message count on the jump button."))
                Text(ui.channelText("В сведениях о канале ищите файлы и участников, меняйте настройки уведомлений.",
                    "Channel details now include files, member search and notification preferences."))
                Text(ui.channelText("В настройках можно включить проверку обновлений раз в 6 часов и скопировать отчёт для обратной связи.",
                    "Settings now offer update checks every 6 hours and a short diagnostic report you can copy for feedback."))
                ReleaseHeading("0.31.1")
                Text(ui.channelText("Первый публичный выпуск. Чат с собой подписан именем. При редактировании клавиатура предлагает заглавные буквы в начале предложений.",
                    "First public release. Your self-chat shows your name. Editing requests automatic sentence capitalization."))
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(ui.close) } },
    )
}

@Composable
private fun ReleaseHeading(version: String) {
    Text(version, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary)
}

// Only bounded counters, flags and enums. Do not include identifiers, log lines,
// exception messages, paths, account information or any text from the server.
internal fun supportReport(context: Context, state: ChatState?): String = buildString {
    appendLine("Turbo MM " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")")
    appendLine("Android API " + Build.VERSION.SDK_INT)
    val network = context.getSystemService(ConnectivityManager::class.java)
    appendLine("Network available=" + (network?.activeNetwork != null) + ", metered=" + network?.isActiveNetworkMetered)
    appendLine("Battery saver=" + context.getSystemService(PowerManager::class.java)?.isPowerSaveMode)
    val runtime = Runtime.getRuntime()
    appendLine("Heap MiB=" + ((runtime.totalMemory() - runtime.freeMemory()) shr 20) + "/" + (runtime.maxMemory() shr 20))
    if (state != null) {
        fun SyncState.status() = if (refreshing) "busy" else issue?.name ?: "idle"
        appendLine("WebSocket connected=" + state.connected)
        appendLine("Sync directory=" + state.directorySync.status() + ", timeline=" + state.timelineSync.status())
        appendLine("Read receipts pending=" + state.pendingReads.size + ", failed=" + state.failedReads.size)
    }
    val background = BackgroundChecks.diagnostics(context)
    append("Notifications scheduled=" + background.scheduled + ", last=" + (background.result?.name ?: "-"))
}

@Composable
internal fun DiagnosticDialog(close: () -> Unit) {
    val context = LocalContext.current
    val account = currentAccountContext()
    val ui = LocalStrings.current
    val snapshot = LocalDiagnostics.current
    val report = remember(account) { supportReport(account, snapshot()) }
    var copied by remember(account) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, title = { Text(ui.diagnosticsTitle) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(ui.channelText("Проверьте отчёт перед копированием. Он никуда не отправляется. Не добавляйте в публичное обращение адрес сервера, имена, переписку или данные входа.",
                    "Review this report before copying it. Nothing is sent automatically. Keep server addresses, names, messages and sign-in details out of public issues."))
                SelectionContainer { Text(report, Modifier.testTag("diagnostic-preview"), style = MaterialTheme.typography.bodyMedium) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                context.getSystemService(ClipboardManager::class.java)?.let {
                    it.setPrimaryClip(ClipData.newPlainText("Turbo MM", report))
                    copied = true
                }
            }, modifier = Modifier.testTag("copy-diagnostics")) {
                Text(if (copied) ui.channelText("Скопировано", "Copied") else ui.channelText("Копировать", "Copy"))
            }
        },
        dismissButton = { TextButton(onClick = close) { Text(ui.close) } },
    )
}
