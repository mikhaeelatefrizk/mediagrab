# NOTES — MediaGrab (private GitHub repo + self-update)

## Decisions
- Private repo: `mikhaeelatefrizk/mediagrab` (main branch).
- CI: GitHub Actions (`.github/workflows/release.yml`) on every push to `main` (and manual
  dispatch; commits with `[skip ci]` in the message are skipped) builds + lints, signs with the
  existing release key (kept in repo secrets), bumps versionCode = run_number + 1
  (name `1.0.<code>`), publishes a GitHub Release with the APK and `update.json`.
- In-app updater (`update/AppUpdater.kt`, `UpdateWorker.kt`, `UpdateInstallActivity.kt`,
  `InstallResultReceiver.kt`):
  - WorkManager periodic check every 15 min with network constraint, plus a throttled on-launch
    one-off (5 min gap). Checks are serialized with a Mutex (worker / launch / manual tap never
    overlap). Skips while a media download is active (`Result.retry()`).
  - GitHub API `releases/latest` with a fine-grained read token embedded at build time from the
    repo secret `UPDATE_TOKEN` (user's explicit choice; anyone with the APK can read releases).
    If the secret is absent the release still builds, and its updater reports "not configured".
  - Verifies SHA-256 + size from `update.json`, package name, versionCode, and that the APK
    signing cert equals the installed app's cert before installing.
  - Install through PackageInstaller session (system confirmation sheet; S25 is not rooted).
    Requires one-time "Install unknown apps" permission; the app opens that Settings page once
    per version and re-prompts on return via MainActivity.onResume. APK copy runs on IO.
  - Auto-prompt only while MainActivity is RESUMED (repeatOnLifecycle), once per version,
    never during an active download; "update ready" notification posted once per version.
- Repo secrets configured: KEYSTORE_BASE64, KEYSTORE_STORE_PASSWORD, KEYSTORE_KEY_ALIAS,
  KEYSTORE_KEY_PASSWORD. **UPDATE_TOKEN not set yet** (user chose "Skip self-update for now",
  2026-12-18).

## Device facts (verified over adb)
- S25: `SM-S931B` (pa1q), Android 17 / API 37, serial `RFCY80LWG7V`, bootloader green (unrooted).
  Wireless debugging at 192.168.1.202; mDNS instance `adb-RFCY80LWG7V-HJmsCN._adb-tls-connect._tcp`.
  Paired from PC on 2026-12-18; keep the phone's wireless debugging on.
- MediaGrab originally installed: v1.0 (code 1), byte-identical to root `MediaGrab.apk`
  (SHA-256 81126BBB...D4D), signed CN=MediaGrab cert 6abdb8da...
- Currently installed on S25: v1.0.4 (code 4), installed via adb 2026-12-18. Launches cleanly
  (process alive, no crash in logcat). Because it was built without UPDATE_TOKEN its updater
  reports "not configured" and does not poll GitHub.

## How to finish auto-update (when ready)
1. Create a fine-grained PAT: https://github.com/settings/personal-access-tokens/new
   Repository access: Only select repositories -> mikhaeelatefrizk/mediagrab;
   Repository permissions -> Contents: Read-only; choose an expiry.
2. Set it as repo secret `UPDATE_TOKEN`:
   `gh secret set UPDATE_TOKEN -R mikhaeelatefrizk/mediagrab`
   (or GitHub repo Settings -> Secrets and variables -> Actions -> New repository secret).
3. Push any commit (or `gh workflow run Release -R mikhaeelatefrizk/mediagrab`) -> CI publishes a
   token-bearing release.
4. Install that release once on the S25 via adb (or have the updater do it once a token build
   is installed). Grant "Install unknown apps" for MediaGrab when prompted
   (`adb shell appops set com.mikhaeel.mediagrab REQUEST_INSTALL_PACKAGES allow` also works).
5. Push another change (or re-run) -> the phone's periodic worker downloads, verifies and pops
   the system install confirmation; tap Install.
NOT VERIFIED end to end on device yet because no token-bearing release has been installed.

## Verification so far
- Local: `.gradlew.bat --console=plain assembleRelease lintRelease` -> BUILD SUCCESSFUL,
  0 errors, 9 pre-existing warnings.
- CI run 50201869005 succeeded -> release v1.0.4 (versionCode 4); update.json sha256 matches
  downloaded APK; signature CN=MediaGrab digest 6abdb8da...1124 (same cert as original).
- v1.0.4 installed on S25 via `adb install -r`, launched, process alive, no FATAL/AndroidRuntime
  or updater errors in logcat (screen was locked, so no visual UI check of Settings).
- Repo is private: anonymous API/asset access returns 404. No secrets tracked by git.
- Reviewer subagent reviewed the change set twice; all Critical/Important findings fixed.

## Known residual risks (accepted / documented)
- 15-min WorkManager window may cut off a very slow 90 MB download (no resume; next check
  restarts). Updates download over metered networks too.
- Token is extractable from the APK by design (read-only for this repo only).
- Android's background-activity-launch rules: if the system drops the installer-confirm launch
  without throwing, the updater shows no error until the next attempt. Not observed in testing
  yet (not device-verified).
