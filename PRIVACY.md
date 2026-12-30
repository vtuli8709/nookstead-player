# Privacy

**Nookstead Player** (Windows desktop, Android phone, Android TV / Fire TV,
and the optional Firefox for Android capture extension) keeps your library and
activity on your devices.

## What is stored on your device

- **Channel library:** saved stream URLs, channel names/titles, categories,
  custom flags, tombstones (deleted-channel markers) and health status.
- **Pairing and sync data:** desktop address, per-device sync tokens, device
  name, and the last-sync bookkeeping needed to merge changes.
- **Settings:** device name, browser-bridge toggle, update source URL, optional
  cloud endpoint/session token if you sign in.
- **Desktop capture profile (optional):** only if you choose **Visible
  capture**; stored under the desktop app's user-data folder until you press
  **Clear capture login**.
- **Downloaded updates:** saved in the app cache until installed or cleared.
- **Browser tabs (phone):** private tabs are not written to history, the tab
  restore list or the last-page preference. While a private tab is in front,
  WebView cookies are rejected globally and other tab WebViews are unloaded;
  the private page itself is destroyed before cookies are re-enabled, so no
  page keeps running in the background. Downloads started from a private tab
  never read or send the shared cookie jar. Other site storage (localStorage,
  IndexedDB, cache) uses the shared WebView profile and is removed only by
  **Clear browsing data**.

Uninstalling an app or clearing its data removes this local information.

## What leaves your device

- **Media playback:** the player connects directly to the stream source (and
  segment) servers you ask it to play. Captured request headers for that
  stream are sent only to its source, never to Nookstead.
- **LAN sync:** only when you pair a desktop and phone/TV on your own network;
  library data and pairing credentials are sent directly between your devices
  over LAN. The desktop listener is protected by per-device tokens.
- **Browser bridge (desktop and phone):** a localhost-only listener on port
  `47615` accepts requests only from browser-extension origins and forwards
  captured stream URLs between the browser extension and the app.
- **Cloud sync (optional, off by default):** only after you enter your own
  Supabase project URL, anon key and account and choose to sync. Data goes only
  to your Supabase project; Nookstead has no cloud service of its own.
- **Update checks (only when you press Check for updates):** the app requests
  `latest.yml` / `android.json` and the installer/APK from the configured
  update source. The default source is this repository's GitHub Releases
  (`github.com/vtuli8709/nookstead-player`), which is subject to GitHub's
  privacy policy.

## What is never collected

- No analytics, telemetry, crash reporting, advertising, tracking, or vendor
  accounts.
- No remote code is loaded. Update downloads are installer/APK packages that
  you explicitly confirm (Android always shows the system installer and Play
  Protect; desktop NSIS updates are verified against the SHA-512 checksum in
  the update manifest).
- Cookie and Authorization header values are redacted in the UI, are not
  stored in the saved library, and are never logged.
- The camera permission on Android is used only on-device for scanning pairing
  QR codes. No photos or video are recorded or uploaded.
- Health checks (live/expired/restricted) are device-local and never synced.

## Data removal

- Remove channels in the app; deletions propagate as tombstones when synced.
- Desktop: delete `%APPDATA%\stream-url-extractor-app` after quitting the app.
- Android phone/TV: clear app storage in Android settings or uninstall.
- Optional cloud: delete your row in your own Supabase project and sign out.

## Authorized use

Nookstead Player is a neutral media inspection and playback tool for content
you own or are authorized to access. It does not bypass DRM, paywalls, or
geo-restrictions and does not generate access tokens. This notice is not legal
advice.
