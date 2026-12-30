# Nookstead Player

Nookstead Player is a local-first media library and player for content you
own or are authorized to access. It captures or imports stream URLs, keeps a
personal channel library, and plays those streams on Windows, Android phones
and Android TV / Fire TV. Devices sync directly over your LAN, through a JSON
file, or optionally through your own Supabase project (off by default).

**Everything stays on your device.** There is no telemetry, no analytics, no
ads, and no vendor account.

## Download

Get the latest files from [Releases](https://github.com/vtuli8709/nookstead-player/releases/latest).

> **Android signing status:** the phone APKs published as 0.2.3 and 0.2.4
> (`nookstead-player-0.2.4.apk` and its `android.json` feed) are debug-signed
> **testing builds**, not durable release builds. Source 0.2.5 and later
> requires a non-debuggable build signed with the durable release key; see
> [`android/RELEASE_SIGNING.md`](android/RELEASE_SIGNING.md) for the signing
> and one-time migration plan. Do not treat the 0.2.4 feed as an in-place
> updatable release channel.

| App | File | Version |
|---|---|---|
| Windows x64 desktop | `Nookstead-Player-1.0.4-Setup-x64.exe` | 1.0.4 |
| Android phone (testing build) | `nookstead-player-0.2.4.apk` | 0.2.4 (versionCode 6, debug-signed) |
| Android phone (signed release) | pending 0.2.5 signing key | — |
| Fire TV / Android TV | `Nookstead-Player-0.1.0-firetv.apk` | 0.1.0 (versionCode 1) |
| Phone update feed | `android.json` | 0.2.4 (testing build) |
| Desktop update feed | `latest.yml` | 1.0.4 |

`SHA256SUMS.txt` contains the SHA-256 checksum of every asset. Verify with
`Get-FileHash <file> -Algorithm SHA256` on Windows or `sha256sum <file>` on
Linux/macOS/Android.

Release notes and checksums are also shown on the release page.

## Install

### Windows desktop (Windows 10/11 x64)

1. Run `Nookstead-Player-1.0.4-Setup-x64.exe` (unsigned build).
   Windows SmartScreen may show "Windows protected your PC" — choose
   **More info → Run anyway**.
2. Launch **Nookstead Player** from the Start menu.
3. Paste a page URL to capture streams, or import a channel list (JSON/M3U).
4. **Auto-update:** open **Sync → App update**. The public update feed is
   pre-filled; press **Check for updates**, then **Download update** and
   **Restart and install** when a newer version is available. You can replace
   the URL with your own static update folder if you prefer.
5. App data (saved library, paired devices, update setting) lives in
   `%APPDATA%\stream-url-extractor-app`.

### Android phone (Android 5.0+)

1. Copy `Nookstead-Player-0.2.2-android.apk` to the phone and open it, or run
   `adb install -r Nookstead-Player-0.2.2-android.apk`.
2. Allow installing from unknown apps when Android asks (sideloaded build;
   not on Google Play yet).
3. Open the app. On the desktop open **Sync → Show pairing code** and scan the
   QR from the phone's **Scan QR from the desktop** button (or type the
   desktop address and 6-digit code).
4. The library syncs automatically; edits on the phone push back to the
   desktop after a short debounce. **Sync now** forces a pull/push.
5. **Self-update:** Settings → **App update** → **Check for updates**. The
   update source defaults to the public release feed (`android.json`); a newer
   APK downloads and the Android system installer asks you to confirm.

### Fire TV / Android TV (Fire OS 7/8)

1. Install `Nookstead-Player-0.1.0-firetv.apk` with a sideloading app
   (Downloader) or `adb install -r Nookstead-Player-0.1.0-firetv.apk`.
   It is not on the Amazon Appstore yet.
2. Launch **Nookstead Player**. Enter the desktop address and the 6-digit code
   shown in the desktop's **Sync → Show pairing code** dialog (or scan the QR
   with a phone and open the `nookstead://` link).
