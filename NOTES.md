# NOTES — MediaGrab (public GitHub repo + self-update)

## Decisions
- The optional desktop inventory binds a known complete collection before transfer.
  Version 1 hashes the sorted sequence of raw receipt SHA-256 values and, separately,
  sorted file SHA-256 values each followed by the file size in eight big-endian bytes.
  Hashes use the 32-byte binary form and duplicate records remain repeated.
  Creation follows the final metadata pass and a full match. It uses exclusive
  creation and read-back outside both folders. Comparison checks the original
  inventory before and after scanning. Its canonical JSON checksum detects damage,
  but anyone able to replace the inventory can generate another. The unpinned
  command still checks only the supplied pairs and writes no files.
- Desktop collection verification is separate from the phone. `scripts/verify_receipts.py`
  accepts the three-field Android receipt (UTF-8 JSON, at most 4 KiB, positive signed
  64-bit size, lowercase digest, UTC date with 0, 3, 6 or 9 fractional digits). It
  streams files in 1 MiB blocks and retains metadata per entry. It compares directory
  snapshots and open file identities. On Windows, compare change times only within
  the same metadata API because handle and path timestamps can differ. Reopen each
  item for a final handle comparison. A same-size rewrite preserving modification time
  can leave a path snapshot unchanged while the handle reports a newer change time.
  The receipt read must also cover the exact recorded file length, even when a prefix
  alone would parse. These checks cannot guarantee an atomic snapshot. The report
  omits filenames and digests unless explicitly requested. Receipts remain unsigned.
  Run `python -B -m unittest discover -s scripts -p test_verify_receipts.py` for
  synthetic checks independent of Android storage, the document picker and devices.
- A job's output name is the requested label. Only an explicit file check asks the provider
  for the display name of that exact URI. This avoids adding a metadata query between a
  provider write and its durable checkpoint. Unavailable metadata cannot erase a byte match.
- JobStore reads old URI and filename arrays by original slot, keeping unaffected associations.
  Unequal array lengths leave names unknown. Incomplete records keep the invalid-count guard
  so removing a corrupt slot cannot authorize an automatic retry.
- **Save check receipt** is offered after matching bytes. Android's document picker requests
  local storage. The checked JSON includes only SHA-256, bytes and the device's UTC check
  time. Even provider-supplied filenames can contain private identifiers. Receipt success
  requires an exact read-back after close. A different URI can refer to an existing file.
  Receipt export requests a non-truncating `rw` handle and checks its position and size
  before writing. Nonempty or unseekable targets are refused. The provider must honor
  the requested mode. This cannot undo a picker replacing a file or prevent concurrent
  writes by another app. JVM tests use synthetic files, streams, labels and JSON.
  Actual picker behavior, device rotation and storage-provider naming still need device checks.
- Partial retries preserve saved destinations and receipts through fetch failures and
  cancellation. The explicit confirmation covers provider rereads for single and playlist
  retries. Restoring an interrupted job with outputs requires a fresh confirmation.
- SaveBatch checks the previous count when known, matches each receipt to one incoming
  file and rereads all earlier destinations before publishing anything. A cloud-backed
  folder can use data. Only incoming bytes that correspond to a previous success have
  a baseline. A successful retry cannot prove every source item stayed identical.
- A newly allocated URI already retained by this job is rejected before opening a write
  stream or entering cleanup. Before each provider write, the worker syncs and reads back
  a pending filename in the existing atomic queue. It checkpoints the saved receipt or a
  confirmed failure before continuing. Routine queue snapshots are captured inside the
  same write lock so an older pending write cannot replace a newer checkpoint.
- A write interrupted before its receipt was committed can leave an unverified file.
  An unresolved filename or uncertain cleanup blocks automatic and bulk retry.
  The individual card requires the user to check the original folder first. An uncertain
  file is never adopted based on its name, overwritten or deleted during recovery.
  Both the history limit and Clear finished protect recovery cards and their playlist
  siblings. Removing a card or playlist explicitly discards its recovery information.
  Starting a separate job does not reuse previous receipts.
- Retry tests use temporary synthetic files and fake provider callbacks. The Android
  queue serialization checks use synthetic URIs and JSON. Actual device storage,
  cloud provider behavior and abrupt process termination remain unverified.
