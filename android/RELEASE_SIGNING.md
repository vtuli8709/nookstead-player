# Android release signing and migration plan

Status: 2026-12-29

- **0.2.5 is the first durable release-signed phone build** (non-debuggable).
  It uses a new key created for this purpose:
  - Keystore: `~/.nookstead/nookstead-release-0.2.5.keystore` (PKCS12, RSA 4096,
    10000-day validity, alias `nookstead`)
  - Certificate: `CN=Nookstead Player, OU=Mobile, O=Nookstead, L=Akron, ST=Ohio, C=US`
  - SHA-256: `b53d71f3d0227f7f9d39bcb4c06acb386976884f3742ad4589a7c7d4256bbf82`
  - On the build machine the passwords live only in the gitignored
    `android/keystore.properties` and in
    `~/.nookstead/nookstead-release-0.2.5-CREDENTIALS.txt`. Back both up
    offline (password manager / encrypted copy). Never commit them.
- The published mobile **0.2.3 / 0.2.4** APKs were debug builds
  (`CN=Android Debug`, `android:debuggable=true`). They are testing builds
  only. Because they are signed with a different certificate than 0.2.5,
  they cannot update in place; section 3 applies to them.
- `~/.nookstead/nookstead-release.keystore` (the older keystore) still exists
  but its passwords and alias are unknown, so it is **not used**. Do not guess
  or brute-force the passwords.
- From 0.2.5 source onward, `:mobile:assembleRelease` / `:tv:assembleRelease`
  refuse to run unless a complete `android/keystore.properties` is present, and
  release builds force `isDebuggable = false`.

**Decision for 0.2.5: Option B below was chosen and completed** - a new durable
key was generated because the old keystore could not be opened and no
release-signed installs were known to exist. Use the `nookstead-release-0.2.5`
key for every later release, including 0.2.6 and beyond.

## 1. Choose the signing key

### Option A - recover the existing release key (preferred if release-signed installs exist)

Obtain the keystore password, key alias and key password from wherever they
were stored, then create `android/keystore.properties` (gitignored):

```properties
storeFile=C:/Users/<you>/.nookstead/nookstead-release.keystore
storePassword=<store password>
keyAlias=<alias>
keyPassword=<key password>
# Optional pin checked by release-mobile.ps1 (SHA-256 of the signing certificate)
certSha256=<64 hex chars, no colons>
```

Use this option if any user has an older **release-signed** install that must
be updatable in place. Debug-signed 0.2.3/0.2.4 installs still need the
one-time migration in section 3.

### Option B - create a new durable release key (if the old key/password is lost)

This is the only safe route if the existing keystore cannot be opened. Make a
long-lived RSA key once, outside the repository, and never reuse the debug key:

```powershell
keytool -genkeypair -v -keystore "$env:USERPROFILE\.nookstead\nookstead-release-0.2.5.keystore" `
  -alias nookstead -keyalg RSA -keysize 4096 -validity 10000 `
  -dname "CN=Nookstead Player, OU=Mobile, O=Nookstead, L=Akron, ST=Ohio, C=US"
```

Then write `android/keystore.properties` as above pointing at that keystore.

Back up the keystore file, passwords and certificate SHA-256 offline (password
manager + encrypted copy). Losing them means no future update can be installed
over existing releases. Once a build signed with this key is published, keep
using the same key for every later release. If Google Play distribution is used
later, enroll in Play App Signing and keep this as the upload key.

> Changing keys breaks in-place updates: Android refuses to update an installed
> app with an APK signed by a different certificate. A new key therefore
> requires every user to migrate once (section 3).

## 2. Build, verify and publish

```powershell
powershell -ExecutionPolicy Bypass -File android\release-mobile.ps1
```

The script:

1. requires `android/keystore.properties` and refuses to build a debug/unsigned
   release;
2. verifies `APP_VERSION`, `versionName` and `versionCode` agree;
3. runs `:core:test`, `:mobile:testDebugUnitTest` and `:mobile:assembleRelease`;
4. checks the APK with `aapt2` (package/version match, **not** `application-debuggable`);
5. verifies the signature with `apksigner` and refuses `CN=Android Debug` or a
   certificate SHA-256 that differs from the optional `certSha256` pin;
6. stages `dist/mobile-<version>/nookstead-player-<version>.apk`, `android.json`
   (absolute GitHub release asset URL) and `SHA256SUMS.txt`.

After committing the release and confirming the working tree is clean, publish:

```powershell
powershell -ExecutionPolicy Bypass -File android\release-mobile.ps1 -Publish
```

`-Publish` tags `mobile-v<version>` and creates the GitHub release with the
staged APK and `android.json`. Never attach `mobile-debug.apk` to a public
release. `deploy-ota.ps1` / `assembleDebug` are for local test installs only.

Release checklist:

- [ ] `versionCode`, `versionName` in `android/mobile/build.gradle.kts` and
      `APP_VERSION` in `AppState.kt` bumped together, changelog added under
      `fastlane/metadata/android/en-US/changelogs/`.
- [ ] `android/keystore.properties` present, correct (long-lived) key, backed up.
- [ ] `release-mobile.ps1` passes tests and verification.
- [ ] Commit, push and `-Publish`.
- [ ] Confirm the online feed returns the new `android.json` and APK with
      matching SHA-256.
- [ ] Test an in-app update from the previous **same-key** signed build.

The `mobile-v0.2.4` GitHub release and its `android.json` pointed at a debug
testing build. The signed 0.2.5 release supersedes it as the latest phone
release; do not publish another debug APK.

## 3. One-time migration for existing installs

Existing installs are either debug-signed (0.2.3 / 0.2.4) or signed with an
older release key that cannot be reproduced. Neither can update in place to a
build signed with a new key (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`).

1. **Export/sync first.** In the old app: Settings -> File transfer -> Export
   the library to a file outside the app, and/or sync it to the paired desktop
   or cloud account. Note that pairing tokens and app settings are not part of
   the library export and must be re-entered/re-paired.
2. **Uninstall the old build.** Use the system UI or
   `adb uninstall com.vtuli8709.nookstead.mobile`. The same `applicationId`
   with a different signing certificate cannot coexist or update over it.
3. **Install the signed release APK** (from the release assets or update feed).
4. **Import/re-pair.** Import the exported JSON (merges with the same rules),
   or pair/sign in and sync again. Verify the channel count.
5. Tablet/phone data is not recoverable after uninstall unless exported or
   synced first — never run `pm clear` or uninstall on a populated installation
   without doing this.

## 4. Test devices

Devices currently carrying the ADB-installed 0.2.4 debug test build need the
same export -> uninstall -> install signed release -> import flow once. After
that, in-app updates work only from builds signed with the same release key.
