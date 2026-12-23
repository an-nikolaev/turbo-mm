# Сторонние компоненты и данные

Условия ниже относятся к указанным библиотекам и данным. Этот документ не определяет лицензию собственного кода приложения.

## Имена реакций

[reaction-names.txt](app/src/main/resources/dev/mmalt/reaction-names.txt) — адаптированная таблица из [каталога Mattermost Mobile](https://github.com/mattermost/mattermost-mobile/blob/9e46f66793fc00444a63084988462ed648447c68/app/utils/emoji/emoji.json). Для каждой из 3300 последовательностей Unicode поле `image` преобразовано из шестнадцатеричных кодов в символы. За ними через пробел идут основное имя и псевдонимы из `short_names`. Для единственной записи без кода Unicode используется [исходный значок `:mattermost:`](https://github.com/mattermost/mattermost-mobile/blob/9e46f66793fc00444a63084988462ed648447c68/assets/base/images/emojis/mattermost.png) без изменений. Библиотека emoji-java дополняет поиск ключевыми словами.

- **Mattermost Mobile**. Copyright 2015-present Mattermost, Inc. [Apache-2.0](third_party/Apache-2.0.txt) · [уведомление в APK](third_party/Mattermost-Mobile-NOTICE.txt) · [исходная лицензия](https://github.com/mattermost/mattermost-mobile/blob/9e46f66793fc00444a63084988462ed648447c68/LICENSE.txt) · [NOTICE](https://github.com/mattermost/mattermost-mobile/blob/9e46f66793fc00444a63084988462ed648447c68/NOTICE.txt).
- **emoji-java**. Copyright (c) 2014-present Vincent DURMONT. [MIT](third_party/emoji-java-MIT.txt) · [исходная лицензия](https://github.com/vdurmont/emoji-java/blob/v5.1.1/LICENSE.md).
- **gemoji**. Copyright (c) 2019 GitHub, Inc. Авторы [emoji-java указывают gemoji как основу своих данных](https://github.com/vdurmont/emoji-java/tree/v5.1.1#credits). [MIT](third_party/gemoji-MIT.txt) · [исходная лицензия](https://github.com/github/gemoji/blob/master/LICENSE).
- **emoji-data**. Copyright (c) 2013 Cal Henderson. Дополнительные сведения об именах см. в [каталоге emoji-data](https://github.com/iamcal/emoji-data). Для него приложена отдельная копия [MIT](third_party/emoji-data-MIT.txt) · [исходная лицензия](https://github.com/iamcal/emoji-data/blob/master/LICENSE).

## Библиотеки Android

[Перечень 84 зависимостей](third_party/android-runtime.txt) содержит координаты Maven и лицензии библиотек из [конфигурации приложения](app/build.gradle.kts), включая транзитивные зависимости. В частности, Jetpack использует Kotlin Serialization. Инструменты сборки и тестовые зависимости в перечень не входят. При обновлении библиотек следует сверять версии и лицензии.

| Компонент | Версии | Лицензия |
| --- | --- | --- |
| [AndroidX](https://developer.android.com/jetpack/androidx) | Compose 1.10.5, Material 3 1.4.0, Activity 1.12.3, Browser 1.10.0, ExifInterface 1.4.2, Lifecycle 2.10.0, Room 2.8.4 | [Apache-2.0](third_party/Apache-2.0.txt) |
| [Kotlin](https://github.com/JetBrains/kotlin), [Coroutines](https://github.com/Kotlin/kotlinx.coroutines), [Serialization](https://github.com/Kotlin/kotlinx.serialization) | 2.2.21, 1.10.2, 1.7.3 | [Apache-2.0](third_party/Apache-2.0.txt) |
| [OkHttp](https://github.com/square/okhttp), [Okio](https://github.com/square/okio) | 5.3.2, 3.16.4 | [Apache-2.0](third_party/Apache-2.0.txt) |
| [commonmark-java](https://github.com/commonmark/commonmark-java/tree/commonmark-parent-0.33.0) с расширениями таблиц и зачёркивания GFM | 0.33.0 | [BSD-2-Clause](third_party/commonmark-java-BSD-2-Clause.txt) |
| [emoji-java](https://github.com/vdurmont/emoji-java) | 5.1.1 | [MIT](third_party/emoji-java-MIT.txt) |

Текст [Apache License 2.0](third_party/Apache-2.0.txt) получен у [Apache Software Foundation](https://www.apache.org/licenses/LICENSE-2.0.txt). [Лицензия commonmark-java](https://github.com/commonmark/commonmark-java/blob/commonmark-parent-0.33.0/LICENSE.txt) содержит уведомление Robin Stocker.

### Список публичных доменных суффиксов

OkHttp включает `PublicSuffixDatabase.list`. Для этих данных действуют [Mozilla Public License 2.0](third_party/MPL-2.0.txt) и [уведомление OkHttp](third_party/OkHttp-PublicSuffixList-NOTICE.txt). В [исходниках OkHttp 5.3.2](https://github.com/square/okhttp/tree/parent-5.3.2/okhttp/src/jvmTest/resources/okhttp3/internal/publicsuffix) доступна использованная версия списка. [Актуальный список](https://publicsuffix.org/list/) и [текст лицензии Mozilla](https://www.mozilla.org/en-US/MPL/2.0/) опубликованы отдельно.

## Тестовые медиа

[preview.gif](app/src/androidTest/assets/preview.gif) (24×24, 3 кадра) и [preview.mp4](app/src/androidTest/assets/preview.mp4) (32×32, 5 кадров H.264) созданы из синтетической тестовой последовательности [FFmpeg testsrc2](https://ffmpeg.org/ffmpeg-filters.html#testsrc2). Оба файла используются только в инструментальных тестах Android. В них нет записей с камеры, звука или пользовательских сообщений.
