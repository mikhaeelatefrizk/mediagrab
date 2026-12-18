package com.mikhaeel.mediagrab.download

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import com.mikhaeel.mediagrab.core.Connectivity
import com.mikhaeel.mediagrab.core.FailureKind
import com.mikhaeel.mediagrab.core.Failures
import com.mikhaeel.mediagrab.core.JobStore
import com.mikhaeel.mediagrab.core.MediaStoreWriter
import com.mikhaeel.mediagrab.core.Notifications
import com.mikhaeel.mediagrab.engine.DownloadSpec
import com.mikhaeel.mediagrab.engine.MediaMode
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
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
    private val lastSelfHeal = AtomicLong(0L)

    private val _jobs = MutableStateFlow<List<DownloadJob>>(emptyList())
    val jobs: StateFlow<List<DownloadJob>> = _jobs.asStateFlow()

    @Volatile private var appContext: Context? = null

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
        if (_jobs.value.isNotEmpty()) return

        val saved = JobStore.load(app)
        if (saved.isEmpty()) return
        _jobs.value = saved

        val resumable = saved.filter { !it.isTerminal }
        Log.i(TAG, "restored ${saved.size} job(s), ${resumable.size} unfinished")
        if (resumable.isEmpty()) return

        startService(app)
        resumable.forEach { job -> running[job.id] = scope.launch { run(app, job.id) } }
    }

    /**
     * Restarts the foreground service if active jobs exist but it is not running - the
     * recovery path after Android's six-hour background limit parked everything.
     */
    fun resumeIfNeeded(context: Context) {
        val app = context.applicationContext
        appContext = app
        val stalled = _jobs.value.filter { it.isActive && it.id !in running.keys }
        if (stalled.isEmpty()) return
        Log.i(TAG, "resuming ${stalled.size} parked download(s)")
        startService(app)
        stalled.forEach { job -> running[job.id] = scope.launch { run(app, job.id) } }
    }

    /**
     * Called by the service when Android's dataSync time limit fires: the transfers can no
     * longer be protected, so stop them cleanly and mark them resumable.
     */
    fun pauseForSystemLimit() {
        val active = _jobs.value.filter { it.isActive }
        active.forEach { job ->
            running.remove(job.id)?.cancel()
            YtDlpEngine.cancel(job.id)
        }
        _jobs.update { list ->
            list.map {
                if (it.isActive) it.copy(status = JobStatus.WAITING, statusLine = "Paused by Android - open the app to continue")
                else it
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

        _jobs.value.firstOrNull { !it.isTerminal && it.spec.url == spec.url && it.spec.mode == spec.mode }
            ?.let { return it.id }

        val id = UUID.randomUUID().toString()
        _jobs.update { current ->
            current + DownloadJob(
                id = id,
                spec = spec,
                title = title.ifBlank { spec.url },
                thumbnail = thumbnail,
            )
        }
        persist()

        startService(app)
        running[id] = scope.launch { run(app, id) }
        return id
    }

    fun cancel(id: String) {
        running.remove(id)?.cancel()
        YtDlpEngine.cancel(id)
        mutate(id) {
            if (it.isTerminal) it
            else it.copy(status = JobStatus.CANCELLED, statusLine = "Cancelled")
        }
        persist()
    }

    /** Re-runs a failed or cancelled job in place - one card, not a duplicate. */
    fun retry(context: Context, id: String) {
        val app = context.applicationContext
        appContext = app
        val job = _jobs.value.firstOrNull { it.id == id } ?: return
        if (!job.isTerminal) return

        // Register the new worker before the job is re-queued, and start it only after:
        // a previous worker still unwinding from Cancel then sees it is no longer the owner.
        val worker = scope.launch(start = CoroutineStart.LAZY) { run(app, id) }
        running[id] = worker
        _jobs.update { list ->
            list.map {
                if (it.id == id) it.copy(
                    status = JobStatus.QUEUED,
                    statusLine = "Queued",
                    progress = 0f,
                    attempts = 0,
                    resumeAt = 0L,
                    error = null,
                    outputUris = emptyList(),
                    outputNames = emptyList(),
                    log = emptyList(),
                ) else it
            }
        }
        persist()
        startService(app)
        worker.start()
    }

    fun clearFinished() {
        _jobs.update { list -> list.filter { !it.isTerminal } }
        persist()
    }

    fun remove(id: String) {
        cancel(id)
        _jobs.update { list -> list.filterNot { it.id == id } }
        persist()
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
        val workDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "work/$id")
        var selfHealedThisJob = false
        var offlineStreak = 0
        // Identity of this worker: a Retry issued while it is still unwinding from Cancel
        // re-queues the job under a new worker, and only the current owner may touch it.
        val self = coroutineContext[Job]
        fun ownsJob() = running[id].let { it == null || it == self }

        val log: (String) -> Unit = { line ->
            appendLog(id, line)
            Log.d("YtDlpOut", line)
        }

        try {
            while (true) {
                val job = _jobs.value.firstOrNull { it.id == id } ?: return
                if (job.status == JobStatus.CANCELLED) return

                // Park *before* taking a slot, never while holding one.
                if (!Connectivity.isOnline()) waitForNetwork(id, offlineStreak)

                val attemptStarted = System.currentTimeMillis()

                // The permit covers only the transfer. Waiting inside it would let two
                // parked jobs hold both slots and stall the entire queue - a job waiting
                // for signal or backing off must cost nothing.
                val outcome = gate.withPermit {
                    mutate(id) {
                        it.copy(
                            status = JobStatus.RUNNING,
                            statusLine = if (it.attempts > 0) "Retrying" else "Starting",
                            progress = 0f,
                            resumeAt = 0L,
                            error = null,
                        )
                    }
                    persist()
                    workDir.mkdirs()
                    fetch(context, id, workDir, log)
                }

                val files = outcome.getOrNull()
                if (!files.isNullOrEmpty()) {
                    coroutineContext.ensureActive()
                    publish(context, id, files)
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
                            fail(context, id, FailureKind.TRANSIENT, "The site's servers could not be reached.")
                            return
                        }
                        waitForNetwork(id, offlineStreak++)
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
                            fail(context, id, kind, error?.message)
                            return
                        }
                    }

                    FailureKind.TRANSIENT -> {
                        val attempts = _jobs.value.firstOrNull { it.id == id }?.attempts ?: 0
                        if (attempts >= BACKOFF_MS.size) {
                            fail(context, id, kind, error?.message)
                            return
                        }
                        val wait = BACKOFF_MS[attempts]
                        mutate(id) {
                            it.copy(
                                status = JobStatus.WAITING,
                                attempts = it.attempts + 1,
                                resumeAt = System.currentTimeMillis() + wait,
                                statusLine = "Retrying in ${formatEta(wait / 1000)}",
                            )
                        }
                        persist()
                        log("transient failure; retrying in ${wait / 1000}s")
                        delay(wait)
                        // The countdown has reached zero; if both slots are busy the card
                        // must say so instead of freezing on "Retrying in 30s".
                        if (gate.availablePermits == 0) {
                            mutate(id) { it.copy(statusLine = "Waiting for a free slot", resumeAt = 0L) }
                        }
                    }

                    FailureKind.GEO_BLOCKED, FailureKind.PERMANENT -> {
                        fail(context, id, kind, error?.message)
                        return
                    }
                }
            }
        } catch (e: CancellationException) {
            if (ownsJob()) {
                mutate(id) {
                    if (it.isTerminal) it else it.copy(status = JobStatus.CANCELLED, statusLine = "Cancelled")
                }
                persist()
            }
        } catch (e: Exception) {
            Log.e(TAG, "job $id crashed", e)
            fail(context, id, Failures.classify(e.message), e.message)
        } finally {
            // Only clear the scratch space once the job is genuinely over. A job that is
            // merely parked keeps its `.part` so a retry - or a restore after a process
            // kill - resumes instead of starting over. A superseded worker touches nothing.
            if (ownsJob()) {
                if (_jobs.value.firstOrNull { it.id == id }?.isTerminal != false) {
                    workDir.deleteRecursively()
                }
                running.remove(id)
            }
        }
    }

    /** One full attempt: engine ladder, with the photo path as an automatic fallback. */
    private suspend fun fetch(
        context: Context,
        id: String,
        workDir: File,
        log: (String) -> Unit,
    ): Result<List<File>> {
        val job = _jobs.value.firstOrNull { it.id == id }
            ?: return Result.failure(IllegalStateException("job vanished"))

        if (job.spec.mode == MediaMode.PHOTO) return fetchPhotos(job.spec.url, workDir, id, log)

        val result = YtDlpEngine.download(
            context = context,
            spec = job.spec,
            destination = workDir,
            processId = id,
            log = log,
            onProgress = { percent, eta ->
                mutate(id) { it.copy(progress = percent, statusLine = progressLabel(percent, eta)) }
            },
        )

        // A picture post is not a failed video download. An explicit branch rather than
        // recoverCatching, which would swallow a CancellationException into a "failure".
        val error = result.exceptionOrNull()
        if (error != null && YtDlpEngine.isNoVideoError(error.message)) {
            log("no video in this post - saving pictures instead")
            mutate(id) { it.copy(statusLine = "Saving pictures") }
            return fetchPhotos(job.spec.url, workDir, id, log)
        }
        return result
    }

    private suspend fun fetchPhotos(
        url: String,
        workDir: File,
        id: String,
        log: (String) -> Unit,
    ): Result<List<File>> {
        val context = appContext ?: return Result.failure(IllegalStateException("no context"))

        val viaEngine = YtDlpEngine.downloadImages(context, url, workDir, id, log)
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
    private fun publish(context: Context, id: String, files: List<File>) {
        if (!mutateIfLive(id) {
                it.copy(status = JobStatus.SAVING, statusLine = "Saving to your library", progress = 100f)
            }
        ) return
        val job = _jobs.value.firstOrNull { it.id == id } ?: return

        val uris = mutableListOf<Uri>()
        val names = mutableListOf<String>()
        var saveError: String? = null
        for (file in files) {
            MediaStoreWriter.publish(context, file, job.spec.mode)
                .onSuccess { uris.add(it.uri); names.add(it.displayName) }
                .onFailure { e ->
                    saveError = e.message ?: "Could not save ${file.name}"
                    appendLog(id, "save failed: ${e.message}")
                }
        }

        if (uris.isEmpty()) {
            fail(context, id, FailureKind.PERMANENT, saveError ?: "Could not save the download")
            return
        }

        val partial = saveError?.takeIf { uris.size < files.size }
        val done = mutateIfLive(id) {
            it.copy(
                status = JobStatus.COMPLETED,
                statusLine = if (uris.size > 1) "Saved ${uris.size} files to ${MediaStoreWriter.ALBUM}"
                else "Saved to ${MediaStoreWriter.ALBUM}",
                progress = 100f,
                outputUris = uris,
                outputNames = names,
                error = partial?.let { "${uris.size} of ${files.size} files saved - $it" },
            )
        }
        persist()
        if (done) notifyDone(context, id)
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

    /** Parks a job without failing it: nothing is wrong, it just cannot proceed yet. */
    private fun park(id: String, message: String) {
        mutate(id) { it.copy(status = JobStatus.WAITING, statusLine = message, resumeAt = 0L) }
        persist()
    }

    /**
     * Parks the job until the phone is online, then a little longer - see [OFFLINE_GRACE_MS].
     * [streak] is how many consecutive attempts have already ended offline.
     */
    private suspend fun waitForNetwork(id: String, streak: Int) {
        park(id, "Waiting for a connection")
        Connectivity.awaitOnline()
        mutate(id) { it.copy(statusLine = "Reconnecting") }
        delay(OFFLINE_GRACE_MS shl minOf(streak, OFFLINE_GRACE_MAX_DOUBLINGS))
    }

    private fun fail(context: Context, id: String, kind: FailureKind, raw: String?) {
        val message = Failures.userMessage(kind, raw)
        val changed = mutateIfLive(id) {
            it.copy(status = JobStatus.FAILED, statusLine = "Failed", error = message)
        }
        persist()
        if (changed) notifyDone(context, id)
    }

    private fun notifyDone(context: Context, id: String) {
        _jobs.value.firstOrNull { it.id == id }?.let { Notifications.notifyFinished(context, it) }
    }

    private fun persist() {
        appContext?.let { JobStore.save(it, _jobs.value) }
    }

    private fun progressLabel(percent: Float, eta: Long): String {
        val pct = percent.coerceIn(0f, 100f)
        return if (eta > 0) "%.1f%% · %s left".format(pct, formatEta(eta))
        else "%.1f%%".format(pct)
    }

    private fun formatEta(seconds: Long): String = when {
        seconds >= 3600 -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
        seconds >= 60 -> "${seconds / 60}m ${seconds % 60}s"
        else -> "${seconds}s"
    }

    private fun appendLog(id: String, line: String) = mutate(id) { job ->
        val trimmed = line.trim()
        if (trimmed.isEmpty()) job
        else job.copy(log = (job.log + trimmed).takeLast(MAX_LOG_LINES))
    }

    private inline fun mutate(id: String, crossinline transform: (DownloadJob) -> DownloadJob) {
        _jobs.update { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    /**
     * Like [mutate], but refuses to touch a job that has already reached a terminal state.
     * This is what stops a Cancel pressed during "Saving" from being overwritten by the
     * COMPLETED that the non-suspending MediaStore copy writes a moment later.
     * Returns whether the change was applied.
     */
    private inline fun mutateIfLive(id: String, crossinline transform: (DownloadJob) -> DownloadJob): Boolean {
        var applied = false
        _jobs.update { list ->
            list.map {
                if (it.id == id && !it.isTerminal) { applied = true; transform(it) } else it
            }
        }
        return applied
    }
}
