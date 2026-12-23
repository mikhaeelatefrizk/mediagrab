package com.mikhaeel.mediagrab.download

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.mikhaeel.mediagrab.core.Connectivity
import com.mikhaeel.mediagrab.core.Diagnostics
import com.mikhaeel.mediagrab.core.DownloadHistory
import com.mikhaeel.mediagrab.core.FailureKind
import com.mikhaeel.mediagrab.core.Failures
import com.mikhaeel.mediagrab.core.JobStore
import com.mikhaeel.mediagrab.core.MediaStoreWriter
import com.mikhaeel.mediagrab.core.Notifications
import com.mikhaeel.mediagrab.core.Naming
import com.mikhaeel.mediagrab.core.SaveBatch
import com.mikhaeel.mediagrab.core.SaveIntegrity
import com.mikhaeel.mediagrab.core.SavedFile
import com.mikhaeel.mediagrab.core.Settings
import com.mikhaeel.mediagrab.core.TrackedPlaylists
import com.mikhaeel.mediagrab.engine.DownloadSpec
import com.mikhaeel.mediagrab.engine.MediaMode
import com.mikhaeel.mediagrab.engine.PlaylistEntry
import com.mikhaeel.mediagrab.engine.YtDlpEngine
import com.mikhaeel.mediagrab.photo.PhotoExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * The download queue.
 *
 * Its job is to make a download something you start once and stop thinking about. Losing
 * signal, a rate limit, a site changing its markup, or Android killing the process are all
 * recovered from automatically; only a genuinely unrecoverable failure is ever surfaced.
 */
object Downloads {

    private const val TAG = "Downloads"
    private const val MAX_CONCURRENT = 2
    private const val MAX_LOG_LINES = 400

    /** Backoff schedule for transient failures: three retries, four attempts in total. */
    private val BACKOFF_MS = listOf(30_000L, 120_000L, 480_000L)

    /**
     * Pause after connectivity returns, doubled per consecutive offline outcome (3s ... 96s).
     * Android reports a freshly reconnected network as validated a few seconds before DNS
     * answers for this process; without this, a job re-launched yt-dlp several times in a
     * row against a network that "was up" (seen on the S25 after airplane mode, 6 Sep 2026).
     */
    private const val OFFLINE_GRACE_MS = 3_000L
    private const val OFFLINE_GRACE_MAX_DOUBLINGS = 5

    /**
     * Consecutive offline outcomes tolerated while the phone itself is online (about three
     * minutes of paused retries). Past that the host is the problem - a dead domain resolves
     * to "no address" forever - and the job must fail rather than wait for a connection
     * that already exists.
     */
    private const val OFFLINE_STREAK_LIMIT = 6

    /** A site-parsing failure triggers at most one engine refresh per hour. */
    private val SELF_HEAL_INTERVAL_MS = TimeUnit.HOURS.toMillis(1)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(MAX_CONCURRENT)
    private val running = ConcurrentHashMap<String, Job>()
    /**
     * The yt-dlp process id of the worker currently transferring each job. Unique per worker
     * run (never just the job id), so a stale worker unwinding from a cancel can only ever
     * kill its own process - not the one a Retry or resume started for the same job.
     */
    private val activeProcesses = ConcurrentHashMap<String, String>()
    /** Playlists whose "finished" summary has already been posted, so it is posted once. */
    private val notifiedPlaylists = ConcurrentHashMap.newKeySet<String>()
    /** Serializes "is this playlist terminal?" with marking it notified, so it cannot be missed. */
    private val notifyLock = Any()
    /** Leading "001 - " prefix on saved playlist filenames. */
    private val PLAYLIST_PREFIX = Regex("^\\d+ - ")
    private val queueLock = Any()
    private val lastSelfHeal = AtomicLong(0L)

    private val _jobs = MutableStateFlow<List<DownloadJob>>(emptyList())
    val jobs: StateFlow<List<DownloadJob>> = _jobs.asStateFlow()

    private val _paused = MutableStateFlow(false)
    val paused: StateFlow<Boolean> = _paused.asStateFlow()

    private var networkObserver: Job? = null

    @Volatile private var appContext: Context? = null

    /** Result of one playlist enqueue: what was added and why entries were skipped. */
    data class PlaylistEnqueueResult(
        val added: Int,
        val skippedQueued: Int,
        val skippedDownloaded: Int,
    ) {
        val skipped: Int get() = skippedQueued + skippedDownloaded
    }

    private fun networkAllowed(): Boolean =
        Connectivity.isOnline() && (!Settings.wifiOnly.value || Connectivity.isUnmetered())

    // ------------------------------------------------------------------ lifecycle

    /**
     * Reloads the queue from disk and restarts anything that was unfinished.
     *
     * Called once at process start, which is exactly when Android has just killed us
     * mid-download and the user is expecting their file to still be coming.
     */
    fun restore(context: Context) {
        val app = context.applicationContext
        appContext = app
        _paused.value = Settings.queuePaused.value
        startNetworkObserver(app)
        if (_jobs.value.isNotEmpty()) return

        val saved = JobStore.load(app)
        if (saved.isEmpty()) return
        _jobs.value = saved

        val resumable = saved.filter { !it.isTerminal }
        Log.i(TAG, "restored ${saved.size} job(s), ${resumable.size} unfinished")
        Diagnostics.event(TAG, "restored ${saved.size} job(s), ${resumable.size} unfinished, paused=${_paused.value}")
        if (resumable.isEmpty() || _paused.value) return

        startService(app)
        resumable.forEach { job -> launchWorker(app, job.id) }
    }

    /**
     * Resumes work automatically when the network becomes usable under the current policy
     * (Wi-Fi returns, the phone reconnects after a pause, or Wi-Fi-only is turned off).
     * Workers parked inside [waitForNetwork] wake themselves; this observer covers jobs
     * parked by [pauseForSystemLimit] or [enforceNetworkPolicy] whose workers were detached.
     */
    private fun startNetworkObserver(app: Context) {
        if (networkObserver?.isActive == true) return
        networkObserver = scope.launch {
            combine(
                Connectivity.online,
                Connectivity.unmetered,
                Settings.wifiOnly,
            ) { online, unmetered, wifiOnly -> online && (!wifiOnly || unmetered) }
                .distinctUntilChanged()
                .collect { allowed -> if (allowed) resumeIfNeeded(app) }
        }
    }

