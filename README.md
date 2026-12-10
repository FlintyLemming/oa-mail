<div align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.png" width="96" height="96" alt="OA Mail Icon" />
  <h1>OA Mail</h1>
  <p><strong>A native Android read-only email archive client for OpenArchiver</strong></p>
  <p>Built with Kotlin, Jetpack Compose, and Material 3 Expressive — designed for fast cache-first reading, strict privacy, and encrypted offline access.</p>
  <p>
    <strong>English</strong> | <a href="README.zh-CN.md">简体中文</a>
  </p>
  <p>
    <img src="https://img.shields.io/badge/Android-7.0%2B%20(API%2024)-3DDC84?logo=android&logoColor=white" alt="Android 7.0+" />
    <img src="https://img.shields.io/badge/Kotlin-Compose-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin & Jetpack Compose" />
    <img src="https://img.shields.io/badge/Design-Material%203%20Expressive-6750A4" alt="Material 3 Expressive" />
  </p>
</div>

---

## Overview

**OA Mail** connects to a single self-hosted **OpenArchiver** instance so you can browse, search, and read archived emails, inspect or export attachments, and continue reading cached messages offline — all inside a fast, native Android interface with no server-side modifications required.

> **Read-only by design:** OA Mail focuses strictly on browsing and reading email archives. It does not send, reply, forward, or delete emails on the server, nor manage ingestion sources or users.

---

## Screenshots

> All screenshots below are captured from the built-in **`OA Mail Mock`** debug build using in-memory English sample data.

### Mail, Search & Reading

| Mail List (Compact) | Safe Reader & Image Blocker | Inline Quick Search | Advanced Search |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/en/mail-list.png" width="210" alt="Mail List" /> | <img src="docs/screenshots/en/mail-detail.png" width="210" alt="Mail Detail" /> | <img src="docs/screenshots/en/quick-search.png" width="210" alt="Inline Quick Search" /> | <img src="docs/screenshots/en/advanced-search.png" width="210" alt="Advanced Search" /> |

### Settings, mTLS & Offline Cache

| Settings (Pixel Expressive) | Client Certificate (mTLS) | Storage & Cache Budget | Auto Prefetch |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/en/settings.png" width="210" alt="Settings Home" /> | <img src="docs/screenshots/en/settings-certificate.png" width="210" alt="Client Certificate" /> | <img src="docs/screenshots/en/settings-storage.png" width="210" alt="Storage Settings" /> | <img src="docs/screenshots/en/settings-prefetch.png" width="210" alt="Auto Prefetch" /> |

### Dark Theme

| Mail List (Dark) | Safe Reader (Dark) | Settings (Dark) |
| :---: | :---: | :---: |
| <img src="docs/screenshots/en/mail-list-dark.png" width="230" alt="Mail List Dark" /> | <img src="docs/screenshots/en/mail-detail-dark.png" width="230" alt="Mail Detail Dark" /> | <img src="docs/screenshots/en/settings-dark.png" width="230" alt="Settings Dark" /> |

---

## Features

### Native Material 3 Expressive Experience
- **Compact & Comfortable Densities**: Defaults to a crisp 2-line compact list (sender, timestamp, subject, unread dot, attachment icon) with an optional comfortable layout that adds message previews.
- **Modern Motion & Navigation**: Floating capsule bottom navigation bar with independent back stacks for Mail and Settings, predictive back gestures with haptic feedback, and Pixel Expressive grouped settings with instant local settings search.
- **Adaptive Theming**: Supports System / Light / Dark themes and Material You dynamic color on Android 12+.
- **Quick Local Read Tracking**: Swipe right on any email to toggle read/unread locally with a one-tap **Undo** snackbar and full TalkBack accessibility actions.

### Cache-First Instant Startup & Subtle Sync Status
- **Instant Cold Start**: Opens straight into locally cached mail (both downloaded bodies and metadata) without blocking on remote network round trips, while refreshing sources concurrently in the background.
- **Unobtrusive Sync Indicator**: A top-right cloud status icon shows live sync progress, synced confirmation, offline state, partial source failures, or expired credentials without cluttering the list with banners.
- **Sync Status Sheet & Auto Retry**: Tap the status icon to inspect the last sync time, redacted error details, or trigger an immediate retry. When connectivity returns (including LAN/VPN setups), failed syncs automatically retry in the background without ever wiping displayed cached mail.

