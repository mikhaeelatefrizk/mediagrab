# MediaGrab

A self-contained Android media downloader for the Galaxy S25. Share any link - or a whole
playlist - to it, pick **Video** or **Audio** (and, per download, the quality and audio
format), and save the best available version to Gallery or Music. File sizes depend on
free space and the chosen storage provider. Extras include a playlist picker, tracked playlists,
Wi-Fi-only downloads, pause/resume and reorder, a custom save folder, and optional
`cookies.txt` import for posts you can already view while signed in.

Everything runs on the phone: it bundles Python 3.12, yt-dlp, ffmpeg and a QuickJS engine,
so it works anywhere without a PC.

---

## Releases and automatic phone updates

The source lives in a **public GitHub repo** (`mikhaeelatefrizk/mediagrab`). You never need
to touch the phone or this PC to ship a change:

1. Edit the code and push to `main` (on GitHub or from this machine; or run
   `pwsh -File scripts\ship.ps1 -Message "..."`, which tests, commits, pushes, waits for CI and
   verifies the release).
2. GitHub Actions (`.github/workflows/release.yml`) tests, lints, compiles the on-device tests,
   builds and signs the release APK with the same release key, bumps `versionCode`, and
   publishes a GitHub Release containing the APK and an `update.json` manifest (version,
   SHA-256, size).
3. While the phone is online, MediaGrab's background worker checks the latest release every
   15 minutes, immediately when the phone regains internet (while the app process is alive),
   and when the app comes to the foreground (throttled to once every 5 minutes). When a newer
   version exists it downloads the APK (resuming a partial `.part` download with HTTP Range
   after an interruption), verifies the SHA-256 from the manifest, verifies the package name,
   `versionCode` and that the APK is signed with the **exact same certificate** as the
   installed app, and then offers it to Android's own installer. Android shows its standard
   install confirmation sheet (no root needed) — tap **Install** and the app is replaced in
   place. If the app is in the foreground the installer prompt opens automatically; otherwise
   a notification ("MediaGrab x.y.z is ready — tap to install") appears and opens it.

The first time the in-app installer runs, Android asks once to allow **Install unknown apps**
for MediaGrab (the app opens that settings page for you). After that one-time grant, every
future update is one tap on **Install**.

**One-time bootstrap:** builds up to v1.0.6 polled the private repo with a token and report
"Update channel is not configured" when built without one. If such a build is installed,
install the latest GitHub Release APK once via adb (`adb install -r
mediagrab-<version>.apk`) or on the phone; every release after that updates itself
automatically. Releases from the public-repo build onward need no token at all.

Settings → **App updates** shows the running version, the current status, a toggle for the
automatic check and a **Check for updates now** button.

### Public repo and update feed

MediaGrab reads the public release feed, update manifest and APK anonymously. The app
accepts no GitHub credential at build time. Rate limits trigger a later retry.
The release workflow signs the APK with the private signing key and uses GitHub's
temporary workflow credential to publish the release. Keep personal information
and credentials out of the source and release assets.

Repository secrets used by the workflow:

| Secret | Purpose |
| --- | --- |
| `KEYSTORE_BASE64` | base64 of `mediagrab-release.jks` (keeps the signing identity stable) |
| `KEYSTORE_STORE_PASSWORD` | keystore password |
| `KEYSTORE_KEY_ALIAS` | key alias (currently `mediagrab`) |
| `KEYSTORE_KEY_PASSWORD` | key password |

Without `KEYSTORE_BASE64` the workflow refuses to publish (it will not silently ship a
debug-signed APK that cannot upgrade the installed app).

---

## Quick start (local build)

```bash
.\gradlew.bat assembleRelease
```

Then, with the phone on the same Wi-Fi and **Developer options → Wireless debugging** on:

```bash
C:\Android\Sdk\platform-tools\adb.exe install -r "app\build\outputs\apk\release\app-release.apk"
```

If adb does not already see the phone, pair it first (Wireless debugging → *Pair device with
pairing code*):

```bash
C:\Android\Sdk\platform-tools\adb.exe pair 192.168.1.x:PORT
```

Pure parsing/classification logic has JVM unit tests (57 tests):