- Pull requests to `main` use the read-only `verify-pr.yml` workflow to run
  `testReleaseUnitTest`, `lintRelease` and `compileDebugAndroidTestKotlin`. It does not
  sign or publish a release. Device tests remain separate.
- File checks record the final output stream in a single pass with a 64 KiB buffer. A separate,
  explicit check rereads the destination because storage providers can change or truncate data
  even after a successful write. Cloud providers may use the network for that read.
- Receipts are keyed by the existing destination URI in the private queue. They contain a
  byte count and SHA-256 only. Legacy jobs and malformed receipts stay unverified. A missing
  MediaStore publication or a partial set can no longer create a successful history entry.
  Past Saved flags are unchanged.
- Repo: `mikhaeelatefrizk/mediagrab` (main branch). Private through v1.0.6; made **public**
  on 2026-12-19 so the updater needs no token.
- CI: GitHub Actions (`.github/workflows/release.yml`) on every push to `main` (and manual
  dispatch; commits with `[skip ci]` in the message are skipped) builds + lints, signs with the
  existing release key (kept in repo secrets), bumps versionCode = run_number + 1
  (name `1.0.<code>`), publishes a GitHub Release with the APK and `update.json`.
- In-app updater (`update/AppUpdater.kt`, `UpdateWorker.kt`, `UpdateInstallActivity.kt`,
  `InstallResultReceiver.kt`):
  - WorkManager periodic check every 15 min with network constraint, plus a throttled on-launch
    one-off (5 min gap). Checks are serialized with a Mutex (worker / launch / manual tap never
    overlap). Skips while a media download is active (`Result.retry()`).
  - The app reads the public GitHub feed, manifest and APK anonymously. No build setting can
    include a GitHub credential for updates. Public API limits still trigger backoff.
  - Verifies SHA-256 + size from `update.json`, package name, versionCode, and that the APK
    signing cert equals the installed app's cert before installing.
  - Install through PackageInstaller session (system confirmation sheet; S25 is not rooted).
    Requires one-time "Install unknown apps" permission; the app opens that Settings page once
    per version and re-prompts on return via MainActivity.onResume. APK copy runs on IO.
  - Auto-prompt only while MainActivity is RESUMED (repeatOnLifecycle), once per version,
    never during an active download; "update ready" notification posted once per version.
- Repo secrets configured: KEYSTORE_BASE64, KEYSTORE_STORE_PASSWORD, KEYSTORE_KEY_ALIAS,
  KEYSTORE_KEY_PASSWORD. These signing secrets stay separate from update requests.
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

