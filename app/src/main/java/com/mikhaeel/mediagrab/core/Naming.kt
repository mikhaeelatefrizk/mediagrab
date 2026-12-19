package com.mikhaeel.mediagrab.core

import java.util.Locale

/**
 * Filename and folder-name hygiene shared by the MediaStore and SAF output paths.
 *
 * Playlist titles come from remote sites, so they can contain path separators, control
 * characters, quotes, reserved Windows names, trailing dots or thousands of characters. Any
 * of those either break `RELATIVE_PATH` / a DocumentsProvider or make a folder impossible to
 * open on a PC later. Everything here is pure Kotlin so it is covered by JVM unit tests.
 */
object Naming {

    /** Longest folder segment we ever create. Keeps full relative paths well under limits. */
    const val MAX_FOLDER_LENGTH = 80

    private val RESERVED_WINDOWS_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    /**
     * Turns an arbitrary playlist title into a single safe directory name.
     *
     * Replaces path separators and characters that are illegal on FAT/exFAT/Windows with
     * spaces, collapses whitespace, trims leading/trailing dots and spaces (Windows rejects
     * those), avoids device names, and bounds the length. Falls back to [fallback] when
     * nothing usable remains.
     */
    fun folderName(raw: String?, fallback: String = "Playlist"): String {
        val cleaned = buildString {
            for (ch in raw.orEmpty()) {
                when {
                    ch.code < 0x20 || ch.code == 0x7F -> append(' ')
                    ch in "/\\:*?\"<>|" -> append(' ')
                    else -> append(ch)
                }
            }
        }
        val collapsed = cleaned.trim().trim('.', ' ').replace(Regex("\\s+"), " ")
        val bounded = collapsed.take(MAX_FOLDER_LENGTH).trim().trim('.', ' ')
        if (bounded.isEmpty()) return fallback
        // Windows reserves these names even with an extension, so avoid them outright.
        if (bounded.uppercase(Locale.ROOT) in RESERVED_WINDOWS_NAMES) return "${bounded}_"
        return bounded
    }
}
