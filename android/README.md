# Nookstead Player — Android / Fire TV

Kotlin project for the Android phone (`:mobile`) and Fire TV (`:tv`) apps,
sharing a `:core` module that mirrors the desktop library schema and merge
rules.

Current source (0.2.5 phone / 0.1.0 Fire TV): LAN pairing and sync (6-digit
code or QR), optional cloud sync (Supabase, off by default), JSON file
export/import, channel editing, live/expired/restricted health handling
(expired channels are hidden, deletion is explicit), an in-app capture browser
with tabs and stream detection, and Media3 (ExoPlayer) playback. `:core` and
`:mobile` have unit tests covering schema, merge engine, M3U, expiry, storage,
sync, updates, sync reconciliation and browser privacy rules. Both apps have
been verified on real devices.

> **Signing status:** published mobile 0.2.3 / 0.2.4 APKs are debug testing
> builds. See [`RELEASE_SIGNING.md`](RELEASE_SIGNING.md) for the release-key
> and migration plan; 0.2.5 release builds require a configured release key.

## Toolchain (verified on this machine, 2026-12-12)

| Item | Version |
|---|---|
| Gradle | 9.9.4 (wrapper) |
| Android Gradle plugin | 9.5.3 |
| Kotlin | 2.2.10 via AGP built-in Kotlin |
| JDK | Studio JBR 25, compiling to Java 17 |
| Compose | 1.9.3 (last line compatible with minSdk 21) |
| Media3 / ExoPlayer | 1.8.1 (last line compatible with minSdk 21) |
| compileSdk | 36 |
| minSdk | 21 (Fire OS 7 = Android 9, Fire OS 8 = Android 11) |

AGP 9 compiles Kotlin itself — do **not** add the `org.jetbrains.kotlin.android`
plugin, it fails the build by design. Configure the compiler through
`kotlin { compilerOptions { … } }` if ever needed. The Compose compiler plugin
(`org.jetbrains.kotlin.plugin.compose`) is applied per module that uses Compose
(`:tv`, `:mobile`), never at the root. Timestamps use
`java.util.Calendar` / `SimpleDateFormat`, not `java.time`, so minSdk 21 works
without core-library desugaring.

## Build

```bash
./gradlew :core:testDebugUnitTest :mobile:testDebugUnitTest   # unit tests
./gradlew :core:assembleRelease        # library AAR
./gradlew :tv:assembleDebug            # TV debug APK (local testing only)
./gradlew :tv:assembleRelease          # TV release APK (needs release key)
./gradlew :tv:bundleRelease            # TV release AAB (needs release key)
./gradlew :mobile:assembleDebug        # phone debug APK (local testing only)
./gradlew :mobile:assembleRelease      # phone release APK (needs release key)
./gradlew :mobile:bundleRelease        # phone release AAB (needs release key)
./gradlew :mobile:lintDebug            # phone lint
```

`local.properties` (SDK path) is machine-specific and ignored by git.

### Release signing

Public APKs must be **non-debuggable and signed with the durable release key**.
Create `android/keystore.properties` (ignored by git, never commit it):

```properties
storeFile=C:/Users/<you>/.nookstead/nookstead-release.keystore
storePassword=<store password>
keyAlias=<alias>
keyPassword=<key password>
# Optional: pin the signing certificate checked by release-mobile.ps1
certSha256=<64 hex chars, no colons>
```

When the file is missing or incomplete, `:mobile:assembleRelease` /
`:tv:assembleRelease` and `bundleRelease` fail instead of producing an unsigned
or debug artifact. Use `assembleDebug` for local test installs and
`android/release-mobile.ps1` to build, verify and stage a signed release.
Back up the keystore and passwords offline: future updates must be signed with
the same key or Android will refuse to install them. See
[`RELEASE_SIGNING.md`](RELEASE_SIGNING.md) for the key/migration plan.

## Update feed

