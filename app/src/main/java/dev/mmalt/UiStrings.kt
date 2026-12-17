package dev.mmalt

import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.util.Locale

internal enum class AppLanguage {
    System, English, Russian;

    fun resolve(system: Locale): UiStrings = when (this) {
        English -> UiStrings.English
        Russian -> UiStrings.Russian
        System -> if (system.language == "ru") UiStrings.Russian else UiStrings.English
    }
}

internal val LocalStrings = staticCompositionLocalOf { UiStrings.Russian }

@Composable
internal fun AppLanguageProvider(preferences: ThemePreferences, content: @Composable () -> Unit) {
    val config = LocalConfiguration.current
    val context = LocalContext.current
    val ui = preferences.language.resolve(config.locales[0])
    // Localize Material's built-in controls too, without restarting the session or changing the device locale.
    val localized = remember(context, config, ui) {
        context.createConfigurationContext(Configuration(config).apply { setLocale(ui.locale) }).resources
    }
    CompositionLocalProvider(
        LocalThemePreferences provides preferences, LocalStrings provides ui,
        LocalAnimatedEmoji provides preferences.animatedEmoji,
        LocalConfiguration provides localized.configuration, LocalResources provides localized,
        content = content,
    )
}

@Composable
internal fun LanguageDialog(onDismiss: () -> Unit) {
    val preferences = checkNotNull(LocalThemePreferences.current)
    val ui = LocalStrings.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(ui.language) },
        text = {
            Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
                for (language in AppLanguage.entries) {
                    val selected = language == preferences.language
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("language-${language.name}")
                            .selectable(selected, role = Role.RadioButton) { preferences.chooseLanguage(language) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected, onClick = null)
                        Text(when (language) {
                            AppLanguage.System -> ui.systemLanguage
                            AppLanguage.English -> "English"
                            AppLanguage.Russian -> "Русский"
                        }, Modifier.padding(start = 12.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(ui.done) } },
    )
}

// Resolve asynchronous feedback when displayed, even if the language changed during a request.
internal enum class Notice(private val ru: String, private val en: String) {
    Sent("Сообщение отправлено", "Message sent"),
    Replied("Ответ отправлен", "Reply sent"),
    Pending("Подождите, пока сохранится отметка", "Please wait while the read status is saved"),
    Unread("Отмечено непрочитанным", "Marked as unread"),
    UnreadFailed("Не удалось отметить непрочитанным", "Could not mark as unread"),
    EditedOffline("Сообщение изменено, но не обновилось в кеше", "Message edited, but the local cache could not be updated"),
    BookmarkAdded("Добавлено в закладки", "Bookmark added"),
    BookmarkRemoved("Убрано из закладок", "Bookmark removed"),
    BookmarkFailed("Не удалось изменить закладки", "Could not update bookmarks"),
    CannotEdit("Редактирование недоступно", "Editing unavailable"),
    EditLoadFailed("Не удалось загрузить исходный текст", "Could not load the original message"),
    EditFailed("Сохранение не подтверждено. Проверьте текст и повторите попытку.", "Save not confirmed. Check the text and try again.");

    fun text(ui: UiStrings) = if (ui == UiStrings.English) en else ru
}

// Shared by Compose, date formatting and the offline channel filter. Never translate server text by value.
@Immutable
internal class UiStrings private constructor(val locale: Locale) {
    companion object {
        val Russian = UiStrings(Locale.forLanguageTag("ru"))
        val English = UiStrings(Locale.ENGLISH)
    }

    private fun pick(ru: String, en: String) = if (locale.language == "ru") ru else en

