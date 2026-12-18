# NOTES — MediaGrab (private GitHub repo + self-update)

## Decisions
- Private repo: `mikhaeelatefrizk/mediagrab` (created, main branch).
- CI: GitHub Actions on every push to `main` (and manual dispatch) builds + lints, signs with the
  existing release key (kept in repo secrets), bumps versionCode = run_number + 1
  (name `1.0.<code>`), publishes a GitHub Release with the APK and `update.json`.
- In-app updater (`update/AppUpdater.kt`, `UpdateWorker.kt`, `UpdateInstallActivity.kt`,
  `InstallResultReceiver.kt`):
  - WorkManager periodic check every 15 min with network constraint, plus a throttled on-launch
    one-off (5 min gap). Checks are serialized with a Mutex (worker / launch / manual tap never
    overlap). Skips while a media download is active (`Result.retry()`).
  - GitHub API `releases/latest` with a fine-grained read token embedded at build time from the
    repo secret `UPDATE_TOKEN` (user's explicit choice; anyone with the APK can read releases).
    CI fails fast if `UPDATE_TOKEN` is missing.
  - Verifies SHA-256 + size from `update.json`, package name, versionCode, and that the APK
    signing cert equals the installed app's cert before installing.
  - Install through PackageInstaller session (system confirmation sheet; S25 is not rooted).
    Requires one-time "Install unknown apps" permission; the app opens that Settings page once
    per version and re-prompts on return via MainActivity.onResume. APK copy runs on IO.
  - Prompts automatically when the app is foregrounded (once per version, never during an
    active download); also posts a single-alert "update ready" notification.
- Repo secrets configured: KEYSTORE_BASE64, KEYSTORE_STORE_PASSWORD, KEYSTORE_KEY_ALIAS,
  KEYSTORE_KEY_PASSWORD. **UPDATE_TOKEN still to be added by user** (workflow now refuses to
  build without it).

## Device facts (verified over adb)
- S25: `SM-S931B` (pa1q), Android 17 / API 37, serial `RFCY80LWG7V`, bootloader green (unrooted).
  Wireless debugging at 192.168.1.202; mDNS instance `adb-RFCY80LWG7V-HJmsCN._adb-tls-connect._tcp`.
  Paired from PC on 2026-12-18 using pairing code; keep the phone's wireless debugging on.
- MediaGrab installed originally: v1.0 (code 1), byte-identical to root `MediaGrab.apk`
  (SHA-256 81126BBB...D4D), signed CN=MediaGrab cert 6abdb8da...
- Installed CI build v1.0.3 (code 3) via adb for a smoke test (no token in it; it cannot
  self-update, `isConfigured == false`).

## Progress
- Local build + lint green after review fixes (`assembleRelease lintRelease`, 0 errors, 9
  pre-existing warnings). Local commits ahead of origin: hardening commit (serialized checks,
  stale-failure install flow, off-main install, CI guards). **Not pushed yet** because the
  workflow now fails fast on the missing UPDATE_TOKEN secret.
- Reviewer subagent findings addressed: C1 (stale Failed state / permission re-prompt / keep
  ReadyToInstall on transient failure), C2 (Mutex + tryLock, disabled button while busy),
  I1 (installPending on Dispatchers.IO), I2 (setOnlyAlertOnce), I3 (UPDATE_TOKEN guard),
  I4 (abandonSession on failure, receiver reports launch failure), I5 (promptedUpdateCode only
  after permission granted), M1 (.part cleanup + cancellation checks), M2 (Settings init guard
  in worker), M3 (README wording), M6 (idempotent release create), M7 (apksigner SDK fallback),
  M8 (--no-build-cache in CI), M10 (tools:targetApi=36), M13 (clearer API errors), M14 (README).

## Open items
- User to create fine-grained PAT (Contents: Read on mikhaeelatefrizk/mediagrab only) and set
  secret `UPDATE_TOKEN` (gh secret set UPDATE_TOKEN -R mikhaeelatefrizk/mediagrab, or GitHub
  Settings → Secrets → Actions).
- Then: push local commits → CI publishes new release → adb install that APK once on S25 →
  grant "Install unknown apps" → trigger next release → verify on-device update flow end to end.
- Known residual risks (accepted / documented): 15-min WorkManager window may cut off a very
  slow 90 MB download (no resume, next check restarts); updates download over metered networks;
  token is extractable from APK by design.

## Verification
- Local: `.gradlew.bat --console=plain assembleRelease lintRelease` → BUILD SUCCESSFUL,
  0 errors, 9 pre-existing warnings.
- CI run 50191989286 succeeded → release v1.0.3, APK signature verified (same cert), versionCode 3.
- Repo is private: anonymous API/asset access returns 404. No secrets tracked by git.
- On-device self-update: NOT YET VERIFIED (blocked on UPDATE_TOKEN).
