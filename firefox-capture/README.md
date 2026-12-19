# Nookstead Stream Capture (Firefox for Android)

A small Firefox-Android add-on that watches the pages you browse for media
streams and sends them to **Nookstead Player** on the same phone through its
loopback bridge (`http://127.0.0.1:47615`). Nothing leaves the phone.

This mirrors the desktop extension's job, but uses the HTTP bridge instead of
native messaging, because Firefox for Android does not support native
messaging.

## How it fits together

```
Firefox for Android  --webRequest-->  background.js
                                          |  POST /streams (JSON)
                                          v
Nookstead Player (phone)  <-- 127.0.0.1:47615 bridge (foreground service)
                                          |
                                          v
                                   saved channel library
```

The phone app must be running with **Settings → Browser bridge: ON** (a
foreground notification stays up while it runs). The bridge only listens on
loopback, so other devices on the Wi-Fi cannot reach it.

## Protocol (same as the desktop app's bridge)

| Route | Purpose |
|---|---|
| `GET /ping` | health probe, returns `ok` |
| `GET /status` | app name, version, saved count, last seen |
| `GET /library` | saved streams (url, title, category, health) |
| `POST /stream` | one captured stream |
| `POST /streams` | `{streams: [...]}` batch (max 300) |
| `POST /focus` | bring the app to the front |

CORS headers are only returned for extension origins (`moz-extension://…`).

## Installing on the phone

Firefox for Android only installs signed add-ons from AMO, or temporary ones
from a debug build:

1. **Firefox Nightly (easiest for testing)**
   - Install Firefox Nightly on the phone.
   - Open `about:debugging` → This Firefox → Load Temporary Add-on.
   - Pick `manifest.json` from this folder (copy the folder to the phone or use
     a file manager).
2. **Firefox Beta/stable**
   - Settings → About Firefox → tap the logo 5 times to enable the Debug menu.
   - Debug menu → "Install extension from file" (available on recent versions),
     or publish it to AMO as an unlisted add-on with `web-ext sign` and install
     it from the collection.

## Updating the extension

- **AMO (listed or unlisted/signed)**: Firefox checks AMO automatically and
  updates the add-on in the background. Publish a new version to AMO; no app
  update is needed. Unlisted builds are installable only via their AMO link
  (e.g. for a private test group).
- **Temporary add-on (about:debugging)**: Firefox never updates temporary
  add-ons; reload the updated `manifest.json` from `about:debugging`.
- **Self-hosted (optional)**: add `browser_specific_settings.gecko.update_url`
  to `manifest.json`, host a signed `.xpi` plus an `updates.json` file on the
  same server, and Firefox will poll it like AMO. The add-on must be signed by
  Mozilla (`web-ext sign`) for Firefox for Android to install updates. The
  phone app's own update path (Settings → App update) does not involve the
  extension.

## Using it

1. In Nookstead Player: Settings → **Browser bridge: ON**.
2. Browse to a page playing a stream in Firefox.
3. The stream shows up in the app's library (and syncs to the desktop and TV
   if they are paired).

## Notes

- Segment requests (`.ts`, `.m4s`, …) are ignored; only playlists, manifests
  and media files are sent.
- Each URL is sent once per browser session.
- If the app is not running, captures are quietly dropped; the next request
  for the same URL is captured again.