    val language = pick("Язык", "Language")
    val systemLanguage = pick("Как в системе", "System default")
    val theme = pick("Тема", "Theme")
    val systemTheme = pick("Системная", "System default")
    val light = pick("Светлая", "Light")
    val dark = pick("Тёмная", "Dark")
    val navy = pick("Тёмно-синий список чатов", "Navy chat list")
    val done = pick("Готово", "Done")
    val cancel = pick("Отмена", "Cancel")
    val back = pick("Назад", "Back")
    val close = pick("Закрыть", "Close")
    val menu = pick("Меню", "Menu")
    val feedback = pick("Обратная связь", "Feedback")
    val drafts = pick("Черновики", "Drafts")
    val channelBanner = pick("Объявление канала", "Channel announcement")
    val muted = pick("Без уведомлений", "Muted")
    val retry = pick("Повторить", "Retry")
    val save = pick("Сохранить", "Save")
    val saving = pick("Сохраняем…", "Saving…")
    val refresh = pick("Обновить", "Refresh")
    val loading = pick("Загрузка…", "Loading…")
    val updating = pick("Обновляем", "Updating")
    val updated = pick("Обновлено", "Updated")
    val opening = pick("Открываем…", "Opening…")
    val offline = pick("Нет сети", "Offline")
    val syncFailed = pick("Сбой обновления", "Update failed")
    val storageError = pick("Ошибка кеша", "Cache error")
    val noAccess = pick("Нет доступа к чату", "No access to this chat")
    val unavailable = pick("Сообщение недоступно", "Message unavailable")
    val live = pick("События подключены", "Live updates connected")
    val polling = pick("Периодическая проверка", "Checking periodically")
    val offlineEmpty = pick("Нет сети. Сохранённых данных нет.", "Offline. No cached data available.")
    val cacheFailed = pick("Не удалось открыть кеш", "Could not open the cache")
    val loadFailed = pick("Не удалось загрузить данные", "Could not load data")

    val signIn = pick("Войти через SSO (SAML)", "Sign in with SSO (SAML)")
    val serverAddress = pick("Адрес сервера Mattermost", "Mattermost server URL")
    val invalidAddress = pick("Нужен HTTPS-адрес без пути, логина и пароля", "Use an HTTPS address without a path or credentials")
    val browserPrompt = pick("Страница входа откроется в браузере", "The sign-in page will open in your browser")
    val browserContinue = pick("Завершите вход в браузере", "Complete sign-in in your browser")
    val checkingSession = pick("Проверяем сеанс…", "Checking your session…")
    val openingStorage = pick("Открываем хранилище…", "Opening local storage…")
    val signedIn = pick("Вход выполнен", "Signed in")
    val sessionOffline = pick("Сеанс пока не подтверждён. Проверьте подключение и попробуйте снова.", "Could not verify your session. Check your connection and try again.")
    val browserUnavailable = pick("Браузер не поддерживает безопасный вход. Обновите Chrome и попробуйте снова.", "Your browser does not support secure sign-in. Update Chrome and try again.")
    val signInCancelled = pick("Вход отменён", "Sign-in canceled")
    val signInFailed = pick("Не удалось войти. Попробуйте ещё раз.", "Sign-in failed. Try again.")
    val sessionExpired = pick("Сеанс истёк. Войдите заново.", "Session expired. Sign in again.")
    val storageUnavailable = pick("Не удалось получить доступ к защищённому хранилищу.", "Could not access secure storage.")
    val cancelSignIn = pick("Отменить", "Cancel")
    val signOutDevice = pick("Выйти на этом устройстве", "Sign out on this device")
    val confirmSignOut = pick("Выйти из аккаунта?", "Sign out of your account?")
    val signOutExplanation = pick("История чатов на этом устройстве будет очищена. Сообщения на сервере сохранятся.", "This will clear chat history on this device. Your messages will stay on the server.")
    val signOut = pick("Выйти", "Sign out")

    val chats = pick("Чаты", "Chats")
    val findChats = pick("Поиск каналов и ЛС", "Find channels/DM")
    val searchMessages = pick("Поиск сообщений", "Search messages")
    val clearSearch = pick("Очистить поиск", "Clear search")
    val noResults = pick("Ничего не найдено", "No results")
    val noChats = pick("Нет доступных чатов", "No chats available")
    val channels = pick("Каналы", "Channels")
    val privateChannels = pick("Закрытые каналы", "Private channels")
    val favorites = pick("Избранное", "Favorites")
    val directs = pick("Личные сообщения", "Direct messages")
    val groups = pick("Групповые чаты", "Group messages")
    val directChat = pick("Личный чат", "Direct message")
    val groupChat = pick("Групповой чат", "Group message")
    val selfChat get() = you
    val workspace = pick("Рабочее пространство", "Workspace")
    val folder = pick("Папка Mattermost", "Mattermost category")
    val section = pick("Раздел чатов", "Chat section")
    val expanded = pick("Развёрнуто", "Expanded")
    val collapsed = pick("Свёрнуто", "Collapsed")
    val showAll = pick("Показать все", "Show all")
    val recent = pick("Недавние", "Recent")
    val chatActions = pick("Действия с чатом", "Chat actions")
    val mentions = pick("Упоминаний", "Mentions")
    val markRead = pick("Отметить прочитанным", "Mark as read")
    val publicChannel = pick("Открытый канал", "Public channel")
    val privateChannel = pick("Закрытый канал", "Private channel")