- Feature pass (2026-12-19, unreleased at first, targeting 1.0.6 / code 6 locally):
  - **Playlist item picker** (`ui/PlaylistPicker.kt`): per-item ticks, Select all / Clear,
    numeric From/To range (1-based playlist positions), Saved/Queued badges, and a
    "Skip already downloaded/queued" toggle default ON (saved items start unchecked+locked
    until toggled off; queued items always locked because enqueue dedups). Live size estimate
    for the selection. Used by ShareTargetActivity and the MainActivity paste path; tracked
    new-items check reuses it with only the fresh entries. Subset selection keeps original
    playlist positions for filename prefixes (`PlaylistEntry.index`, `spec.playlistIndex/
    playlistSize`) while the card count is the number actually queued.
  - **Organized output**: `Naming.folderName` sanitizes playlist titles (control chars,
    `/\:*?"<>|`, collapsed whitespace, trimmed dots/spaces, max 80, Windows reserved names
    suffixed `_`, fallback "Playlist"). `MediaStoreWriter.publish(..., playlistTitle)` writes
    `Movies|Music|Pictures/MediaGrab/<folder>` (RELATIVE_PATH) and sets `"album"` metadata on
    audio/video; custom SAF trees create the same playlist subfolder (lookup/create guarded
    by `folderLock` so two concurrent entries cannot split a playlist into `Title (1)`).
  - **Download history**: `DownloadHistory` (SharedPreferences `mediagrab_history`, key
    `MODE|url`, LinkedHashSet capped 5000, async apply). Marked on publish completion;
    `enqueuePlaylist` skips saved entries when `skipAlreadyDownloaded=true`, counts
    `skippedQueued`/`skippedDownloaded`. Picker-confirmed entries pass `false` so a
    deliberately ticked saved item is downloaded again.
  - **Tracked playlists**: `TrackedPlaylists` (AtomicFile `files/tracked_playlists.json`,
    StateFlow, identity `(url, mode)`, cap 200 by oldest createdAt, unions known URLs on
    track, replaces on `updateChecked(updateKnown=true)`). `enqueuePlaylist(playlistUrl=
    ..., trackedEntryUrls=full list)` auto-tracks after adding >=1 job; baseline is the whole
    playlist shown, not just the selected subset. Home section lists tracked playlists with
    Check for new items / Remove; check probes `forcePlaylist=true`, diffs against knownUrls,
    refreshes metadata (no baseline change when new items are found), shows picker of fresh
    entries; confirming queues selected entries with `track=false` and replaces knownUrls
    with `baseKnown + selected` so unselected new items stay new; dismissing changes nothing;
    "No new items" updates baseline to the current list. No background polling.
  - **Wi-Fi-only**: `Settings.wifiOnly` (persisted, default false), `Connectivity.unmetered`
    (NOT_METERED capability), `Downloads.networkAllowed()`; workers park "Waiting for Wi-Fi"
    for both pre-attempt checks and offline classification, and `waitForNetwork` wakes on
    combine(online, unmetered, wifiOnly) then re-evaluates. `enforceNetworkPolicy()` parks
    active non-SAVING jobs when toggled on while metered. A network observer coroutine in
    Downloads re-launches detached parked jobs when policy becomes allowed; runs inside the
    FGS so Wi-Fi return resumes automatically.
  - **Size estimates**: `SizeEstimator` uses extractor-reported sizes (best video-only +
    best audio-only, else combined, else root filesize/filesize_approx) for single items, or
    duration x typical bitrate for the mode/height/profile/format. Playlist estimates sum
    entry durations x bitrate (flat probes have no formats). UI always prefixes `~`.
  - **Per-share quality/format**: ShareSheet holds local `DownloadOptions` (videoProfile,
    maxHeight, audioFormat, embedSubtitles) initialised from Settings, with chips for
    Best/4K/1080p/720p, H.264 toggle, M4A/MP3 320/Original. Never writes Settings. The
    chosen options flow into single jobs, playlist baseSpec, picker estimates and picker
    enqueue; `addPlaylist` skips saved only when the picker was not used.
  - **Queue controls**: `Settings.queuePaused` + `Downloads._paused`; `pauseAll` persists,
    cancels active non-SAVING workers, marks WAITING "Paused"; `resumeAll` clears flag,
    starts service and launches active jobs not running. `DownloadService.serviceNeeded`
    ignores manually paused jobs except SAVING so the FGS/wake lock stop while paused.
    Enqueue/retry while paused create park-state jobs without workers/service.
    `Downloads.move(id, up)` reorders whole rows (playlists move as a group) in `_jobs` and
    restarts only QUEUED workers in new priority order (top of screen = last row of `_jobs`).
  - **Custom SAF folder**: `Settings.outputTreeUri/outputFolderLabel`, OpenDocumentTree +
    takePersistableUriPermission; MediaStoreWriter writes via DocumentsContract into the tree
    (playlist subfolder too); reset clears Settings and releases permission. Errors are
    surfaced as job save failures.
  - **Cookies**: `Cookies` stores Netscape cookies.txt in `noBackupFilesDir/cookies.txt`
    (max 5 MB + 1 streaming check, strict 7-tab-field validation incl. `#HttpOnly_` and
    comments/BOM, temp file + atomic move, 0600 best effort, never logs). yt-dlp gets
    `--cookies <path>` only while the file exists (`baseRequest(context, url)` used by probe,
    download, images). Settings UI import/replace/remove with warning text; diagnostics never
    read it.
  - **Diagnostics**: `Diagnostics` installs a process-wide uncaught-exception handler writing
    `files/diagnostics/crash-<ts>.txt` (max 5, 512 KB each) before delegating to the previous
    handler; rotating sanitized `events.log` (128 KB x2); `buildReport` bounded to 200 KB
    with sections for versions/device, extra (engine/js-runtime), settings, queue counts,
    unfinished job titles/errors/logs (no spec URLs), event tail, crash files; redacts
    bearer credentials defensively. Settings has "Export diagnostics..." via CreateDocument.
    Events logged for app start, engine ready/init failure, self-heal, queue pause/resume,
    Wi-Fi parking, playlist enqueue, completion, failures, folder/cookies changes.
  - **Tests**: +unit tests Naming(5), SizeEstimator(6), Cookies(7), DownloadHistory(6),
    TrackedPlaylists(5), MediaInfo sizes/index(+4) -> 55 total. +androidTest
    CookiesInstrumentedTest(5), DownloadHistoryInstrumentedTest(4),
    TrackedPlaylistsInstrumentedTest(1), DiagnosticsInstrumentedTest(3),
    SettingsStateInstrumentedTest(2) -> 15 on-device tests; `testInstrumentationRunner`
    AndroidJUnitRunner, deps androidx.test.ext:junit 1.2.1 + androidx.test:runner 1.6.2.
    Debug variant has `.debug` applicationId so `connectedDebugAndroidTest` never touches
    the release app; Gradle uninstalls both test APKs after the run.
  - Reviewer subagent rounds on this pass: see Verification.
  - Post-review fixes: queue state transitions QUEUED->RUNNING and RUNNING->SAVING under
    `queueLock`, `move()` defensive worker relaunch; cookie import Result unwrapped on IO,
    BOM stripped before storing, stale temp sweep, `@Synchronized`; diagnostics report
    redacts raw http(s) URLs (plus token); picker selection stable across queue changes
    and range matches displayed original positions; ShareSheet keyed on whole URL list,
    hidden (kept composed) while picker sheet is open, enqueues on IO; tracked checks
    try/finally + removal guard + one-at-a-time + IO writes; knownUrls capped at 5000;
    MediaInfo audio estimate never uses a combined video+audio stream; DownloadHistory
    canonicalizes YouTube link spellings; DownloadService `timedOut` guard after FGS timeout.