```bash
.\gradlew.bat testReleaseUnitTest
```

On-device instrumentation tests cover the real Android file/prefs APIs (cookies jar import
and permissions, downloaded history, tracked playlists, diagnostics events/report, settings
and pause/resume persistence). They install the separate `.debug` application id so the
release app on the phone is never replaced, and Gradle removes both test APKs afterwards:

```bash
.\gradlew.bat connectedDebugAndroidTest
```

Pull requests run the release unit tests, Android lint and instrumentation test compilation.
The verification workflow does not sign or publish an APK. Install releases from GitHub
Releases and keep any local signing files outside version control.

---

## How it works

| Piece | What it does |
| --- | --- |
| `engine/YtDlpEngine.kt` | Drives yt-dlp: the **retry ladder**, image extraction, error text, optional `--cookies`. |
| `engine/Quality.kt` | Format selection - the "highest quality" policy and the quality floor. |
| `engine/MediaInfo.kt` | Parses the metadata probe; decides whether a link is video or pictures; entry positions and reported sizes. |
| `engine/SizeEstimator.kt` | Size estimates from extractor-reported sizes or a duration x bitrate model. |
| `core/Failures.kt` | Classifies every failure: offline / transient / extraction / geo / permanent. |
| `core/Naming.kt` | Sanitizes playlist titles into safe folder names (reserved names, separators, length). |
| `core/DownloadHistory.kt` | Remembers completed `(url, mode)` pairs so playlists can skip items already saved. |
| `core/FileReceipt.kt` | Records each output's size and SHA-256 checksum during the copy and checks it on request. |
| `core/CheckedOutput.kt` | Restores filename associations, records a fresh destination check, and verifies the exported JSON receipt. |
| `core/TrackedPlaylists.kt` | Followed playlists and their known-entry baseline for "Check for new items". |
| `core/Cookies.kt` | Validated, atomic, owner-only import of a Netscape `cookies.txt` into no-backup storage. |
| `core/Diagnostics.kt` | Crash handler, rotating event log, and the bounded exportable diagnostics report. |
| `download/Downloads.kt` | The queue: playlist batches, item picker/history, pause/resume, reorder, Wi-Fi-only parking, retries with backoff, offline parking, self-heal. |
| `download/DownloadService.kt` | Foreground service + wake lock while transfers need protection; stops while manually paused. |
| `core/JobStore.kt` | Persists the queue atomically so a process kill resumes rather than forgets. |
| `core/Connectivity.kt` | Knows when the phone is online and whether the network is unmetered. |
| `core/MediaStoreWriter.kt` | Publishes finished files to MediaStore or a custom SAF folder, with playlist subfolders and album metadata. |
| `core/Settings.kt` | Persisted quality, Wi-Fi-only, queue-paused, custom save folder and engine preferences. |
| `ui/PlaylistPicker.kt` | Reusable item picker: per-item ticks, Select all/Clear, From/To range, Saved/Queued badges, skip toggle, live size estimate. |
| `photo/PhotoExtractor.kt` | Fallback image extractor for X, Reddit and OpenGraph sites. |
| `update/AppUpdater.kt` | Self-update: polls GitHub Releases, resumable download, checks SHA-256, package/version and signer certificate. |
| `update/UpdateWorker.kt` | WorkManager job: check every 15 min while online, on network reconnect and foreground; never during a download. |
| `update/UpdateInstallActivity.kt` | Hands the verified APK to Android's PackageInstaller. |

### The retry ladder

Sites break individual access methods at different times, so one attempt is never enough.
A YouTube link is tried in this order, and only reported as failed once every *distinct*
rung has missed:

1. `default` - yt-dlp's own client set
2. `web_embedded` - no PO token needed, still exposes the full adaptive format list
3. `tv`
4. `android_vr`
5. `web,mweb`
6. *any quality* - the quality floor is dropped
7. *web_embedded, any quality* - a floor-less token-free client, in case the default one is broken
8. *progressive* - one combined file instead of separate video+audio streams

Every other site gets rungs 1, 6 and 8. Rungs that would issue an identical command to an
earlier one are skipped.

