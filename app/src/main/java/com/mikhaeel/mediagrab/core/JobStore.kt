package com.mikhaeel.mediagrab.core

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.Log
import com.mikhaeel.mediagrab.download.DownloadJob
import com.mikhaeel.mediagrab.download.JobStatus
import com.mikhaeel.mediagrab.download.retainQueue
import com.mikhaeel.mediagrab.engine.AudioFormat
import com.mikhaeel.mediagrab.engine.DownloadSpec
import com.mikhaeel.mediagrab.engine.MediaMode
import com.mikhaeel.mediagrab.engine.VideoProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persists the download queue so it survives the process being killed.
 *
 * Without this, everything queued or in flight vanished the moment Android reclaimed the
 * app - silently, with no way to tell what had been lost. A restored job's work directory
 * and `.part` file survive the kill too, so it resumes mid-file rather than starting over.
 *
 * Routine writes are coalesced on an IO coroutine. Storage checkpoints use the same
 * [AtomicFile] under the same lock and read it back before the next provider operation.
 */
object JobStore {

    private const val TAG = "JobStore"
    private const val FILE_NAME = "queue.json"

    /**
     * Upper bound on ordinary history. Active jobs, recovery records and their
     * playlist siblings are retained separately, regardless of age.
     */
    private const val MAX_ENTRIES = 1000

    /** Terminal jobs keep a tail of their log across restarts so "Show log" survives. */
    private const val LOG_LINES_KEPT = 80

