package com.mikhaeel.mediagrab.core

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Netscape-format `cookies.txt` support for yt-dlp.
 *
 * The file lives in app-private [Context.getNoBackupFilesDir] storage and is never logged or
 * backed up. Callers hand us a browser-exported cookies file from the system picker; we validate
 * it strictly before replacing any previously imported file so a bad pick can never break a
 * working login.
 */
object Cookies {

    private const val FILE_NAME = "cookies.txt"
    private const val MAX_BYTES = 5L * 1024 * 1024
    private const val TOO_LARGE_ERROR = "Cookies file is too large (max 5 MB)"
    private const val FORMAT_ERROR = "That file doesn't look like a Netscape cookies.txt export"
    private const val HTTP_ONLY_PREFIX = "#HttpOnly_"

    /** Where yt-dlp expects the cookie jar (`--cookies`). */
    fun file(context: Context): File = File(context.noBackupFilesDir, FILE_NAME)

    fun isPresent(context: Context): Boolean {
        val f = file(context)
        return f.isFile && f.length() > 0L
    }

    /**
     * Validates and atomically replaces the stored cookie jar with the bytes from [input].
     * Returns the number of cookie lines imported, or a failure with the previous file left
     * untouched. The input stream is not closed by this method.
     */
    @Synchronized
    fun import(context: Context, input: InputStream): Result<Int> = runCatching {
        val bytes = readLimited(input)
        val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
        val count = validateAndCount(text)
        // Store the BOM-free text: Python's MozillaCookieJar checks that the first line
        // starts with "# Netscape HTTP Cookie File", so a stored UTF-8 BOM breaks yt-dlp.
        val normalized = text.toByteArray(Charsets.UTF_8)

        val target = file(context)
        val dir = target.parentFile ?: throw IOException("Cookies directory is unavailable")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Could not create cookies directory")
        }
        // Sweep temp files left behind by a process kill during an earlier import. Imports
        // are serialized by @Synchronized, so no other import's temp can be removed here.
        dir.listFiles { f -> f.isFile && f.name.startsWith("cookies-") && f.name.endsWith(".tmp") }
            ?.forEach { stale -> runCatching { stale.delete() } }
        val temp = File.createTempFile("cookies-", ".tmp", dir)
        try {
            FileOutputStream(temp).use { out ->
                out.write(normalized)
                out.flush()
                out.fd.sync()
            }
            restrictToOwner(temp)
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            restrictToOwner(target)
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
        count
    }

    /** Deletes the stored cookie jar. Best effort: true when no file remains. */
    fun clear(context: Context): Boolean = runCatching {
        val f = file(context)
        !f.exists() || f.delete() || !f.exists()
    }.getOrDefault(false)

    /** Human-readable status for the settings screen. Never exposes cookie contents. */
    fun label(context: Context): String {
        val f = file(context)
        if (!f.isFile || f.length() <= 0L) return "No cookies imported"
        val kb = ((f.length() + 1023L) / 1024L).coerceAtLeast(1L)
        return "Cookies imported ($kb KB)"
    }

    /**
     * Validates Netscape `cookies.txt` text and returns how many cookie lines it contains.
     *
     * Blank lines and `#` comments are ignored, except `#HttpOnly_` lines, which are real
     * cookies. Every other line must be exactly 7 tab-separated fields with a non-empty domain
     * and name. Throws [IllegalArgumentException] with a message suitable for the UI.
     */
    internal fun validateAndCount(text: String): Int =
        validateAndCount(text.removePrefix("\uFEFF").lines())

    internal fun validateAndCount(lines: List<String>): Int {
        var count = 0
        for (rawLine in lines) {
            val line = rawLine.trimEnd('\r')
            if (line.isBlank()) continue
            if (line.startsWith("#") && !line.startsWith(HTTP_ONLY_PREFIX)) continue

            val fields = line.split('\t')
            if (fields.size != 7) throw IllegalArgumentException(FORMAT_ERROR)
            val domain = fields[0].removePrefix(HTTP_ONLY_PREFIX)
            val name = fields[5]
            if (domain.isBlank() || name.isBlank()) throw IllegalArgumentException(FORMAT_ERROR)
            count++
        }
        if (count == 0) throw IllegalArgumentException(FORMAT_ERROR)
        return count
    }

    /** Reads at most [MAX_BYTES] + 1 bytes so an oversized stream is rejected without slurping it. */
    private fun readLimited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (total <= MAX_BYTES) {
            val remaining = MAX_BYTES + 1L - total
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, want)
            if (n < 0) break
            if (n == 0) {
                val one = input.read()
                if (one < 0) break
                out.write(one)
                total += 1
            } else {
                out.write(buf, 0, n)
                total += n
            }
            if (total > MAX_BYTES) throw IllegalArgumentException(TOO_LARGE_ERROR)
        }
        if (total > MAX_BYTES) throw IllegalArgumentException(TOO_LARGE_ERROR)
        return out.toByteArray()
    }

    /** Owner read/write only (0600). Best effort: some filesystems ignore POSIX bits. */
    private fun restrictToOwner(f: File) {
        runCatching {
            f.setReadable(false, false)
            f.setReadable(true, true)
            f.setWritable(false, false)
            f.setWritable(true, true)
            f.setExecutable(false, false)
        }
    }
}