### Inline Quick Search, Filters & Advanced Search
- **In-Place Quick Search**: Search directly from the home search pill with explicit submission (never fires per-keystroke requests that spam server audit logs).
- **Transparent Search Scope**: Always labels whether results come from **Server Search** or **Local Cache Only**, with one-tap switching and automatic fallback messaging when offline or lacking `search:archive` permission.
- **Source & Mailbox Filter**: Filter the main list by one or more ingestion sources or a specific mailbox address with live facet suggestions.
- **Multi-Criteria Advanced Search**: Combine keywords, ingestion sources, mailbox, sender, UTC date range, attachment filter (any / with / without), sort order (newest, oldest, relevance), and explicit offline cache search.

### Privacy-First Safe Mail Reader & Attachments
- **Isolated HTML Rendering**: Headers and attachments render natively in Compose, while HTML bodies are sanitized and displayed inside a hardened `SafeBodyWebView` — JavaScript, cookies, DOM storage, file/content access, mixed content, and popups are disabled, all subresource requests are intercepted locally, and dark mode styling adapts automatically.
- **Strict External Image Blocking**: Remote images are blocked by default (plaintext HTTP images are always blocked). Allow HTTPS images **once** for the current view or **always for an exact sender address** (no wildcard domain rules), fetched through an isolated unauthenticated client with zero API keys, client certs, cookies, or referer headers. Revoke any sender anytime in Settings.
- **Inline CID Media & Safe Attachments**: Embedded `cid:` images render directly from cached MIME content. Independent attachments download on demand, open via temporary scoped share leases, and export to user-chosen files (along with archived `.eml` export) only after an explicit plaintext warning.

### Secure Single-Instance Connection & Optional mTLS
- **HTTPS + `X-API-Key` Only**: Preserves reverse-proxy subpaths, enforces standard system CA and hostname verification (no "ignore TLS errors" bypass), and forbids cross-origin credential redirects.
- **Optional Mutual TLS (mTLS)**: Import password-protected `.p12` / `.pfx` client certificates with validity checks and multi-alias selection. Import passwords are never stored; private keys, certificate chains, and API tokens are encrypted in app-private storage protected by Android Keystore.
- **Staged Connection Testing & Safe Switching**: Verifies TLS & certificate, user profile (`/users/profile`), ingestion sources, per-message read access, and search capability in stages. Edits stay in a draft and replace the active configuration atomically only after passing tests; same-identity token or certificate rotation preserves all local cache and read states.

### Encrypted Offline Storage & Automatic Prefetch
- **Encrypted at Rest**: Metadata is stored in Room backed by **SQLCipher**, and cached MIME/body/attachment objects are encrypted with AES-GCM using Android Keystore-wrapped keys.
- **Hard Disk Budget**: All managed mail cache is accounted under a configurable physical storage limit (default **512 MB**, binary `1 MB = 1,048,576 bytes`), showing exact breakdowns for database, mail content, and temporary files.
- **Configurable Auto Prefetch**: Background WorkManager sync downloads recent mail bodies for offline reading with full controls for lookback days (default `7`), newest email count (default `100`), per-mail MIME limit (default `5 MB`), unmetered Wi-Fi-only restriction, and periodic interval (default `30 min`). Background prefetch uses at most 80% of the cache budget so foreground reading always takes priority.
- **Granular Cleanup**: Lower the cache limit with a reclaim preview, clear standalone attachment caches, or clear all mail cache without losing your server connection, read records, or external image permissions.

---

## Build & Mock Preview

### Requirements
- Android Studio / JDK 17+
- Android 7.0+ (`minSdk 24`, `targetSdk 36`, `compileSdk 37`)

### App Identities
- **Release**: `moe.flinty.oamail` (`OA Mail`)
- **Debug**: `moe.flinty.oamail.debug` (`OA Mail Preview`, plus an extra **`OA Mail Mock`** launcher icon)

### Try Without a Server (`OA Mail Mock`)
Debug builds include a standalone **`OA Mail Mock`** launcher entry backed by in-memory mock data (`app/src/debug/`). Install the debug build and launch **OA Mail Mock** to explore the mail list, safe reader, search, filters, and all settings screens without connecting to a live OpenArchiver server. You can also launch the English mock dataset via ADB:

```bash
adb shell am start -n moe.flinty.oamail.debug/moe.flinty.oamail.debug.DebugMockActivity --es locale en
```

Mock code is excluded from release builds.

### Commands
```bash
# Build debug APK (includes OA Mail Mock launcher)
./gradlew assembleDebug

# Install debug APK to a connected device or emulator
./gradlew installDebug

# Run unit tests
./gradlew testDebugUnitTest

# Build signed release APK (requires keystore.properties)
./gradlew assembleRelease
```

### Release Signing
Copy `keystore.properties.example` to `keystore.properties` at the repository root and point it to your local release keystore outside the repository. `keystore.properties` is ignored by Git.
