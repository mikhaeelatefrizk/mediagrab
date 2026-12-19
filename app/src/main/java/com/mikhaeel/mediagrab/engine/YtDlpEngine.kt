package com.mikhaeel.mediagrab.engine

import android.content.Context
import android.util.Log
import com.mikhaeel.mediagrab.core.Cookies
import com.mikhaeel.mediagrab.core.EngineChannel
import com.mikhaeel.mediagrab.core.FailureKind
import com.mikhaeel.mediagrab.core.Failures
import com.mikhaeel.mediagrab.core.JsRuntime
import com.mikhaeel.mediagrab.core.MediaStoreWriter
import com.mikhaeel.mediagrab.core.Settings
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.coroutines.coroutineContext

/**
 * Everything that talks to yt-dlp.
 *
 * The engine is deliberately defensive about YouTube: a single extraction attempt is not
 * good enough in 2026, because PO-token enforcement and SABR rollouts break individual
 * player clients at different times. [attemptPlan] turns one logical download into an
 * ordered list of attempts using different `player_client` values and format strategies,
 * and we only report failure once every distinct one has been tried.
 *
 * One library fact shapes the error handling throughout: `YoutubeDL.execute` **throws**
 * `YoutubeDLException(stderr)` on any non-zero exit. So the response-based path only ever
 * sees exit code 0, and real failures arrive as exceptions whose message is raw stderr.
 */
object YtDlpEngine {

    private const val TAG = "YtDlpEngine"

    /**
     * Sites whose titles are generic enough to collide. Instagram names every reel
     * "Video by <account>", so four different clips from one account all land on the same
     * filename and MediaStore silently appends (1), (2), (3) - leaving you unable to tell
     * them apart. Appending the post id makes each unique and traceable back to the post.
     */
    private val GENERIC_TITLE_HOSTS = listOf("instagram.com", "facebook.com", "fb.watch")

    private val YOUTUBE_HOSTS = listOf("youtube.com", "youtu.be", "youtube-nocookie.com")

    sealed interface InitState {
        data object NotStarted : InitState
        data object Ready : InitState
        data class Failed(val message: String) : InitState
    }

    @Volatile
    var initState: InitState = InitState.NotStarted
        private set

    /** One attempt in the ladder: a different client or format strategy, tried in order. */
    private data class Attempt(
        val label: String,
        val extractorArgs: String?,
        /** Demand a minimum resolution, so this rung fails rather than downgrading. */
        val enforceFloor: Boolean = true,
        /**
         * Use the single-combined-file selector instead of the computed one.
         *
         * This is what makes a retry a real retry. Re-running the same selection produces
         * the same stream URLs, so when a media URL is dead the retry dies identically -
         * exactly what happened on an Instagram reel whose DASH pair 404'd twice in a row.
         */
        val progressive: Boolean = false,
    )

    /** Outcome of one rung, kept so the ladder can report the most informative failure. */
    private class RungFailure(val message: String, val kind: FailureKind)

    // ---------------------------------------------------------------- init

    suspend fun ensureInitialized(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        if (initState is InitState.Ready) return@withContext Result.success(Unit)
        synchronized(this@YtDlpEngine) {
            if (initState is InitState.Ready) return@synchronized
            try {
                val app = context.applicationContext
                YoutubeDL.init(app)
                FFmpeg.init(app)
                initState = InitState.Ready
                Log.i(TAG, "engine ready: yt-dlp=${YoutubeDL.version(app)} js=${JsRuntime.describe(app)}")
            } catch (e: Exception) {
                initState = InitState.Failed(e.message ?: e.javaClass.simpleName)
                Log.e(TAG, "engine init failed", e)
            }
        }
        when (val s = initState) {
            is InitState.Ready -> Result.success(Unit)
            is InitState.Failed -> Result.failure(IllegalStateException(s.message))
            InitState.NotStarted -> Result.failure(IllegalStateException("not initialized"))
        }
    }

    fun engineVersion(context: Context): String? =
        runCatching { YoutubeDL.version(context) }.getOrNull()

