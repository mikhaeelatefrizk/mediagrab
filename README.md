# MediaGrab

A self-contained Android media downloader for the Galaxy S25. Share any link to it, pick
**Video** or **Audio**, and it saves the highest-quality version straight into your Gallery
or Music. No websites, no accounts, no ads, no size limits.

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
| `download/Downloads.kt` | The queue: retries with backoff, parks offline, self-heals the engine, resumes. |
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
  opening the app resumes it.

**Errors you actually see are real ones.** A job only reaches FAILED when it is genuinely
unrecoverable, and the message says which: private, deleted, age-restricted, or unsupported.

## Known limits

- **Age-gated and private Instagram posts cannot be downloaded.** Instagram enforces this
  server-side against a logged-in adult account, and the app deliberately has no login.
  Every open-source downloader (yt-dlp, cobalt, gallery-dl, instaloader) confirms in writing
  that a logged-in session is the only route. The share sheet detects the gate and says so
  before any download is attempted.
- **Deleted content** is gone; nothing can fetch it.
- **YouTube is adversarial.** The daily update, self-healing and the ladder absorb most of
  it; occasional breakage between nightly builds is inherent.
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
