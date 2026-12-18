package com.mikhaeel.mediagrab.engine

import org.json.JSONArray
import org.json.JSONObject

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
) {
    val bestHeight: Int? get() = availableHeights.maxOrNull()

    val durationLabel: String?
        get() = durationSeconds?.takeIf { it > 0 }?.let { total ->
            val s = total.toInt()
            if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
            else "%d:%02d".format(s / 60, s % 60)
        }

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

        /**
         * `optString` returns the literal text "null" for a JSON null - Android's org.json
         * coerces `JSONObject.NULL` with `String.valueOf`. Codec fields are null for many
         * generic/HLS sources, so without this they would count as present.
         */
        fun JSONObject.optStringOrNull(key: String): String? {
            if (!has(key) || isNull(key)) return null
            return optString(key).takeIf { it.isNotBlank() && it != "null" }
        }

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

        fun parse(json: String): MediaInfo {
            val root = JSONObject(json)
            val type = root.optString("_type", "video")
            val isPlaylist = type == "playlist" || type == "multi_video"

            // For a playlist the top-level object has no formats; represent the container
            // itself and let the caller decide whether to expand entries.
            val entries: JSONArray? = root.optJSONArray("entries")
            val primary = if (isPlaylist && (entries?.length() ?: 0) > 0) {
                entries!!.optJSONObject(0) ?: root
            } else {
                root
            }

            var hasVideo = false
            var hasAudio = false
            val heights = mutableSetOf<Int>()
            val images = mutableListOf<String>()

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
                }

                // An image post carries no formats at all; yt-dlp puts the real full-size
                // picture in `thumbnails` (from Instagram's image_versions2 / display_url).
                if (!nodeHasMedia) bestThumbnail(node)?.let(images::add)
            }

            return MediaInfo(
                title = root.optStringOrNull("title") ?: primary.optStringOrNull("title") ?: "media",
                extractorKey = primary.optStringOrNull("extractor_key")
                    ?: primary.optStringOrNull("extractor")
                    ?: "generic",
                thumbnail = primary.optStringOrNull("thumbnail"),
                durationSeconds = primary.optDouble("duration").takeIf { !it.isNaN() && it > 0 },
                uploader = primary.optStringOrNull("uploader") ?: primary.optStringOrNull("channel"),
                hasVideoStream = hasVideo,
                hasAudioStream = hasAudio,
                imageUrls = images.distinct(),
                availableHeights = heights.sortedDescending(),
            )
        }
    }
}