**The quality floor is the important part.** Strict rungs demand a minimum resolution
(`min(probed height, 1080)`, further clamped by your cap), so a client that can only offer
360p **fails** and the ladder moves on. Without this, a real observed failure looked like
success: YouTube 403'd the AV1 2160p stream, the next client served format 18 (360p), and
the download "succeeded" at a twentieth of the quality.

**The progressive rung is the other half.** Re-running the same selection produces the same
stream URLs, so a dead URL dies identically on retry. A single combined file is a different
URL entirely - which is how an Instagram reel whose DASH pair 404'd twice still downloaded.

### Quality policy

**Video** - `bv*+ba` sorted by `res,fps,hdr:12,vcodec,br`: genuinely the best available, up
to 8K, HDR preserved, merged into MP4 only. The audio track prefers AAC so the result plays
everywhere. Nothing is re-encoded. Subtitles are embedded; live chat is excluded.

**Audio** - prefers the native AAC/M4A stream and remuxes it with `-c copy`. This matters:
YouTube's *best* audio is Opus, which beats AAC bit-for-bit but will not play in most car
head units. M4A is the highest quality that plays everywhere, and only an Opus-only source
pays a re-encode (capped at 256 kbps). Cover art, title/artist/album and chapters are
embedded so head units display them properly.

`Settings → MP3 320` exists for genuinely old hardware, but it is *lower* quality than the
M4A default, not higher - it re-encodes already-lossy audio.

**Filenames.** Most sites give distinct titles, so the name is just the title. Instagram and
Facebook title every post "Video by <account>", so the post code is appended -
`Video by someone [DbvpQNIqX8q].mp4` - which keeps four different reels from one account
from collapsing into `name (1)`, `(2)`, `(3)`, and lets you find the original post again.
Playlist entries get a zero-padded numeric prefix sized to the list (`01 - Title.mp4` for a
2-item playlist, widening to `001 - ...` at 100+ items) so they keep playlist order in
Gallery/Music.

### Playlists

Paste a playlist link into the home screen, or share one, and choose **Video** or **Audio**.
The same Settings (quality cap, video profile, audio format, subtitles) apply to every entry,
unless you override them for that share.

- **Item picker.** Before a playlist is queued, a picker lists every entry with per-item
  checkboxes, **Select all / Clear**, and a numeric **From / To** range for long lists. Entries
  already downloaded or already queued carry **Saved** / **Queued** badges. **Skip already
  downloaded/queued** is ON by default (saved and queued items start unchecked and locked;
  queued items stay locked always because the queue de-duplicates them). Turn it off to
  download saved items again. Original playlist positions are kept for filename prefixes even
  when only a subset is selected, and the picker shows a live size estimate for the selection.
- **Organized folders.** Playlist entries are saved into a sanitized subfolder named after
  the playlist (`Movies/MediaGrab/<Playlist>` or `Music/MediaGrab/<Playlist>`), with album
  metadata set so music players group the playlist. In a custom SAF save folder the same
  playlist subfolder is created. Folder-name hygiene handles separators, control characters,
  reserved Windows names, trailing dots and length limits.
- **Tracked playlists.** Enqueuing a playlist automatically tracks it (URL + mode + its
  quality/format options + the baseline of entry URLs). A **Tracked playlists** section on the
  home screen shows each one with **Check for new items** and **Remove**. Checking probes the
  playlist with `forcePlaylist=true` and compares entries against the known baseline: no new
  items prints "No new items in ..." and refreshes the count/time; new items open the same
  picker showing only the new entries. Confirmed items are added to the known baseline;
  unselected new items stay available for the next check.
- The probe uses `--flat-playlist`, so listing a 182-video playlist takes seconds and a few
  hundred KB instead of the four minutes / 54 MB a full metadata expansion used to cost.
- A `watch?v=...&list=...` link shared on its own keeps the single-video choice, and also
  offers **the whole playlist** as a separate card once its entry list has loaded (both probes
  run in parallel). Pasting that link into the home box downloads the single video.
- Each entry becomes its own queue job sharing a playlist id. That means one retry ladder,
  offline parking, backoff, self-heal, resume and failure state **per entry**: one private or
  deleted video fails alone while the rest of the playlist still downloads, and a process
  kill resumes at the first unfinished entry with its `.part` intact.
