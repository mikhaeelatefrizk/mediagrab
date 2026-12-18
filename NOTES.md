# NOTES — MediaGrab (private GitHub repo + self-update)

## Decisions
- Private repo: `mikhaeelatefrizk/mediagrab` (created, main branch).
- CI: GitHub Actions on every push to `main` (and manual dispatch) builds + lints, signs with the
  existing release key (kept in repo secrets), bumps versionCode = run_number + 1
  (name `1.0.<code>`), publishes a GitHub Release with the APK and `update.json`.
- In-app updater (`update/AppUpdater.kt`, `UpdateWorker.kt`, `UpdateInstallActivity.kt`,
  `InstallResultReceiver.kt`):
  - WorkManager periodic check every 15 min with network constraint, plus a throttled on-launch
    one-off. Skips while a media download is active (`Result.retry()`).
  - GitHub API `releases/latest` with fine-grained read token embedded at build time from the
    repo secret `UPDATE_TOKEN` (user's explicit choice; anyone with the APK can read releases).
  - Verifies SHA-256 + size from `update.json`, package name, versionCode, and that the APK
    signing cert equals the installed app's cert before installing.
  - Install through PackageInstaller session (system confirmation sheet; S25 is not rooted).
    Requires one-time "Install unknown apps" permission; the app opens that Settings page.
  - Prompts automatically when the app is foregrounded; also posts an "update ready" notification.
- Repo secrets configured: KEYSTORE_BASE64, KEYSTORE_STORE_PASSWORD, KEYSTORE_KEY_ALIAS,
  KEYSTORE_KEY_PASSWORD. **UPDATE_TOKEN still to be added by user.**

## Device facts (verified over adb)
- S25: `SM-S931B` (pa1q), Android 17 / API 37, serial `RFCY80LWG7V`, bootloader green (unrooted).
  Wireless debugging at 192.168.1.202; mDNS instance `adb-RFCY80LWG7V-HJmsCN._adb-tls-connect._tcp`.
  Paired from PC on 2026-12-18 using pairing code; keep the phone's wireless debugging on.
- MediaGrab installed originally: v1.0 (code 1), byte-identical to root `MediaGrab.apk`
  (SHA-256 81126BBB...D4D), signed CN=MediaGrab cert 6abdb8da...
- Installed CI build v1.0.3 (code 3) via adb for a smoke test (no token in it yet).

## Open items
- User to create fine-grained PAT (Contents: Read on mikhaeelatefrizk/mediagrab only) →
  set secret UPDATE_TOKEN; re-run workflow; install that APK once on S25; then verify
  end-to-end update (publish next release → phone downloads → system prompt → install).
- Verify "Install unknown apps" permission grant on phone (appops / Settings toggle).
- The other phone on the LAN (Galaxy A52s 5G, 192.168.1.201:5555) was NOT touched.

## Verification
- Local: `.\gradlew.bat --console=plain assembleRelease lintRelease` → BUILD SUCCESSFUL,
  0 errors, 9 pre-existing warnings.
- CI run 50191989286 succeeded → release v1.0.3, APK signature verified (same cert), versionCode 3.
- Repo is private: anonymous API/asset access returns 404. No secrets tracked by git.
