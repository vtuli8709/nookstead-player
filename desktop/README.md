# Nookstead Player desktop

Windows desktop app built with Electron 33. It captures eligible media stream
URLs from pages you open (neutral network inspection, authorized use only),
keeps a local saved library, plays streams in-app (HLS via hls.js, DASH via
dash.js), serves a localhost bridge for browser extensions, syncs over LAN
with the phone and Fire TV apps, and updates itself via `electron-updater`.

## Run and test

```bash
npm ci
npm test        # schema checks + LAN sync checks
npm start       # run from source
npm run dist    # build NSIS installer into dist/ (uses --publish never)
```

## Update feed

`main.js` defaults the update URL to
`https://github.com/vtuli8709/nookstead-player/releases/latest/download/`.
`electron-builder` writes `latest.yml` and the installer; upload both (plus
the `.blockmap`) to a release. Users can override the feed URL in
**Sync → App update**; the value is stored in
`%APPDATA%\stream-url-extractor-app\update-settings.json`.

## Local data

`%APPDATA%\stream-url-extractor-app` holds `saved-streams.json`,
`paired-devices.json` and update settings. Capture uses throwaway in-memory
sessions; optional Visible capture keeps its own on-device profile until you
press **Clear capture login**.

## Privacy

See [`../PRIVACY.md`](../PRIVACY.md). No analytics, telemetry or remote code.