- The home screen shows one playlist card with aggregate progress, success/failure counts,
  Cancel, Retry failed, Remove, Open and Share all, plus **Move up / Move down** to reorder
  playlists and single jobs; expand it to see and control individual entries. Notifications
  are one summary when the playlist finishes, not one per entry.
- Playlist links are persisted in `queue.json`; active jobs are never dropped by the history
  cap. Each entry's `.part` lives in its own work directory so entries cannot collide.

### Data controls, queue controls and output

- **Wi-Fi-only** (Settings → Network & data, off by default): while ON, transfers only run on
  an unmetered network. A running transfer on metered data parks as **Waiting for Wi-Fi** and
  resumes by itself when unmetered Wi-Fi returns or the toggle is turned off. Turning the
  toggle on while metered immediately interrupts and parks active transfers. This is
  independent of the existing offline parking.
- **Size estimates**: the share sheet buttons and playlist picker show `~` estimates. Single
  items use extractor-reported format sizes (video + best audio, or combined stream, or root
  size) when available, otherwise duration × typical bitrate for the chosen resolution/format.
  Playlist estimates sum entry durations × bitrate because flat playlist probes carry no
  per-entry formats. Every estimate is explicitly approximate.
- **Per-share quality and audio format**: the share sheet has Video quality chips
  (**Best / 4K / 1080p / 720p**, plus an **H.264** compatibility toggle) and **Audio format**
  chips (**M4A / MP3 320 / Original**). They apply only to that share and never change global
  Settings; the picker and queued jobs inherit the per-share choices.
- **Pause all / Resume all** on the home Downloads header: pauses every unfinished transfer
  (a file already being copied into the library finishes saving), persists the paused state
  across process death, and stops the foreground service while manually paused. Resume all
  restarts the active jobs in queue order.
- **Reorder**: **Move up / Move down** on single-job cards and playlist cards reorders whole
  queue rows; waiting workers are restarted so the new order determines which transfers take
  the next free slots (already-running transfers are left alone).
- **Custom save folder**: Settings → Save location → **Choose folder...** opens Android's
  folder picker, keeps persistable read/write access, and writes finished files (with
  playlist subfolders) into the chosen SAF tree instead of MediaStore. **Reset to default**
  forgets the folder and releases the persisted permission. If access disappears, the job
  reports a clear error asking you to pick the folder again.
- **Optional cookies**: Settings → Account cookies → **Import cookies.txt** loads a
  Netscape-format `cookies.txt` exported from a browser where you are signed in. It is
  validated strictly (max 5 MB, 7 tab-separated fields per cookie line, `#HttpOnly_` and
  comments supported), written atomically to app-private `noBackupFilesDir/cookies.txt` with
  owner-only permissions, excluded from backups, never logged and never included in
  diagnostics. yt-dlp gets `--cookies` only while the file exists; **Remove cookies** deletes
  it.
- **Diagnostics** (Settings → Diagnostics → **Export diagnostics...**): saves a bounded
  plain-text report with app/Android/device versions, current settings, queue status, failing
  or pending job titles/logs, the last events and recent crash reports. A process-wide crash
  handler records uncaught exceptions to `filesDir/diagnostics/crash-*.txt` (newest 5, 512 KB
  each) before Android finishes the crash. Raw http(s) links in job logs/errors are replaced
  with `[url]`. The report avoids reading the cookie jar and masks bearer credentials.
  Review titles and logs before sharing. A rotating `events.log` records app
  start, engine readiness/updates, queue pauses, playlist enqueues, completions and failures.

### Checking files for research

Use only public or authorized media you have permission to save and study. For a reproducible
collection, record the public source identifier, access date, permission or licence, app and
engine versions, selected format and any processing alongside your lab notes. Omit cookies,
private links and signed URL parameters. Record each output separately.

1. Open the job card, expanding the playlist first if necessary. Tap **File checks**. A new
   save records the byte count and SHA-256 of the final output sent to Android storage, after
   any conversion. Hold the checksum to select and copy it into your notes.
