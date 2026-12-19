package com.mikhaeel.mediagrab.core

import android.content.Context
import android.os.Build
import android.os.Process
import com.mikhaeel.mediagrab.BuildConfig
import com.mikhaeel.mediagrab.download.DownloadJob
import com.mikhaeel.mediagrab.download.JobStatus
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

/**
 * Crash capture and a plain-text diagnostics report the user can copy or share.
 *
 * Files live in `filesDir/diagnostics`:
 *  - `crash-<timestamp>.txt`: last uncaught exception, at most 5 kept, 512 KB each.
 *  - `events.log` (+ `events.log.1` when rotated): small timestamped event ring, 128 KB each.
 *
 * Nothing here may ever throw into its caller, and nothing reads the cookie jar or embeds
 * the update token (the report additionally redacts the token defensively).
 */
object Diagnostics {

    private const val DIR_NAME = "diagnostics"
    private const val EVENTS_FILE = "events.log"
    private const val EVENTS_ROTATED = "events.log.1"
    private const val CRASH_PREFIX = "crash-"
    private const val CRASH_SUFFIX = ".txt"

    private const val MAX_CRASH_FILES = 5
    private const val MAX_CRASH_BYTES = 512 * 1024
    private const val MAX_EVENT_LINE = 500
    private const val MAX_EVENT_TAG = 60
    private const val MAX_EVENT_FILE_BYTES = 128 * 1024

    private const val MAX_REPORT_BYTES = 200 * 1024
    private const val MAX_REPORT_EVENTS = 200
    private const val MAX_REPORT_JOB_LOG = 40
    private const val MAX_REPORT_CRASH_EACH = 20 * 1024
    private const val EXTRA_BUDGET = 6 * 1024
    private const val JOB_SECTION_BUDGET = 64 * 1024
    private const val EVENT_SECTION_BUDGET = 36 * 1024
    private const val CRASH_SECTION_BUDGET = 74 * 1024
    private const val MAX_JOB_TITLE = 200
    private const val MAX_JOB_ERROR = 1000
    private const val MAX_JOB_LOG_LINE = 500

    @Volatile
    private var crashHandlerInstalled = false

    @Volatile
    private var appContext: Context? = null

    private val eventLock = Any()
    private val crashLock = Any()

