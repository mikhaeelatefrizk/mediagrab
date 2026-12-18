package com.mikhaeel.mediagrab.core

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Health check for the QuickJS binary that yt-dlp needs to solve YouTube's signature and
 * `n`-parameter challenges.
 *
 * Since yt-dlp 2025.11.12 an external JavaScript runtime is mandatory for full YouTube
 * support and Android ships none. youtubedl-android 0.18.1 solves this for us: it bundles
 * `libqjs.so` per-ABI and passes `--js-runtimes quickjs:<nativeLibraryDir>/libqjs.so` on
 * every invocation. (This is exactly why apps pinned to older versions of the library still
 * fail with "No supported JavaScript runtime could be found".)
 *
 * We do not re-wire any of that. What we do is *verify* it, because the failure mode that
 * matters is the silent one: if the runtime is missing or refuses to exec on this device,
 * YouTube degrades to 403s that look like a network problem. Better to surface it plainly
 * in Settings and in the download log.
 *
 * Both probes execute a process, so [status] must be called off the main thread; the result
 * is cached for the process lifetime.
 */
object JsRuntime {

    private const val TAG = "JsRuntime"
    private const val BIN = "libqjs.so"
    private const val PROBE_TIMEOUT_S = 5L

    sealed interface Status {
        /** Binary present and proven to execute on this device. */
        data class Working(val path: String, val version: String) : Status
        /** Binary present but would not run (SELinux, wrong ABI, corrupt payload). */
        data class Broken(val path: String, val reason: String) : Status
        /** Binary not shipped at all - library version too old. */
        data object Missing : Status
    }

    @Volatile
    private var cached: Status? = null

    fun status(context: Context): Status {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val result = evaluate(context)
            when (result) {
                is Status.Working -> Log.i(TAG, "QuickJS OK: ${result.path} (${result.version})")
                is Status.Broken -> Log.e(TAG, "QuickJS present but not runnable: ${result.reason}")
                Status.Missing -> Log.e(TAG, "QuickJS binary absent; YouTube will fail")
            }
            cached = result
            return result
        }
    }

    /** Short line for the Settings screen. */
    fun describe(context: Context): String = when (val s = status(context)) {
        is Status.Working -> "QuickJS ${s.version}"
        is Status.Broken -> "present but not runnable"
        Status.Missing -> "missing"
    }

    private fun evaluate(context: Context): Status {
        val binary = File(context.applicationInfo.nativeLibraryDir, BIN)
        if (!binary.exists()) return Status.Missing

        val path = binary.absolutePath
        return try {
            // Actually execute it. Anything less would not prove it runs on this device:
            // presence on disk says nothing about SELinux or ABI compatibility.
            val (code, output) = runBounded(path, "-e", "console.log(6*7)")
            if (code == 0 && output.contains("42")) {
                Status.Working(path, probeVersion(path))
            } else {
                Status.Broken(path, "exit=$code output=${output.take(200)}")
            }
        } catch (e: Exception) {
            Status.Broken(path, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun probeVersion(path: String): String = try {
        val (_, text) = runBounded(path, "--help")
        Regex("""version\s+(\S+)""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)
            ?: "unknown"
    } catch (e: Exception) {
        "unknown"
    }

    /** Runs the binary with a hard timeout, so a hung process can never block the caller. */
    private fun runBounded(vararg command: String): Pair<Int, String> {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        if (!process.waitFor(PROBE_TIMEOUT_S, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("timed out after ${PROBE_TIMEOUT_S}s")
        }
        return process.exitValue() to output
    }
}