2. The **Requested name** can differ from the actual filename if Android resolved a collision
   or someone renamed a file. Tap **Check now** to read each saved file and ask its storage
   provider for the **Name at check**. A cloud folder can use data, even with the download
   queue paused. If the name is unavailable, the file can still match by content.
3. **Matched at last check** means that the stored bytes matched that output at check time.
   It cannot establish source authenticity, permission, or equivalence to a remote original.
   **Different content or size** calls for checking the saved copy before analysis. If a file
   is unreadable or lacks a checksum, its integrity is unknown. Old downloads have no baseline.

4. After a match, select **Save check receipt** and choose a new file in a local folder.
   Avoid replacing an existing document. MediaGrab checks that the destination is empty
   before writing. If the provider cannot confirm this, try a new name in local storage.
   MediaGrab reads the JSON file back before reporting success. It contains exactly `sha256`,
   `bytes` and `checkedAtUtc`. The time comes from the device clock when the bytes matched.
   Keep the file name and attribution in your own notes. The receipt omits names, links and
   locations. It is an unsigned record of one check and cannot prove ownership or licensing.
   A later change to the file requires another check.

The original checksums stay with the private queue. Keep a separate record before removing
a card or clearing history. The queue retains up to 1,000 ordinary finished jobs across restarts.
Active jobs, partial saves, interrupted writes and their playlists stay outside that limit.
**Clear finished** keeps them too. Removing an individual card or playlist explicitly
discards its recovery information.

### Verify a collection offline on a computer

Use [the desktop checker](scripts/verify_receipts.py) with Python 3.10 or later.
It needs no extra packages. Copy the original check receipts into one local folder
and the saved files into another. Use one receipt per intended copy. Close anything
editing these files and avoid cloud or network folders. From the repository root, run

```sh
python -B scripts/verify_receipts.py "./receipts" "./saved-files"
```

The checker reads every file, including hidden files, in the two folders. It matches
SHA-256 and byte count regardless of name or order. Two receipts for identical bytes
require two distinct copies. The JSON report gives counts and an exit status.

| Result | Meaning |
| --- | --- |
| `MATCH` (0) | Every supplied receipt has a matching copy and there are no extras. |
| `DIFFERENT` (1) | A copy is missing or unexpected, or the collection differs from a supplied inventory. A changed file can count as missing and unexpected. |
| `INCOMPLETE` (2) | No reliable result. Check the reported side and reason before retrying. |

Add `--details` to see local filenames and checksums grouped by content. Keep that
output private. If saving a report, put it outside both folders. Use regular files
only, with no subfolders, links or shortcuts to cloud storage. The checker refuses
unreadable or malformed receipts, an empty receipt set, file aliases and detectable
changes during the check. It reopens each item at the end to check its metadata
without hashing the content twice. A short receipt read or lost access makes the
check incomplete. Pause sync and other writers before checking. Some filesystems
can hide changes, and the checker cannot lock the collection or distinguish identical
copies by origin. Keep an independent inventory and trusted receipts. If a file and
its receipt are both omitted, the remaining collection can still match.

#### Check for lost pairs after a transfer

Before copying a known complete collection, save an inventory in a new local file
outside both folders. Keep this small file separately, with your trusted records.
After transfer, compare the destination folders to that original inventory.

```sh
python -B scripts/verify_receipts.py ./receipts ./saved-files --save-inventory ./baseline.json
python -B scripts/verify_receipts.py ./copy/receipts ./copy/saved-files --against ./baseline.json
```

Creation requires a full match. Look for `"inventory_saved": true` after the checker
reads the new file back. It never overwrites an existing file. If saving fails,
keep the originals and retry with a new name.

With `--against`, the usual counts describe the two folders you supplied. The
`inventory` section adds the original pair count and separate `receipts_match` and
`files_match` results. Losing both members of a pair can now give `DIFFERENT` even
when the remaining files all match their receipts. An unreadable or damaged
inventory gives `INCOMPLETE`.

Renaming is fine. Keep receipts byte-for-byte, including timestamps and whitespace.
The inventory contains a count and aggregate checksums, with no names or source
addresses. It is unsigned. Protect it from replacement and only trust a baseline
made before any loss. It cannot reconstruct missing files or prove authorship.

### Recovering an incomplete save