    /**
     * Pulls the newest yt-dlp from the channel chosen in Settings.
     *
     * Callers must not run this while a download is in flight: the library deletes and
     * recopies the yt-dlp archive in place, and a running Python process lazily imports
     * extractor modules from it. `Downloads.updateEngine` provides that exclusion.
     */
    suspend fun updateEngine(context: Context): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            ensureInitialized(context).getOrThrow()
            val channel = when (Settings.engineChannel.value) {
                EngineChannel.NIGHTLY -> YoutubeDL.UpdateChannel.NIGHTLY
                EngineChannel.STABLE -> YoutubeDL.UpdateChannel.STABLE
            }
            val status = YoutubeDL.updateYoutubeDL(context.applicationContext, channel)
            val version = YoutubeDL.version(context.applicationContext) ?: "unknown"
            "$status ($version)"
        }
    }

    fun cancel(processId: String): Boolean =
        runCatching { YoutubeDL.destroyProcessById(processId) }.getOrDefault(false)

    // ---------------------------------------------------------------- probe

    /**
     * Reads metadata without downloading. Used by the share sheet to decide whether the link
     * is video, audio-only, a playlist or a photo post, and to show a preview while the user
     * chooses.
     *
     * `--flat-playlist` is always on: on a playlist URL it makes yt-dlp list the entries
     * without expanding every video's formats (a pure playlist used to take four minutes and
     * dump 54 MB of JSON, where listing it takes a few seconds). On an ordinary video URL it
     * changes nothing. For a `watch?v=...&list=...` link `--no-playlist` still selects the
     * single video, preserving the existing behaviour; [forcePlaylist] flips that to list the
     * whole playlist as an extra option.
     */
    suspend fun probe(
        context: Context,
        url: String,
        processId: String? = null,
        log: (String) -> Unit = {},
        forcePlaylist: Boolean = false,
    ): Result<MediaInfo> = withContext(Dispatchers.IO) {
        ensureInitialized(context).onFailure { return@withContext Result.failure(it) }

        val jobContext = coroutineContext
        // Always have a kill handle, even for callers that did not pass a process id.
        val cancelId = processId ?: "probe-${java.util.UUID.randomUUID()}"
        var firstFailure: RungFailure? = null
        // The probe ignores floor and format strategy, so only the client matters here;
        // running byte-identical invocations three times gained nothing.
        for (attempt in attemptPlan(url).distinctBy { it.extractorArgs }) {
            try {
                jobContext.ensureActive()
                val request = baseRequest(context, url).apply {
                    addOption("--dump-single-json")
                    addOption("--flat-playlist")
                    if (forcePlaylist) addOption("--yes-playlist") else addOption("--no-playlist")
                    addOption("--skip-download")
                    // Without this, an image post dies on "There is no video in this post"
                    // and we never learn it is a photo. The flag downgrades that to a
                    // warning and still returns the metadata - including the `thumbnails`
                    // array, which for Instagram holds the actual full-size pictures.
                    addOption("--ignore-no-formats-error")
                }
                applyAttempt(request, attempt)

                val response = YoutubeDL.execute(request, cancelId, false) { _, _, _ ->
                    // Cancellation can arrive while the blocking execute() runs (e.g. the
                    // user dismisses the share sheet). Kill the process so it stops promptly.
                    if (!jobContext.isActive) cancel(cancelId)
                }
                jobContext.ensureActive()
                val jsonLine = response.out.lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.startsWith("{") }
                    ?: return@withContext Result.failure(
                        EngineException("The site returned nothing that could be read.")
                    )

                val info = MediaInfo.parse(jsonLine)
                val warnings = noMediaWarnings(response.err)
                val warning = warnings.firstOrNull().orEmpty()

                // `--ignore-no-formats-error` also silences every playability failure on
                // sites like YouTube (private, removed, age-gated, bot check). Those arrive
                // as "no formats" with placeholder thumbnails, and the real reason is in a
                // WARNING line. A picture post is only confirmed when the extractor either
                // said nothing or said "There is no video in this post" - not when it failed
                // for another reason (rate limit, login wall) and still left thumbnails.
                val photoConfirmed = isConfirmedPhoto(info, warnings)

                if (info.isPlaylist && !photoConfirmed) {
                    if (info.playlistEntries.isNotEmpty()) {
                        log("probe ok (playlist, ${info.playlistEntries.size} items) via ${attempt.label}")
                        return@withContext Result.success(info)
                    }
                    val message = warning.ifBlank { "This playlist has no downloadable items." }
                    val kind = Failures.classify(message)
                    log("empty playlist via ${attempt.label}: $message")
                    if (firstFailure == null) firstFailure = RungFailure(message, kind)
                    if (kind == FailureKind.OFFLINE) break
                    continue
                }

                if (info.hasNoMedia && !photoConfirmed) {
                    val message = warning.ifBlank { "This link has no downloadable media." }
                    val kind = Failures.classify(message)
                    log("probe found no media via ${attempt.label}: $message")
                    if (firstFailure == null) firstFailure = RungFailure(message, kind)
                    // One client's verdict is not the site's: an "unavailable" from the web
                    // client is routinely playable through tv or web_embedded, exactly as the
                    // download ladder would find. Only a dead network ends the search early.
                    if (kind == FailureKind.OFFLINE) break
                    continue
                }

                log("probe ok via ${attempt.label}")
                return@withContext Result.success(info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: YoutubeDL.CanceledException) {
                throw CancellationException("cancelled")
            } catch (e: Exception) {
                val message = cleanMessage(e)
                val kind = Failures.classify(message)
                log("probe error via ${attempt.label}: $message")
                if (firstFailure == null) firstFailure = RungFailure(message, kind)
                // Every client gets its turn, as in download(); only a dead network ends it.
                if (kind == FailureKind.OFFLINE) break
            }
        }
        Result.failure(EngineException(firstFailure?.message ?: "Could not read this link."))
    }

    // ---------------------------------------------------------------- download

    /**
     * Downloads into [destination], which must be a directory owned by this job.
     * Produced files are simply "whatever ended up in here" of the requested kind.
     *
     * Partial `.part`/`.ytdl` files are kept between rungs and across process death so a
     * retry resumes where it stopped (yt-dlp's default `--continue` behaviour). Different
     * rungs pick different format ids and therefore different `.part` names, so a leftover
     * from one rung is harmless to the next and is swept away when the job ends.
     */
    suspend fun download(
        context: Context,
        spec: DownloadSpec,
        destination: File,
        processId: String,
        log: (String) -> Unit = {},
        onProgress: (percent: Float, etaSeconds: Long) -> Unit = { _, _ -> },
    ): Result<List<File>> = withContext(Dispatchers.IO) {
        ensureInitialized(context).onFailure { return@withContext Result.failure(it) }
        destination.mkdirs()

        val jobContext = coroutineContext
        var firstFailure: RungFailure? = null
        var lastProgress = -1f
        var lastEta = -1L

        for (attempt in distinctRungs(spec)) {
            try {
                jobContext.ensureActive()
                val request = buildDownloadRequest(context, spec, destination, attempt)
                applyAttempt(request, attempt)

                val floor = spec.qualityFloor()?.takeIf { attempt.enforceFloor }
                log("downloading via ${attempt.label}" + (floor?.let { " (min ${it}p)" } ?: ""))
                YoutubeDL.execute(request, processId, false) { progress, eta, line ->
                    // Cancellation can arrive while the blocking execute() runs. Kill the
                    // process rather than letting a cancelled download run to completion.
                    if (!jobContext.isActive) {
                        cancel(processId)
                    } else {
                        // The library re-sends the last known progress with every output line;
                        // only forward genuine changes so the UI is not rewritten per log line.
                        if (progress >= 0f && (progress != lastProgress || eta != lastEta)) {
                            lastProgress = progress
                            lastEta = eta
                            onProgress(progress, eta)
                        }
                        if (line.isNotBlank()) log(line.trimEnd())
                    }
                }
                jobContext.ensureActive()

                val produced = producedFor(destination, spec.mode)
                if (produced.isNotEmpty()) {
                    log("done via ${attempt.label}: ${produced.joinToString { it.name }}")
                    return@withContext Result.success(produced)
                }

                // Exit 0 but nothing of the requested kind: yt-dlp considered the job done
                // (e.g. a post with pictures only) but we have no video/audio to show for it.
                val leftovers = nonMediaLeftovers(destination)
                val message = "yt-dlp finished without producing a ${spec.mode.name.lowercase()} file" +
                    if (leftovers.isEmpty()) "." else " - only ${leftovers.joinToString(limit = 3)}."
                log("attempt ${attempt.label} produced nothing usable")
                if (firstFailure == null) firstFailure = RungFailure(message, Failures.classify(message))
                cleanBetweenRungs(destination)
            } catch (e: CancellationException) {
                throw e
            } catch (e: YoutubeDL.CanceledException) {
                // The user pressed cancel. Without this the ladder would treat it as a
                // failed attempt and cheerfully start downloading again on the next rung.
                throw CancellationException("cancelled")
            } catch (e: Exception) {
                val message = cleanMessage(e)
                val kind = Failures.classify(message)
                log("attempt ${attempt.label} error: $message")
                if (firstFailure == null) firstFailure = RungFailure(message, kind)
                cleanBetweenRungs(destination)

                // No client can help with these; burning every rung (each with its own
                // --retries) only delays the right response.
                if (kind == FailureKind.OFFLINE || isNoVideoError(message)) break
            }
        }

        val failure = firstFailure ?: RungFailure("Download failed.", FailureKind.PERMANENT)
        Result.failure(EngineException(failure.message))
    }

    /**
     * Saves the pictures from a post that contains no video.
     *
     * This exists because yt-dlp already solves the hard part. Its Instagram extractor sets
     * up an anonymous session, passes the accessibility check and parses the post - it
     * simply refuses to emit anything when there are no video formats, discarding the images
     * it already holds in `thumbnails`. `--ignore-no-formats-error` turns that refusal into a
     * warning, and `--write-thumbnail` then writes the full-size picture to disk.
     *
     * Reusing yt-dlp here rather than scraping ourselves matters: every plain-HTTP route to
     * Instagram is dead (the API 404s, the embed and post pages return a JS-only shell), yet
     * yt-dlp gets through.
     */
    suspend fun downloadImages(
        context: Context,
        url: String,
        destination: File,
        processId: String,
        log: (String) -> Unit = {},
    ): Result<List<File>> = withContext(Dispatchers.IO) {
        ensureInitialized(context).onFailure { return@withContext Result.failure(it) }
        destination.mkdirs()

        val jobContext = coroutineContext
        return@withContext try {
            jobContext.ensureActive()
            val request = baseRequest(context, url).apply {
                addOption("--ignore-no-formats-error")
                addOption("--skip-download")
                addOption("--write-thumbnail")
                // Carousels come back as a playlist, one entry per slide, so this is what
                // turns a multi-picture post into every picture rather than just the first.
                addOption("--yes-playlist")
                addOption("-P", destination.absolutePath)
                addOption("-o", outputTemplate(url, forImages = true))
            }

            log("fetching images via yt-dlp")
            val response = YoutubeDL.execute(request, processId, false) { _, _, line ->
                if (!jobContext.isActive) {
                    cancel(processId)
                } else if (line.isNotBlank()) {
                    log(line.trimEnd())
                }
            }
            jobContext.ensureActive()

            val images = producedFor(destination, MediaMode.PHOTO)
            if (images.isNotEmpty()) {
                log("got ${images.size} image(s) from yt-dlp")
                Result.success(images)
            } else {
                Result.failure(
                    EngineException(
                        noMediaReason(response.err)
                            .ifBlank { "yt-dlp returned no images." }
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: YoutubeDL.CanceledException) {
            throw CancellationException("cancelled")
        } catch (e: Exception) {
            Result.failure(EngineException(cleanMessage(e)))
        }
    }

    // ---------------------------------------------------------------- produced files

    /**
     * Files of the *requested* kind that a run left behind - and only those.
     *
     * `--embed-thumbnail` writes a `.jpg` next to the video before embedding it; if that
     * step fails the picture survives, and without this filter it would be published to
     * Pictures alongside (or instead of) the video. Subtitle and `.description` sidecars are
     * already excluded by [MediaStoreWriter.isMediaFile].
     */
    private fun producedFor(directory: File, mode: MediaMode): List<File> {
        val wanted = when (mode) {
            MediaMode.VIDEO -> "video/"
            MediaMode.AUDIO -> "audio/"
            MediaMode.PHOTO -> "image/"
        }
        return directory.walkTopDown()
            .filter { it.isFile && MediaStoreWriter.isMediaFile(it) }
            .filter { MediaStoreWriter.mimeOf(it).startsWith(wanted) }
            .sortedBy { it.name }
            .toList()
    }

    /**
     * Between rungs, remove finished outputs and sidecars but keep `.part`/`.ytdl` so a
     * later rung or a backoff retry can resume rather than restart.
     */
    private fun cleanBetweenRungs(directory: File) {
        directory.listFiles()?.forEach { entry ->
            if (entry.isDirectory) {
                entry.deleteRecursively()
            } else if (!entry.name.endsWith(".part") && !entry.name.endsWith(".ytdl")) {
                entry.delete()
            }
        }
    }

    /** For the "exit 0 but nothing produced" case: whatever non-media files it did leave. */
    private fun nonMediaLeftovers(directory: File): List<String> =
        directory.listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()

    // ---------------------------------------------------------------- request building

    private fun baseRequest(context: Context, url: String): YoutubeDLRequest = YoutubeDLRequest(url).apply {
        // Never read a user config file; the app's behaviour must be fully predictable.
        addOption("--ignore-config")
        addOption("--no-mtime")
        addOption("--retries", "10")
        addOption("--fragment-retries", "10")
        addOption("--socket-timeout", "30")
        // Optional user-supplied account cookies (age-gated / private posts). The file lives
        // in app-private no-backup storage and is never logged; omitting it keeps the
        // anonymous path identical to before.
        if (Cookies.isPresent(context)) {
            addOption("--cookies", Cookies.file(context).absolutePath)
        }
    }

    /**
     * Output filename template.
     *
     * Most sites give a title that already identifies the video, so the name stays clean.
     * For sites where the title is boilerplate (see [GENERIC_TITLE_HOSTS]) the post id is
     * appended, because otherwise every clip from one account overwrites into
     * `name (1).mp4`, `name (2).mp4` and becomes impossible to tell apart.
     */
    private fun outputTemplate(
        url: String,
        forImages: Boolean = false,
        playlistPrefix: String? = null,
    ): String {
        // `%(playlist_index& {}|)s` renders " 2", " 3" ... for carousel slides and nothing
        // for a single item; a bare %(playlist_index)s would render the literal "NA".
        val index = if (forImages) "%(playlist_index& {}|)s" else ""
        val prefix = playlistPrefix.orEmpty()
        return if (GENERIC_TITLE_HOSTS.any { url.contains(it, ignoreCase = true) }) {
            "${prefix}%(title).90B$index [%(id)s].%(ext)s"
        } else {
            "${prefix}%(title).110B$index.%(ext)s"
        }
    }

    /**
     * "001 - " style prefix for playlist entries, so files sort in playlist order in the
     * gallery/music app. Width grows with the playlist size (2 digits up to 99, 3 up to 999).
     * Locale.ROOT matters here: an Arabic/Hindi locale would otherwise write non-ASCII digits.
     */
    private fun playlistPrefix(index: Int?, size: Int?): String? {
        if (index == null || index <= 0) return null
        val width = maxOf(2, (size ?: index).coerceAtLeast(1).toString().length)
        return String.format(Locale.ROOT, "%0${width}d - ", index)
    }

    private fun buildDownloadRequest(
        context: Context,
        spec: DownloadSpec,
        destination: File,
        attempt: Attempt,
    ): YoutubeDLRequest =
        baseRequest(context, spec.url).apply {
            addOption("-P", destination.absolutePath)
            addOption("--no-overwrites")
            addOption("--no-playlist")
            addOption("-o", outputTemplate(spec.url, playlistPrefix = playlistPrefix(spec.playlistIndex, spec.playlistSize)))
            // Parallel fragment fetching is where most of the speed comes from on YouTube's
            // DASH streams.
            addOption("--concurrent-fragments", "8")

            addOption("-f", selectorFor(spec, attempt))
            spec.formatSort()?.let { addOption("-S", it) }

            when (spec.mode) {
                MediaMode.AUDIO -> {
                    addOption("-x")
                    addOption("--audio-format", spec.audioFormat.ytDlpFormat)
                    addOption("--audio-quality", spec.audioFormat.quality)
                    addOption("--embed-thumbnail")
                    addOption("--embed-metadata")
                }

                MediaMode.VIDEO -> {
                    // Single value, not "mp4/mkv": with a list yt-dlp is free to pick
                    // Matroska, and every Instagram reel came out as .mkv, which Samsung
                    // Gallery handles inconsistently. MP4 holds H.264, AV1 and VP9 fine.
                    addOption("--merge-output-format", "mp4")
                    addOption("--embed-thumbnail")
                    addOption("--embed-metadata")
                    addOption("--embed-chapters")
                    if (spec.embedSubtitles) {
                        // `--embed-subs` implies downloading them; yt-dlp deletes the sidecar
                        // after embedding by default. (`--compat-options no-keep-subs`, once
                        // used here, actually *disables* the download - subtitles silently
                        // stopped existing.) `-live_chat` excludes only the live-chat track;
                        // auto-generated captions are not requested at all.
                        addOption("--embed-subs")
                        addOption("--sub-langs", "all,-live_chat")
                    }
                }

                MediaMode.PHOTO -> error("PHOTO downloads go through downloadImages()")
            }
        }

    private fun selectorFor(spec: DownloadSpec, attempt: Attempt): String =
        if (attempt.progressive) spec.progressiveSelector() else spec.formatSelector(attempt.enforceFloor)

    private fun applyAttempt(request: YoutubeDLRequest, attempt: Attempt) {
        attempt.extractorArgs?.let { request.addOption("--extractor-args", it) }
    }

    /**
     * The retry ladder.
     *
     * Attempt 1 is yt-dlp's own default client set, which is right the vast majority of the
     * time. The rest exist for YouTube specifically: `web_embedded` and `tv` do not require a
     * GVS PO token at all, which makes them the reliable escape hatch when YouTube tightens
     * enforcement on the default client. The floor-less rungs come last - a 360p file beats
     * no file, but only once real quality has genuinely been tried on more than one client.
     */
    private fun attemptPlan(url: String): List<Attempt> {
        val isYouTube = YOUTUBE_HOSTS.any { url.contains(it, ignoreCase = true) }

        if (!isYouTube) {
            return listOf(
                Attempt("default", null),
                Attempt("default(any quality)", null, enforceFloor = false),
                // Different strategy, not just looser limits: one combined file instead of
                // separate video+audio streams, which on Instagram means the progressive MP4
                // rather than the DASH pair that just failed.
                Attempt("progressive", null, enforceFloor = false, progressive = true),
            )
        }

        return listOf(
            Attempt("default", null),
            // web_embedded needs no GVS PO token and, unlike `tv`, still exposes the full
            // adaptive format list - so it is the best token-free shot at real quality.
            Attempt("web_embedded", "youtube:player_client=web_embedded"),
            Attempt("tv", "youtube:player_client=tv"),
            Attempt("android_vr", "youtube:player_client=android_vr"),
            Attempt("web+mweb", "youtube:player_client=web,mweb"),
            Attempt("any quality", null, enforceFloor = false),
            // A floor-less rung on a token-free client too: if the default client is the
            // broken one, "something beats nothing" must still be reachable.
            Attempt("web_embedded(any quality)", "youtube:player_client=web_embedded", enforceFloor = false),
            Attempt("progressive", null, enforceFloor = false, progressive = true),
        )
    }

    /**
     * Drops rungs that would issue an identical yt-dlp command to an earlier one. For AUDIO
     * the floor is null, so "any quality" would exactly repeat "default"; for a paste-path
     * VIDEO with no probe there is no floor either.
     */
    private fun distinctRungs(spec: DownloadSpec): List<Attempt> =
        attemptPlan(spec.url).distinctBy { it.extractorArgs to selectorFor(spec, it) }

    // ---------------------------------------------------------------- errors

    class EngineException(message: String) : Exception(message)

    /**
     * Recognises "this post has pictures, not video" so the caller can switch to the image
     * path instead of reporting a dead end. Deliberately narrow: yt-dlp's generic
     * "no video formats found" fires for *any* broken extractor and must not be here, or an
     * extraction failure would be "fixed" by saving the poster frame.
     */
    fun isNoVideoError(message: String?): Boolean {
        val text = message?.lowercase() ?: return false
        return "there is no video in this post" in text ||
            "no video could be found" in text
    }

    /**
     * Readable text for a thrown failure. The library throws `YoutubeDLException` whose
     * message is raw stderr, so this - not the response path - is where nearly every real
     * error arrives.
     */
    private fun cleanMessage(e: Exception): String =
        lastError(e.message.orEmpty())
            .ifBlank { lastLine(e.message.orEmpty()) ?: e.javaClass.simpleName }

    /** The last non-empty line, bounded - never the whole of a multi-page stderr. */
    private fun lastLine(text: String): String? =
        text.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }?.take(300)

    /**
     * The definitive line of a failed run. yt-dlp prints its final `ERROR:` last, after any
     * retries, so the last such line is the one that matters - failing that, the last line
     * of anything at all, since the library throws raw stderr as the exception message.
     */
    private fun lastError(stderr: String): String {
        val lines = stderr.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val line = lines.lastOrNull { it.startsWith("ERROR:") } ?: lines.lastOrNull()
        return tidy(line.orEmpty().removePrefix("ERROR:"))
    }

    /**
     * Every informative warning in a run's stderr, in order. Under
     * `--ignore-no-formats-error` yt-dlp prints the extractor's message first
     * ("[youtube] This video is unavailable") and then its own wrapper lines ("No video
     * formats found!", "Requested format is not available"), which add nothing - so those
     * wrapper lines are dropped. Unlike errors, the *first* remaining warning is the one
     * to show; later ones may include the "no video in this post" confirmation.
     */
    internal fun noMediaWarnings(stderr: String): List<String> =
        stderr.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("WARNING:") }
            .map { it.removePrefix("WARNING:").trim() }
            .filter { line ->
                val lower = line.lowercase()
                WRAPPER_WARNINGS.none { it in lower } &&
                    !("yt-dlp version" in lower && "is older than" in lower)
            }
            .map(::tidy)
            .filter { it.isNotBlank() }
            .toList()

    /**
     * True only when the extractor confirmed an image post: it either stayed silent (apart
     * from wrapper lines) or explicitly said there is no video in this post. Any other
     * warning - rate limit, login wall, private video - means leftover thumbnails are not
     * the post's pictures and the real failure must surface instead. Checking *all*
     * warnings matters: a harmless notice printed before the confirmation must not turn a
     * photo post into a failure.
     */
    internal fun isConfirmedPhoto(info: MediaInfo, warnings: List<String>): Boolean =
        info.isPhotoOnly && (warnings.isEmpty() || warnings.any { isNoVideoError(it) })

    private fun noMediaReason(stderr: String): String = noMediaWarnings(stderr).firstOrNull().orEmpty()

    private val WRAPPER_WARNINGS = listOf(
        "no video formats found",
        "requested format is not available",
    )

    /** Strips yt-dlp's boilerplate tail and trailing punctuation, and caps length for the UI. */
    private fun tidy(line: String): String =
        line.trim().replace(BOILERPLATE, "").trim().trimEnd(';', ',', '.', ' ').take(300)

    /**
     * yt-dlp appends "please report this issue..." / "Confirm you are on the latest
     * version..." to extractor errors. It is noise to the user, and the punctuation before
     * it varies - matching only on a semicolon (as this once did) let it through intact.
     */
    private val BOILERPLATE = Regex(
        """\s*[;.,]?\s*(please report this issue.*|confirm you are on the latest version.*|use --cookies.*)""",
        RegexOption.IGNORE_CASE,
    )
}