    /**
     * Registers a worker's Job handle before the coroutine can run, so ownership checks
     * (`running[id] === self`) never race with a worker that starts instantly on launch().
     */
    private fun launchWorker(app: Context, id: String) {
        // Registration is under queueLock so a finishing old worker cannot delete the work
        // directory between registration and the new worker's first mkdirs(). While the
        // queue is manually paused jobs stay queued without a coroutine; resumeAll() starts
        // them later. Network policy is enforced inside the worker (it parks itself), so a
        // job without a usable connection still gets its worker when started.
        if (_paused.value) return
        synchronized(queueLock) {
            if (_paused.value) return
            // Several callers check "not in running" outside this lock (enqueue, resume,
            // restore, the network observer). Without a guarded insert two workers could
            // own the same job id and run two yt-dlp processes into one work directory.
            if (running.containsKey(id)) return
            val worker = scope.launch(start = CoroutineStart.LAZY) { run(app, id) }
            running[id] = worker
            worker.start()
        }
    }

    private fun workDirFor(context: Context, id: String): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "work/$id")

    /**
     * Restarts the foreground service if active jobs exist but it is not running - the
     * recovery path after Android's six-hour background limit parked everything.
     */
    fun resumeIfNeeded(context: Context) {
        val app = context.applicationContext
        appContext = app
        startNetworkObserver(app)
        if (_paused.value || !networkAllowed()) return
        val stalled = _jobs.value.filter { it.isActive && it.id !in running.keys }
        if (stalled.isEmpty()) return
        Log.i(TAG, "resuming ${stalled.size} parked download(s)")
        startService(app)
        stalled.forEach { job -> launchWorker(app, job.id) }
    }

    /** Pauses every unfinished transfer; resumes only when the user taps Resume all. */
    fun pauseAll(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (_paused.value) return
        Settings.setQueuePaused(true)
        _paused.value = true
        synchronized(queueLock) {
            _jobs.value.filter { it.isActive && it.status != JobStatus.SAVING }.forEach { job ->
                running.remove(job.id)?.cancel()
                activeProcesses.remove(job.id)?.let { YtDlpEngine.cancel(it) }
            }
            _jobs.update { list ->
                list.map {
                    if (it.isActive && it.status != JobStatus.SAVING) it.copy(
                        status = JobStatus.WAITING,
                        statusLine = "Paused",
                        resumeAt = 0L,
                    ) else it
                }
            }
        }
        persist()
        Diagnostics.event(TAG, "queue paused by user")
    }

    /** Resumes everything paused by [pauseAll] (or queued while paused). */
    fun resumeAll(context: Context) {
        val app = context.applicationContext
        appContext = app
        startNetworkObserver(app)
        if (!_paused.value) {
            resumeIfNeeded(app)
            return
        }
        Settings.setQueuePaused(false)
        _paused.value = false
        val active = _jobs.value.filter { it.isActive }
        if (active.isEmpty()) return
        startService(app)
        active.filter { it.id !in running.keys }.forEach { job -> launchWorker(app, job.id) }
        Diagnostics.event(TAG, "queue resumed by user (${active.size} active job(s))")
    }

    /**
     * Called when Wi-Fi-only is switched on while a metered network is active: interrupts
     * running transfers and parks them until an unmetered network returns. The connectivity
     * observer calls [resumeIfNeeded] as soon as Wi-Fi comes back.
     */
    fun enforceNetworkPolicy() {
        if (!Settings.wifiOnly.value || Connectivity.isUnmetered()) return
        var parked = 0
        synchronized(queueLock) {
            _jobs.value.filter { it.isActive && it.status != JobStatus.SAVING }.forEach { job ->
                running.remove(job.id)?.cancel()
                activeProcesses.remove(job.id)?.let { YtDlpEngine.cancel(it) }
                parked++
            }
            if (parked > 0) {
                _jobs.update { list ->
                    list.map {
                        if (it.isActive && it.status != JobStatus.SAVING) it.copy(
                            status = JobStatus.WAITING,
                            statusLine = "Waiting for Wi-Fi",
                            resumeAt = 0L,
                        ) else it
                    }
                }
            }
        }
        if (parked > 0) {
            persist()
            Diagnostics.event(TAG, "parked $parked job(s) for Wi-Fi-only policy")
        }
    }

    /**
     * Called by the service when Android's dataSync time limit fires: the transfers can no
     * longer be protected, so stop them cleanly and mark them resumable.
     *
     * The worker handle is removed from [running] *before* it is cancelled. That makes the
     * worker's own CancellationException handler see it no longer owns the job and leave the
     * WAITING status alone - previously it overwrote the pause with CANCELLED, so a job
     * parked by Android's six-hour limit never came back.
     */
    fun pauseForSystemLimit() {
        // A job already SAVING is copying bytes into MediaStore and cannot be interrupted;
        // detaching its worker here used to leave it SAVING forever (the final COMPLETED
        // mutation requires ownership). Let that copy finish under the service, and do not
        // touch the manual pause flag - only the user clears that.
        synchronized(queueLock) {
            _jobs.value.filter { it.isActive && it.status != JobStatus.SAVING }.forEach { job ->
                running.remove(job.id)?.cancel()
                activeProcesses.remove(job.id)?.let { YtDlpEngine.cancel(it) }
            }
            _jobs.update { list ->
                list.map {
                    if (it.isActive && it.status != JobStatus.SAVING) it.copy(
                        status = JobStatus.WAITING,
                        statusLine = "Paused by Android - open the app to continue",
                        resumeAt = 0L,
                    ) else it
                }
            }
        }
        persist()
    }

    /**
     * Adds a job. A non-terminal job for the same link and mode is returned instead of
     * being duplicated - sharing the same reel twice should not download it twice.
     */
    fun enqueue(
        context: Context,
        spec: DownloadSpec,
        title: String,
        thumbnail: String? = null,
    ): String {
        val app = context.applicationContext
        appContext = app
        startNetworkObserver(app)

        val id = UUID.randomUUID().toString()
        synchronized(queueLock) {
            _jobs.value.firstOrNull { !it.isTerminal && it.spec.url == spec.url && it.spec.mode == spec.mode }
                ?.let { return it.id }

            val pausedNow = _paused.value
            _jobs.update { current ->
                current + DownloadJob(
                    id = id,
                    spec = spec,
                    title = title.ifBlank { spec.url },
                    thumbnail = thumbnail,
                    status = if (pausedNow) JobStatus.WAITING else JobStatus.QUEUED,
                    statusLine = if (pausedNow) "Paused" else "Queued",
                )
            }
            persist()
        }

        if (!_paused.value) {
            startService(app)
            launchWorker(app, id)
        }
        return id
    }

    /**
     * Adds every entry of a playlist as its own job in one atomic batch.
     *
     * One job per entry is deliberate: each video gets its own retry ladder, offline
     * parking, backoff, self-heal, progress and failure state, so one deleted or private
     * video in a playlist fails alone instead of killing the whole download, and a process
     * kill resumes at the first unfinished entry. All entries share [DownloadJob.playlistId]
     * so the UI and notifications present them as one playlist.
     */
    fun enqueuePlaylist(
        context: Context,
        baseSpec: DownloadSpec,
        playlistTitle: String,
        thumbnail: String?,
        entries: List<PlaylistEntry>,
        playlistUrl: String? = null,
        skipAlreadyDownloaded: Boolean = true,
        track: Boolean = true,
        trackedEntryUrls: Collection<String>? = null,
        playlistTotal: Int? = null,
    ): PlaylistEnqueueResult {
        if (entries.isEmpty()) return PlaylistEnqueueResult(0, 0, 0)
        val app = context.applicationContext
        appContext = app
        startNetworkObserver(app)
        val playlistId = UUID.randomUUID().toString()
        val total = entries.size
        // Prefix width follows the whole playlist the user saw, not the picked subset, so a
        // 182-item list picked as items 1-10 still names files "001 - ...", "002 - ...".
        val prefixSize = maxOf(playlistTotal ?: 0, total, entries.maxOfOrNull { it.index } ?: 0)
        val pausedNow = _paused.value
        var skippedQueued = 0
        var skippedDownloaded = 0
        var added = 0

        synchronized(queueLock) {
            val current = _jobs.value
            val activeKeys = current
                .filter { !it.isTerminal }
                .map { it.spec.url to it.spec.mode }
                .toMutableSet()
            val newJobs = mutableListOf<DownloadJob>()
            entries.forEachIndexed { position, entry ->
                val key = entry.url to baseSpec.mode
                if (!activeKeys.add(key)) {
                    skippedQueued++
                    return@forEachIndexed
                }
                if (skipAlreadyDownloaded && DownloadHistory.isDownloaded(entry.url, baseSpec.mode)) {
                    skippedDownloaded++
                    return@forEachIndexed
                }
                val originalIndex = entry.index.takeIf { it > 0 } ?: (position + 1)
                val spec = baseSpec.copy(
                    url = entry.url,
                    expectedHeight = null,
                    playlistIndex = originalIndex,
                    playlistSize = prefixSize,
                )
                val fallbackTitle = entry.title.isBlank() || entry.titleIsFallback
                newJobs += DownloadJob(
                    id = UUID.randomUUID().toString(),
                    spec = spec,
                    title = entry.title.ifBlank { "Item $originalIndex" },
                    thumbnail = entry.thumbnail ?: thumbnail,
                    playlistId = playlistId,
                    playlistTitle = playlistTitle.ifBlank { "Playlist" },
                    playlistIndex = originalIndex,
                    // The card counts the jobs actually queued for this download, while the
                    // filename prefix keeps the original playlist width/position.
                    playlistCount = total,
                    titleIsPlaceholder = fallbackTitle,
                    status = if (pausedNow) JobStatus.WAITING else JobStatus.QUEUED,
                    statusLine = if (pausedNow) "Paused" else "Queued",
                )
            }
            if (newJobs.isNotEmpty()) {
                _jobs.update { it + newJobs }
                persist()
                added = newJobs.size
            }
        }

        if (added > 0) {
            if (track && !playlistUrl.isNullOrBlank()) {
                TrackedPlaylists.track(
                    context = app,
                    url = playlistUrl,
                    title = playlistTitle.ifBlank { "Playlist" },
                    thumbnail = thumbnail,
                    mode = baseSpec.mode,
                    videoProfile = baseSpec.videoProfile,
                    maxHeight = baseSpec.maxHeight,
                    audioFormat = baseSpec.audioFormat,
                    embedSubtitles = baseSpec.embedSubtitles,
                    // The baseline is the whole playlist the user saw, not just the subset
                    // queued: deliberately deselected items must not pop up as "new" later.
                    entryUrls = trackedEntryUrls ?: entries.map { it.url },
                )
            }
            Diagnostics.event(TAG, "enqueued playlist '$playlistTitle': added=$added skippedQueued=$skippedQueued skippedDownloaded=$skippedDownloaded")
            if (!_paused.value) {
                startService(app)
                _jobs.value.filter { it.playlistId == playlistId }.forEach { launchWorker(app, it.id) }
            }
        }
        return PlaylistEnqueueResult(added, skippedQueued, skippedDownloaded)
    }

    fun cancel(id: String, notify: Boolean = true) {
        var playlistId: String? = null
        var wasActive = false
        // Detach, kill and mark CANCELLED all under queueLock. A worker registering its
        // process id in that same lock can never slip between remove() and the kill, and a
        // worker reaching its finally block either sees the terminal state (and cleans the
        // work dir) or is still registered when cancel runs. A job with no worker at all
        // (parked/queued) gets its work dir deleted here, guarded so a Retry that already
        // registered its new worker is not wiped. The pre-update job is read in the same
        // critical section so a concurrent Retry cannot make the notify decision stale.
        synchronized(queueLock) {
            val before = _jobs.value.firstOrNull { it.id == id }
            playlistId = before?.playlistId
            wasActive = before?.isActive == true
            val w = running.remove(id)
            w?.cancel()
            activeProcesses.remove(id)?.let { YtDlpEngine.cancel(it) }
            _jobs.update { list ->
                list.map {
                    if (it.id == id && !it.isTerminal) it.copy(status = JobStatus.CANCELLED, statusLine = "Cancelled")
                    else it
                }
            }
            if (w == null) {
                val current = _jobs.value.firstOrNull { it.id == id }
                if (running[id] == null && (current == null || current.isTerminal)) {
                    appContext?.let { ctx -> runCatching { workDirFor(ctx, id).deleteRecursively() } }
                }
            }
        }
        persist()
        // Cancelling the last outstanding entries of a playlist must still post its summary
        // (the saved items would otherwise never be announced). Explicit removals pass
        // notify=false: removing a playlist should not pop a notification for it.
        if (notify && playlistId != null && wasActive) {
            appContext?.let { ctx -> maybeNotifyPlaylist(ctx, playlistId) }
        }
    }

    /** Cancels everything still active in a playlist; entries already SAVING finish saving. */
    fun cancelPlaylist(playlistId: String) {
        _jobs.value
            .filter { it.playlistId == playlistId && it.isActive && it.status != JobStatus.SAVING }
            .forEach { cancel(it.id) }
    }

    /** Re-queues failed or cancelled entries of a playlist, leaving successful ones alone. */
    fun retryFailedPlaylist(context: Context, playlistId: String, verifySaved: Boolean = false) {
        _jobs.value
            .filter { it.playlistId == playlistId && it.canRetry && it.unconfirmedOutput == null }
            .forEach { retry(context, it.id, verifySaved) }
    }

    /** Removes an entire playlist group, cancelling anything still in flight. */
    fun removePlaylist(playlistId: String) {
        val jobs = _jobs.value.filter { it.playlistId == playlistId }
        if (jobs.isEmpty()) return
        // Held across the removal so a finishing entry cannot post the summary for a
        // playlist that is being removed. Lock order notifyLock -> queueLock (via cancel).
        synchronized(notifyLock) {
            jobs.forEach { cancel(it.id, notify = false) }
            _jobs.update { list -> list.filterNot { it.playlistId == playlistId } }
            notifiedPlaylists.remove(playlistId)
        }
        persist()
    }

    /** Re-runs a failed or cancelled job in place - one card, not a duplicate. */
    fun retry(context: Context, id: String, verifySaved: Boolean = false, checkedOutput: String? = null) {
        val app = context.applicationContext
        appContext = app
        val job = _jobs.value.firstOrNull { it.id == id } ?: return
        if (!job.canRetry) return

        // Register the new worker, re-queue the job and release its playlist's notified mark
        // as one transition under notifyLock. That way a sibling entry finishing at the same
        // moment cannot post a summary from the old terminal state (it sees the re-queued
        // active entry), and an in-flight summary for the previous run finishes first.
        // The worker registration and the QUEUED state share queueLock as well: a concurrent
        // cancel() therefore either wins before this (it sees a terminal job and does nothing,
        // and the fresh worker starts normally) or runs after it (it sees the non-terminal job,
        // cancels the lazy worker and leaves the job CANCELLED) - never QUEUED without a worker.
        // Lock order is notifyLock -> queueLock, consistent with cancel/removePlaylist.
        startNetworkObserver(app)
        val worker = synchronized(notifyLock) {
            val w = synchronized(queueLock) {
                // A second tap must not replace a worker that already started.
                val latest = _jobs.value.firstOrNull { it.id == id } ?: return
                if (!latest.permitsRetry(verifySaved, checkedOutput)) return
                val pausedNow = _paused.value
                _jobs.update { list ->
                    list.map {
                        if (it.id == id) it.copy(
                            status = if (pausedNow) JobStatus.WAITING else JobStatus.QUEUED,
                            statusLine = if (pausedNow) "Paused" else "Queued",
                            progress = 0f,
                            attempts = 0,
                            resumeAt = 0L,
                            error = null,
                            // Keep all saved outputs reachable even if fetching fails or is cancelled.
                            log = emptyList(),
                        ) else it
                    }
                }
                if (!pausedNow) {
                    val nw = scope.launch(start = CoroutineStart.LAZY) { run(app, id) }
                    running[id] = nw
                    nw
                } else {
                    null
                }
            }
            job.playlistId?.let { notifiedPlaylists.remove(it) }
            w
        }
        persist()
        if (worker != null) {
            startService(app)
            worker.start()
        }
    }

    /**
     * Drop only routine history. Active or recoverable playlists keep completed siblings
     * so that totals, Open and Share all still refer to the complete group.
     */
    fun clearFinished() {
        synchronized(notifyLock) {
            _jobs.update { it.retainQueue(historyLimit = 0) }
            notifiedPlaylists.retainAll(_jobs.value.mapNotNull { it.playlistId }.toSet())
        }
        persist()
    }

    fun remove(id: String) {
        var playlistId: String? = null
        var wasActive = false
        // Same lock order as removePlaylist (notifyLock -> queueLock via cancel) so a finishing
        // sibling cannot post a summary while this entry is being removed, and removing the
        // last active entry of a playlist can still announce the entries that were saved.
        synchronized(notifyLock) {
            val job = _jobs.value.firstOrNull { it.id == id }
            playlistId = job?.playlistId
            wasActive = job?.isActive == true
            cancel(id, notify = false)
            _jobs.update { list -> list.filterNot { it.id == id } }
        }
        persist()
        if (wasActive && playlistId != null) {
            appContext?.let { ctx -> maybeNotifyPlaylist(ctx, playlistId) }
        }
    }

    /**
     * Moves the row containing [id] one step up or down in the on-screen queue (playlists
     * move as a whole group). Waiting workers for queued jobs are restarted in the new
     * order, so the change affects which transfers take the next free slot, not just the UI;
     * already-running transfers are left alone.
     */
    fun move(id: String, up: Boolean): Boolean {
        var moved = false
        var queuedToRestart: List<String> = emptyList()
        synchronized(queueLock) {
            val rows = jobRows(_jobs.value)
            val index = rows.indexOfFirst { row -> row.any { it.id == id } }
            if (index < 0) return@synchronized
            val target = if (up) index + 1 else index - 1
            if (target !in rows.indices) return@synchronized
            val nextRows = rows.toMutableList()
            val row = nextRows.removeAt(index)
            nextRows.add(target, row)
            // Reorder by id against the latest list inside _jobs.update: progress/log
            // updates do not take queueLock and must not be overwritten by this snapshot.
            _jobs.update { current ->
                val byId = current.associateBy { it.id }
                nextRows.flatMap { r -> r.mapNotNull { byId[it.id] } }
            }
            moved = true
            // Only workers still waiting for a slot (their job is still QUEUED) are
            // restarted. Their work dir is empty/non-terminal so the old worker's finally
            // leaves it alone; the replacement worker is registered cleanly below.
            queuedToRestart = _jobs.value
                .filter { it.status == JobStatus.QUEUED && running.containsKey(it.id) }
                .map { it.id }
            queuedToRestart.forEach { running.remove(it)?.cancel() }
        }
        if (!moved) return false
        persist()
        if (!_paused.value) {
            appContext?.let { ctx ->
                startService(ctx)
                val ids = queuedToRestart.toSet()
                // Also relaunch any active job that somehow has no worker (defensive: the
                // QUEUED -> RUNNING transition in run() is serialized under queueLock, so
                // the id list should already be exact).
                priorityJobIds(_jobs.value)
                    .filter { jobId ->
                        if (running.containsKey(jobId)) return@filter false
                        if (jobId in ids) return@filter true
                        val job = _jobs.value.firstOrNull { it.id == jobId } ?: return@filter false
                        job.isActive && (job.status == JobStatus.QUEUED || job.status == JobStatus.RUNNING)
                    }
                    .forEach { launchWorker(ctx, it) }
            }
        }
        return true
    }

    /** Groups jobs into UI rows (singles and playlists) in queue-list order. */
    private fun jobRows(jobs: List<DownloadJob>): List<List<DownloadJob>> {
        val rows = LinkedHashMap<String, MutableList<DownloadJob>>()
        for (job in jobs) {
            val key = job.playlistId?.let { "p:$it" } ?: "j:${job.id}"
            rows.getOrPut(key) { mutableListOf() }.add(job)
        }
        return rows.values.toList()
    }

    /** Job ids in on-screen priority order (top row first), playlists in entry order. */
    private fun priorityJobIds(jobs: List<DownloadJob>): List<String> {
        val order = mutableListOf<String>()
        for (row in jobRows(jobs).asReversed()) {
            val ordered = if (row.firstOrNull()?.playlistId != null) {
                row.sortedBy { it.playlistIndex }
            } else {
                row
            }
            ordered.forEach { order += it.id }
        }
        return order
    }

    /**
     * Refreshes yt-dlp with no download in flight.
     *
     * The library deletes and recopies the yt-dlp archive in place, and a running Python
     * process lazily imports extractor modules from it - so an update during a transfer can
     * break that transfer. Holding every permit makes updates and downloads mutually
     * exclusive; parked jobs are unaffected because they hold no permit.
     */
    suspend fun updateEngine(context: Context): Result<String> {
        // Acquire inside the try and count what was taken: a cancellation between the two
        // acquire() calls must not leak a permit, or the queue would deadlock for good.
        var held = 0
        try {
            repeat(MAX_CONCURRENT) { gate.acquire(); held++ }
            return YtDlpEngine.updateEngine(context)
        } finally {
            repeat(held) { gate.release() }
        }
    }

    // ------------------------------------------------------------------ worker

    private suspend fun run(context: Context, id: String) {
        val workDir = workDirFor(context, id)
        var selfHealedThisJob = false
        var offlineStreak = 0
        // Identity of this worker: a Retry issued while it is still unwinding from Cancel
        // re-queues the job under a new worker, and only the current owner may touch it.
        // Strict identity on purpose: a detached worker (removed by cancel/pause) is not
        // the owner, even though the map no longer contains the id.
        val self = requireNotNull(coroutineContext[Job]) { "worker coroutine has no Job" }
        fun ownsJob() = running[id] === self
        // Unique per worker run: a stale worker's yt-dlp callback can then only kill its
        // own process, never the process a Retry or resume started under the same job id.
        val processId = "$id:${UUID.randomUUID()}"

        val log: (String) -> Unit = { line ->
            if (ownsJob()) {
                appendLog(id, self, line)
                Log.d("YtDlpOut", line)
            }
        }

        try {
            while (true) {
                coroutineContext.ensureActive()
                if (!ownsJob()) return
                val job = _jobs.value.firstOrNull { it.id == id } ?: return
                if (job.status == JobStatus.CANCELLED) return

                // Park *before* taking a slot, never while holding one. A manual pause parks
                // too (the worker normally is not launched while paused, but a pause racing
                // a launch can land here).
                if (_paused.value) {
                    if (!mutateOwned(id, self) {
                            it.copy(status = JobStatus.WAITING, statusLine = "Paused", resumeAt = 0L)
                        }) return
                    persist()
                    return
                }
                if (!networkAllowed()) {
                    waitForNetwork(id, offlineStreak, self)
                    continue
                }

                val attemptStarted = System.currentTimeMillis()

                // The permit covers only the transfer. Waiting inside it would let two
                // parked jobs hold both slots and stall the entire queue - a job waiting
                // for signal or backing off must cost nothing.
                val outcome = gate.withPermit {
                    // Cancellation and supersession are checked inside the permit too: a
                    // worker detached between the loop check and here must not overwrite
                    // the state its Cancel just set. The transition itself takes queueLock
                    // so pauseAll/move (which snapshot statuses while holding it) either
                    // see QUEUED and detach this worker, or see RUNNING and leave it alone.
                    val started = synchronized(queueLock) {
                        coroutineContext.ensureActive()
                        mutateOwned(id, self) {
                            it.copy(
                                status = JobStatus.RUNNING,
                                statusLine = if (it.attempts > 0) "Retrying" else "Starting",
                                progress = 0f,
                                resumeAt = 0L,
                                error = null,
                            )
                        }
                    }
                    if (!started) throw CancellationException("superseded")
                    persist()
                    workDir.mkdirs()
                    // Register the process id under queueLock together with an ownership
                    // re-check: cancel()/pauseForSystemLimit() detach and kill in that same
                    // lock, so a stale worker can never overwrite the new worker's entry.
                    synchronized(queueLock) {
                        coroutineContext.ensureActive()
                        if (!ownsJob()) throw CancellationException("superseded")
                        activeProcesses[id] = processId
                    }
                    try {
                        fetch(context, id, self, processId, workDir, log)
                    } finally {
                        activeProcesses.remove(id, processId)
                    }
                }
                // A detached worker can still return normally from the blocking yt-dlp call
                // (e.g. with a failure Result). Never let it act on the job now owned by a
                // newer Retry/resume worker.
                coroutineContext.ensureActive()
                if (!ownsJob()) return

                val files = outcome.getOrNull()
                if (!files.isNullOrEmpty()) {
                    publish(context, id, files, self)
                    return
                }

                val error = outcome.exceptionOrNull()
                val kind = Failures.classify(error?.message)
                log("failure classified as $kind")
                if (kind != FailureKind.OFFLINE) offlineStreak = 0

                when (kind) {
                    // Offline is not a failure. Park and pick up where we left off.
                    FailureKind.OFFLINE -> {
                        if (Connectivity.isOnline() && offlineStreak >= OFFLINE_STREAK_LIMIT) {
                            fail(context, id, FailureKind.TRANSIENT, "The site's servers could not be reached.", self)
                            return
                        }
                        waitForNetwork(id, offlineStreak++, self)
                    }

                    // The site changed shape. A newer engine usually already knows about
                    // it, so refresh and try the whole ladder again before complaining. If
                    // another job refreshed the engine *after* this attempt began, this
                    // attempt never ran on the new engine - so it still deserves one retry.
                    FailureKind.EXTRACTION -> {
                        val refreshedSinceStart = lastSelfHeal.get() > attemptStarted
                        if (!selfHealedThisJob && (refreshedSinceStart || selfHeal(context, log))) {
                            selfHealedThisJob = true
                        } else {
                            fail(context, id, kind, error?.message, self)
                            return
                        }
                    }

                    FailureKind.TRANSIENT -> {
                        val attempts = _jobs.value.firstOrNull { it.id == id }?.attempts ?: 0
                        if (attempts >= BACKOFF_MS.size) {
                            fail(context, id, kind, error?.message, self)
                            return
                        }
                        val wait = BACKOFF_MS[attempts]
                        if (!mutateOwned(id, self) {
                                it.copy(
                                    status = JobStatus.WAITING,
                                    attempts = it.attempts + 1,
                                    resumeAt = System.currentTimeMillis() + wait,
                                    statusLine = "Retrying in ${formatEta(wait / 1000)}",
                                )
                            }) return
                        persist()
                        log("transient failure; retrying in ${wait / 1000}s")
                        delay(wait)
                        coroutineContext.ensureActive()
                        if (!ownsJob()) return
                        // The countdown has reached zero; if both slots are busy the card
                        // must say so instead of freezing on "Retrying in 30s".
                        if (gate.availablePermits == 0) {
                            mutateOwned(id, self) {
                                it.copy(statusLine = "Waiting for a free slot", resumeAt = 0L)
                            }
                        }
                    }

                    FailureKind.GEO_BLOCKED, FailureKind.PERMANENT -> {
                        fail(context, id, kind, error?.message, self)
                        return
                    }
                }
            }
        } catch (e: CancellationException) {
            // cancel() and pauseForSystemLimit() detach the worker from [running] before
            // cancelling it, so a detached worker must not touch the job: cancel() already
            // marked it CANCELLED, pause already marked it WAITING. Only a cancellation that
            // arrives while this worker is still the registered owner is handled here.
            if (ownsJob()) {
                mutate(id) {
                    if (it.isTerminal) it else it.copy(status = JobStatus.CANCELLED, statusLine = "Cancelled")
                }
                persist()
            }
        } catch (e: Exception) {
            Log.e(TAG, "job $id crashed", e)
            // A superseded/removed worker (e.g. Retry replaced it) must not fail the new job.
            if (ownsJob()) fail(context, id, Failures.classify(e.message), e.message, self)
        } finally {
            activeProcesses.remove(id, processId)
            // Only clear the scratch space once the job is genuinely over. A job that is
            // merely parked keeps its `.part` so a retry - or a restore after a process
            // kill - resumes instead of starting over. A job superseded by Retry keeps its
            // directory because the new worker may be using it. The check and the delete
            // run under queueLock, which Retry/launchWorker also take to register a new
            // worker, so a Retry cannot slip in between the check and the delete.
            synchronized(queueLock) {
                if (running[id] === self) running.remove(id)
                val current = _jobs.value.firstOrNull { it.id == id }
                if ((current == null || current.isTerminal) && running[id] == null) {
                    runCatching { workDir.deleteRecursively() }
                }
            }
        }
    }

    /** One full attempt: engine ladder, with the photo path as an automatic fallback. */
    private suspend fun fetch(
        context: Context,
        id: String,
        owner: Job,
        processId: String,
        workDir: File,
        log: (String) -> Unit,
    ): Result<List<File>> {
        val job = _jobs.value.firstOrNull { it.id == id }
            ?: return Result.failure(IllegalStateException("job vanished"))

        if (job.spec.mode == MediaMode.PHOTO) {
            return fetchPhotos(job.spec.url, workDir, processId, id, log)
        }

        val result = YtDlpEngine.download(
            context = context,
            spec = job.spec,
            destination = workDir,
            processId = processId,
            log = log,
            onProgress = { percent, eta ->
                // Owner-guarded: a stale worker past its cancellation check must not write
                // progress onto the job a newer Retry worker just re-queued.
                mutateOwned(id, owner) {
                    it.copy(progress = percent, statusLine = progressLabel(percent, eta))
                }
            },
        )

        // A picture post is not a failed video download. An explicit branch rather than
        // recoverCatching, which would swallow a CancellationException into a "failure".
        val error = result.exceptionOrNull()
        if (error != null && YtDlpEngine.isNoVideoError(error.message)) {
            log("no video in this post - saving pictures instead")
            mutateOwned(id, owner) { it.copy(statusLine = "Saving pictures") }
            return fetchPhotos(job.spec.url, workDir, processId, id, log)
        }
        return result
    }

    private suspend fun fetchPhotos(
        url: String,
        workDir: File,
        processId: String,
        id: String,
        log: (String) -> Unit,
    ): Result<List<File>> {
        val context = appContext ?: return Result.failure(IllegalStateException("no context"))

        val viaEngine = YtDlpEngine.downloadImages(context, url, workDir, processId, log)
        viaEngine.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return Result.success(it) }

        log("yt-dlp returned no images; trying the direct extractors")
        val viaHttp = PhotoExtractor.download(url, workDir, log)
        viaHttp.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return Result.success(it) }

        return Result.failure(
            viaHttp.exceptionOrNull()
                ?: viaEngine.exceptionOrNull()
                ?: IllegalStateException("No pictures found on this page")
        )
    }

    /** Publishes the finished files into the user's library. */
    private fun publish(context: Context, id: String, files: List<File>, owner: Job) {
        // Enter SAVING under queueLock: pauseAll/enforceNetworkPolicy/pauseForSystemLimit take
        // that lock to decide which workers to detach and skip SAVING jobs. Without the lock
        // a worker could become SAVING right after their snapshot and be cancelled while the
        // status update leaves it SAVING forever.
        val beganSaving = synchronized(queueLock) {
            mutateIfLive(id, owner) {
                val line = if (it.outputUris.isEmpty()) "Saving to your library" else "Checking saved files"
                it.copy(status = JobStatus.SAVING, statusLine = line, progress = 100f)
            }
        }
        if (!beganSaving) return
        persist()
        val job = _jobs.value.firstOrNull { it.id == id } ?: return

        var saveError: String? = null
        val outputs = try {
            SaveBatch.save(
                files = files,
                previousUris = job.outputUris.map { it.toString() },
                previousNames = job.outputNames,
                receipts = job.receipts,
                previousCount = job.expectedOutputCount,
                open = { address ->
                    val uri = address.toUri()
                    if (uri.scheme == "content") context.contentResolver.openInputStream(uri) else null
                },
                checkCancellation = { owner.ensureActive() },
                publish = { file, reserved, expected ->
                    val output = MediaStoreWriter.publish(
                        context, file, job.spec.mode, job.playlistTitle, reserved, expected,
                    ).getOrThrow()
                    SavedFile(output.uri.toString(), output.displayName, output.receipt)
                },
                checkpoint = { saved, pendingName ->
                    val updated = mutateIfLive(id, owner) { current ->
                        current.copy(
                            outputUris = saved.map { it.uri.toUri() },
                            outputNames = saved.map { it.name },
                            receipts = saved.associate { it.uri to it.receipt },
                            expectedOutputCount = files.size.takeIf { saved.isNotEmpty() },
                            unconfirmedOutput = pendingName,
                            statusLine = "${saved.size} of ${files.size} files saved",
                        )
                    }
                    if (!updated) throw CancellationException("superseded")
                    if (!JobStore.checkpoint(context) { _jobs.value }) {
                        throw IOException("Could not confirm the save record. Check storage space and the folder.")
                    }
                },
                onFailure = { message ->
                    saveError = message
                    appendLog(id, owner, "save failed: $message")
                },
            )
        } catch (error: IOException) {
            val stopped = mutateIfLive(id, owner) {
                it.copy(status = JobStatus.FAILED, statusLine = "Retry stopped", error = error.message)
            }
            persist()
            if (stopped) notifyDone(context, id)
            return
        }

        val uris = outputs.map { it.uri.toUri() }
        val names = outputs.map { it.name }
        val receipts = outputs.associate { it.uri to it.receipt }
        if (uris.isEmpty()) {
            fail(context, id, FailureKind.PERMANENT, saveError ?: "Could not save the download", owner)
            return
        }

        val complete = SaveIntegrity.complete(files.size, uris.map { it.toString() }, receipts)
        val done = mutateIfLive(id, owner) {
            // Some extractors return flat playlist entries without titles (SoundCloud sets
            // are one). Now that the real filename is known, replace the placeholder with
            // the filename stem (minus the "007 - " ordering prefix). An explicit flag is
            // used instead of sniffing the title, so a real title starting with "Item "
            // is never rewritten.
            val displayTitle = if (it.isPlaylistEntry && it.titleIsPlaceholder) {
                names.firstOrNull()
                    ?.substringBeforeLast('.')
                    ?.replace(PLAYLIST_PREFIX, "")
                    ?.takeIf { name -> name.isNotBlank() }
                    ?: it.title
            } else {
                it.title
            }
            it.copy(
                title = displayTitle,
                titleIsPlaceholder = false,
                status = if (complete) JobStatus.COMPLETED else JobStatus.FAILED,
                statusLine = if (job.outputUris.isNotEmpty()) {
                    "${uris.size} of ${files.size} saved · ${job.outputUris.size} verified and reused"
                } else run {
                    val dest = Settings.outputFolderLabel.value
                        ?: job.playlistTitle?.takeIf { it.isNotBlank() }?.let { Naming.folderName(it) }
                            ?.let { "${MediaStoreWriter.ALBUM}/$it" }
                        ?: MediaStoreWriter.ALBUM
                    if (uris.size > 1) "Saved ${uris.size} files to $dest" else "Saved to $dest"
                },
                progress = 100f,
                outputUris = uris,
                outputNames = names,
                receipts = receipts,
                expectedOutputCount = files.size,
                unconfirmedOutput = null,
                error = if (complete) null else "${receipts.size} of ${files.size} files saved. " +
                    (saveError ?: "The folder reused a destination."),
            )
        }
        persist()
        if (done) {
            if (complete) DownloadHistory.mark(context, job.spec.url, job.spec.mode)
            Diagnostics.event(TAG, "saved ${uris.size} of ${files.size} files (${job.spec.mode})")
            notifyDone(context, id)
        }
    }

    /**
     * Refreshes yt-dlp mid-job when a site's markup has changed.
     *
     * Checking once a day at launch is not enough: a site can break at 10am and the app
     * would stay broken until tomorrow. Throttled with a compare-and-set so two jobs that
     * fail together cannot both trigger a refresh.
     */
    private suspend fun selfHeal(context: Context, log: (String) -> Unit): Boolean {
        val now = System.currentTimeMillis()
        val previous = lastSelfHeal.get()
        if (now - previous < SELF_HEAL_INTERVAL_MS) return false
        if (!lastSelfHeal.compareAndSet(previous, now)) return false

        log("site may have changed - updating the download engine and retrying")
        Diagnostics.event(TAG, "self-heal: updating engine after extraction failure")
        return updateEngine(context)
            .onSuccess { log("engine updated: $it") }
            .onFailure { log("engine update failed: ${it.message}") }
            .isSuccess
    }

    /**
     * Removes scratch directories that no job owns any more. A directory belonging to a
     * live or resumable job is left alone - deleting it would throw away a partial download
     * that was about to resume.
     */
    fun purgeStaleWorkDirs(context: Context) {
        val root = File(context.getExternalFilesDir(null) ?: context.filesDir, "work")
        val keep = _jobs.value.filterNot { it.isTerminal }.map { it.id }.toSet() + running.keys
        root.listFiles()?.forEach { dir ->
            if (dir.isDirectory && dir.name !in keep) {
                runCatching { dir.deleteRecursively() }
                    .onSuccess { Log.i(TAG, "purged orphaned work dir ${dir.name}") }
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun startService(app: Context) {
        // On API 31+ this throws when the app is background-restricted. The coroutines run
        // regardless; the service returns on the next foreground enqueue or a sticky restart.
        runCatching {
            ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
        }.onFailure { Log.w(TAG, "could not start foreground service: ${it.message}") }
    }

    /**
     * Parks the job until the phone is online, then a little longer - see [OFFLINE_GRACE_MS].
     * [streak] is how many consecutive attempts have already ended offline. Every mutation
     * is guarded by worker [owner]: a Cancel landing just before the park must win.
     */
    private suspend fun waitForNetwork(id: String, streak: Int, owner: Job) {
        while (true) {
            val wifiOnly = Settings.wifiOnly.value
            val online = Connectivity.isOnline()
            val allowed = online && (!wifiOnly || Connectivity.isUnmetered())
            if (allowed) break
            val line = when {
                !online -> "Waiting for a connection"
                wifiOnly && !Connectivity.isUnmetered() -> "Waiting for Wi-Fi"
                else -> "Waiting for a connection"
            }
            if (!mutateOwned(id, owner) {
                    it.copy(status = JobStatus.WAITING, statusLine = line, resumeAt = 0L)
                }) return
            persist()
            // Wake on connectivity changes, unmetered-capability changes, or the user
            // toggling Wi-Fi-only off, then re-evaluate the policy in the loop.
            combine(
                Connectivity.online,
                Connectivity.unmetered,
                Settings.wifiOnly,
            ) { o, u, w -> o && (!w || u) }.first { it }
        }
        if (!mutateOwned(id, owner) { it.copy(statusLine = "Reconnecting") }) return
        delay(OFFLINE_GRACE_MS shl minOf(streak, OFFLINE_GRACE_MAX_DOUBLINGS))
    }

    private fun fail(context: Context, id: String, kind: FailureKind, raw: String?, owner: Job) {
        val message = Failures.userMessage(kind, raw)
        val changed = mutateIfLive(id, owner) {
            it.copy(status = JobStatus.FAILED, statusLine = "Failed", error = message)
        }
        persist()
        if (changed) {
            Diagnostics.event(TAG, "failed job $id ($kind): $message")
            notifyDone(context, id)
        }
    }

    private fun notifyDone(context: Context, id: String) {
        val job = _jobs.value.firstOrNull { it.id == id } ?: return
        val playlistId = job.playlistId
        if (playlistId == null) {
            Notifications.notifyFinished(context, job)
        } else {
            maybeNotifyPlaylist(context, playlistId)
        }
    }

    /**
     * One summary notification for the whole playlist, posted only once every entry has
     * reached a terminal state (saved, failed or cancelled). 182 entries must not fire 182
     * separate notifications, and a Cancel that ends the run must still announce what was
     * saved. [notifiedPlaylists] makes it exactly-once even when two entries finish together.
     */
    private fun maybeNotifyPlaylist(context: Context, playlistId: String) {
        // Check "is every entry terminal?", mark notified and post under one lock, after the
        // state mutation completed. A sibling that finishes together either sees the active
        // entry and returns (letting that entry's completion post), or waits for the claim
        // and then no-ops. Retry/removePlaylist/clearFinished take the same lock, so an old
        // summary cannot be posted after the playlist was re-queued or removed.
        synchronized(notifyLock) {
            val group = _jobs.value.filter { it.playlistId == playlistId }
            if (group.isEmpty() || group.any { it.isActive }) return
            if (!notifiedPlaylists.add(playlistId)) return
            val saved = group.count { it.status == JobStatus.COMPLETED }
            val failed = group.count { it.status == JobStatus.FAILED }
            // All-cancelled playlists stay silent; the id stays claimed until Retry removes
            // it under notifyLock, so a later completion can notify again.
            if (saved == 0 && failed == 0) return
            val cancelled = group.count { it.status == JobStatus.CANCELLED }
            Notifications.notifyPlaylistFinished(
                context = context,
                playlistId = playlistId,
                title = group.firstOrNull()?.playlistTitle ?: "Playlist",
                total = group.size,
                saved = saved,
                failed = failed,
                cancelled = cancelled,
                firstError = group.firstOrNull { it.status == JobStatus.FAILED }?.error,
            )
        }
    }

    private fun persist() {
        appContext?.let { JobStore.save(it) { _jobs.value } }
    }

    private fun progressLabel(percent: Float, eta: Long): String {
        val pct = percent.coerceIn(0f, 100f)
        // Locale.ROOT: an Arabic/Hindi locale must not turn progress digits non-ASCII.
        return if (eta > 0) String.format(Locale.ROOT, "%.1f%% · %s left", pct, formatEta(eta))
        else String.format(Locale.ROOT, "%.1f%%", pct)
    }

    private fun formatEta(seconds: Long): String = when {
        seconds >= 3600 -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
        seconds >= 60 -> "${seconds / 60}m ${seconds % 60}s"
        else -> "${seconds}s"
    }

    private fun appendLog(id: String, owner: Job?, line: String) {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return
        val transform: (DownloadJob) -> DownloadJob = { job ->
            job.copy(log = (job.log + trimmed).takeLast(MAX_LOG_LINES))
        }
        // Owner-guarded on the worker path, so a stale worker cannot append to a re-queued job.
        if (owner != null) mutateOwned(id, owner, transform) else mutate(id, transform)
    }

    private inline fun mutate(id: String, crossinline transform: (DownloadJob) -> DownloadJob) {
        _jobs.update { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    /**
     * Worker-side mutation that only lands while [owner] is still the registered worker
     * for the job. The ownership check happens *inside* the atomic state update, so once
     * cancel()/pauseForSystemLimit() detach the worker from [running] a stale worker can
     * no longer overwrite the state its replacement or cancel just set.
     * Returns whether the job was found and updated.
     */
    private inline fun mutateOwned(id: String, owner: Job, crossinline transform: (DownloadJob) -> DownloadJob): Boolean {
        var applied = false
        _jobs.update { list ->
            if (running[id] !== owner) {
                applied = false
                list
            } else {
                var changed = false
                val next = list.map {
                    if (it.id == id) {
                        changed = true
                        transform(it)
                    } else {
                        it
                    }
                }
                applied = changed
                next
            }
        }
        return applied
    }

    /**
     * Like [mutate], but refuses to touch a job that has already reached a terminal state
     * (or, when [owner] is given, a job whose worker has been replaced/detached). This is
     * what stops a Cancel pressed during "Saving" from being overwritten by the COMPLETED
     * that the non-suspending MediaStore copy writes a moment later.
     * Returns whether the change was applied.
     */
    private inline fun mutateIfLive(
        id: String,
        owner: Job? = null,
        crossinline transform: (DownloadJob) -> DownloadJob,
    ): Boolean {
        var applied = false
        _jobs.update { list ->
            if (owner != null && running[id] !== owner) {
                applied = false
                list
            } else {
                var changed = false
                val next = list.map {
                    if (it.id == id && !it.isTerminal) {
                        changed = true
                        transform(it)
                    } else {
                        it
                    }
                }
                applied = changed
                next
            }
        }
        return applied
    }
}