Keep the failed card. **Open**, **Share** and **File checks** remain available for the
files already saved. The set does not receive a Saved flag while incomplete.

1. Restore access to the original folder and check that your current save folder has space.
   Changing custom folders releases the earlier permission. If needed, choose the original
   folder again in Settings before retrying.
2. Tap **Retry** or **Retry failed items** on the playlist. Choose **Check and retry**
   to allow the app to reread the saved files. This can use data for cloud storage, and
   the job still fetches the source set again.
3. MediaGrab compares the new files and the saved copies with the recorded byte counts
   and SHA-256 values. It reuses each verified copy once, even if the order changed,
   and writes missing items to the current save folder. Identical items in the original
   set keep separate copies.

If an earlier copy is unreadable, changed or lacks a checksum, recovery stops before
writing. Check the original files and permissions. If the source has changed and you
need the new version, start a separate job and keep the old records. A new job can
create additional copies. Older partial saves lack the original total, so a retry
requires a larger set than the number already saved and cannot verify the original count.

If Android stops the app between files, a restored partial record requires another
**Check and retry**. If a write was in progress or cleanup could not be confirmed,
**Retry failed items** skips that entry. Use **Show items** to open its individual card.
Tap **Retry** to see the intended filename and check the original folder. The provider
may have renamed the file. Choose **Cancel** if a copy exists or you are unsure. Keep
that copy separate until you can verify it. Choose **File missing. Retry** only if you
have checked that the output is absent. The app cannot automatically verify or adopt
a file that has no saved checksum.

### How photos work

Instagram serves anonymous clients a JavaScript-only shell: its media API returns **404**,
and the post and `/embed/` pages contain no media URLs at all. Scraping it over plain HTTP
cannot work, and hand-rolled Instagram scrapers were removed once measured.

yt-dlp, however, gets through - it negotiates a session and passes the accessibility check.
It just refuses image posts by design:

```python
if not is_playlist and not info_dict.get('formats'):
    self.raise_no_formats('There is no video in this post', expected=True)
```

`expected=True` means **`--ignore-no-formats-error` downgrades it to a warning**, and the
images it already parsed survive in `thumbnails`. So photo detection and download both run
through yt-dlp with that flag, and `--write-thumbnail` writes the full-size picture.
`--yes-playlist` turns a carousel into every slide.

One consequence is handled carefully: that same flag also silences YouTube's playability
errors (private, removed, age-gated), which arrive as "no formats" with placeholder
thumbnails. Thumbnails are only treated as photos for extractors that genuinely host
pictures; for everything else the real reason is surfaced instead.

`PhotoExtractor` is only the fallback, for X, Reddit galleries and ordinary OpenGraph sites.

---

## Reliability

The goal is that a download is something you start once and stop thinking about.

- **Runs in the background** - a foreground service with a partial wake lock keeps the
  transfer alive after the source app, and MediaGrab itself, are closed, screen off included.
  The battery-optimisation exemption is requested once on first launch; on One UI it is
  what stops long downloads being killed.
- **Survives a process kill** - the queue is persisted atomically (`queue.json`), work
  directories and `.part` files are kept, and unfinished jobs resume on the next launch
  from where they stopped.
- **Losing signal is not a failure** - a job hitting a transport error while offline parks
  as "Waiting for a connection" and resumes by itself when the network returns. With
  Wi-Fi-only on, a metered connection likewise parks as "Waiting for Wi-Fi" and resumes on
  unmetered Wi-Fi.
- **Manual pause is durable** - Pause all stops running transfers, releases the foreground
  service/wake lock while paused, persists the paused flag, and Resume all continues from the
  saved `.part` files.
- **Transient errors retry silently** - timeouts, resets, rate limits and 5xx back off
  (30s → 2m → 8m) without surfacing anything.
- **Self-heals when a site changes** - an extraction failure refreshes yt-dlp and retries the
  whole ladder once, throttled to one refresh per hour. Updates and downloads are mutually
  exclusive: the library replaces the yt-dlp archive in place, and a running download imports
  from it.
- **Nightly engine by default** - site fixes reach yt-dlp's nightly channel within days;
  stable lands every few weeks. A picker in Settings switches channels and updates at once.
