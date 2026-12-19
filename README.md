# MediaGrab

A self-contained Android media downloader for the Galaxy S25. Share any link — or a whole
playlist — to it, pick **Video** or **Audio**, and it saves the highest-quality version
straight into your Gallery or Music. No websites, no accounts, no ads, no size limits.

Everything runs on the phone: it bundles Python 3.12, yt-dlp, ffmpeg and a QuickJS engine,
so it works anywhere without a PC.

---

## Releases and automatic phone updates

The source lives in a **private GitHub repo** (`mikhaeelatefrizk/mediagrab`). You never need
to touch the phone or this PC to ship a change:

1. Edit the code and push to `main` (on GitHub or from this machine).
2. GitHub Actions (`.github/workflows/release.yml`) builds, lints and signs the release APK
   with the same release key, bumps `versionCode`, and publishes a GitHub Release containing
   the APK and an `update.json` manifest (version, SHA-256, size).
3. While the phone is online, MediaGrab's background worker checks the latest release every
   15 minutes (and once when the app opens). When a newer version exists it downloads the
   APK, verifies the SHA-256 from the manifest, verifies the package name, `versionCode`
   and that the APK is signed with the **exact same certificate** as the installed app, and
   then offers it to Android's own installer. Android shows its standard install confirmation
   sheet (no root needed) — tap **Install** and the app is replaced in place.

The first time the in-app installer runs, Android asks once to allow **Install unknown apps**
for MediaGrab (the app opens that settings page for you).

Settings → **App updates** shows the running version, the current status, a toggle for the
automatic check and a **Check for updates now** button.

### Private repo access

Because the repo is private, the updater authenticates with a fine-grained GitHub token that
is **read-only for this one repo** (`Contents: Read`). The workflow bakes it into the build
from the repository secret `UPDATE_TOKEN`, so the token never appears in git. Rotate it by
updating the secret and pushing (or re-running the workflow). Anyone who extracts the token
from an APK can read the private repo's releases, so keep APKs of this app to yourself.

Repository secrets used by the workflow:

| Secret | Purpose |
| --- | --- |
| `KEYSTORE_BASE64` | base64 of `mediagrab-release.jks` (keeps the signing identity stable) |
| `KEYSTORE_STORE_PASSWORD` | keystore password |
| `KEYSTORE_KEY_ALIAS` | key alias (currently `mediagrab`) |
| `KEYSTORE_KEY_PASSWORD` | key password |
| `UPDATE_TOKEN` | fine-grained PAT, `Contents: Read` on this repo only |

Without `KEYSTORE_BASE64` the workflow refuses to publish (it will not silently ship a
debug-signed APK that cannot upgrade the installed app). If `UPDATE_TOKEN` is not set yet, the
release is still published, but its in-app updater reports "not configured" until a release is
built with the secret in place.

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

Pure parsing/classification logic has JVM unit tests:

```bash
.\gradlew.bat testReleaseUnitTest
```

Local builds carry no `UPDATE_TOKEN` unless you set the `UPDATE_TOKEN` environment variable
for the build, so the in-app updater reports "not configured" for them.
`MediaGrab.apk` in the project root is the last hand-built signed release (v1.0); the real
feed is GitHub Releases.

---

## How it works

| Piece | What it does |
| --- | --- |
| `engine/YtDlpEngine.kt` | Drives yt-dlp: the **retry ladder**, image extraction, error text. |
| `engine/Quality.kt` | Format selection - the "highest quality" policy and the quality floor. |
| `engine/MediaInfo.kt` | Parses the metadata probe; decides whether a link is video or pictures. |
| `core/Failures.kt` | Classifies every failure: offline / transient / extraction / geo / permanent. |
| `download/Downloads.kt` | The queue: playlist batches, retries with backoff, parks offline, self-heals the engine, resumes. |
| `download/DownloadService.kt` | Foreground service + wake lock so a download survives everything being closed. |
| `core/JobStore.kt` | Persists the queue atomically so a process kill resumes rather than forgets. |
| `core/Connectivity.kt` | Knows when the phone is actually online. |
| `core/MediaStoreWriter.kt` | Publishes finished files so they appear in Gallery/Music at once. |
| `photo/PhotoExtractor.kt` | Fallback image extractor for X, Reddit and OpenGraph sites. |
| `update/AppUpdater.kt` | Self-update: polls GitHub Releases, downloads, checks SHA-256 and signature. |
| `update/UpdateWorker.kt` | WorkManager job: check every 15 min while online; never during a download. |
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
The same Settings (quality cap, video profile, audio format, subtitles) apply to every entry.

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
  Cancel, Retry failed, Remove, Open and Share all; expand it to see and control individual
  entries. Notifications are one summary when the playlist finishes, not one per entry.
- Playlist links are persisted in `queue.json`; active jobs are never dropped by the history
  cap. Each entry's `.part` lives in its own work directory so entries cannot collide.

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
  as "Waiting for a connection" and resumes by itself when the network returns.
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

- **Age-gated and private Instagram posts cannot be downloaded.** Instagram enforces this
  server-side against a logged-in adult account, and the app deliberately has no login.
  Every open-source downloader (yt-dlp, cobalt, gallery-dl, instaloader) confirms in writing
  that a logged-in session is the only route. The share sheet detects the gate and says so
  before any download is attempted.
- **Deleted content** is gone; nothing can fetch it.
- **YouTube is adversarial.** The daily update, self-healing and the ladder absorb most of
  it; occasional breakage between nightly builds is inherent.
- **Playlists download every entry.** There is no per-entry picker yet; deleted/private
  entries fail individually and the playlist card reports how many failed (Retry failed
  re-queues just those). Playlist entries are probed flat, so the per-entry quality floor
  has no probed height - each entry takes the best format its first working client offers,
  still respecting the resolution cap. A very large playlist can hit Android's six-hour
  background cap and resume when the app is opened, like any other queue.
- **App updates need one tap.** Android does not let a sideloaded app silently replace
  itself. MediaGrab downloads and verifies the new version by itself and then shows the
  system install confirmation; a single tap on **Install** finishes the update. The check runs
  every 15 minutes while the phone is online and at app open (throttled to once every 5
  minutes).
- **Prebuilt APK install only.** The updater is not part of the hand-built v1.0 APK; it
  arrives with the first release published by GitHub Actions.

---

## When something breaks

1. Open the failed item and tap **Show log** - that is yt-dlp's own output, which is almost
   always explicit about the cause. Failed jobs keep their log across restarts.
2. `Settings → Update engine now`. Most site breakages are already fixed upstream.
3. From the PC: `adb logcat -s YtDlpOut:D YtDlpEngine:I JsRuntime:I Downloads:I`

## Signing

`keystore.properties` + `mediagrab-release.jks` hold the local release key. Keep them - losing
the key means future builds can no longer upgrade an installed copy, only replace it. Both
are git-ignored; GitHub Actions gets the same key from the repository secrets listed above,
and the in-app updater only accepts APKs signed by this certificate. If the files are absent a
local build still works, falling back to the debug key.
