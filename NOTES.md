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
- Playlist architecture (added 2026-12-19, version 1.0.5): one `DownloadJob` per playlist
  entry sharing `playlistId` / `playlistTitle` / `playlistIndex` / `playlistCount`;
  `Downloads.enqueuePlaylist(...)` adds the batch atomically; each entry keeps its own retry
  ladder, offline parking, backoff, self-heal, progress, `.part` resume and failure isolation.
  Home screen groups entries into one `PlaylistCard`; one summary notification per playlist.
  Filenames get a zero-padded playlist prefix (`01 - Title.ext` for 2 items, `001 - ...` for
  100+). Probe always uses `--flat-playlist` (182-entry YouTube playlist: 3.2 s / 232 KB vs
  241.9 s / 54 MB before) and `--no-playlist` unless `forcePlaylist=true` (`--yes-playlist`).
  a `watch?v=...&list=...` link shared on its own probes the single video normally and the
  playlist in parallel, offering both choices ("Or download the whole playlist"); the paste box
  probes the single video only. Pure-playlist URLs never fall back to one plain job.
- Reliability fixes shipped in 1.0.5: worker ownership (`ownsJob`, `mutateOwned`,
  `mutateIfLive`) so a paused/detached worker cannot overwrite WAITING/CANCELLED; lazy
  register-then-start under `queueLock`; unique yt-dlp process id per worker run
  (`"$id:${UUID.randomUUID()}"`) in `activeProcesses`; cancel/pause kill processes and set
  terminal state under `queueLock`; work dirs cleaned in worker `finally` under `queueLock`;
  lock order `notifyLock` -> `queueLock`; playlist finish notification and Retry/Remove/Clear
  serialized under `notifyLock`; `clearFinished()` keeps terminal entries of active playlists;
  photo fallback only on confirmed photo posts (`warnings` check); playlist-like URLs excluded
  from the "Save pictures instead" escape hatch; share sheet stays up with "Starting..." while
  enqueue/follow-up probe completes.

## Device facts (verified over adb)
- S25: `SM-S931B` (pa1q), Android 17 / API 37, serial `RFCY80LWG7V`, bootloader green (unrooted).
  Wireless debugging mDNS instance `adb-RFCY80LWG7V-HJmsCN._adb-tls-connect._tcp` (endpoint moved
  to `192.168.1.201:33149` on 2026-12-19 after the phone reconnected). Keep wireless debugging on.
- MediaGrab originally installed: v1.0 (code 1), byte-identical to root `MediaGrab.apk`
  (SHA-256 81126BBB...D4D), signed CN=MediaGrab cert 6abdb8da...
- Currently installed on S25: **v1.0.5 (code 5)**, built locally 2026-12-19
  (`assembleRelease -PappVersionCode=5 -PappVersionName=1.0.5`) and installed via `adb install -r`.
  Because it was built without UPDATE_TOKEN its updater reports "not configured" and does not
  poll GitHub. Root `MediaGrab.apk` was not touched.
- Pre-existing media untouched. On-device test media was deleted through MediaStore after
  verification; `/sdcard/Movies/MediaGrab` 96 files, `/sdcard/Music/MediaGrab` 67 files,
  `/sdcard/Pictures/MediaGrab` 17 files (identical lists before and after), app work dir empty.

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
- 2026-12-18: `.gradlew.bat --console=plain assembleRelease lintRelease` -> BUILD SUCCESSFUL,
  0 errors, 9 pre-existing warnings. CI run 50201869005 succeeded -> release v1.0.4 (code 4);
  update.json sha256 matches downloaded APK; signature CN=MediaGrab digest 6abdb8da...1124.
  Repo is private (anonymous API/asset access 404); no secrets tracked by git.
- 2026-12-19 local: `.\gradlew.bat --console=plain assembleRelease testReleaseUnitTest
  lintRelease -PappVersionCode=5 -PappVersionName=1.0.5` -> BUILD SUCCESSFUL; **22 unit tests,
  0 failures, 0 errors** (`UrlsTest` 5, `FailuresTest` 5, `MediaInfoTest` 8, `YtDlpEngineTest`
  4); lint 0 errors, 10 pre-existing version-only warnings; APK 106,401,317 bytes.
- Local yt-dlp 2026.07.04 probes: flat probe timings as above; Instagram photo-post warning
  confirmed (`There is no video in this post`); SoundCloud set (`MECHANICALS | Demos`, 2 tracks)
  flat entries have blank titles and use the placeholder-title path.
