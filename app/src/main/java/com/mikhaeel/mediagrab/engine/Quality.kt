package com.mikhaeel.mediagrab.engine

/** What the user tapped on the share sheet. */
enum class MediaMode { VIDEO, AUDIO, PHOTO }

/**
 * Audio output policy.
 *
 * The default is deliberately M4A rather than "whatever is best". YouTube's genuinely best
 * audio stream is Opus (~160 kbps), which beats AAC bit-for-bit but will not play on most
 * car head units, older Bluetooth speakers or hi-fi receivers. yt-dlp remuxes an AAC source
 * into .m4a with `-c copy`, so M4A_BEST is lossless *and* universally playable; only an
 * Opus-only source pays a re-encode.
 *
 * MP3_320 exists purely for hardware old enough to reject AAC. It is strictly worse than
 * M4A_BEST in quality terms - lossy re-encoded from an already-lossy source.
 */
enum class AudioFormat(val ytDlpFormat: String, val quality: String, val extension: String) {
    /**
     * `quality` only ever applies when a re-encode is unavoidable. An AAC source is remuxed
     * with `-c copy` and this value is ignored entirely.
     *
     * 256K is deliberate: with `--audio-quality 0` ffmpeg's native AAC encoder picks its own
     * VBR target and lands around 400 kbps, which wastes ~3x the bytes for no audible gain
     * over a ~160 kbps Opus source. Anything above 10 is read by yt-dlp as a bitrate.
     */
    M4A_BEST("m4a", "256K", "m4a"),
    MP3_320("mp3", "320K", "mp3"),
    /** Keep the site's best audio stream byte-for-byte, whatever container it lands in. */
    ORIGINAL("best", "0", ""),
}

/**
 * Video output policy. BEST chases maximum resolution/fps/HDR; the Galaxy S25 decodes AV1
 * and VP9 in hardware, so there is no compatibility cost on-device. COMPATIBLE prefers
 * H.264 for playback on anything else, falling back to any codec rather than failing.
 */
enum class VideoProfile { BEST, COMPATIBLE }

data class DownloadSpec(
    val url: String,
    val mode: MediaMode,
    val videoProfile: VideoProfile = VideoProfile.BEST,
    val maxHeight: Int? = null,
    val audioFormat: AudioFormat = AudioFormat.M4A_BEST,
    val embedSubtitles: Boolean = true,
    /** Best height the metadata probe saw, used to detect a silent quality downgrade. */
    val expectedHeight: Int? = null,
    /** 1-based position in a playlist, used to keep saved files in playlist order. */
    val playlistIndex: Int? = null,
    /** Total entries in the playlist, used to size the numeric filename prefix. */
    val playlistSize: Int? = null,
) {

    /**
     * Minimum acceptable height for an attempt.
     *
     * This exists because of a real failure seen on YouTube: the `android_vr` client offered
     * AV1 2160p, the download 403'd on PO-token enforcement, and the next rung (`tv`) happily
     * served format 18 - 360p. The ladder "succeeded" while quietly throwing away 4K.
     *
     * Capped at 1080 so a genuinely low-resolution video is never made undownloadable, and
     * deliberately not applied on the final rungs, where something beats nothing. Null when
     * the probe did not run (the paste path) or the mode has no height.
     */
    fun qualityFloor(): Int? {
        if (mode != MediaMode.VIDEO) return null
        val expected = expectedHeight ?: return null
        val floor = minOf(expected, DEFAULT_FLOOR)
        // Never let the floor fight an explicit user cap.
        return maxHeight?.let { minOf(floor, it) } ?: floor
    }

    /**
     * yt-dlp `-f` selector.
     *
     * Bounds use the `?` form (`height>=?N`) so formats whose height is *unknown* are not
     * excluded - some extractors report none, and a strict bound would fail every rung.
     *
     * When [enforceFloor] is set there is intentionally **no** unconstrained `b` fallback:
     * we want yt-dlp to fail with "Requested format is not available" so the engine moves to
     * the next client, rather than quietly handing back a 360p file.
     */
    fun formatSelector(enforceFloor: Boolean = false): String = when (mode) {
        // AAC first so the M4A path is a lossless remux rather than a re-encode. The later
        // branches only engage when the site (or the YouTube client we landed on) offers
        // nothing but Opus.
        MediaMode.AUDIO -> "ba[acodec^=mp4a]/ba[ext=m4a]/ba/b"

        MediaMode.VIDEO -> {
            val ceiling = maxHeight?.let { "[height<=?$it]" }.orEmpty()
            val floor = if (enforceFloor) qualityFloor()?.let { "[height>=?$it]" }.orEmpty() else ""
            val bounds = "$ceiling$floor"

            val branches = when (videoProfile) {
                VideoProfile.COMPATIBLE -> listOf(
                    "bv*[vcodec^=avc1]$bounds+ba[ext=m4a]",
                    "bv*[vcodec^=avc1]$bounds+ba",
                    "b[ext=mp4]$bounds",
                    "bv*$bounds+ba",
                    "b$bounds",
                )

                VideoProfile.BEST -> listOf(
                    "bv*$bounds+ba[ext=m4a]",
                    "bv*$bounds+ba",
                    "b$bounds",
                )
            }
            // The bare `b` escape hatch only exists once we have stopped demanding quality.
            (if (enforceFloor) branches else branches + "b").joinToString("/")
        }

        MediaMode.PHOTO -> "b"
    }

    /**
     * Best single combined file - no separate DASH streams - still honouring the user's cap.
     * Used as the last ladder rung: a different container means a different URL, which is
     * the only thing that can beat a dead one.
     */
    fun progressiveSelector(): String =
        maxHeight?.let { "b[height<=?$it]/b" } ?: "b"

    /**
     * yt-dlp `-S` sort. Resolution first, then frame rate, then HDR, then codec quality,
     * then bitrate - i.e. "highest quality" in the order a human actually perceives it.
     */
    fun formatSort(): String? = when (mode) {
        MediaMode.VIDEO -> when (videoProfile) {
            VideoProfile.BEST -> "res,fps,hdr:12,vcodec,br"
            VideoProfile.COMPATIBLE -> "res,fps,br"
        }
        MediaMode.AUDIO -> "aext:m4a,abr,asr"
        MediaMode.PHOTO -> null
    }

    companion object {
        /**
         * Anything at or above this counts as "not a downgrade". 1080p is the line below
         * which a download stops feeling like the high-quality one that was asked for.
         */
        const val DEFAULT_FLOOR = 1080
    }
}
