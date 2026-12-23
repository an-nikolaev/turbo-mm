# Contributing to Turbo MM

[English README](README.en.md) · [Русский](README.md) · [Privacy](PRIVACY.md)

Reports and pull requests are welcome in English or Russian. This is an unofficial Android client. The [functional specification](specs/README.md) describes the intended behavior in Russian.

## Report a problem

Check [existing issues](https://github.com/an-nikolaev/turbo-mm/issues) first. Include a minimal sequence of actions, what you expected and what you observed. Mention the Turbo MM and Android versions. For server-specific behavior include the Mattermost version if known, the sign-in method, and whether the deployment uses a subpath. Use a placeholder such as `https://example.org/chat`.

**Issues are public.** Use fictional messages and accounts. Leave out real names, server addresses, chat screenshots, notification text, logs, cookies, tokens, login redirects and one-time codes. For an optional summary, review **Settings → Diagnostics** and copy only what you need. For a sensitive security concern avoid posting the details publicly. If private vulnerability reporting is available in the repository’s Security tab, use it.

## Make a change

1. Follow the [build setup](README.en.md#build-an-apk) and make a focused change on a branch.
2. Preserve instant access to cached conversations on a slow or unavailable network. Test the error and retry paths. Keep session data separate when switching accounts, signing out and opening notifications.
3. Provide both English and Russian UI copy. Add a regression test using synthetic data. Update the relevant specification or README if the visible behavior changes.
4. Summarize how to reproduce and verify the change in your pull request. Distinguish emulator results from physical-device or real-server testing. Leave signing keys, local configuration, generated APKs and personal data out of the diff.

## Run checks

The [Android workflow](.github/workflows/android.yml) runs unit tests and lint, compiles the Android tests, and compares two unsigned optimized APKs built in separate directories. It uses read-only repository permissions and has no signing or publishing step. To repeat the APK comparison in a clean checkout with JDK 21 and `ANDROID_HOME` set, run `bash scripts/check-release.sh`. The script compares your working tree against the committed sources in `HEAD`. A match only establishes repeatability for the tested toolchain. Release signing changes the APK bytes.

To check a published APK against its source tag, follow [Build verification](docs/verification.en.md). You can reproduce the release and verify the GitHub attestation without access to the private signing key.

Use a test emulator or dedicated Android device. The debug package is `dev.mmalt.debug`. Keep real accounts out of that installation. From the project root run the relevant checks.

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug
./gradlew :app:connectedDebugAndroidTest
```

A test double cannot establish compatibility with a particular identity provider or proxy. When testing against an authorized server, use a test account and a designated test channel. Record only the configuration and outcome, without identifying details.

## Refresh README screenshots

[PublicScreenshotsTest](app/src/androidTest/java/dev/mmalt/PublicScreenshotsTest.kt) renders fictional data with the app’s Compose components. It captures only the test content and writes PNGs inside the debug app. Use a portrait emulator with default font size. With a single test device connected, build and install the debug app and its test APK.

```sh
./gradlew :app:installDebug :app:installDebugAndroidTest
adb="$ANDROID_HOME/platform-tools/adb"
"$adb" shell am instrument -w -e class dev.mmalt.PublicScreenshotsTest \
  dev.mmalt.debug.test/androidx.test.runner.AndroidJUnitRunner
```

Check that all three tests passed before replacing the images. Pull them from the same emulator.

```sh
mkdir -p docs/screenshots
for name in chats conversation catch-up; do
  "$adb" exec-out run-as dev.mmalt.debug cat "files/public-screenshots/$name.png" \
    > "docs/screenshots/$name.png"
done
```

Inspect each image at full size and in both READMEs. Only include synthetic content. Do not use screenshots from a personal or work installation.