3. Browse the library with the D-pad; tap OK/Select to play, or open the
   channel details to rename, categorize or delete.
4. Fire TV updates are installed manually from newer release APKs.

### Firefox for Android capture extension (optional)

Source lives in [`firefox-capture/`](firefox-capture/) — the **Nookstead
Stream Capture** extension forwards media URLs discovered in Firefox for
Android to the phone app over `127.0.0.1:47615` (enable **Browser bridge** in
the phone's Settings first). It is not yet published on addons.mozilla.org;
load it with `web-ext run --target firefox-android` or as a temporary add-on.
The desktop extension is the separate **Stream URL Extractor** add-on:
<https://addons.mozilla.org/en-US/firefox/addon/stream-url-extractor/>.

## How sync works

All apps use the same schema and merge rules (last-write-wins per field,
tombstones for deletes, 500-channel cap, custom categories/flags preserved):

- **LAN (default when paired):** the desktop runs a token-protected listener
  on port `47616`; pairing issues each device its own token. Phone/TV pull and
  push directly over your local network. The desktop's update endpoints are
  public but only serve `android.json` and the APK.
- **File export/import:** Settings → File transfer on phone/TV; JSON import
  and export on desktop. Works offline and across networks.
- **Cloud (optional, off by default):** enter your own Supabase project URL,
  anon key and account in Settings. Nothing is sent until you sign in.
- **Health** (live/expired/restricted checks) is device-local and never
  synced. Expired/restricted channels can be deleted with the dedicated
  actions in the library toolbar; channels expired for 7 days in a row are
  tombstoned automatically.

## Privacy and authorized use

Read [PRIVACY.md](PRIVACY.md). In short: no analytics, telemetry, or remote
code; saved libraries, pairing tokens and settings stay on your devices;
update checks contact the configured feed (default: this repository's GitHub
Releases) only when you press **Check for updates**; optional cloud sync
contacts only the Supabase project you configure.

**Authorized use only.** Nookstead Player is a neutral media inspection and
playback tool. It does not circumvent DRM, paywalls, or geo-restrictions, and
does not generate tokens. Only use it with content you own or are authorized
to access. Not legal advice.

## Source layout

| Folder | Contents |
|---|---|
| [`desktop/`](desktop/) | Windows desktop app (Electron + electron-updater; tests in `test/`) |
| [`android/`](android/) | Shared `:core` sync engine plus `:mobile` and `:tv` Compose apps |
| [`firefox-capture/`](firefox-capture/) | Firefox for Android capture extension |

### Build from source

Desktop (Node.js 18+):

```bash
cd desktop
npm ci
npm test
npm start          # run unpackaged
npm run dist       # build NSIS installer into dist/
```

Android (JDK 17+, Android SDK 36):

```bash
cd android
./gradlew :core:testDebugUnitTest :mobile:assembleRelease :tv:assembleRelease
```

Release signing uses `android/keystore.properties` (not committed). See
[`android/README.md`](android/README.md) and [`desktop/README.md`](desktop/README.md)
for details.

## Current store status

- **Desktop:** distributed here on GitHub Releases (unsigned installer).
- **Android phone:** signed APK here and AAB ready for Google Play; Play
  Console listing is not published yet.
- **Fire TV:** distributed here on GitHub Releases as a signed sideload
  APK (`Nookstead-Player-0.1.0-firetv.apk`); the AAB is also ready. Amazon
  Appstore submission is blocked pending Amazon developer identity
  verification, so no store listing yet.
- **Firefox extension (Stream URL Extractor):** listed on addons.mozilla.org
  (1.4.1). The Android capture extension is not listed yet.

## Support

Open an issue on GitHub:
<https://github.com/vtuli8709/nookstead-player/issues>. Include app version,
platform, and steps to reproduce. Do not attach personal library exports or
tokens.
