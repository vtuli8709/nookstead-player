# Nookstead Stream Capture (Firefox for Android)

Small companion extension that watches Firefox for media stream URLs and sends
them to the Nookstead Player phone app running on the same device.

It reuses the desktop app's local bridge protocol (`/streams` on
`127.0.0.1:47615`), so the phone app's existing listener accepts them and the
library/sync engine handles the rest.

## Install

1. In the Nookstead phone app, open **Settings** and turn **Browser bridge: ON**.
2. Install this extension in Firefox for Android (temporary/debug install for
   now: `web-ext run --target=firefox-android` or sideload the folder).
3. Browse to a page that plays video. Detected HLS/DASH/media URLs are posted
   to the app and appear in the library.

## Notes

- Nothing leaves the phone: the bridge is loopback-only.
- The extension only forwards the stream URL and the page URL/title; headers and
  cookies stay in the browser.
- Authorized use only; no DRM/circumvention.

## Updating the extension

- **AMO (listed/signed):** submission is in progress on addons.mozilla.org
  (`nookstead-capture@vtuli8709`). Once approved/listed, Firefox handles
  extension updates automatically.
- **Temporary / debug install:** temporary add-ons are not auto-updated.
  Reload the updated folder (`about:debugging` / `web-ext run`).
- **Self-hosted (if ever used):** set
  `browser_specific_settings.gecko.update_url` to an HTTPS `updates.json` you
  host, and bump `version` in `manifest.json` for each signed XPI.