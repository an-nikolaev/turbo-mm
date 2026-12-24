# Turbo MM

**100% vibe-coded, 0% guarantees.**

An unofficial Mattermost client for Android 8.0 and later, built with Kotlin, Jetpack Compose and Room. Read cached conversations, switch channels and write replies while the network catches up.

[Русский](README.md) · [Releases](https://github.com/an-nikolaev/turbo-mm/releases) · [Verify and update](#verify-and-update) · [Build an APK](#build-an-apk) · [Privacy](PRIVACY.md) · [Contributing](CONTRIBUTING.md)

<p>
  <img src="docs/screenshots/chats.png" width="31%" alt="Chats grouped into folders with unread badges">
  <img src="docs/screenshots/conversation.png" width="31%" alt="Conversation with reactions and a followed thread">
  <img src="docs/screenshots/catch-up.png" width="31%" alt="Catch up in dark mode">
</p>

The screenshots use fictional conversations. The interface supports English and Russian.

## Highlights

- **Catch up** shows up to three recent unread messages per chat. Swipe left to skip or right to mark the whole chat read. Undo within 3.5 seconds, before your next action.
- **Search** online or in your local cache. Filter by author, channel, date, bookmarks and file type. Open several results in turn without losing your place.
- **Reading progress** remembers where you left off on this device. The server receives a channel read receipt when you reach the end.
- **Reactions** groups emoji by the message they refer to. Tap an emoji count to see who reacted. Mark all reactions read independently of chats and threads.
- **Compose** with Markdown, custom emoji, slash commands, drafts, an outgoing queue and scheduled messages. Preview, crop or annotate photos before attaching them. Available actions depend on server capabilities.
- **Make it yours** with configurable home shortcuts, themes, text size, spacing, gestures and local reminders.

## Install and sign in

1. Download the APK and `SHA256SUMS` from the **same** [GitHub release](https://github.com/an-nikolaev/turbo-mm/releases). [Verify the APK](#verify-and-update) before opening it, or build it yourself.
2. Enter the HTTPS base URL for your Mattermost installation, such as `chat.example.org` or `https://example.org/chat`. Include the deployment path if there is one. Omit the team, channel, query and fragment. Check the displayed address before entering credentials.
3. Choose an available sign-in method. SAML and OpenID Connect require mobile sign-in on the server and a browser with Auth Tab support. Turbo MM tries your default browser first, then Chrome. If neither supports Auth Tab, set a compatible browser as your default. For password sign-in, use the email address, username or LDAP identifier offered by your server. If prompted, enter the six-digit code from your authenticator. Set up MFA in the web client first.

If the client cannot read the public sign-in settings, you can try SAML manually. Password sign-in requires confirmation from the server. OpenID Connect requires the server’s generic OpenID Connect option. Separate Google, GitLab and Microsoft 365 sign-in buttons are unsupported.

Paths are case sensitive. Segments can contain ASCII letters, digits and `._~-`. Empty segments, `.`, `..` and percent encoding are unsupported.

We tested 0.60.0 with test accounts on two local Mattermost Team Edition installations. Version 11.7.16 ran at the root and 12.2.0 under `/chat`. Both supported password sign-in, reading messages, WebSocket connections and switching accounts. After one session was revoked, its data remained inaccessible offline and the other account kept working.

Features depend on server configuration and licensing. Both installations rejected requests for scheduled messages and channel bookmarks. Check SAML, OpenID Connect and other proxy configurations with your provider.

### Accounts and notifications

Add or switch accounts in **My profile → Accounts**, including accounts on the same server. Each account has its own chats, drafts, outgoing queue, search history and reading progress. Switching keeps these on the phone. Signing out clears that account’s local data, including unsent drafts, and opens another saved account if available. Signing out of the last account returns to the sign-in screen. When sharing from another app, check the destination account and recipient before sending.

Only the active account uses a live connection while the app is open. **There are no instant push notifications.** Under **My profile → Settings → Notifications**, opt in to periodic checks for direct messages and mentions per account. Choose 15, 30 or 60 minutes and optional quiet hours. The first successful check establishes a baseline. Android may delay checks, especially in battery saver mode or without network or VPN access. Opening a notification selects the relevant account.

The app can only search content it has received when offline. Reactions received while disconnected may be missing. If delivery is uncertain, check the conversation before resending.

## Verify and update

**Running 0.55.0 or earlier?** Install 0.56.0 when offered in Settings, then check again. If you're on a version earlier than 0.45.0, open the saved APK manually. Both repositories offer the same signed 0.56.0 APK. This is the last release in the old repository. Starting with 0.56.0, the app checks only [an-nikolaev/turbo-mm](https://github.com/an-nikolaev/turbo-mm/releases/latest) for updates. Update in place to keep your accounts, drafts and settings.

In the download directory, substitute the filename from your release. Compare the first command’s output with the matching line in `SHA256SUMS`. The second command uses Android SDK Build Tools.

```sh
apk=turbo-mm-0.56.0.apk
sha256sum "$apk"
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --verbose --print-certs "$apk"
```

On macOS use `shasum -a 256 "$apk"`. For APKs published by this project, check that `Signer #1 certificate SHA-256 digest` matches `a56a213c5d9028382639065f5e57d595dc753cad023893f429a343af732a9a15`. The APK file digest changes between releases.

Starting with 0.56.0, GitHub Actions builds the APK from the release source. The maintainer signs it locally and keeps the private key off GitHub. See [Build verification](docs/verification.en.md) to verify the GitHub attestation and compare the signed APK with your own build from source.

Check for updates in Settings, or enable a check every six hours while the app is open. Downloads are manual. The app checks the size, hash, package, version and signing certificate before handing the APK to Android or saving a copy. Android may ask for permission to install apps from Turbo MM and requires your confirmation.

## Build an APK

Install JDK 21, Android SDK Platform 36, Build Tools 36.0.0 and Platform Tools. Set `JAVA_HOME` and `ANDROID_HOME`, or supply the SDK path as `sdk.dir` in a local `local.properties` file. The Gradle wrapper downloads dependencies on the first run.

From the project root on Linux or macOS, run the following. The install command is optional and requires USB debugging or an emulator. On Windows use `gradlew.bat`.

```sh
./gradlew :app:assembleDevice
"$ANDROID_HOME/platform-tools/adb" install -r app/build/outputs/apk/device/app-device.apk
```

The personal build uses package `dev.mmalt` and a local debug signing key. It can coexist with the published `dev.mmalt.turbo` build. For a release with your own signing key, follow the [signing commands](README.md#сборка-релиза-со-своим-ключом). Android requires a compatible signature for in-place updates.

## Privacy and feedback

No in-app telemetry. Read [how data is stored and shared](PRIVACY.md) before connecting a work account. The session is encrypted using Android Keystore. The local chat database and media cache have no additional application-level encryption.

[GitHub issues](https://github.com/an-nikolaev/turbo-mm/issues) are public. Settings also links to a [feedback form](https://forms.gle/663mZwb7DkEoHJBx7). Diagnostics can be reviewed and copied manually. Keep login details, server addresses, names and chat content out of reports.

See [Contributing](CONTRIBUTING.md) for testing instructions and the [functional specification](specs/README.md) for product behavior in Russian.

## License

Turbo MM uses the [MIT license](LICENSE). [Third-party components and data](THIRD_PARTY_NOTICES.md) retain their own licenses.