## Device facts (verified over adb)
- S25: `SM-S931B` (pa1q), Android 17 / API 37, bootloader green (unrooted). Wireless
  debugging advertises via mDNS (`adb mdns services`); its port/IP change across reconnects.
  Keep wireless debugging on. (Device serial/IP removed from the public repo docs.)
- MediaGrab originally installed: v1.0 (code 1), byte-identical to root `MediaGrab.apk`
  (SHA-256 81126BBB...D4D), signed CN=MediaGrab cert 6abdb8da...
- Currently installed on S25: **v1.0.5 (code 5)**, built locally 2026-12-19
  (`assembleRelease -PappVersionCode=5 -PappVersionName=1.0.5`) and installed via `adb install -r`.
  Because it was built before the public-repo switch (private-repo/token mode with no token)
  its updater reports "not configured" and does not poll GitHub; install the new public-repo
  release once via adb to bootstrap automatic updates. Root `MediaGrab.apk` was not touched.
- Pre-existing media untouched. On-device test media was deleted through MediaStore after
  verification; `/sdcard/Movies/MediaGrab` 96 files, `/sdcard/Music/MediaGrab` 67 files,
  `/sdcard/Pictures/MediaGrab` 17 files (identical lists before and after), app work dir empty.

## Auto-update status (2026-12-19)
- Public repo + public releases: no token is needed or baked into builds. Every push to `main`
  publishes a new signed release via CI; use `pwsh -File scripts\ship.ps1 -Message "..."` to
  test -> commit -> push -> wait for CI -> verify release. The installed app polls
  `releases/latest` anonymously, resumes partial APK downloads, verifies SHA-256/size/package/
  versionCode/signature, then shows the system install confirmation (auto-prompt in foreground
  or tap the ready notification).
- One-time bootstrap for the S25: the build currently installed (v1.0.5/v1.0.6) predates the
  public-repo switch and reports "not configured", so install the public release once:
  `pwsh -File scripts\install-on-phone.ps1 -MdnsPrefix "<S25 mDNS prefix>"` when the phone is
  on the same network with Wireless debugging on. That script finds the S25 via mDNS, verifies
  model SM-S931B, downloads the latest public release anonymously, verifies SHA-256/size,
  `adb install -r`, pre-grants install/notifications/battery whitelist, opens the app once to
  schedule the update worker, and returns to home.