- 2026-12-19 on-device (S25, v1.0.5):
  - Share → YouTube 2-video playlist (`PLpl4aJ3zxvDVeIU2wbuh_QDjScgWOA5Ey`) → Video:
    sheet showed "Download the whole playlist · 2 items"; toast "Downloading playlist
    (2 items)..."; both files saved (`01 - ...mp4`, `02 - ...mp4`, 36.7 MB + 43.3 MB),
    MediaStore durations 188.6 s / 221.0 s; home card "Playlist · 2 items · 2 of 2 saved"
    with Open / Share all; summary notification posted; work dir empty afterwards.
  - Share → SoundCloud set (`boom-library/sets/mechanicals`) → Audio: sheet showed playlist
    2 items; both tracks saved (`01 - ...m4a`, `02 - ...m4a`, ~1.8 MB each; ffprobe 65.2 s,
    valid M4A); MediaStore durations 65.2 s / 63.7 s; live home card progressed from
    "0 of 2 saved · item 1: Starting" to "2 of 2 saved"; notification "Playlist saved"
    "MECHANICALS | Demos · 2 of 2 items saved to MediaGrab".
  - Share → `watch?v=CBJtzEKetBM&list=PLpl4aJ3zxvDVeIU2wbuh_QDjScgWOA5Ey`: sheet showed single
    video choices (Video up to 768p, Audio M4A) plus "Or download the whole playlist" card
    (Video / Audio M4A); cancelled without downloading.
  - Process kill + restart restored both playlist cards from `queue.json` (the queue held 204
    jobs in total, including older history entries; the app log reported `restored 204 job(s)`).
  - All test media (2 mp4, 8 m4a from repeated runs) deleted via MediaStore content delete;
    file lists and MediaStore queries verified clean; app queue cleared via "Clear finished";
    `$env:TEMP\mgtest` deleted.
- Reviewer subagent reviewed the change set through four rounds; all Critical/Important findings
  fixed. Rounds 1-3: unreadable-playlist photo fallback, notify race, cancel work-dir cleanup,
  toast wording, sheet-dismiss/enqueue race, ownership/process-registration/placeholder-title
  fixes. Round 4 found 1 Important (Retry vs Cancel race leaving a job QUEUED: worker
  registration and QUEUED state now share one critical section) and minor hardening (Cancel
  reads pre-update state inside the lock; removing a single active playlist entry still posts
  the saved summary; live `busy.value` double-tap guard; share serial moved process-wide;
  follow-up probe now has a process id and is cancelled on a new share; `configChanges` keeps
  the sheet alive across rotation; docs wording aligned with behaviour) - all fixed and
  rebuilt/tested/linted.
- After round-4 fixes: `assembleRelease testReleaseUnitTest lintRelease -PappVersionCode=5
  -PappVersionName=1.0.5` -> BUILD SUCCESSFUL, 22 tests / 0 failures, lint 0 errors, APK
  106,402,469 bytes; installed on S25 (`adb install -r`), share sheet probed the SoundCloud
  playlist and showed "Download the whole playlist - 2 items", Cancel returned to the
  previous app, file counts unchanged (67/96/17), work dir empty. `testReleaseUnitTest` was
  also added to the CI release workflow.
- NOT VERIFIED on device: auto-update end to end (no token-bearing build); playlist
  cancellation/retry mid-run and mixed-image-host carousel on a playlist were covered by code
  review/unit tests only, not tapped through on the phone.

## Known residual risks (accepted / documented)
- 15-min WorkManager window may cut off a very slow 90 MB download (no resume; next check
  restarts). Updates download over metered networks too.
- Token is extractable from the APK by design (read-only for this repo only).
- Android's background-activity-launch rules: if the system drops the installer-confirm launch
  without throwing, the updater shows no error until the next attempt. Not observed in testing
  yet (not device-verified).
- Playlists have no per-entry picker; playlist entries are probed flat, so there is no
  per-entry quality floor (each entry takes the best first working client offers, still
  respecting the resolution cap). Very long playlists can hit Android's six-hour background
  cap and resume when the app is opened.
- During one on-device run the home screen did not visibly refresh with the new playlist card
  until the app was force-stopped/restarted; the same flow then updated live repeatedly when
  retested (and persisted correctly in all runs). Root cause was not reproduced; watch for it.