- **Android 15's six-hour background cap** parks the queue with a clear notification;
  opening the app resumes it. The worker detached during a pause can no longer overwrite the
  parked state with CANCELLED (a root-cause bug fixed in 1.0.5).
- **Cancelling actually stops yt-dlp** - cancellation is checked before and during the
  blocking engine call, and the process is killed by id, so a cancelled job cannot keep
  downloading in the background.
- **Photos are confirmed, not guessed** - an image host's post only counts as pictures when
  yt-dlp either stayed silent or said "There is no video in this post"; a rate-limit or
  login warning with leftover thumbnails is surfaced as that failure instead.

**Errors you actually see are real ones.** A job only reaches FAILED when it is genuinely
unrecoverable, and the message says which: private, deleted, age-restricted, or unsupported.

### Failure history (root causes fixed)

The issues below were each seen on a real device or a real engine run; every one is fixed
at its cause and kept as a regression guard where it is pure logic (see `app/src/test`).

| Failure seen | Root cause | Fix |
| --- | --- | --- |
| 4K YouTube request silently saved 360p | Next retry client served format 18 after a 403 | Quality floor on strict rungs; floorless rungs only at the end |
| Instagram reel DASH pair 404'd twice | Retrying re-used the same dead stream URLs | `progressive` ladder rung chooses a different single-file format |
| Instagram photo posts could not be saved | yt-dlp refuses image posts without `--ignore-no-formats-error`; plain HTTP scraping is dead | `--write-thumbnail --yes-playlist` + image-host confirmation |
| Private/deleted YouTube looked like a photo | The same ignore flag silenced playability errors | Real warning surfaced unless the extractor confirmed "no video in this post" |
| Subtitles silently stopped being saved | `--compat-options no-keep-subs` disables subtitle download | Removed; `--embed-subs --sub-langs all,-live_chat` |
| Reels from one account collided as `name (1)`, `(2)` | Instagram's generic "Video by account" title | Post id appended for Instagram/Facebook |
| "null" codec string counted as a real stream | Android `optString` coerces JSON null to `"null"` | `optStringOrNull` helper |
| Raw multi-page stderr reached the UI | Library throws raw stderr | Last `ERROR:` line, boilerplate tail stripped, honest messages |
| Private/rate-limit errors were called permanent | Permanent words matched before "try again later"/429 | Transient-first classification, hard-wall check |
| Link lost after airplane mode | Reconnected network validated before DNS worked | Park as WAITING + exponential offline grace + streak limit |
| Queue vanished after process kill | In-memory only | Atomic `queue.json` + work dirs + `.part` resume |
| Two writers corrupted the queue file | Shared temp file race | Single writer coroutine + `AtomicFile` |
| Notification rate-limit "Shedding" | Re-posted on every progress tick | One-second collector cadence + signature check |
| TikTok failed on latest stable yt-dlp | Stable lags site changes by weeks | Nightly channel default + daily auto-update + self-heal on extraction failure |
| Engine update raced an active download | Library replaces archive in place while Python imports it | Permits make update and downloads mutually exclusive |
| YouTube failed with JS-runtime warning | yt-dlp needs QuickJS; Android ships none | Bundled libqjs verified by executing it in Settings |
| Wi-Fi lock did nothing | `WIFI_MODE_FULL_HIGH_PERF` ignored on Android 14+ | Removed; partial wake lock + FGS |
| Six-hour FGS cap left jobs CANCELLED | Detached worker's cancellation handler overwrote the parked WAITING state | Worker ownership + detach-before-cancel; parked job survives (fixed 1.0.5) |
| Sharing a playlist hung for minutes / downloaded nothing useful | Probe/download forced `--no-playlist`, full 54 MB playlist dump | Flat probe, playlist detection, per-entry jobs, group UI (added 1.0.5) |
| Playlists longer than 200 items lost entries after restart | JobStore truncated the whole queue to the newest 200 | Keep every active job; cap only finished history (fixed 1.0.5) |
| Cancelled job could finish downloading in the background | Blocking yt-dlp call did not observe coroutine cancellation | Pre/periodic active check kills the process by id (fixed 1.0.5) |
| "Save pictures instead" on an unreadable playlist saved every entry's thumbnail | Playlist-like links were offered the photo fallback; PHOTO mode fell through to one playlist URL | Photo option suppressed for playlist-like links unless the probe found pictures; PHOTO re-probes and only enqueues a confirmed photo post (fixed 1.0.5) |
| Playlist summary could be posted twice or after Retry/Remove | "All entries finished?" check, notified mark and post were not one critical section | Finished-check, notified mark and post run in one `notifyLock` critical section shared with Retry/Remove/Clear (fixed 1.0.5) |
| Retry followed immediately by Cancel could leave a job stuck QUEUED | Worker registration and the QUEUED state transition were separate critical sections | Registration, QUEUED state and notified-mark reset happen atomically under the locks; Cancel either wins cleanly before or cancels the fresh worker after (fixed 1.0.5) |
| Cancelled entry could leave its scratch dir behind | Cancel's state mutation and cleanup decision were separate | Detach, kill, CANCELLED state and cleanup decision happen in one `queueLock` block (fixed 1.0.5) |
| Share sheet closed before enqueue finished | Follow-up playlist probe could call `startForegroundService` from the background; an old enqueue could close a newer share | Sheet shows "Starting download..." with dismissal blocked until enqueue completes; share serial guards a newer share (fixed 1.0.5) |