- NOT VERIFIED end to end on device yet: phone was away from the network when this was
  shipped. v1.0.7 is published and anonymously downloadable; automatic update from v1.0.7 to
  v1.0.8+ still has to be observed on the phone after the bootstrap install.

## Verification so far
- 2026-12-23 local verification with JDK 21 and Android SDK 36. All 71 JVM tests passed,
  including 10 file integrity tests and 4 anonymous update and redaction tests. Release lint
  finished with 0 errors, 5 existing dependency warnings and 1 existing Compose hint.
  Debug instrumentation tests compiled. An artificial build canary was absent from all
  generated BuildConfig variants. No real credential or media was used for these tests.
  This run did not install the app, exercise Android storage providers or test the updater
  on a phone. The file tests used local byte streams, the request tests used no network.
- 2026-12-19 v1.0.7 shipped: repo made public (`private=false`; anonymous API/release access
  verified 200); commit c97bebd pushed via scripts/ship.ps1 -> CI run 50513710764 success ->
  release v1.0.7 published (`mediagrab-1.0.7.apk` 106,627,257 bytes, sha256
  `c570f466...87928`, versionCode 7). Downloaded anonymously without auth: update.json matches
  size and sha256, aapt2 shows versionCode 7 / versionName 1.0.7, apksigner signer CN=MediaGrab
  digest 6abdb8da...1124; temp dir removed. Local `testReleaseUnitTest lintRelease
  compileDebugAndroidTestKotlin assembleRelease` -> BUILD SUCCESSFUL, 55 unit tests / 0
  failures, lint 0 errors.
- 2026-12-18: `.gradlew.bat --console=plain assembleRelease lintRelease` -> BUILD SUCCESSFUL,
  0 errors, 9 pre-existing warnings. CI run 50201869005 succeeded -> release v1.0.4 (code 4);
  update.json sha256 matches downloaded APK; signature CN=MediaGrab digest 6abdb8da...1124.
  Repo was private at that time (anonymous API/asset access 404); no secrets tracked by git.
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
- 2026-12-19 v1.0.6 pass (local): `testReleaseUnitTest lintRelease compileDebugAndroidTestKotlin`
  -> BUILD SUCCESSFUL, 55 unit tests / 0 failures, lint 0 errors; `assembleRelease
  -PappVersionCode=6 -PappVersionName=1.0.6` -> APK 106,624,641 bytes. Instrumentation suite
  previously passed 11 tests on S25; S25 wireless debugging went offline afterwards
  (`adb devices`/`adb mdns services` empty), so the 4 tests added since (URL redaction, cookie
  BOM storage, youtu.be history key, Settings state) and the v1.0.6 release build are NOT yet
  on-device verified.
- 2026-12-19 reviewer round 2 on v1.0.6: no Critical/Important findings. Minor fixes applied:
  case-insensitive URL redaction (plus uppercase test case), `move()` reorders by id via
  `_jobs.update` so concurrent progress is not lost, unconditional missing-worker relaunch in
  `move()` when not paused, removed dead combined-audio branch in MediaInfo, picker toggle
  preserves manual ticks, tracked check no longer closes a paste picker (toast instead),
  Settings test tearDown restores paused state correctly, documented 5000 knownUrls limit.
  Left as-is: ShareTarget toast wording when picker skips queued items, SAF folder lookup
  O(n^2) for very large playlists, cleaned/unknown-saved marker while picker open.
  Final local build: `testReleaseUnitTest lintRelease compileDebugAndroidTestKotlin
  assembleRelease -PappVersionCode=6 -PappVersionName=1.0.6` -> BUILD SUCCESSFUL, 55 unit
  tests / 0 failures, lint 0 errors, APK 106,625,461 bytes signed CN=MediaGrab digest
  6abdb8da...1124.
- 2026-12-19 v1.0.6 shipped: commit `4d08e96` pushed to `main`; CI run 50509074945
  succeeded; GitHub release `v1.0.6` published with `mediagrab-1.0.6.apk`
  (106,625,385 bytes) and `update.json` (versionCode 6, versionName 1.0.6, sha256
  `89e0aa77...c92cc6`). Downloaded release APK verified: sha256 and size match update.json,
  aapt2 reports versionCode 6 / versionName 1.0.6, apksigner signer CN=MediaGrab digest
  6abdb8da...1124; temp verify dir removed. `gh secret list` still shows only KEYSTORE_*
  (no private repository access), so this release's updater reports "not configured".