    private val writer = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeLock = Any()
    private val pending = MutableSharedFlow<Pair<Context, () -> List<DownloadJob>>>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    init {
        writer.launch { pending.collect { (context, jobs) -> writeNow(context, jobs) } }
    }

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)

    /** Schedules a write. Safe to call from any thread; never blocks the caller. */
    fun save(context: Context, snapshot: () -> List<DownloadJob>) {
        pending.tryEmit(context.applicationContext to snapshot)
    }

    /** IO worker only. Never start a provider write without its durable recovery marker. */
    internal fun checkpoint(context: Context, snapshot: () -> List<DownloadJob>): Boolean =
        writeNow(context, snapshot, verify = true)

    private fun writeNow(
        context: Context,
        snapshot: () -> List<DownloadJob>,
        verify: Boolean = false,
    ): Boolean = synchronized(writeLock) {
        val atomic = AtomicFile(file(context))
        var out: java.io.FileOutputStream? = null
        try {
            // Capture inside the lock so an old queued update cannot overwrite a checkpoint.
            val jobs = snapshot()
            val array = JSONArray()
            jobs.retainQueue(MAX_ENTRIES).forEach { job -> array.put(toJson(job)) }
            val bytes = array.toString().toByteArray()
            out = atomic.startWrite()
            out.write(bytes)
            if (verify) out.fd.sync()
            atomic.finishWrite(out)
            out = null
            !verify || atomic.readFully().contentEquals(bytes)
        } catch (e: Exception) {
            Log.w(TAG, "could not save queue: ${e.message}")
            out?.let { runCatching { atomic.failWrite(it) } }
            false
        }
    }

    fun load(context: Context): List<DownloadJob> {
        val f = file(context)
        val atomic = AtomicFile(f)
        return runCatching {
            val array = JSONArray(atomic.readFully().toString(Charsets.UTF_8))
            (0 until array.length()).mapNotNull { i -> array.optJSONObject(i)?.let(::fromJson) }
        }.getOrElse {
            // Let AtomicFile restore its backup before deciding this is a new install.
            if (it is java.io.FileNotFoundException && !f.exists()) return emptyList()
            // Never let the next save() bury a queue that merely failed to parse: set it aside
            // under a name the writer will not touch, so the history can still be recovered.
            Log.w(TAG, "could not read queue (${it.message}); keeping it as $FILE_NAME.unreadable")
            f.renameTo(File(f.parentFile, "$FILE_NAME.unreadable"))
            emptyList()
        }
    }

    internal fun toJson(job: DownloadJob) = JSONObject().apply {
        put("id", job.id)
        put("title", job.title)
        put("thumbnail", job.thumbnail ?: JSONObject.NULL)
        put("status", job.status.name)
        put("statusLine", job.statusLine)
        put("error", job.error ?: JSONObject.NULL)
        put("attempts", job.attempts)
        put("resumeAt", job.resumeAt)
        put("outputNames", JSONArray(job.outputNames))
        put("outputUris", JSONArray(job.outputUris.map { it.toString() }))
        if (job.receipts.isNotEmpty()) put("receipts", SaveIntegrity.encode(job.receipts))
        job.expectedOutputCount?.let { put("expectedOutputCount", it) }
        job.unconfirmedOutput?.let { put("unconfirmedOutput", it) }
        put("playlistId", job.playlistId ?: JSONObject.NULL)
        put("playlistTitle", job.playlistTitle ?: JSONObject.NULL)
        put("playlistIndex", job.playlistIndex)
        put("playlistCount", job.playlistCount)
        put("titleIsPlaceholder", job.titleIsPlaceholder)
        // Failed and cancelled entries keep their log across restarts. A finished playlist
        // entry drops it: hundreds of successful entries x 80 lines would bloat queue.json
        // for no diagnostic value.
        val keepLog = when (job.status) {
            JobStatus.FAILED, JobStatus.CANCELLED -> true
            JobStatus.COMPLETED -> job.playlistId == null
            else -> false
        }
        if (keepLog) put("log", JSONArray(job.log.takeLast(LOG_LINES_KEPT)))
        put("spec", JSONObject().apply {
            put("url", job.spec.url)
            put("mode", job.spec.mode.name)
            put("videoProfile", job.spec.videoProfile.name)
            put("maxHeight", job.spec.maxHeight ?: JSONObject.NULL)
            put("audioFormat", job.spec.audioFormat.name)
            put("embedSubtitles", job.spec.embedSubtitles)
            put("expectedHeight", job.spec.expectedHeight ?: JSONObject.NULL)
            put("playlistIndex", job.spec.playlistIndex ?: JSONObject.NULL)
            put("playlistSize", job.spec.playlistSize ?: JSONObject.NULL)
        })
    }

    internal fun fromJson(o: JSONObject): DownloadJob? = runCatching {
        val s = o.getJSONObject("spec")
        val spec = DownloadSpec(
            url = s.getString("url"),
            mode = enumOr(s.optString("mode"), MediaMode.VIDEO),
            videoProfile = enumOr(s.optString("videoProfile"), VideoProfile.BEST),
            maxHeight = s.optInt("maxHeight").takeIf { !s.isNull("maxHeight") && it > 0 },
            audioFormat = enumOr(s.optString("audioFormat"), AudioFormat.M4A_BEST),
            embedSubtitles = s.optBoolean("embedSubtitles", true),
            expectedHeight = s.optInt("expectedHeight").takeIf { !s.isNull("expectedHeight") && it > 0 },
            playlistIndex = s.optInt("playlistIndex").takeIf { !s.isNull("playlistIndex") && it > 0 },
            playlistSize = s.optInt("playlistSize").takeIf { !s.isNull("playlistSize") && it > 0 },
        )

        val saved = enumOr(o.optString("status"), JobStatus.QUEUED)
        val outputs = StoredOutputs(o)
        val uris = outputs.uris
        // Anything that was mid-flight when we died goes back into the queue - and says so,
        // rather than carrying a frozen "42% · 1m left" until it gets a slot.
        val interrupted = saved == JobStatus.RUNNING || saved == JobStatus.SAVING || saved == JobStatus.WAITING
        // Reading cloud-backed outputs requires a deliberate Retry after restart.
        val unconfirmed = if (o.has("unconfirmedOutput")) {
            (o.opt("unconfirmedOutput") as? String)?.takeIf { it.isNotBlank() } ?: "Unknown output"
        } else null
        val review = unconfirmed != null ||
            ((uris.isNotEmpty() || outputs.incomplete) && (interrupted || saved == JobStatus.QUEUED))
        DownloadJob(
            id = o.getString("id"),
            spec = spec,
            title = o.optString("title").ifBlank { spec.url },
            thumbnail = o.stringOrNull("thumbnail"),
            status = when {
                review -> JobStatus.FAILED
                interrupted -> JobStatus.QUEUED
                else -> saved
            },
            statusLine = when {
                review -> "Retry needed"
                interrupted -> "Queued"
                else -> o.optString("statusLine").ifBlank { "Queued" }
            },
            error = when {
                unconfirmed != null -> "Save interrupted. Check the folder before retrying this item."
                review -> "Saving was interrupted. Retry to verify the saved files."
                else -> o.stringOrNull("error")
            },
            unconfirmedOutput = unconfirmed,
            attempts = o.optInt("attempts", 0),
            resumeAt = if (interrupted) 0L else o.optLong("resumeAt", 0L),
            outputNames = outputs.requestedNames,
            outputUris = uris.map(Uri::parse),
            receipts = SaveIntegrity.decode(o.optJSONObject("receipts"), uris),
            // Distinguish a legacy missing count from a corrupt or rounded count.
            expectedOutputCount = when {
                outputs.incomplete -> -1
                o.has("expectedOutputCount") -> o.opt("expectedOutputCount") as? Int ?: -1
                else -> null
            },
            log = o.optJSONArray("log").toStringList(),
            playlistId = o.stringOrNull("playlistId"),
            playlistTitle = o.stringOrNull("playlistTitle"),
            playlistIndex = o.optInt("playlistIndex", 0),
            playlistCount = o.optInt("playlistCount", 0),
            titleIsPlaceholder = o.optBoolean("titleIsPlaceholder", false),
        )
    }.getOrNull()

    /** `optString` renders a JSON null as the literal "null"; treat both as absent. */
    private fun JSONObject.stringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() && it != "null" }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optString(it).takeIf { s -> s.isNotBlank() } }
    }

    private inline fun <reified T : Enum<T>> enumOr(name: String?, fallback: T): T =
        runCatching { enumValueOf<T>(name.orEmpty()) }.getOrDefault(fallback)
}
