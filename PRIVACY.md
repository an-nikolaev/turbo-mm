# Turbo MM privacy

[English README](README.en.md) · [Русский](README.md#ограничения-и-данные)

Turbo MM has no in-app analytics, advertising SDK, usage counters or automatic crash reporting. It connects to the Mattermost servers you choose. Using those servers, downloading a release or opening an external link still creates network traffic visible to the services involved.

## Sign-in and communication

- Entering a server address and continuing requests its public sign-in configuration over HTTPS. Verify the host and deployment path before entering credentials.
- Password sign-in sends the supplied identifier, password and any requested one-time code to the selected Mattermost instance. Turbo MM does not save the password or one-time code to disk. Browser-based SAML and OpenID Connect use an Auth Tab in your default browser or Chrome and your identity provider, which can maintain their own sessions.
- The active account retrieves chats, member details, attachments and updates from its server. Actions such as sending, reacting, searching online and marking messages read send the appropriate requests to that server. Offline search uses the local cache. Draft sync, when enabled and supported, also sends drafts to the server.
- Account switching keeps the previous account signed in. Only the active account opens a live WebSocket while the app is open. Other accounts may still make requests if you enable their background checks.
- Attaching a file can upload it before you send the message. Original photos may contain location or camera metadata. Canceling a draft cannot guarantee removal of an upload from the server. Links opened externally go to the browser or another app. Your Mattermost server and organization determine their own retention and access policies.

## What stays on your device

- Session records containing the server address and token are encrypted with Android Keystore keys. This protection does not extend to all app data.
- Chat history, names, attachments, emoji, drafts, the outgoing queue, search history, tasks, unread counters and reading positions can reside in the app’s private storage. The chat database and media cache have no additional app-level encryption. App backup and device transfer are disabled in the Android configuration.
- Each account has separate chat data. Appearance and other device preferences can persist across accounts. Switching accounts preserves local data. Signing out removes the current account’s local data, including unsent drafts. It does not delete your remote account, messages already sent, copies saved to Downloads, data shared with other apps or browser sessions.
- Clearing app storage in Android removes all local accounts and preferences. Keep any files or drafts you need before doing this.

## Optional network access and notifications

- **Message checks** are opt-in per account. A shared Android job checks due accounts for direct message and mention counters. It stores a baseline of channel identifiers and counters. Notification checks do not download message bodies. Opening a notification can load the conversation from the server. Android controls delivery timing and lock-screen visibility. Signing out stops checks for that account. You can disable checks independently in each account’s notification settings.
- **Local reminders** use Android notifications. Review Android’s notification settings if other people can see your lock screen.
- **Updates** contact GitHub for the latest stable release when requested or when you enable periodic checks while the app is open. Versions through 0.55.0 check the original repository for the final 0.56.0 update. Starting with 0.56.0, the app checks only `an-nikolaev/turbo-mm`. APK downloads require a separate action. Update requests include no Mattermost credentials or installation identifier. GitHub can count asset downloads independently of the app.

## Diagnostics and feedback

Open **Settings → Diagnostics** to inspect a local report. It contains the app version, Android API level, network and battery-saver flags, memory usage, connection and sync states, read-receipt counts and background-check status. It omits server addresses, account and chat identifiers, names, tokens and message text.

Nothing is submitted automatically. **Copy** places the displayed text on the system clipboard. The GitHub and Google Forms links open externally without prefilled diagnostics. GitHub issues are public. The form’s “Anonymous feedback” label means Turbo MM does not attach your account information. The external service can still receive browser and network information. Review anything you submit, including images and their metadata.

For safe reporting instructions see [Contributing](CONTRIBUTING.md).
