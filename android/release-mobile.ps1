param(
  [string]$RepoPath = (Split-Path -Parent $PSScriptRoot),
  [switch]$Publish,
  [switch]$SkipTests,
  [string]$CertSha256 = ''
)

# Builds, verifies and stages a release-signed, non-debuggable phone APK.
# See RELEASE_SIGNING.md. Debug builds are for local testing only and must
# never be attached to a public release.

$ErrorActionPreference = 'Stop'
$androidDir = Join-Path $RepoPath 'android'
$mobileDir = Join-Path $androidDir 'mobile'

$env:JAVA_HOME = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { 'C:\Program Files\Android\Android Studio\jbr' }
if (-not $env:ANDROID_HOME) {
  $localProps = Join-Path $androidDir 'local.properties'
  if (Test-Path $localProps) {
    $m = Select-String -Path $localProps -Pattern '^sdk\.dir=(.+)$' | Select-Object -First 1
    if ($m) { $env:ANDROID_HOME = $m.Matches[0].Groups[1].Value.Trim().Replace('\\', '\') }
  }
  if (-not $env:ANDROID_HOME) { $env:ANDROID_HOME = 'C:\Users\vtuli\AppData\Local\Android\Sdk' }
}

function Fail([string]$Message) {
  Write-Host "ERROR: $Message" -ForegroundColor Red
  exit 1
}

# --- 1. Release keystore must be configured ------------------------------
$propsFile = Join-Path $androidDir 'keystore.properties'
if (-not (Test-Path $propsFile)) {
  Fail ("Android release signing is not configured (android/keystore.properties is missing). " +
    "See android/RELEASE_SIGNING.md. This script refuses to build a debug/unsigned release.")
}
$props = @{}
Get-Content $propsFile | ForEach-Object {
  $line = $_.Trim()
  if ($line -and -not $line.StartsWith('#') -and -not $line.StartsWith('!') -and $line.Contains('=')) {
    $k, $v = $line -split '=', 2
    $props[$k.Trim()] = $v.Trim()
  }
}
foreach ($key in @('storeFile', 'storePassword', 'keyAlias', 'keyPassword')) {
  if (-not $props[$key]) { Fail "android/keystore.properties is missing $key (see android/RELEASE_SIGNING.md)." }
}
$storePath = $props['storeFile']
if (-not [System.IO.Path]::IsPathRooted($storePath)) { $storePath = Join-Path $androidDir $storePath }
if (-not (Test-Path $storePath)) { Fail "Release keystore not found: $storePath" }
if (-not $CertSha256 -and $props['certSha256']) { $CertSha256 = $props['certSha256'] }
$expectedSha = ($CertSha256 -replace '[:\s]', '').ToLowerInvariant()

# --- 2. Versions must agree ------------------------------------------------
$appState = Get-Content (Join-Path $mobileDir 'src\main\kotlin\com\vtuli8709\nookstead\mobile\AppState.kt') -Raw
$gradle = Get-Content (Join-Path $mobileDir 'build.gradle.kts') -Raw
$appVersion = [regex]::Match($appState, 'APP_VERSION\s*=\s*"([^"]+)"').Groups[1].Value
$gradleVersion = [regex]::Match($gradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
$versionCode = [regex]::Match($gradle, 'versionCode\s*=\s*(\d+)').Groups[1].Value
if (-not $appVersion -or $appVersion -ne $gradleVersion) {
  Fail "APP_VERSION ($appVersion) and mobile versionName ($gradleVersion) do not match."
}
if (-not $versionCode) { Fail 'Could not read versionCode from mobile/build.gradle.kts.' }
Write-Host "Building Nookstead Player mobile $appVersion (versionCode $versionCode) ..."

# --- 3. Tests + release build ---------------------------------------------
$tasks = @()
if (-not $SkipTests) { $tasks += ':core:test', ':mobile:testDebugUnitTest' }
$tasks += ':mobile:assembleRelease'
Push-Location $androidDir
try {
  $gradleArgs = $tasks + @('--console=plain')
  & .\gradlew.bat @gradleArgs
  if ($LASTEXITCODE -ne 0) { Fail "Gradle failed ($($tasks -join ' '))." }
} finally {
  Pop-Location
}

$apk = Join-Path $mobileDir 'build\outputs\apk\release\mobile-release.apk'
if (-not (Test-Path $apk)) {
  $unsigned = Join-Path $mobileDir 'build\outputs\apk\release\mobile-release-unsigned.apk'
  if (Test-Path $unsigned) { Fail 'Only an unsigned release APK was produced; check keystore.properties.' }
  Fail "Release APK not found at $apk"
}

# --- 4. Verify the artifact (not debuggable, release-signed) -------------
$buildTools = Join-Path $env:ANDROID_HOME 'build-tools'
$aapt2 = Get-ChildItem $buildTools -Directory -ErrorAction SilentlyContinue |
  Sort-Object Name -Descending |
  ForEach-Object { Join-Path $_.FullName 'aapt2.exe' } |
  Where-Object { Test-Path $_ } | Select-Object -First 1
$apksigner = Get-ChildItem $buildTools -Directory -ErrorAction SilentlyContinue |
  Sort-Object Name -Descending |
  ForEach-Object { Join-Path $_.FullName 'apksigner.bat' } |
  Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $aapt2 -or -not $apksigner) { Fail 'Android build-tools (aapt2/apksigner) not found.' }

$badging = (& $aapt2 dump badging $apk 2>$null | Out-String)
if ($badging -notmatch "package: name='com\.vtuli8709\.nookstead\.mobile'") { Fail 'APK package name mismatch.' }
if ($badging -notmatch "versionCode='$versionCode'") { Fail 'APK versionCode mismatch.' }
if ($badging -notmatch "versionName='$([regex]::Escape($appVersion))'") { Fail 'APK versionName mismatch.' }
if ($badging -match 'application-debuggable') { Fail 'APK is debuggable; public releases must be non-debuggable.' }

$signOut = (& cmd.exe /c "`"$apksigner`" verify --verbose --print-certs `"$apk`" 2>&1" | Out-String)
if ($LASTEXITCODE -ne 0 -or $signOut -notmatch '(?m)^Verifies\s*$') { Fail "APK signature verification failed:`n$signOut" }
$dn = [regex]::Match($signOut, 'certificate DN: (.+)').Groups[1].Value.Trim()
if ($dn -match 'Android Debug') { Fail "APK is signed with the Android debug key ($dn); refusing to stage." }
$actualSha = ([regex]::Match($signOut, 'certificate SHA-256 digest: ([0-9a-fA-F:]+)').Groups[1].Value -replace ':', '').ToLowerInvariant()
if ($expectedSha -and $actualSha -ne $expectedSha) {
  Fail "APK signer SHA-256 $actualSha does not match expected $expectedSha."
}
Write-Host "Verified: non-debuggable, signed by $dn (SHA-256 $actualSha)."

# --- 5. Stage APK + update manifest --------------------------------------
$outDir = Join-Path $RepoPath "dist\mobile-$appVersion"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
$stagedApk = Join-Path $outDir "nookstead-player-$appVersion.apk"
Copy-Item $apk $stagedApk -Force
$apkSha = (Get-FileHash $stagedApk -Algorithm SHA256).Hash.ToLowerInvariant()

$tag = "mobile-v$appVersion"
$apkUrl = "https://github.com/vtuli8709/nookstead-player/releases/download/$tag/nookstead-player-$appVersion.apk"
$changelog = Join-Path $RepoPath "fastlane\metadata\android\en-US\changelogs\$versionCode.txt"
$notes = if (Test-Path $changelog) {
  ((Get-Content $changelog) | Where-Object { $_.Trim() -and $_.Trim() -ne $appVersion }) -join ' '
} else {
  "Nookstead Player mobile $appVersion"
}
$manifest = [ordered]@{ apk = $apkUrl; version = $appVersion; notes = $notes } | ConvertTo-Json -Compress
$manifestPath = Join-Path $outDir 'android.json'
[System.IO.File]::WriteAllText($manifestPath, $manifest, (New-Object System.Text.UTF8Encoding($false)))
$sumsPath = Join-Path $outDir 'SHA256SUMS.txt'
$sumLine = "$apkSha  nookstead-player-$appVersion.apk`n$((Get-FileHash $manifestPath -Algorithm SHA256).Hash.ToLowerInvariant())  android.json`n"
[System.IO.File]::WriteAllText($sumsPath, $sumLine, (New-Object System.Text.UTF8Encoding($false)))

Write-Host "Staged in $outDir"
Write-Host "  nookstead-player-$appVersion.apk  sha256=$apkSha"
Write-Host "  android.json"

if ($Publish) {
  $dirty = (& git -C $RepoPath status --porcelain 2>&1 | Out-String).Trim()
  if ($dirty) { Fail "Working tree is not clean; commit the release first.`n$dirty" }
  & cmd.exe /c "gh release view $tag --repo vtuli8709/nookstead-player >NUL 2>&1"
  if ($LASTEXITCODE -eq 0) { Fail "Release $tag already exists." }
  $notesFile = Join-Path $outDir 'release-notes.md'
  Set-Content -Path $notesFile -Value $notes -Encoding UTF8
  & git -C $RepoPath tag $tag
  if ($LASTEXITCODE -ne 0) { Fail "Could not create tag $tag." }
  & git -C $RepoPath push origin $tag
  if ($LASTEXITCODE -ne 0) { Fail "Could not push tag $tag." }
  & cmd.exe /c "gh release create $tag `"$stagedApk`" `"$manifestPath`" --repo vtuli8709/nookstead-player --title `"Nookstead Player mobile v$appVersion`" --notes-file `"$notesFile`""
  if ($LASTEXITCODE -ne 0) { Fail "gh release create failed." }
  Write-Host "Published release $tag."
}