## Known limits

- **Age-gated and private Instagram posts still cannot be downloaded anonymously.**
  Instagram enforces this server-side against a logged-in adult account. The optional
  `cookies.txt` import lets yt-dlp use a session you already have in a browser (for sites
  where that works); if you do not import cookies, a gate is detected and reported before a
  download is attempted. Cookies are stored app-privately but are sensitive - anyone with
  access to your exported `cookies.txt` can use it, so treat the file as a credential.
- **Deleted content** is gone; nothing can fetch it.
- **YouTube is adversarial.** The daily update, self-healing and the ladder absorb most of
  it; occasional breakage between nightly builds is inherent.
- **Playlist estimates are approximate.** Flat probes carry no per-entry formats, so the
  picker sums durations x typical bitrate for the chosen mode/cap; single-item estimates use
  reported format sizes when the extractor provides them and fall back to the same model.
- **Playlists are probed flat**, so the per-entry quality floor has no probed height - each
  entry takes the best format its first working client offers, still respecting the
  resolution cap. A very large playlist can hit Android's six-hour background cap and resume
  when the app is opened, like any other queue. Entries that were deleted/private fail
  individually and the playlist card reports how many failed (Retry failed re-queues just
  those).
- **Tracked playlist checks are manual.** Tapping **Check for new items** probes the playlist
  on demand; there is no background polling. The baseline is the entry URLs seen when the
  playlist was enqueued plus any new items you later confirm, so items you deliberately left
  unticked can still appear as new later.
- **App updates need one tap.** Android does not let a sideloaded app silently replace
  itself. MediaGrab downloads and verifies the new version by itself and then shows the
  system install confirmation; a single tap on **Install** finishes the update. Checks run
  every 15 minutes while the phone is online, immediately when internet returns while the
  app process is alive, and at app open (throttled to once every 5 minutes). Partial APK
  downloads resume on the next attempt.
- **Prebuilt APK install only.** The updater is not part of the hand-built v1.0 APK; it
  arrives with the first release published by GitHub Actions.

---

## When something breaks

1. Open the failed item and tap **Show log** - that is yt-dlp's own output, which is almost
   always explicit about the cause. Failed jobs keep their log across restarts.
2. `Settings → Update engine now`. Most site breakages are already fixed upstream.
3. `Settings → Diagnostics → Export diagnostics...` saves a report with versions, settings,
   queue status, recent events and crash files. Review it before sharing.
4. From the PC: `adb logcat -s YtDlpOut:D YtDlpEngine:I JsRuntime:I Downloads:I`

## Signing

`keystore.properties` + `mediagrab-release.jks` hold the local release key. Keep them - losing
the key means future builds can no longer upgrade an installed copy, only replace it. Both
are git-ignored; GitHub Actions gets the same key from the repository secrets listed above,
and the in-app updater only accepts APKs signed by this certificate. If the files are absent a
local build still works, falling back to the debug key.
