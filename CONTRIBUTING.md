# Contributing to Turbo MM

[English README](README.en.md) · [Инструкция на русском](CONTRIBUTING.ru.md) · [Privacy](PRIVACY.md)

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

Use JDK 21, Android SDK Platform 36 and Build Tools 36.0.0. Use a fresh emulator or dedicated Android device. The debug package is `dev.mmalt.debug`. Keep real accounts out of that installation. Some tests remove local test data. From the project root run the relevant checks.

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebugAndroidTest
./gradlew :app:connectedDebugAndroidTest
```

For a focused test, supply the class and, optionally, the method. For example, this checks that a burst of sends refreshes just the affected chat even if the socket echo never arrives.

```sh
./gradlew :app:connectedDebugAndroidTest \
  '-Pandroid.testInstrumentationRunnerArguments.class=dev.mmalt.ReadSyncTest#sentBurstSharesASingleTargetedReadEvenWithoutASocketEcho'
```

Check skipped tests as well as failures. Notification tests cover both permission states. Use a dedicated test installation, grant notifications for the scheduling cases and deny them for the permission test. The [Russian acceptance scenarios](specs/acceptance.md) give inputs and expected results.

## Pick checks for your change

| Change | Try | Expected result |
| --- | --- | --- |
| Sign-in or networking | Use two test servers, one at the domain root and one under `/chat`. Switch twice and revoke one session. | Every request keeps its server path. The other account stays usable. Revoked data cannot be reopened offline. |
| Sending or attachments | Lose the response after the server receives a post. Interrupt a file download and change the file version on resume. | A lost response never duplicates the post. A download never joins bytes from different versions. |
| Background work | Check two accounts with different intervals. Repeat with a network error on one account. | Each account follows its schedule. A failure does not suppress the other account. |
| UI or navigation | Try English and Russian at default and doubled font size. Try TalkBack, disabled animations and a cancelled swipe. | Essential actions remain reachable, link targets are distinguishable, and cancelling a gesture leaves the message untouched. |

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
