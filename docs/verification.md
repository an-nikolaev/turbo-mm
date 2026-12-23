# Как проверить APK Turbo MM

[English](verification.en.md) · [Установка и обновление](../README.md#как-обновиться)

Начиная с 0.56.0 можно проверить, какой процесс GitHub Actions выпустил конкретный APK, а затем самостоятельно собрать приложение из того же коммита и сравнить файлы побайтово. Закрытый ключ разработчика для этого не нужен.

Для примера возьмём [релиз 0.56.0](https://github.com/an-nikolaev/turbo-mm/releases/tag/v0.56.0). [GitHub Actions](https://github.com/an-nikolaev/turbo-mm/actions/runs/51412437913) собрал его из [коммита `93771c0`](https://github.com/an-nikolaev/turbo-mm/commit/93771c0fe933ab3821c479429ccece05b347e8d8193561c93e4f7e78981aa341). В старом и новом репозиториях лежит один и тот же APK. В обоих случаях проверяйте его по новому репозиторию.

## 1. Проверить скачанный файл

Понадобятся Bash, GNU `sha256sum` и свежая версия [GitHub CLI](https://cli.github.com/) с выполненным входом через `gh auth login`.

Откройте пустую папку. Если APK уже скачан, положите его в неё под именем `turbo-mm-0.56.0.apk`. Команда с `--skip-existing` сохранит вашу копию и скачает недостающие файлы. Для другого релиза замените значение `version`. При любой ошибке остановитесь и выясните причину до установки.

```bash
set -euo pipefail
repo=an-nikolaev/turbo-mm
version=0.56.0
tag=v$version
apk=turbo-mm-$version.apk
gh release download "$tag" -R "$repo" -p "$apk" -p SHA256SUMS --skip-existing
sha256sum -c --ignore-missing SHA256SUMS
gh release verify-asset "$tag" "$apk" -R "$repo"
gh attestation verify "$apk" -R "$repo" \
  --signer-workflow "$repo/.github/workflows/release.yml" \
  --source-ref "refs/tags/$tag" --deny-self-hosted-runners
```

- **Контрольная сумма** помогает обнаружить повреждение при скачивании. Убедитесь, что `sha256sum` сообщил об успехе именно для APK.
- **Проверка релиза** подтверждает, что GitHub зафиксировал этот файл в [неизменяемом релизе](https://docs.github.com/en/code-security/concepts/supply-chain-security/immutable-releases) с указанным тегом.
- **[Аттестация сборки](https://docs.github.com/en/actions/concepts/security/artifact-attestations)** связывает SHA-256 файла с конкретным запуском [release.yml](../.github/workflows/release.yml). Команда проверяет репозиторий, тег, путь к файлу процесса сборки и то, что задание аттестации выполнилось на машине GitHub.

Эти проверки подтверждают происхождение файла. Для проверки соответствия исходникам выполните второй шаг. Чтобы оценить безопасность самого приложения, нужно изучить код, зависимости и сценарии сборки.

## 2. Повторить сборку и сравнить каждый байт

Понадобятся Linux, Git 2.30 или новее с поддержкой репозиториев SHA-256, JDK 21, Android SDK Platform 36, Build Tools 36.0.0 и Python 3 с модулем `venv`. Укажите путь к Android SDK в `ANDROID_HOME`. Продолжайте в том же сеансе Bash. Перед запуском изучите сценарии сборки и зависимости. По возможности используйте изолированную среду.

```bash
git clone --branch "$tag" --depth 1 "https://github.com/$repo.git" source
cd source
git rev-parse HEAD
gh attestation verify "../$apk" -R "$repo" \
  --signer-workflow "$repo/.github/workflows/release.yml" \
  --source-ref "refs/tags/$tag" --source-digest "$(git rev-parse HEAD)" \
  --deny-self-hosted-runners
python3 -m venv ../tools
source ../tools/bin/activate
pip install --require-hashes --only-binary=:all: -r scripts/apk-tools.txt
./gradlew --no-build-cache :app:assembleRelease
bash scripts/verify-apk.sh "../$apk"
```

Параметр `--source-digest` сверяет коммит в аттестации с тем, который вы скачали. Собранный файл пока без подписи, поэтому его SHA-256 отличается от опубликованного.

[Скрипт проверки](../scripts/verify-apk.sh) проверяет сертификат Android и выравнивание ZIP, переносит готовую подпись из релиза на вашу сборку с помощью [apksigcopier](https://github.com/obfusk/apksigcopier), сравнивает файлы командой `cmp` и проверяет подпись полученного APK через `apksigner`. Если содержимое изменилось, проверка не пройдёт. При успехе `cmp` ничего не выводит, а скрипт завершается с кодом 0.

Отпечаток SHA-256 сертификата подписи Turbo MM — `a56a213c5d9028382639065f5e57d595dc753cad023893f429a343af732a9a15`. Сверьте его с ранее установленным релизом, которому доверяете. Это отпечаток сертификата, он может оставаться одинаковым у разных версий приложения.

## Как разработчик выпускает релиз

1. После отправки в `main` GitHub Actions собирает и аттестует APK без подписи. Отдельный [процесс проверки Android](../.github/workflows/android.yml) запускает тесты и сравнивает две сборки из чистых каталогов. Разработчик проверяет оба результата и сравнивает APK с локальной сборкой из того же коммита.
2. Разработчик ставит тег на этот коммит и проверяет аттестацию файла для `main` и конкретного коммита. Затем подписывает APK локально с помощью Build Tools 36.0.0 и запускает скрипт сравнения. Для подписи используются параметры `apksigner sign --alignment-preserved true --v1-signing-enabled false --v4-signing-enabled false`. Закрытый ключ и пароль остаются у разработчика.
3. Команда `apksigcopier extract` извлекает блок подписи. При запуске сборки по тегу разработчик передаёт в GitHub только `APKSigningBlock` в формате Base64, его смещение в байтах и SHA-256 подписанного APK. На чистой машине GitHub приложение собирается заново. Процесс добавляет подпись, проверяет файл, версию, имя пакета и сертификат. Отдельное задание аттестует результат без запуска кода проекта.
4. Разработчик проверяет аттестацию по тегу и сравнивает APK из Actions с подписанным локально файлом. В черновик релиза загружает APK из Actions, архивы исходников и спецификаций и контрольные суммы. После публикации повторяет проверку доступных всем файлов.