    val markReadFailed = pick("Не удалось отметить прочитанным", "Could not mark as read")
    val loadingUnread = pick("Загружаем непрочитанные…", "Loading unread messages…")
    val retryUnread = pick("Загрузить непрочитанные ещё раз", "Retry loading unread messages")
    val newMessages = pick("Новые сообщения", "New messages")
    val latestMessages = pick("К последним сообщениям", "Jump to latest messages")
    val latest = pick("К последним ↓", "Jump to latest ↓")
    val emptyChat = pick("Пока нет сообщений", "No messages yet")
    val you = pick("Вы", "You")
    val user = pick("Пользователь", "User")
    val deleted = pick("Сообщение удалено", "Message deleted")
    val loadHistory = pick("Загрузить историю", "Load earlier messages")
    val retryHistory = pick("Повторить загрузку истории", "Retry loading history")
    val today = pick("Сегодня", "Today")
    val yesterday = pick("Вчера", "Yesterday")
    val showMore = pick("Показать полностью", "Show more")
    val collapse = pick("Свернуть", "Show less")
    val edited = pick("изменено", "edited")
    val messageActions = pick("Действия с сообщением", "Message actions")
    val copied = pick("Скопировано", "Copied")
    val quote = pick("Цитировать", "Quote")
    val forward = pick("Переслать…", "Forward…")
    val removePost = pick("Удалить сообщение", "Delete message")
    val confirmRemovePost = pick("Удалить сообщение для всех?", "Delete this message for everyone?")
    val removeFailed = pick("Удаление не подтверждено. Обновите чат.", "Deletion not confirmed. Refresh the chat.")
    val sourceMessage = pick("Исходное сообщение", "Original message")
    val forwardHint = pick("Текст и ссылка будут добавлены в черновик. Проверьте получателя перед отправкой.",
        "Text and a link will be added to a draft. Check the recipient before sending.")
    val edit = pick("Редактировать", "Edit")
    val copyText = pick("Скопировать текст", "Copy text")
    val copyLink = pick("Скопировать ссылку", "Copy link")
    val markUnread = pick("Отметить непрочитанным", "Mark as unread")
    val openingMessage = pick("Открываем сообщение…", "Opening message…")
    val noChannel = pick("Канал не найден среди доступных", "Channel not found or unavailable")
    val gone = pick("Сообщение удалено или недоступно", "Message deleted or unavailable")
    val linkFailed = pick("Не удалось открыть ссылку. Попробуйте ещё раз", "Could not open link. Try again.")

    val thread = pick("Тред", "Thread")
    fun replyCount(count: Int): String {
        val noun = when {
            count % 100 in 11..14 -> "ответов"
            count % 10 == 1 -> "ответ"
            count % 10 in 2..4 -> "ответа"
            else -> "ответов"
        }
        return pick("$count $noun", if (count == 1) "1 reply" else "$count replies")
    }
    val threads = pick("Треды", "Threads")
    val replyUnavailable = pick("Ответ недоступен", "Reply unavailable")
    val noThreads = pick("Нет отслеживаемых тредов", "No followed threads")
    val moreThreads = pick("Ещё треды", "More threads")
    val threadUnavailable = pick("Тред недоступен", "Thread unavailable")
    val goToMessage = pick("Перейти к сообщению", "Go to message")
    val noReplies = pick("Пока нет ответов", "No replies yet")
    val olderReplies = pick("Ранние ответы", "Earlier replies")
    val replies = pick("Ответы", "Replies")
    val newReplies = pick("Новые", "New")
    val openThread = pick("Открыть тред", "Open thread")
    val reply = pick("↳ Ответ", "↳ Reply")
    val replyInThread = pick("Ответить в треде", "Reply in thread")
    val following = pick("Подписан", "Following")
    val checkingFollow = pick("Проверяем подписку…", "Checking follow status…")
    val checkFollow = pick("Проверить подписку повторно", "Check follow status again")
    val retryFollow = pick("Не удалось. Повторить?", "Update failed. Retry?")
    val unfollow = pick("Отписаться от треда", "Unfollow thread")
    val follow = pick("Подписаться на тред", "Follow thread")

