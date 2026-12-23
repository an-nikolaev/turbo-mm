# Контракт с Mattermost

[Оглавление](README.md) · [Поведение при сбоях](session.md) · [Тестовые ответы](acceptance.md)

Подмножество протокола, используемое клиентом v0.36.0. Пути ниже относительны к `https://chat.example.org/api/v4`, кроме явно указанных адресов браузера и WebSocket. Скобки обозначают параметры. Идентификаторы `{t}` пространства, `{c}` канала, `{u}` пользователя, `{p}` поста, `{r}` корня и `{f}` файла — по 26 латинских букв или цифр. `{n}` обозначает размер страницы, `{i}` — её номер с нуля. Время сообщений, чтения и расписания — миллисекунды от Unix epoch.

## Вход и транспорт

- Начиная с 0.50.0 перед новым входом запросить `GET /config/client?format=old` без авторизации. Использовать [настройки клиента Mattermost](https://github.com/mattermost/mattermost/blob/master/server/config/client.go). Принимать логические значения и строки `"true"` и `"false"`. Поле `EnableSaml` разрешает SAML. Любое из `EnableSignInWithEmail`, `EnableSignInWithUsername`, `EnableLdap` разрешает соответствующий идентификатор для входа по паролю. Разрешение регистрации по почте само по себе вход не разрешает.
- Для [входа по паролю](https://github.com/mattermost/mattermost/blob/master/api/v4/source/users.yaml) отправить один `POST /users/login` с JSON из `login_id` и `password`. После запроса второго фактора добавить строку `token` из шести цифр. Запрещены автоматические повторы и перенаправления. В ответе `200` или `201` нужны объект пользователя с корректным `id` и единственный заголовок `Token` с токеном сессии. Не путать его с одноразовым кодом.
- Для ошибок `400`, `401` и `403` читать поле `id`. [Коды Mattermost](https://github.com/mattermost/mattermost/blob/master/server/channels/app/authentication.go) `api.user.check_user_mfa.bad_code.app_error`, `mfa.validate_token.authenticate.app_error` и прежний вариант `ent.mfa.validate_token.authenticate.app_error` означают запрос кода, если его ещё не отправляли, или ошибку введённого кода. При `429` предложить подождать. Не выводить произвольные сообщения сервера.
- Эталон открывает в браузере `https://chat.example.org/login/sso/saml?action=mobile&redirect_to=mmauth%3A%2F%2Fcallback`. Убедиться, что сервер разрешает выбранный способ возврата и платформа может связать ответ с инициировавшим сеансом. Произвольный входящий URL не доказывает вход.
- Если включён `EnableSignUpWithOpenId`, предложить общий OpenID Connect. Для мобильного входа открыть `/oauth/openid/mobile_login?redirect_to=mmauth%3A%2F%2Fcallback` относительно адреса установки. Проверки возврата те же, что для SAML.
- У адреса сервера допускается завершающий `/`. При отсутствии схемы использовать HTTPS. Разрешены непустые сегменты пути из `[a-zA-Z0-9._~-]`, кроме `.` и `..`. Запрещены HTTP, пользователь или пароль в адресе, внутренние пробелы, обратная косая черта, `%`, запрос и фрагмент. Сохранять регистр пути. Для установки в `/Chat` добавить этот префикс к путям REST, WebSocket, входа, вложений и ссылок. Соседние `/chat` и `/Chat2` считать другими установками.
- В возврате эталона схема `mmauth`, узел ровно `callback`, путь пуст или `/`, фрагмента нет. После декодирования имена параметров не повторяются. `srv` явно начинается с HTTPS и совпадает с выбранным сервером после нормализации. `MMCSRF` непуст, `MMAUTHTOKEN` соответствует `^[A-Za-z0-9._~-]{20,256}$`. Не сохранять сам адрес возврата.
- JSON API принимает `Authorization: Bearer <токен>` и `Accept: application/json`. Для JSON-тела использовать `Content-Type: application/json`. Передавать авторизацию только согласованному серверу, не следовать перенаправлениям. Для первого входа `GET /users/me` должен вернуть `200` и объект с `id` по `^[a-z0-9]{26}$`.
- Для обычного JSON-запроса эталон отводит 15 секунд, для глобального поиска 45 секунд с ожиданием чтения до 40 секунд. У файлов отдельные ограничения. Ответ `200`, `201` при создании или `204` без тела интерпретировать по операции. Если нужна подтверждающая запись, пустого ответа недостаточно. Различать `401`, отказ в действии, тайм-аут и неверный формат. Не дублировать запросы с побочными эффектами.

## Каталог, история и чтение

| Операция | Минимально необходимые данные |
|---|---|
| `GET /users/me/channels?include_deleted=false` | Массив доступных чатов. `id`, `type`, `team_id`, `name`, `display_name`, `last_post_at` или `create_at`, итоги из [R2](reading.md). Пропускать архивные и неизвестные типы. `O` открытый, `P` закрытый, `D` личный, `G` групповой. В `D` поле `name` содержит два ID через `__`. |
| `GET /users/me/teams`, `POST /users/ids` | Имена пространств и пользователей. Тело POST — массив ID. При отсутствии полного имени использовать логин. Не блокировать загруженные строки при ошибке. |
| `GET /users/me/teams/{t}/channels/categories` | `categories` и `order`. Для каждой папки учитывать ID, тип, `channel_ids`, `sorting`, `collapsed`, `sort_order`. Исключить чужие пространства и пользователей. |
| `GET /users/me/teams/{t}/channels/members` | Массив участий с `channel_id`, `user_id`, `last_viewed_at`, счётчиками и `notify_props`. Применять в пределах доступного каталога. |
| `GET /channels/{c}/posts?per_page=50&collapsedThreads=true&skipFetchThreads=true` | Последняя страница. Для предыдущей добавить `&before={p}` с ID старейшей уже полученной строки. |
| `GET /users/me/channels/{c}/posts/unread?limit_before=8&limit_after=50&collapsedThreads=true&skipFetchThreads=true` | Окно начала непрочитанного. Для движения к новому использовать `GET /channels/{c}/posts?after={p}&per_page=50&collapsedThreads=true&skipFetchThreads=true`. |
| `GET /posts/{p}?collapsedThreads=true` | Для контекста корня дополнительно по запросу `GET /channels/{c}/posts?per_page=20&collapsedThreads=true` с `&before={r}` и с `&after={r}`. Ответ направлять в тред. |
| `POST /channels/members/me/view` | JSON `{"channel_id":"{c}","collapsed_threads_supported":true}`. Не передавать `prev_channel_id`. Ожидать `status = OK`, при наличии учесть `last_viewed_at_times[{c}]`. |
| `POST /users/me/posts/{p}/set_unread` | JSON `{"collapsed_threads_supported":true}`. Проверить канал, пользователя и полученные счётчики. |

**Страница постов.** `order` перечисляет ID от новых к старым. В словаре `posts` могут быть дополнительные родители. Брать только элементы `order`. Проверять наличие записи, совпадение ID и канала, отсутствие повторов и входного курсора. Непустой `prev_post_id` указывает на первый **ещё не загруженный** пост. Использование его в `before` потеряет этот пост. Пустая строка означает конец истории, отсутствие поля оставляет продолжение при полной странице. Некорректный ID, указание внутрь текущей страницы или возврат прежнего курсора означают ошибку страницы.

**Пост.** Нужны `id`, `channel_id`, `user_id`, `create_at`, `message`, `root_id`, `type`. `edit_at > 0` означает правку. При `delete_at > 0` или `type = burn_on_read` отбросить содержимое, вложения, карточки и реакции. Для треда использовать `reply_count`, `is_following` и `participants` при наличии. Неизвестная подписка отличается от явного отказа. Карточки читать из `props.attachments`, реакции из `metadata.reactions`. Для отображения файлов приоритет имеет `file_ids`, в том числе явные `[]` и `null`. Только при отсутствии ключа разрешён запасной источник `metadata.files`. Сопоставлять по ID. Признак изображения — `mime_type` с префиксом `image/` или пустой тип вместе с `has_preview_image`.

## Треды

В этой таблице `T` заменяет `/users/me/teams/{t}/threads`.

| Операция | Результат |
|---|---|
| `GET T?per_page={n}&threadsOnly=true` | Массив `threads`. Проверить `id = post.id`, отфильтровать удалённое, недоступное и отписки. Для `&before={r}` брать последний ID исходной полной страницы до фильтрации. |
| `GET T?totalsOnly=true&unread=true` | `total_unread_threads` и `total_unread_mentions`. |
| `GET T/{r}` | Участие с `post`, `last_reply_at`, `last_viewed_at`, `reply_count`, `unread_replies` и `unread_mentions`. Отсутствие подписки не означает удаления исходного сообщения. |
| `GET /posts/{r}/thread?collapsedThreads=true&direction=up&perPage={n}` | Корень брать по ключу в `posts`, ответы из `order` только с тем же `root_id` и каналом. Продолжение при `has_next` через `&fromPost={p}&fromCreateAt={ms}` старейшего ответа. Положительное `first_inaccessible_post_time` означает недоступность. |
| `PUT T/{r}/read/{ms}` | Пустое тело. Проверить ID треда и `last_viewed_at ≥ ms`. Правила выбора времени в [R6](reading.md). |
| `POST T/{r}/set_unread/{p}` | Пустое тело. Перечитать состояние. |
| `PUT T/{r}/following` и `DELETE T/{r}/following` | Подписка и отписка. Ожидать `status = OK`. |

## Создание и изменение

| Операция | Контракт |
|---|---|
| `POST /posts` | `channel_id`, `message`, `pending_post_id`. При ответе добавить `root_id`, при вложениях — `file_ids`. Подтверждение по [D3](delivery.md). |
| `GET /posts/{p}`, `PUT /posts/{p}/patch`, `DELETE /posts/{p}` | Перечитать, изменить или удалить. Для правки передавать `message`. `file_ids` добавлять при изменении состава. Проверять, что ответ относится к той же записи и автору. |
| `POST /files` | По одному файлу в `multipart/form-data` с полями `channel_id` и `files`. В ответе `file_infos` с одним ID. Если известны оба размера, они должны совпасть. До 10 вложений в сообщении. |
| `GET /files/{f}/info`, `GET /files/{f}` | Описание и содержимое. Связанный `post_id` позволяет сверить неоднозначный результат отправки. Для превью используются суффиксы `/preview` и `/thumbnail`. |
| `GET /users/{u}/teams/{t}/drafts` и `POST /drafts` | Список и сохранение. Тело содержит `channel_id`, `root_id`, `message` и `file_ids`. Не выгружать пустой текст. |
| `POST /posts/schedule` | Собственный 26-значный `id`, `channel_id`, `message`, `scheduled_at` и по необходимости `root_id`, `file_ids`. Проверить автора, ID, адрес, содержимое, время и отсутствие `error_code`. |
| `GET /posts/scheduled/team/{t}?includeDirectChannels=true` | Ответ по ключу пространства и `directChannels`. Личные запрашивать один раз. Для остальных пространств параметр `false`. Для переноса использовать `PUT /posts/schedule/{id}` с исходным объектом и правками, для отмены `DELETE /posts/schedule/{id}`. |

## Поиск и дополнительные возможности

- При нажатии на личное упоминание выполнить `GET /users/username/{username}`. Сверить логин без учёта регистра, ID и отсутствие удаления у полученного пользователя. При отмене или смене учётной записи игнорировать запоздалый ответ.
- В пакетном запросе `POST /users/status/ids` читать `last_activity_at` в миллисекундах. Для показа требуется `EnableLastActiveTime=true` в конфигурации сервера. Скрыть время при `props.show_last_active=false`, статусе «В сети», вручную выбранной невидимости или отсутствии корректной отметки времени.
- `POST /posts/search` и `POST /files/search`. Передать `terms`, `is_or_search`, `include_deleted_channels=false`, `time_zone_offset` в секундах, `page` и `per_page`. Обычно по 60, для упоминаний по 25. Результат постов устроен как страница истории. У файлов словарь `file_infos`. Дозагрузить посты по массиву ID через `POST /posts/ids`. Проверить, что файл по-прежнему прикреплён.
- `GET /users/me/posts/flagged?page={i}&per_page=50` и `GET /users/me/preferences/flagged_post`. Для изменений передать массив записей с `user_id`, `category = flagged_post`, `name = ID поста`, `value = "true"` в `PUT /users/me/preferences` или `POST /users/me/preferences/delete`.
- `POST /reactions` принимает `user_id`, `post_id`, `emoji_name`. Удаление через `DELETE /users/{u}/posts/{p}/reactions/{name}`. Каталог эмодзи — `GET /emoji?page={i}&per_page={n}&sort=name`, изображение — `GET /emoji/{id}/image`. Лента реакций соединяет события и поиск последних собственных постов с фильтром `from:`.
- `POST /users/search`, `GET /users/autocomplete` для поиска людей. `POST /channels/direct` принимает массив из двух ID с собственным первым, для чата с собой ID повторяется. `POST /channels/group` принимает свой ID и уникальных собеседников. Проверить ID, тип и активность возвращённого чата до открытия редактора.
- `GET /channels/{c}/bookmarks?bookmarks_since=0` для шапки. `POST /channels/{c}/members` с `channel_id` и `user_id` добавляет участника, `DELETE /channels/{c}/members/{u}` удаляет. Для выхода использовать только свой ID.
- `GET /teams/{t}/commands/autocomplete` и одноразовый `POST /commands/execute` с `team_id`, `channel_id`, `command` и при необходимости `root_id`. Для актуального действия карточки — `POST /posts/{p}/actions/{action}`, для отправки формы — `POST /actions/dialogs/submit`.
- `PUT /users/{u}/status` для доступности. `PUT /users/me/status/custom` с `emoji`, `text`, `duration` и при необходимости `expires_at` для пользовательского статуса. `DELETE` на том же пути снимает статус.
- `GET /users/me/channel_members?page=-1` для отдельной фоновой проверки счётчиков, если сервер поддерживает этот способ.

## WebSocket

Эталон подключается к `wss://chat.example.org/api/v4/websocket` с тем же заголовком авторизации. Ожидание `hello` до 15 секунд. Проверка связи каждые 25 секунд. Интервал повторного соединения удваивается от 1 до 30 секунд и сбрасывается после `hello`. После `401` прекратить попытки.

Кадр содержит `event`, `data` и область доставки в `broadcast`. Для `post`, `thread` и `reaction` поддерживать вложенный объект и объект в JSON-строке. Сверять пользователя, канал и корень. Неизвестный тип пропустить. При переполнении обработки существенных событий переподключиться и свериться с REST по [S4](session.md).

| События | Действие |
|---|---|
| `posted`, `post_edited`, `post_deleted` | Сверить соответствующую ленту, тред и каталог. У `posted` проверить подтверждение отправки. |
| `post_unread`, `channel_viewed`, `multiple_channels_viewed`, `channel_member_updated` | Обновить счётчики. Для немедленного возврата непрочитанного нужны положительный `last_viewed_at` и полная пара `msg_count` и `mention_count` либо их варианты `_root`. Частичный кадр требует повторного запроса. |
| `thread_updated`, `thread_read_changed`, `thread_follow_changed` | Сверить участие, список, итоги и активный тред. |
| `reaction_added`, `reaction_removed`, `emoji_added`, `emoji_deleted` | Обновить соответствующие посты, ленту реакций или каталог. |
| `user_updated`, `typing`, `stop_typing`, `status_change` | Обновить профиль и кратковременные индикаторы. При разрыве снять индикаторы набора. |
| `channel_updated`, `user_added`, `user_removed`, `direct_added`, `group_added`, `sidebar_category_*`, `preferences_changed`, `preferences_deleted` | Сверить каталог, папки и затронутые предпочтения. |
| `channel_bookmark_*`, `scheduled_post_*` | Обновить шапку канала или список отложенных. |
| `open_dialog`, `ephemeral_message` | Только подходящая сессия, действие и адресат. Не писать в общую историю. |

Для точечной сверки использовать `GET /channels/{c}` и `GET /channels/{c}/members/{u}`, где `{u}` — текущий пользователь. Сопоставить идентификаторы, пространство, время последнего поста, счётчики канала и участия, время просмотра и параметры уведомлений. Применять те же правила подсчёта, что для полного списка. При отказе в доступе, удалении чата, неполном ответе или конфликте с более свежими данными сверить каталог. Запоздалый ответ не должен воссоздавать удалённую запись.

Звёздочка в таблице объединяет семейство событий. При адаптации к конкретному серверу проверять поддержку дополнительных операций независимо от базового обмена сообщениями.
