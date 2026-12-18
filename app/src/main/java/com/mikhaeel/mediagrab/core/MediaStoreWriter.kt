package com.mikhaeel.mediagrab.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.mikhaeel.mediagrab.engine.MediaMode
import java.io.File

/**
 * Publishes a finished download into shared storage so it shows up in Samsung Gallery and
 * music apps immediately, with no media-scan delay and no runtime permission (API 29+).
 *
 * yt-dlp needs a real writable path, and scoped storage forbids writing into the public
 * media folders directly, so downloads land in app-private storage first and are copied
 * here afterwards.
 */
object MediaStoreWriter {

    private const val TAG = "MediaStoreWriter"
    const val ALBUM = "MediaGrab"

    data class Published(val uri: Uri, val displayName: String, val relativePath: String)

    fun publish(context: Context, file: File, mode: MediaMode): Result<Published> = runCatching {
        val mime = mimeOf(file)
        val kind = classify(mime, mode)

        val collection = when (kind) {
            Kind.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            Kind.AUDIO -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            Kind.IMAGE -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }

        val baseDir = when (kind) {
            Kind.VIDEO -> Environment.DIRECTORY_MOVIES
            Kind.AUDIO -> Environment.DIRECTORY_MUSIC
            Kind.IMAGE -> Environment.DIRECTORY_PICTURES
        }
        val relativePath = "$baseDir/$ALBUM"

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            // IS_PENDING hides a half-written file from the Gallery until we finish.
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values)
            ?: error("MediaStore refused to create an entry for ${file.name}")

        try {
            resolver.openOutputStream(uri, "w")?.use { out ->
                file.inputStream().use { input -> input.copyTo(out, DEFAULT_BUFFER_SIZE * 8) }
            } ?: error("could not open output stream for $uri")

            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }

        Log.i(TAG, "published ${file.name} -> $relativePath")
        Published(uri, file.name, relativePath)
    }

    private enum class Kind { VIDEO, AUDIO, IMAGE }

    private fun classify(mime: String, mode: MediaMode): Kind = when {
        mime.startsWith("video/") -> Kind.VIDEO
        mime.startsWith("audio/") -> Kind.AUDIO
        mime.startsWith("image/") -> Kind.IMAGE
        // Fall back to what the user asked for when the extension is unknown.
        mode == MediaMode.AUDIO -> Kind.AUDIO
        mode == MediaMode.PHOTO -> Kind.IMAGE
        else -> Kind.VIDEO
    }

    /**
     * True when this file's extension is a video, audio or image type we know how to store.
     *
     * yt-dlp leaves sidecars in the output directory - `.vtt` subtitles, `.description`,
     * `.info.json`, `.part` - and those map to [UNKNOWN_MIME] here. Note that a leftover
     * thumbnail (`.jpg`/`.webp`) *does* count as media by this test; callers that want only
     * the kind they asked for must filter by MIME prefix (see `YtDlpEngine.producedFor`).
     */
    fun isMediaFile(file: File): Boolean = mimeOf(file) != UNKNOWN_MIME

    private const val UNKNOWN_MIME = "application/octet-stream"

    fun mimeOf(file: File): String = when (file.extension.lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "ts" -> "video/mp2t"
        "3gp" -> "video/3gpp"

        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "opus" -> "audio/opus"
        "ogg", "oga" -> "audio/ogg"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "aac" -> "audio/aac"

        "jpg", "jpeg", "jfif" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "heic" -> "image/heic"
        "avif" -> "image/avif"

        else -> UNKNOWN_MIME
    }
}