    val bookmarks = pick("Закладки", "Bookmarks")
    val removeBookmark = pick("Убрать из закладок", "Remove bookmark")
    val bookmark = pick("Добавить в закладки", "Add bookmark")
    val checkingBookmarks = pick("Проверяем закладки…", "Checking bookmarks…")
    val retryBookmarks = pick("Повторить загрузку закладок", "Retry loading bookmarks")
    val emptyBookmarks = pick("Здесь появятся сообщения, добавленные в закладки", "Bookmarked messages will appear here")
    val threadReply = pick("Ответ в треде", "Thread reply")
    val moreBookmarks = pick("Ещё закладки", "More bookmarks")
    val profilePhoto = pick("Фото профиля", "Profile picture")
    val openImage = pick("Открыть изображение", "Open image")
    val imageAttachment = pick("Вложенное изображение", "Attached image")
    val retryOriginal = pick("Повторить загрузку оригинала", "Retry loading original")
    val image = pick("Изображение", "Image")
    val attachment = pick("Вложение", "Attachment")
    val attachments = pick("Вложения", "Attachments")
    val disappearing = pick("Исчезающее сообщение", "Disappearing message")
    val noText = pick("Сообщение без текста", "Message without text")

    val message = pick("Сообщение", "Message")
    val unconfirmed = pick("Нет подтверждения отправки. Проверьте чат перед повтором.", "Delivery unconfirmed. Check the chat before retrying.")
    val cannotSend = pick("Нет доступа к отправке в этот чат", "You cannot send messages in this chat")
    val rejected = pick("Сервер отклонил сообщение", "Server rejected the message")
    val tooLong = pick("Сообщение слишком длинное", "Message is too long")
    val draftFailed = pick("Не удалось обновить черновик на телефоне", "Could not save your draft on this device")
    val sending = pick("Отправляем", "Sending")
    val send = pick("Отправить", "Send")
    val sendAgain = pick("Отправить ещё раз?", "Send again?")
    val duplicateWarning = pick("Если сообщение уже появилось в чате, повтор может создать копию.", "If the message is already in the chat, sending it again may create a duplicate.")
    val editMessage = pick("Редактировать сообщение", "Edit message")
    val emoji = pick("Эмодзи", "Emoji")
    val addEmoji = pick("Добавить эмодзи", "Insert emoji")
    val allReactions = pick("Все реакции", "All reactions")
    val chooseReaction = pick("Выберите реакцию", "Choose a reaction")
    val emojiQuery = pick("Название или эмодзи", "Name or emoji")
    val noEmoji = pick("Нет подходящих эмодзи", "No matching emoji")
    val yourReaction = pick(", ваша реакция", ", your reaction")
    val addReaction = pick("Добавить реакцию", "Add reaction")
    val reactionFailed = pick("Не удалось изменить реакцию", "Could not update reaction")

    val allChats = pick("Все чаты и пространства", "All chats and teams")
    val search = pick("Найти", "Search")
    val localSearch = pick("Офлайн", "Offline")
    val onlineSearch = pick("Онлайн", "Online")
    val localSearchHint = pick("Только кеш телефона, до 300 совпадений.", "Only messages cached on this device, up to 300 matches.")
    val searchOffline = pick("Не удалось подключиться к серверу", "Could not connect to the server")
    val searchUnavailable = pick("Поиск недоступен на сервере", "Search is unavailable on the server")
    val searchInvalid = pick("Проверьте поисковый запрос", "Check your search terms")
    val searchFailed = pick("Не удалось выполнить поиск", "Search failed")
    val searchHint = pick("Поиск на сервере по всем доступным чатам.", "Search all accessible chats on the server.")
    val searchEmpty = pick("Совпадений в доступных чатах нет", "No matches in your chats")
    val searchMore = pick("Ещё результаты", "More results")
}