    /** Remembers the application context for [event]. Called before anything logs an event. */
    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    /**
     * Installs the process-wide uncaught exception handler once. The crash is written to disk
     * first, then the previous handler (Android's) is allowed to finish the process; with no
     * previous handler we kill the process ourselves.
     */
    fun installCrashHandler(context: Context) {
        val app = context.applicationContext ?: context
        appContext = app
        if (crashHandlerInstalled) return
        synchronized(crashLock) {
            if (crashHandlerInstalled) return
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching { writeCrash(app, thread, throwable) }
                if (previous != null) {
                    try {
                        previous.uncaughtException(thread, throwable)
                    } catch (_: Throwable) {
                        killProcess()
                    }
                } else {
                    killProcess()
                }
            }
            crashHandlerInstalled = true
        }
    }

    /**
     * Appends one sanitized, timestamped event line. Silently does nothing before [init] or
     * when the disk is unavailable; never throws. Rotates `events.log` to `events.log.1`
     * (overwriting the older rotation) once the next line would push it past 128 KB.
     */
    fun event(tag: String, message: String) {
        try {
            val ctx = appContext ?: return
            val line = formatEventLine(tag, message).toByteArray(Charsets.UTF_8)
            synchronized(eventLock) {
                val dir = File(ctx.filesDir, DIR_NAME)
                if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return
                val file = File(dir, EVENTS_FILE)
                val rotated = File(dir, EVENTS_ROTATED)
                if (file.isFile && file.length() > 0L &&
                    file.length() + line.size > MAX_EVENT_FILE_BYTES
                ) {
                    runCatching {
                        if (rotated.exists()) rotated.delete()
                        if (!file.renameTo(rotated)) {
                            file.copyTo(rotated, overwrite = true)
                            file.delete()
                        }
                    }
                }
                FileOutputStream(file, true).use { it.write(line) }
            }
        } catch (_: Throwable) {
            // Diagnostics must never break the feature that was logging.
        }
    }

    /**
     * Builds a bounded plain-text report: versions, device, settings, queue status, failing or
     * pending jobs (titles and logs, never source URLs), the event tail, recent crash files,
     * and the caller-provided [extra] (engine version, etc.).
     */
    fun buildReport(context: Context, jobs: List<DownloadJob>, extra: String = ""): String {
        val app = context.applicationContext ?: context
        val dir = File(app.filesDir, DIR_NAME)
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())

        val sb = StringBuilder()
        sb.append("MediaGrab diagnostics\n")
        sb.append("Generated: ").append(stamp).append('\n')
        sb.append("App: ").append(BuildConfig.VERSION_NAME)
            .append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
        sb.append("Android: ").append(Build.VERSION.RELEASE)
            .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')

        val extraText = extra.trim()
        if (extraText.isNotEmpty()) {
            sb.append("\n--- Extra ---\n")
            sb.append(truncateUtf8(extraText, EXTRA_BUDGET, "\n… extra truncated\n")).append('\n')
        }

        sb.append("\n--- Settings ---\n")
        sb.append(settingsSummary()).append('\n')

        sb.append("\n--- Queue ---\n")
        sb.append(queueSummary(jobs)).append('\n')

        val unfinished = jobs.filter { it.status != JobStatus.COMPLETED }
        sb.append("\n--- Jobs not completed (").append(unfinished.size).append(") ---\n")
        sb.append(runCatching { jobDetails(unfinished) }.getOrElse { "(could not format jobs)\n" }).append('\n')

        sb.append("\n--- Events (last ").append(MAX_REPORT_EVENTS).append(" lines) ---\n")
        val events = runCatching { eventTail(dir) }.getOrNull().orEmpty()
        if (events.isEmpty()) sb.append("(none)\n") else sb.append(events).append('\n')

        val crashes = runCatching { crashFiles(dir) }.getOrDefault(emptyList())
        sb.append("\n--- Crash reports (").append(crashes.size).append(") ---\n")
        sb.append(runCatching { crashDetails(crashes) }.getOrNull() ?: "(could not read crash reports)\n")

        // Job logs, error text and crash files can contain raw https URLs (yt-dlp prints
        // them). The exported report must be safe to share: redact URLs and the token.
        val report = redactUpdateToken(redactUrls(sb.toString()))
        return truncateUtf8(report, MAX_REPORT_BYTES, "\n… report truncated\n")
    }

    // --- Crash capture ---

    private fun killProcess() {
        runCatching { Process.killProcess(Process.myPid()) }
        exitProcess(10)
    }

    private fun writeCrash(context: Context, thread: Thread, throwable: Throwable) {
        val dir = File(context.applicationContext?.filesDir ?: context.filesDir, DIR_NAME)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return
        val now = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date(now))
        val trace = StringWriter().also { sw ->
            PrintWriter(sw).use { throwable.printStackTrace(it) }
        }.toString()
        val text = buildString {
            append("MediaGrab crash report\n")
            append("Time: ").append(stamp).append('\n')
            append("App: ").append(BuildConfig.VERSION_NAME)
                .append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
            append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
            append("Android: ").append(Build.VERSION.RELEASE)
                .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
            append("Thread: ").append(thread.name).append('\n')
            append('\n')
            append(trace)
        }
        val bytes = truncateBytes(text, MAX_CRASH_BYTES)
        synchronized(crashLock) {
            var target = File(dir, "$CRASH_PREFIX$now$CRASH_SUFFIX")
            var n = 1
            while (target.exists() && n < 100) {
                target = File(dir, "$CRASH_PREFIX$now-$n$CRASH_SUFFIX")
                n++
            }
            FileOutputStream(target).use { it.write(bytes) }
            pruneCrashes(dir, keep = target.name)
        }
    }

    /** Keeps the [MAX_CRASH_FILES] newest crash files; the timestamped name sorts by age. */
    private fun pruneCrashes(dir: File, keep: String) {
        val crashes = dir.listFiles { f ->
            f.isFile && f.name.startsWith(CRASH_PREFIX) && f.name.endsWith(CRASH_SUFFIX)
        }?.sortedBy { it.name } ?: return
        var excess = crashes.size - MAX_CRASH_FILES
        if (excess <= 0) return
        for (f in crashes) {
            if (excess <= 0) break
            if (f.name == keep) continue
            if (f.delete()) excess--
        }
    }

    // --- Event log ---

    private fun formatEventLine(tag: String, message: String): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val cleanTag = oneLine(tag).take(MAX_EVENT_TAG)
        val cleanMessage = oneLine(message).take(MAX_EVENT_LINE)
        return "$ts [$cleanTag] $cleanMessage\n"
    }

    /** Collapses newlines and other control characters to spaces so one event is one line. */
    private fun oneLine(text: String): String = buildString(text.length) {
        for (c in text) {
            append(if (c == '\n' || c == '\r' || (c < ' ' && c != '\t')) ' ' else c)
        }
    }

    // --- Report sections ---

    private fun settingsSummary(): String = runCatching {
        "Audio format: ${Settings.audioFormat.value}\n" +
            "Video profile: ${Settings.videoProfile.value}\n" +
            "Max height: ${Settings.maxHeight.value}\n" +
            "Embed subtitles: ${Settings.embedSubtitles.value}\n" +
            "Auto-update engine: ${Settings.autoUpdateEngine.value}\n" +
            "Engine channel: ${Settings.engineChannel.value}\n" +
            "Auto-update app: ${Settings.autoUpdateApp.value}\n" +
            "Wi-Fi only: ${Settings.wifiOnly.value}\n" +
            "Queue paused: ${Settings.queuePaused.value}\n" +
            "Custom save folder: ${Settings.outputFolderLabel.value ?: "default"}"
    }.getOrElse { "Settings unavailable (${it.javaClass.simpleName})" }

    private fun queueSummary(jobs: List<DownloadJob>): String {
        val counts = JobStatus.entries.associateWith { status -> jobs.count { it.status == status } }
        val perStatus = JobStatus.entries.joinToString("  ") { "${it.name}=${counts[it] ?: 0}" }
        return "Total: ${jobs.size}\n$perStatus"
    }

    private fun jobDetails(jobs: List<DownloadJob>): String {
        if (jobs.isEmpty()) return "(none)"
        val out = StringBuilder()
        var used = 0
        var omitted = 0
        for ((index, job) in jobs.withIndex()) {
            val block = jobBlock(job)
            val size = block.toByteArray(Charsets.UTF_8).size
            if (used + size > JOB_SECTION_BUDGET) {
                if (index == 0) {
                    out.append(truncateUtf8(block, JOB_SECTION_BUDGET, "\n… truncated\n"))
                    omitted = jobs.size - 1
                } else {
                    omitted = jobs.size - index
                }
                break
            }
            out.append(block)
            used += size
        }
        if (omitted > 0) out.append("… ").append(omitted).append(" more job(s) omitted\n")
        return out.toString().trimEnd('\n')
    }

    private fun jobBlock(job: DownloadJob): String = buildString {
        append("Job: ").append(oneLine(job.title).take(MAX_JOB_TITLE).ifBlank { "(untitled)" }).append('\n')
        append("  Status: ").append(job.status.name)
        if (job.attempts > 0) append("  Attempts: ").append(job.attempts)
        append('\n')
        val error = job.error?.takeIf { it.isNotBlank() }?.let { oneLine(it).take(MAX_JOB_ERROR) } ?: "none"
        append("  Error: ").append(error).append('\n')
        val log = job.log.takeLast(MAX_REPORT_JOB_LOG)
        if (log.isEmpty()) {
            append("  Log: (none)\n")
        } else {
            append("  Log (last ").append(log.size).append(" lines):\n")
            for (line in log) {
                append("    ").append(oneLine(line).take(MAX_JOB_LOG_LINE)).append('\n')
            }
        }
        append('\n')
    }

    private fun eventTail(dir: File): String {
        val lines = ArrayList<String>()
        for (name in listOf(EVENTS_ROTATED, EVENTS_FILE)) {
            val f = File(dir, name)
            if (f.isFile) {
                runCatching { lines.addAll(f.readLines(Charsets.UTF_8)) }
            }
        }
        if (lines.isEmpty()) return ""
        return tailWithinBudget(lines, MAX_REPORT_EVENTS, EVENT_SECTION_BUDGET)
    }

    /** Keeps the newest lines that fit in [maxBytes], returned in chronological order. */
    private fun tailWithinBudget(lines: List<String>, maxLines: Int, maxBytes: Int): String {
        val picked = ArrayDeque<String>()
        var bytes = 0
        val tail = lines.takeLast(maxLines)
        for (i in tail.indices.reversed()) {
            val clean = oneLine(tail[i]).take(MAX_EVENT_LINE)
            val size = clean.toByteArray(Charsets.UTF_8).size + 1
            if (bytes + size > maxBytes) {
                if (picked.isEmpty()) picked.addFirst(truncateUtf8(clean, maxBytes, "…"))
                break
            }
            picked.addFirst(clean)
            bytes += size
        }
        return picked.joinToString("\n")
    }

    private fun crashFiles(dir: File): List<File> {
        val files = dir.listFiles { f ->
            f.isFile && f.name.startsWith(CRASH_PREFIX) && f.name.endsWith(CRASH_SUFFIX)
        } ?: return emptyList()
        return files.sortedWith(
            compareByDescending<File> { it.lastModified() }.thenByDescending { it.name },
        )
    }

    private fun crashDetails(files: List<File>): String {
        if (files.isEmpty()) return "(none)\n"
        val out = StringBuilder()
        var used = 0
        var omitted = 0
        for ((index, f) in files.withIndex()) {
            val remaining = CRASH_SECTION_BUDGET - used
            if (remaining < 512) {
                omitted = files.size - index
                break
            }
            val content = readCapped(f, minOf(MAX_REPORT_CRASH_EACH, remaining)) ?: continue
            val modified = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(f.lastModified()))
            val block = buildString {
                append("File: ").append(f.name).append('\n')
                append("Modified: ").append(modified).append('\n')
                append(content)
                if (!content.endsWith("\n")) append('\n')
            }
            val size = block.toByteArray(Charsets.UTF_8).size
            if (used + size > CRASH_SECTION_BUDGET) {
                out.append(truncateUtf8(block, remaining, "\n… truncated\n")).append('\n')
                used = CRASH_SECTION_BUDGET
                omitted = files.size - index - 1
                break
            }
            out.append(block).append('\n')
            used += size
        }
        if (omitted > 0) out.append("… ").append(omitted).append(" more crash file(s) omitted\n")
        return out.toString().trimEnd('\n') + "\n"
    }

    /** Reads a file as UTF-8, capped at [maxBytes]; oversized files end with a truncation note. */
    private fun readCapped(file: File, maxBytes: Int): String? = runCatching {
        val limit = maxBytes.coerceAtLeast(0)
        val bytes = if (file.length() <= limit) {
            file.readBytes()
        } else {
            val buf = ByteArray(limit)
            var read = 0
            file.inputStream().use { input ->
                while (read < limit) {
                    val n = input.read(buf, read, limit - read)
                    if (n < 0) break
                    read += n
                }
            }
            val marker = "\n… truncated\n".toByteArray(Charsets.UTF_8)
            val keep = (limit - marker.size).coerceAtLeast(0)
            ByteArray(keep + marker.size).also { out ->
                System.arraycopy(buf, 0, out, 0, keep)
                System.arraycopy(marker, 0, out, keep, marker.size)
            }
        }
        bytes.toString(Charsets.UTF_8)
    }.getOrNull()

    private fun redactUpdateToken(text: String): String {
        val token = runCatching { BuildConfig.UPDATE_TOKEN }.getOrNull()
        return if (token.isNullOrBlank()) text else text.replace(token, "[redacted]")
    }

    private val URL_PATTERN = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)

    /** Replaces raw http(s) links so logs cannot leak source URLs into a shared report. */
    internal fun redactUrls(text: String): String = URL_PATTERN.replace(text, "[url]")

    // --- Size helpers ---

    private fun truncateBytes(text: String, maxBytes: Int): ByteArray {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return bytes
        return truncateUtf8(text, maxBytes, "\n… truncated\n").toByteArray(Charsets.UTF_8)
    }

    /** Truncates on a character boundary so the UTF-8 result fits within [maxBytes]. */
    private fun truncateUtf8(text: String, maxBytes: Int, marker: String): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return text
        val markerBytes = marker.toByteArray(Charsets.UTF_8).size
        val budget = (maxBytes - markerBytes).coerceAtLeast(0)
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            val size = text.substring(0, mid).toByteArray(Charsets.UTF_8).size
            if (size <= budget) lo = mid else hi = mid - 1
        }
        return text.substring(0, lo) + marker
    }
}