- 2026-12-19 auto-update hardening (pending ship):
  - AppUpdater resumable APK download: keeps `update-<code>.apk.part`, sends HTTP Range on
    retry, restarts cleanly on 416 or when server ignores Range, verifies a complete leftover
    before touching the network, deletes only corrupt/validation-failed parts; clears stale
    files while keeping the current `.part`; verifies APK before renaming and retries rename
    after deleting a bad target.
  - UpdateWorker retries transient network failures (IOException plus typed HTTP 408/429/5xx
    `TransientUpdateException` from API/manifest/APK downloads; primary + secondary rate-limit
    403 included) with an initial attempt plus up to 3 retries (4 total) and 5 min linear
    backoff; permanent failures stay on the 15 min cadence.
  - Immediate checks when internet returns while the process is alive (MediaGrabApp collects
    Connectivity.online transitions -> UpdateWorker.checkNowIfDue) and on MainActivity
    onResume; schedule()/launch/foreground all share the 5 min throttle. Restoring a pending
    update at process start resets the one-per-process install prompt so a cancelled install is
    offered again on the next cold start. Auto-prompt marks the version only after
    startActivity succeeds, so blocked launches retry.
  - release.yml: CI compiles androidTest sources (compileDebugAndroidTestKotlin) and verifies
    the APK signer SHA-256 equals the expected release certificate (6abdb8da...1124) before
    publishing, so a mis-provisioned keystore cannot ship an un-installable update.
  - New scripts/ship.ps1: one command runs tests/lint/androidTest-compile, commits, pushes,
    waits for CI, verifies the release assets + update.json version/hash (and APK hash when
    the asset has no digest). Fails fast off `main`, exits cleanly when there is nothing to
    ship. Root AGENTS.md records the always-ship rule and safety rules.
  - README updated: public repo/no token, network/foreground triggers, resumable download,
    one-time bootstrap note.
  - Reviewer round fixes (2026-12-19): keep the old verified pending APK until a newer one
    verifies; `bestKnownState` only keeps ReadyToInstall when the file still exists; reset
    `permissionPromptedCode` on process start too; re-prompt when the media queue goes idle
    in the foreground; manifest-first APK selection and strict device matching / grant checks
    in install-on-phone.ps1.
  - Decision (2026-12-19): user chose to make the GitHub repo **public**. The updater
    treats owner/repo as the config. The optional credential mechanism was later removed.
    Repo history checked: no keystore/APK/credentials ever committed
    (the only matches for cookie are source/test filenames).
  - Pending: installed phone build (v1.0.5/1.0.6) was built for private-repo/token mode and
    reports "not configured"; one manual install of the new public-repo release is needed
    when the S25 is back on the same network with Wireless debugging on (adb install -r),
    after which updates are automatic.
- NOT VERIFIED on device for v1.0.6: S25 was offline from adb throughout the pass, so the
  release build, the 15-test instrumentation suite (last on-device run passed 11 before the
  final 4 tests were added) and all new UI/feature flows (picker, folders/album metadata,
  tracked playlists, Wi-Fi-only, pause/resume/reorder, custom SAF folder, cookies import,
  diagnostics export) have NOT been exercised on the phone. Code review + 55 JVM unit tests
  + lint + local signed build + CI build only.

## Known residual risks (accepted / documented)
- The 15-min WorkManager window can cut off a very slow 90 MB download; the partial file is
  resumed by the next check (HTTP Range), so progress is not lost. Updates download over
  metered networks too.
- GitHub's public API rate limits can delay update checks.
- Android's background-activity-launch rules: if the system drops the installer-confirm launch
  without throwing, the updater shows no error until the next attempt. Not observed in testing
  yet (not device-verified).
- Playlist entries are probed flat, so there is no per-entry quality floor (each entry takes
  the best first working client offers, still respecting the resolution cap). Very long
  playlists can hit Android's six-hour background cap and resume when the app is opened.
- During one on-device run the home screen did not visibly refresh with the new playlist card
  until the app was force-stopped/restarted; the same flow then updated live repeatedly when
  retested (and persisted correctly in all runs). Root cause was not reproduced; watch for it.
