package com.mikhaeel.mediagrab.engine

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** One entry of a playlist, as reported by a flat (`--flat-playlist`) probe. */
data class PlaylistEntry(
    val url: String,
    val title: String,
    val durationSeconds: Double? = null,
    val thumbnail: String? = null,
    val uploader: String? = null,
    /** True when the extractor gave no title and [title] is the "Item N" placeholder. */
    val titleIsFallback: Boolean = false,
    /** 1-based position in the original playlist; 0 when unknown. */
    val index: Int = 0,
)

/**
 * What a metadata probe told us about a link.
 *
 * Parsed from yt-dlp's `--dump-single-json` rather than the library's built-in Jackson
 * model, because we need fields that model omits - notably whether the post contains any
 * *video* stream at all, which is how we decide to hand the URL to the photo engine.
 */
data class MediaInfo(
    val title: String,
    val extractorKey: String,
    val thumbnail: String?,
    val durationSeconds: Double?,
    val uploader: String?,
    val hasVideoStream: Boolean,
    val hasAudioStream: Boolean,
    /** Direct image URLs, for posts that are pictures rather than video. */
    val imageUrls: List<String>,
    val availableHeights: List<Int>,
    /** True when the link resolved to a playlist/collection rather than a single item. */
    val isPlaylist: Boolean = false,
    /** The entries of a playlist, in playlist order. Empty for single items. */
    val playlistEntries: List<PlaylistEntry> = emptyList(),
    /** Extractor-reported size of the best video(+audio) choice, when formats included it. */
    val approxVideoBytes: Long? = null,
    /** Extractor-reported size of the best audio stream, when formats included it. */
    val approxAudioBytes: Long? = null,
) {
    val bestHeight: Int? get() = availableHeights.maxOrNull()

    val durationLabel: String?
        get() = formatDuration(durationSeconds)

    /** Total running time of the playlist, when the site reported per-entry durations. */
    val playlistDurationLabel: String?
        get() = formatDuration(playlistEntries.sumOf { it.durationSeconds ?: 0.0 })

    /** No playable stream of any kind was reported. */
    val hasNoMedia: Boolean get() = !hasVideoStream && !hasAudioStream

    /**
     * True when the link resolved but contains only pictures.
     *
     * Restricted to extractors that genuinely host image posts. Under
     * `--ignore-no-formats-error`, *every* playability failure on YouTube (private, removed,
     * age-gated, bot check) also arrives as "no formats" plus yt-dlp's placeholder
     * thumbnails - and offering to "save a photo" of a private video would be absurd.
     */
    val isPhotoOnly: Boolean get() = hasNoMedia && imageUrls.isNotEmpty() && isImageHost

    /** How many pictures the sheet should offer to save. */
    val photoCount: Int get() = imageUrls.size

    private val isImageHost: Boolean get() = extractorKey.lowercase() in IMAGE_HOST_EXTRACTORS

    companion object {
        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "heic", "gif")

        /** yt-dlp extractor keys (lower-cased) whose posts can legitimately be pictures. */
        private val IMAGE_HOST_EXTRACTORS = setOf(
            "instagram", "instagramstory", "instagramuser",
            "facebook", "twitter", "reddit", "tumblr", "pinterest", "threads",
        )

        fun formatDuration(seconds: Double?): String? {
            val total = seconds?.takeIf { it > 0 }?.toLong() ?: return null
            // Locale.ROOT keeps digits ASCII on Arabic/Persian/Hindi locales.
            return if (total >= 3600) {
                String.format(Locale.ROOT, "%d:%02d:%02d", total / 3600, (total % 3600) / 60, total % 60)
            } else {
                String.format(Locale.ROOT, "%d:%02d", total / 60, total % 60)
            }
        }

        /**
         * `optString` returns the literal text "null" for a JSON null - Android's org.json
         * coerces `JSONObject.NULL` with `String.valueOf`. Codec fields are null for many
         * generic/HLS sources, so without this they would count as present.
         */
        fun JSONObject.optStringOrNull(key: String): String? {
            if (!has(key) || isNull(key)) return null
            return optString(key).takeIf { it.isNotBlank() && it != "null" }
        }

        private fun JSONObject.optDurationOrNull(key: String): Double? {
            if (!has(key) || isNull(key)) return null
            val value = optDouble(key, Double.NaN)
            return value.takeIf { !it.isNaN() && it > 0 }
        }

        private fun JSONObject.optPositiveLong(key: String): Long? {
            if (!has(key) || isNull(key)) return null
            val value = optLong(key, -1L)
            return value.takeIf { it > 0 }
        }

        private fun formatSize(node: JSONObject): Long? =
            node.optPositiveLong("filesize") ?: node.optPositiveLong("filesize_approx")

        /**
         * Highest-resolution thumbnail on a node. For an image post this *is* the photo,
         * so picking the largest matters - the smaller candidates are downscales. When no
         * dimensions are reported at all, fall back to the last entry: yt-dlp orders
         * thumbnails worst-to-best.
         */
        private fun bestThumbnail(node: JSONObject): String? {
            val thumbs = node.optJSONArray("thumbnails")
            if (thumbs == null || thumbs.length() == 0) return node.optStringOrNull("thumbnail")

            val objects = (0 until thumbs.length()).mapNotNull { thumbs.optJSONObject(it) }
            val sized = objects.maxByOrNull { it.optInt("width") * it.optInt("height") }
            val best = if (sized != null && sized.optInt("width") * sized.optInt("height") > 0) {
                sized
            } else {
                objects.lastOrNull()
            }
            return best?.optStringOrNull("url")
        }

        /**
         * The URL to hand back to yt-dlp for one flat-playlist entry.
         *
         * Most extractors put a full URL in `url` (YouTube does). Some older extractors only
         * fill `webpage_url`, and a few emit a bare id alongside `ie_key` - for YouTube we
         * can rebuild the canonical watch URL from that.
         */
        private fun playlistEntryUrl(entry: JSONObject): String? {
            val direct = sequenceOf("url", "webpage_url")
                .mapNotNull { entry.optStringOrNull(it) }
                .firstOrNull { it.startsWith("http://", true) || it.startsWith("https://", true) }
            if (direct != null) return direct
            val id = entry.optStringOrNull("id") ?: return null
            val ie = (entry.optStringOrNull("ie_key") ?: entry.optStringOrNull("extractor_key") ?: "").lowercase()
            return if (ie.contains("youtube")) "https://www.youtube.com/watch?v=$id" else null
        }

        fun parse(json: String): MediaInfo {
            val root = JSONObject(json)
            val type = root.optString("_type", "video")
            val isPlaylistType = type == "playlist" || type == "multi_video"

            // For a playlist the top-level object has no formats; represent the container
            // itself and let the caller decide whether to expand entries.
            val entries: JSONArray? = root.optJSONArray("entries")
            val primary = if (isPlaylistType && (entries?.length() ?: 0) > 0) {
                entries!!.optJSONObject(0) ?: root
            } else {
                root
            }

            val playlistEntries = if (isPlaylistType && entries != null) {
                buildList {
                    for (i in 0 until entries.length()) {
                        val e = entries.optJSONObject(i) ?: continue
                        val url = playlistEntryUrl(e) ?: continue
                        val entryTitle = e.optStringOrNull("title")
                        add(
                            PlaylistEntry(
                                url = url,
                                title = entryTitle ?: "Item ${i + 1}",
                                durationSeconds = e.optDurationOrNull("duration"),
                                thumbnail = bestThumbnail(e),
                                uploader = e.optStringOrNull("uploader") ?: e.optStringOrNull("channel"),
                                titleIsFallback = entryTitle == null,
                                index = i + 1,
                            )
                        )
                    }
                }
            } else {
                emptyList()
            }

            val extractorKey = root.optStringOrNull("extractor_key")
                ?: root.optStringOrNull("extractor")
                ?: primary.optStringOrNull("extractor_key")
                ?: primary.optStringOrNull("extractor")
                ?: "generic"
            val imageHost = extractorKey.lowercase() in IMAGE_HOST_EXTRACTORS

            var hasVideo = false
            var hasAudio = false
            val heights = mutableSetOf<Int>()
            val images = mutableListOf<String>()
            // Size candidates from real format metadata (single videos). A video-only and an
            // audio-only stream are summed; a combined stream is the fallback; an audio-only
            // post prefers its audio stream. Playlist flat entries carry no formats here.
            var bestVideoOnlyBytes: Long? = null
            var bestVideoOnlyScore = -1L
            var bestAudioOnlyBytes: Long? = null
            var bestAudioOnlyScore = -1L
            var bestCombinedBytes: Long? = null
            var bestCombinedScore = -1L

            // Walk every entry, not just the first: an Instagram carousel arrives as a
            // playlist with one entry per slide, and we want all of the pictures.
            val nodes = buildList {
                if (entries != null && entries.length() > 0) {
                    for (i in 0 until entries.length()) entries.optJSONObject(i)?.let(::add)
                } else {
                    add(primary)
                }
            }

            for (node in nodes) {
                val formats = node.optJSONArray("formats") ?: JSONArray()
                var nodeHasMedia = false

                for (i in 0 until formats.length()) {
                    val f = formats.optJSONObject(i) ?: continue
                    val vcodec = f.optStringOrNull("vcodec")
                    val acodec = f.optStringOrNull("acodec")
                    val ext = f.optString("ext", "")

                    // yt-dlp uses the literal "none" for a stream the format does not carry.
                    val hasV = vcodec != null && vcodec != "none"
                    val hasA = acodec != null && acodec != "none"

                    // A still image shows up as a format with neither codec but an image ext.
                    if (!hasV && !hasA && ext.lowercase() in IMAGE_EXTS) {
                        f.optStringOrNull("url")?.let(images::add)
                        continue
                    }
                    if (hasV) {
                        hasVideo = true
                        nodeHasMedia = true
                        f.optInt("height", 0).takeIf { it > 0 }?.let(heights::add)
                    }
                    if (hasA) {
                        hasAudio = true
                        nodeHasMedia = true
                    }

                    val size = formatSize(f)
                    if (size != null && (hasV || hasA)) {
                        val height = f.optInt("height", 0)
                        val fps = f.optDouble("fps", 0.0).takeIf { !it.isNaN() } ?: 0.0
                        val abr = f.optDouble("abr", 0.0).takeIf { !it.isNaN() } ?: 0.0
                        val tbr = f.optDouble("tbr", 0.0).takeIf { !it.isNaN() } ?: 0.0
                        when {
                            hasV && hasA -> {
                                val score = height * 100_000L + (fps * 100).toLong()
                                if (score > bestCombinedScore) {
                                    bestCombinedScore = score
                                    bestCombinedBytes = size
                                }
                            }
                            hasV -> {
                                val score = height * 100_000L + (fps * 100).toLong()
                                if (score > bestVideoOnlyScore) {
                                    bestVideoOnlyScore = score
                                    bestVideoOnlyBytes = size
                                }
                            }
                            hasA -> {
                                val score = (abr * 10_000 + tbr * 100).toLong()
                                if (score > bestAudioOnlyScore) {
                                    bestAudioOnlyScore = score
                                    bestAudioOnlyBytes = size
                                }
                            }
                        }
                    }
                }

                // An image post carries no formats at all; yt-dlp puts the real full-size
                // picture in `thumbnails` (from Instagram's image_versions2 / display_url).
                // Only image hosts get this treatment: on YouTube etc. a node with no
                // formats is a broken/deleted video, and its placeholder thumbnail must not
                // turn into a "save photo" offer (or 182 fake photos for a flat playlist).
                if (!nodeHasMedia && imageHost) bestThumbnail(node)?.let(images::add)
            }

            val thumbnail = root.optStringOrNull("thumbnail")
                ?: bestThumbnail(root)
                ?: playlistEntries.firstOrNull()?.thumbnail
                ?: primary.optStringOrNull("thumbnail")
                ?: bestThumbnail(primary)

            val rootSize = formatSize(root) ?: formatSize(primary)
            val approxVideoBytes = (bestVideoOnlyBytes?.let { v ->
                bestAudioOnlyBytes?.let { a -> v + a } ?: bestCombinedBytes
            }) ?: bestCombinedBytes ?: rootSize
            // Never use a combined video+audio stream as the AUDIO estimate: `-x` extracts a
            // much smaller audio file, so let the UI fall back to its bitrate model instead.
            // Only an audio-only post (no video stream) may treat its root size as audio.
            val approxAudioBytes = bestAudioOnlyBytes
                ?: if (!hasVideo && hasAudio) rootSize else null

            return MediaInfo(
                title = root.optStringOrNull("title") ?: primary.optStringOrNull("title") ?: "media",
                extractorKey = extractorKey,
                thumbnail = thumbnail,
                durationSeconds = primary.optDurationOrNull("duration"),
                uploader = root.optStringOrNull("uploader")
                    ?: root.optStringOrNull("channel")
                    ?: primary.optStringOrNull("uploader")
                    ?: primary.optStringOrNull("channel"),
                hasVideoStream = hasVideo,
                hasAudioStream = hasAudio,
                imageUrls = images.distinct(),
                availableHeights = heights.sortedDescending(),
                isPlaylist = isPlaylistType,
                playlistEntries = playlistEntries,
                approxVideoBytes = approxVideoBytes,
                approxAudioBytes = approxAudioBytes,
            )
        }
    }
}
