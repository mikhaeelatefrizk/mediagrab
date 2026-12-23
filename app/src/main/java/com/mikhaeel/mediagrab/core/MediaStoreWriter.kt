package com.mikhaeel.mediagrab.core

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.core.net.toUri
import com.mikhaeel.mediagrab.engine.MediaMode
import java.io.File

/**
 * Publishes a finished download into shared storage so it shows up in Samsung Gallery and
 * music apps immediately, with no media-scan delay and no runtime permission (API 29+).
 *
 * yt-dlp needs a real writable path, and scoped storage forbids writing into the public
 * media folders directly, so downloads land in app-private storage first and are copied
 * here afterwards. When the user chose a custom folder with Android's folder picker (SAF),
 * files are written there instead; playlist entries go into a sanitized subfolder named
 * after the playlist in both modes so several playlists never mix.
 */
object MediaStoreWriter {

    private const val TAG = "MediaStoreWriter"
    const val ALBUM = "MediaGrab"
    private val folderLock = Any()

    data class Published(val uri: Uri, val displayName: String, val relativePath: String, val receipt: FileReceipt)

    fun publish(
        context: Context,
        file: File,
        mode: MediaMode,
        playlistTitle: String? = null,
        reserved: Set<String> = emptySet(),
        expectedReceipt: FileReceipt? = null,
    ): Result<Published> = runCatching {
        val mime = mimeOf(file)
        val kind = classify(mime, mode)
        val folder = playlistTitle
            ?.takeIf { it.isNotBlank() }
            ?.let { Naming.folderName(it) }

        val tree = Settings.outputTreeUri.value
        if (!tree.isNullOrBlank()) {
            publishToTree(context, tree.toUri(), file, mime, folder, reserved, expectedReceipt)
        } else {
            publishToMediaStore(context, file, mime, kind, folder, reserved, expectedReceipt)
        }
    }

    private fun publishToMediaStore(
        context: Context,
        file: File,
        mime: String,
        kind: Kind,
        folder: String?,
        reserved: Set<String>,
        expectedReceipt: FileReceipt?,
    ): Published {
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
        val relativePath = buildString {
            append(baseDir).append('/').append(ALBUM)
            if (folder != null) append('/').append(folder)
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            // IS_PENDING hides a half-written file from the Gallery until we finish.
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (folder != null && kind != Kind.IMAGE) {
                // Album metadata lets music players group a playlist even when the user
                // browses by album instead of by folder. "album" exists on both Audio and
                // Video columns; using the literal avoids version-specific constants.
                put("album", folder)
            }
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values)
            ?: error("MediaStore refused to create an entry for ${file.name}")
        SaveBatch.requireNewDestination(uri.toString(), reserved)

        val receipt = try {
            SaveIntegrity.copy(
                expectedBytes = file.length(),
                input = { file.inputStream() },
                output = { resolver.openOutputStream(uri, "w") },
                expectedReceipt = expectedReceipt,
                publish = {
                    resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                        null,
                        null,
                    )
                },
            )
        } catch (e: Exception) {
            if (runCatching { resolver.delete(uri, null, null) }.getOrNull() != 1) throw SaveBatch.UnconfirmedWrite()
            throw e
        }

        Log.i(TAG, "published file to MediaStore")
        return Published(uri, file.name, relativePath, receipt)
    }

    /**
     * Writes into the persisted SAF tree chosen in Settings. Creates the playlist folder
     * when absent, copies with a pending-safe pattern (delete the partial document on any
     * failure) and reports a clear error when the permission or folder disappeared.
     */
    private fun publishToTree(
        context: Context,
        treeUri: Uri,
        file: File,
        mime: String,
        folder: String?,
        reserved: Set<String>,
        expectedReceipt: FileReceipt?,
    ): Published {
        val resolver = context.contentResolver
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }
            .getOrElse { error("The custom save folder is unavailable - pick it again in Settings") }
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        // Two entries of one playlist can finish together (MAX_CONCURRENT = 2). Serialize the
        // lookup/create so the provider never sees two concurrent mkdirs for the same folder
        // (which would turn the second one into "Title (1)" and split the playlist).
        val parentUri = if (folder != null) synchronized(folderLock) {
            findChildDirectory(resolver, treeUri, rootUri, folder)
                ?: runCatching {
                    DocumentsContract.createDocument(
                        resolver,
                        rootUri,
                        DocumentsContract.Document.MIME_TYPE_DIR,
                        folder,
                    )
                }.getOrNull()
                ?: error("Could not create the playlist folder \"$folder\" in the custom save location")
        } else {
            rootUri
        }

        val docUri = runCatching {
            DocumentsContract.createDocument(resolver, parentUri, mime, file.name)
        }.getOrNull() ?: error("Could not create ${file.name} in the custom save location")
        SaveBatch.requireNewDestination(docUri.toString(), reserved)

        val receipt = try {
            SaveIntegrity.copy(
                expectedBytes = file.length(),
                input = { file.inputStream() },
                output = { resolver.openOutputStream(docUri, "w") },
                expectedReceipt = expectedReceipt,
            )
        } catch (e: Exception) {
            if (runCatching { DocumentsContract.deleteDocument(resolver, docUri) }.getOrNull() != true) {
                throw SaveBatch.UnconfirmedWrite()
            }
            throw e
        }

        val label = Settings.outputFolderLabel.value?.takeIf { it.isNotBlank() } ?: "Custom folder"
        val relativePath = if (folder != null) "$label/$folder" else label
        Log.i(TAG, "published file to custom folder")
        return Published(docUri, file.name, relativePath, receipt)
    }

    private fun findChildDirectory(
        resolver: android.content.ContentResolver,
        treeUri: Uri,
        parentUri: Uri,
        displayName: String,
    ): Uri? = runCatching {
        val parentId = DocumentsContract.getDocumentId(parentUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val mime = cursor.getString(2)
                val name = cursor.getString(1)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR && name == displayName) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(0))
                }
            }
        }
        null
    }.getOrNull()

    /** Best-effort human-readable name for a freshly picked SAF tree. */
    fun describeTree(context: Context, treeUri: Uri): String {
        return runCatching {
            val resolver = context.contentResolver
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val name = resolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
            name?.takeIf { it.isNotBlank() }
                ?: treeUri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: "Custom folder"
        }.getOrDefault("Custom folder")
    }

    /** Persists read/write access to the selected tree across reboots. */
    fun takeTreePermission(context: Context, treeUri: Uri): Boolean = runCatching {
        context.contentResolver.takePersistableUriPermission(
            treeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        true
    }.getOrDefault(false)

    /** Drops persisted access when the user returns to the default MediaStore location. */
    fun releaseTreePermission(context: Context, uriString: String) {
        runCatching {
            context.contentResolver.releasePersistableUriPermission(
                uriString.toUri(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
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
