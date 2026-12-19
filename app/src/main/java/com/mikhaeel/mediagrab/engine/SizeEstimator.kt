package com.mikhaeel.mediagrab.engine

import java.util.Locale

/**
 * Honest, clearly-labelled size estimates for the share sheet and playlist picker.
 *
 * There are two sources, in order of trust:
 *  1. Sizes reported by the extractor for a single item (only reliable for that exact
 *     format, so we use the best video + audio streams or the best combined stream).
 *  2. A bitrate model (duration × typical bitrate for the chosen quality). This is what
 *     flat playlist probes can offer because they deliberately skip per-video formats.
 *
 * Every user-facing string is prefixed with `~` by the UI; nothing here claims byte accuracy.
 */
object SizeEstimator {

    /** Typical total video bitrate (kbps) for a resolution, including the audio track. */
    fun videoBitrateKbps(height: Int?, profile: VideoProfile): Int {
        // Universal H.264 usually lands a little below the best codec at the same height.
        val base = when {
            height == null || height >= 2160 -> 20_000
            height >= 1440 -> 10_000
            height >= 1080 -> 5_000
            height >= 720 -> 2_500
            height >= 480 -> 1_200
            else -> 700
        }
        return if (profile == VideoProfile.COMPATIBLE) (base * 0.9).toInt().coerceAtLeast(400) else base
    }

    /** Typical audio bitrate (kbps) for the chosen output format. */
    fun audioBitrateKbps(format: AudioFormat): Int = when (format) {
        AudioFormat.MP3_320 -> 320
        AudioFormat.M4A_BEST -> 160
        AudioFormat.ORIGINAL -> 160
    }

    /**
     * Estimate one single-media download. [approxBytes] is the extractor-reported size for
     * the chosen media kind, when the probe had it. Returns null when no duration and no
     * extractor size exist (the UI then simply hides the estimate).
     */
    fun estimate(
        mode: MediaMode,
        durationSeconds: Double?,
        bestHeight: Int?,
        maxHeight: Int?,
        videoProfile: VideoProfile,
        audioFormat: AudioFormat,
        approxBytes: Long? = null,
    ): Long? {
        if (mode == MediaMode.PHOTO) return null
        if (approxBytes != null && approxBytes > 0) return approxBytes
        val seconds = durationSeconds?.takeIf { it > 0 } ?: return null
        val kbps = when (mode) {
            MediaMode.VIDEO -> {
                val effectiveHeight = listOfNotNull(bestHeight, maxHeight).minOrNull() ?: 1080
                videoBitrateKbps(effectiveHeight, videoProfile)
            }
            MediaMode.AUDIO -> audioBitrateKbps(audioFormat)
            MediaMode.PHOTO -> return null
        }
        return (seconds * kbps * 1000.0 / 8.0).toLong().coerceAtLeast(1L)
    }

    /**
     * Estimate the selected playlist entries from their durations. Entries without a
     * reported duration contribute nothing; returns null if none of them had one.
     */
    fun estimatePlaylist(
        entries: List<PlaylistEntry>,
        mode: MediaMode,
        maxHeight: Int?,
        videoProfile: VideoProfile,
        audioFormat: AudioFormat,
    ): Long? {
        if (mode == MediaMode.PHOTO) return null
        var totalSeconds = 0.0
        var any = false
        for (entry in entries) {
            val d = entry.durationSeconds
            if (d != null && d > 0) {
                totalSeconds += d
                any = true
            }
        }
        if (!any) return null
        val kbps = when (mode) {
            MediaMode.VIDEO -> videoBitrateKbps(maxHeight ?: 1080, videoProfile)
            MediaMode.AUDIO -> audioBitrateKbps(audioFormat)
            MediaMode.PHOTO -> return null
        }
        return (totalSeconds * kbps * 1000.0 / 8.0).toLong().coerceAtLeast(1L)
    }

    /** Human-readable binary-ish size with ASCII digits in every locale. */
    fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b >= 1_000_000_000L -> String.format(Locale.ROOT, "%.2f GB", b / 1_000_000_000.0)
            b >= 1_000_000L -> String.format(Locale.ROOT, "%.1f MB", b / 1_000_000.0)
            b >= 1_000L -> String.format(Locale.ROOT, "%.0f KB", b / 1_000.0)
            else -> "$b B"
        }
    }
}