The phone app checks `<update source>/android.json`, expecting
`{"version":"0.2.2","apk":"Nookstead-Player-0.2.2-android.apk","notes":"…"}`.
It downloads the APK and hands it to the Android system installer (the user
confirms installation; the app never installs silently). The default source
is the public release feed; a paired desktop can also host its own
`android.json` + APK in its updates folder and be used instead.

Fire TV builds do not self-update; install newer releases from the release
page (or later from the Amazon Appstore).

### End-to-end sync test (opt-in)

Starts the real desktop `lan-sync.js` harness and points the Kotlin tests at it:

```bash
node tools/lan-test-server.js <path-to-stream-url-extractor-app>/src
./gradlew :core:test -Pnookstead.testBase=http://127.0.0.1:PORT -Pnookstead.testCode=CODE
```

Without the properties `LanSyncIntegrationTest` is reported as skipped.

### Cloud sync (opt-in, off by default)

The cloud transport talks to your own Supabase project and is only used after
you sign in from Settings. No cloud calls happen in a default install.

1. Create a free Supabase project.
2. Run `supabase/schema.sql` in its SQL editor (one `libraries` row per account,
   row level security restricted to the owner).
3. Create an account under Authentication → Users.
4. In the app's Settings, enter the project URL, the anon key, and that
   account's email/password. Only the refresh token is stored on the device.

### File transfer

Settings → File transfer exports the whole library (tombstones included) as a
JSON file and imports one back, merging it with the same rules. This works
offline and across networks; the file shape is the desktop export envelope.

## What's in `:core`

| Package | Responsibility |
|---|---|
| `core` (`Schema.kt`) | v1 constants, category list, URL normalization, ISO-8601 parse/format |
| `core.model` | `Channel`, `Health`, `Library`, export/merge result types |
| `core.merge` | `MergeEngine`: sanitize, migrate, last-write-wins merge, tombstones, custom flags, 500 cap, rename/remove/upsert/export |
| `core.m3u` | `M3uParser`: `#EXTINF`/`group-title`/`#EXTGRP`/`#EXTVLCOPT`, Kodi pipe options, stable IDs, HLS-manifest rejection |
| `core.sync` | `PairingCode`, `SyncTarget` (IP/port validation), `SyncClient` (pair/pull/push over `HttpURLConnection`), `PairingStore`, `PairQr` and `JoinQr` (pairing / device-join QR payloads) |
| `core.cloud` | `CloudConfig`/`CloudSession`/`CloudStore`, `CloudSyncClient` (Supabase auth + library row), `CloudSyncEngine` (pull-merge-push) |
| `core.expiry` | `ChannelExpiry`: live/expired rules, first-expired tracking, 7-day auto-delete as tombstones |
| `core.update` | `Version`, `UpdateManifest`, `UpdateClient`: GitHub/HTTP update feed + APK download |
| `core.storage` | `LibraryStore`/`FileLibraryStore` (atomic writes), `SharedPreferencesPairingStore`, `SharedPreferencesCloudStore`, `DeviceNames` |
| `core.json` | `NooksteadJson`: channel/library/export/disk codecs |

## `:tv`

Compose Material3 UI for D-pad/remote: pair screen (desktop address +
6-digit code, or QR), library list with visible focus, channel detail dialog
(play, rename, category, delete), settings (device name, forget desktop,
cloud sign-in), and an ExoPlayer screen that injects the channel's
`Referer`/`Origin` headers and picks HLS/DASH/progressive sources by `type`.
Uses `HttpURLConnection`-based sync from `:core`; no OkHttp.

## `:mobile`

Phone UI sharing the same `:core` sync engine and stores: pair screen with
**QR scanning** (scan the code the desktop shows to fill address + pairing
code), library list, channel detail dialog with rename/category/delete,
settings with cloud sign-in, browser capture bridge, file transfer and app
updates. App-wide immersive full-screen hides status and navigation bars and
keeps them hidden after backgrounding/reopening. Playback uses Media3 with
tap-to-play, long-press details, PiP (16:9 video-only), half-screen player
with the library below, and custom button rows.
