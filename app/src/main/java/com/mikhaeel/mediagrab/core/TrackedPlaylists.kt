package com.mikhaeel.mediagrab.core

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.mikhaeel.mediagrab.engine.AudioFormat
import com.mikhaeel.mediagrab.engine.MediaMode
import com.mikhaeel.mediagrab.engine.VideoProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * A playlist the user chose to follow for new entries.
 *
 * [knownUrls] is the baseline of entry URLs already seen, so a later check can tell which
 * entries are new. It only ever grows through [TrackedPlaylists.track].
 */
data class TrackedPlaylist(
    val id: String,
    val url: String,
    val title: String,
    val thumbnail: String?,
    val mode: MediaMode,
    val videoProfile: VideoProfile,
    val maxHeight: Int?,
    val audioFormat: AudioFormat,
    val embedSubtitles: Boolean,
    val knownUrls: Set<String> = emptySet(),
    val itemCount: Int = 0,
    val lastCheckedAt: Long = 0L,
    val lastError: String? = null,
    val createdAt: Long = 0L,
)

/**
 * Followed playlists, persisted as JSON in `filesDir/tracked_playlists.json`.
 *
 * State is exposed as a [StateFlow] for Compose; every mutation is serialized on one lock and
 * written through [AtomicFile] so a process death mid-write cannot leave a truncated file.
 */
object TrackedPlaylists {

    private const val TAG = "TrackedPlaylists"
    private const val FILE_NAME = "tracked_playlists.json"
    private const val MAX_PLAYLISTS = 200
    internal const val MAX_KNOWN_URLS = 5000

    private val lock = Any()
    private var initialized = false

    private val _playlists = MutableStateFlow<List<TrackedPlaylist>>(emptyList())
    val playlists: StateFlow<List<TrackedPlaylist>> = _playlists.asStateFlow()

    /** Loads persisted playlists once per process. Idempotent; app calls at startup. */
    fun init(context: Context) {
        synchronized(lock) { ensureInitLocked(context) }
    }

    /**
     * Starts following a playlist, or refreshes the existing one if (url, mode) is already
     * tracked. Identity is (url + mode): refreshing keeps id/createdAt and never drops
     * previously known entry URLs, only unions new ones in.
     */
    fun track(
        context: Context,
        url: String,
        title: String,
        thumbnail: String?,
        mode: MediaMode,
        videoProfile: VideoProfile,
        maxHeight: Int?,
        audioFormat: AudioFormat,
        embedSubtitles: Boolean,
        entryUrls: Collection<String>,
    ): TrackedPlaylist = synchronized(lock) {
        ensureInitLocked(context)
        val now = System.currentTimeMillis()
        val current = _playlists.value
        val index = current.indexOfFirst { it.url == url && it.mode == mode }
        val incoming = entryUrls.toList()
        val stored: TrackedPlaylist
        val updated: List<TrackedPlaylist>

        if (index >= 0) {
            val old = current[index]
            val merged = LinkedHashSet(old.knownUrls)
            merged.addAll(incoming)
            // Keep the most recently listed entries when a huge/looping playlist would grow
            // the persisted JSON without bound.
            val bounded = capKnownUrls(merged)
            stored = old.copy(
                title = title,
                thumbnail = thumbnail,
                videoProfile = videoProfile,
                maxHeight = maxHeight,
                audioFormat = audioFormat,
                embedSubtitles = embedSubtitles,
                knownUrls = bounded,
                itemCount = incoming.distinct().size,
            )
            updated = current.toMutableList().also { it[index] = stored }
        } else {
            stored = TrackedPlaylist(
                id = UUID.randomUUID().toString(),
                url = url,
                title = title,
                thumbnail = thumbnail,
                mode = mode,
                videoProfile = videoProfile,
                maxHeight = maxHeight,
                audioFormat = audioFormat,
                embedSubtitles = embedSubtitles,
                knownUrls = capKnownUrls(incoming),
                itemCount = incoming.distinct().size,
                lastCheckedAt = 0L,
                lastError = null,
                createdAt = now,
            )
            updated = current + stored
        }

        val capped = capOldest(updated, protectId = stored.id)
        _playlists.value = capped
        persistLocked(context, capped)
        stored
    }

    /**
     * Records the outcome of checking a tracked playlist. Always stamps `lastCheckedAt` and
     * replaces `lastError`. Known URLs are only touched when [updateKnown] is set and
     * [currentEntryUrls] is provided, in which case they become that snapshot. Title,
     * thumbnail and item count are updated only when the corresponding argument is non-null.
     */
    fun updateChecked(
        context: Context,
        id: String,
        error: String? = null,
        currentEntryUrls: Collection<String>? = null,
        updateKnown: Boolean = false,
        title: String? = null,
        thumbnail: String? = null,
        itemCount: Int? = null,
    ) {
        synchronized(lock) {
            ensureInitLocked(context)
            val now = System.currentTimeMillis()
            var found = false
            val updated = _playlists.value.map { p ->
                if (p.id != id) {
                    p
                } else {
                    found = true
                    p.copy(
                        lastCheckedAt = now,
                        lastError = error,
                        knownUrls = if (updateKnown && currentEntryUrls != null) {
                            capKnownUrls(currentEntryUrls)
                        } else {
                            p.knownUrls
                        },
                        title = title ?: p.title,
                        thumbnail = thumbnail ?: p.thumbnail,
                        itemCount = itemCount ?: p.itemCount,
                    )
                }
            }
            if (!found) return
            _playlists.value = updated
            persistLocked(context, updated)
        }
    }

    fun remove(context: Context, id: String) {
        synchronized(lock) {
            ensureInitLocked(context)
            val current = _playlists.value
            val updated = current.filter { it.id != id }
            if (updated.size == current.size) return
            _playlists.value = updated
            persistLocked(context, updated)
        }
    }

    fun find(url: String, mode: MediaMode): TrackedPlaylist? =
        _playlists.value.firstOrNull { it.url == url && it.mode == mode }

    private fun ensureInitLocked(context: Context) {
        if (initialized) return
        _playlists.value = capOldest(readLocked(context))
        initialized = true
    }

    private fun storageFile(context: Context): File =
        File((context.applicationContext ?: context).filesDir, FILE_NAME)

    private fun readLocked(context: Context): List<TrackedPlaylist> {
        val f = storageFile(context)
        if (!f.exists()) return emptyList()
        return runCatching {
            fromJson(AtomicFile(f).readFully().toString(Charsets.UTF_8))
        }.getOrElse {
            Log.w(TAG, "could not read tracked playlists: ${it.message}")
            emptyList()
        }
    }

    private fun persistLocked(context: Context, list: List<TrackedPlaylist>) {
        var atomic: AtomicFile? = null
        var out: FileOutputStream? = null
        try {
            val a = AtomicFile(storageFile(context))
            atomic = a
            out = a.startWrite()
            out.write(toJson(list).toByteArray(Charsets.UTF_8))
            a.finishWrite(out)
        } catch (e: Exception) {
            Log.w(TAG, "could not save tracked playlists: ${e.message}")
            out?.let { atomic?.failWrite(it) }
        }
    }

    /**
     * Bounded, order-preserving copy keeping the last [MAX_KNOWN_URLS] entries. A playlist
     * with more than that many entries will re-offer its earliest entries as new on a later
     * check (YouTube itself caps playlists at 5000); the cap keeps the JSON bounded.
     */
    internal fun capKnownUrls(urls: Collection<String>): LinkedHashSet<String> {
        val distinct = LinkedHashSet<String>(minOf(urls.size, MAX_KNOWN_URLS) * 2)
        for (u in urls) distinct.add(u)
        if (distinct.size <= MAX_KNOWN_URLS) return distinct
        val drop = distinct.size - MAX_KNOWN_URLS
        return distinct.asSequence().drop(drop).toCollection(LinkedHashSet())
    }

    /** Drops the oldest-created entries until at most [MAX_PLAYLISTS] remain. */
    private fun capOldest(list: List<TrackedPlaylist>, protectId: String? = null): List<TrackedPlaylist> {
        if (list.size <= MAX_PLAYLISTS) return list
        val result = list.toMutableList()
        while (result.size > MAX_PLAYLISTS) {
            var oldestIdx = -1
            var oldestAt = Long.MAX_VALUE
            for (i in result.indices) {
                val p = result[i]
                if (p.id == protectId) continue
                if (p.createdAt < oldestAt) {
                    oldestAt = p.createdAt
                    oldestIdx = i
                }
            }
            if (oldestIdx < 0) break
            result.removeAt(oldestIdx)
        }
        return result
    }

    // --- Pure JSON helpers (unit-tested on the JVM, no Android types) ---

    internal fun toJson(list: List<TrackedPlaylist>): String {
        val array = JSONArray()
        for (p in list) {
            array.put(JSONObject().apply {
                put("id", p.id)
                put("url", p.url)
                put("title", p.title)
                put("thumbnail", p.thumbnail ?: JSONObject.NULL)
                put("mode", p.mode.name)
                put("videoProfile", p.videoProfile.name)
                put("maxHeight", p.maxHeight ?: JSONObject.NULL)
                put("audioFormat", p.audioFormat.name)
                put("embedSubtitles", p.embedSubtitles)
                put("knownUrls", JSONArray(p.knownUrls.toList()))
                put("itemCount", p.itemCount)
                put("lastCheckedAt", p.lastCheckedAt)
                put("lastError", p.lastError ?: JSONObject.NULL)
                put("createdAt", p.createdAt)
            })
        }
        return array.toString()
    }

    internal fun fromJson(raw: String?): List<TrackedPlaylist> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val result = ArrayList<TrackedPlaylist>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            parse(o)?.let { result.add(it) }
        }
        return result
    }

    private fun parse(o: JSONObject): TrackedPlaylist? {
        val id = o.optString("id", "")
        val url = o.optString("url", "")
        if (id.isBlank() || url.isBlank()) return null
        return runCatching {
            TrackedPlaylist(
                id = id,
                url = url,
                title = o.optString("title", ""),
                thumbnail = o.nullableString("thumbnail"),
                mode = enumOr(o.optString("mode", ""), MediaMode.VIDEO),
                videoProfile = enumOr(o.optString("videoProfile", ""), VideoProfile.BEST),
                maxHeight = o.nullableInt("maxHeight"),
                audioFormat = enumOr(o.optString("audioFormat", ""), AudioFormat.M4A_BEST),
                embedSubtitles = o.optBoolean("embedSubtitles", true),
                knownUrls = capKnownUrls(o.optJSONArray("knownUrls").stringSet()),
                itemCount = o.optInt("itemCount", 0),
                lastCheckedAt = o.optLong("lastCheckedAt", 0L),
                lastError = o.nullableString("lastError"),
                createdAt = o.optLong("createdAt", 0L),
            )
        }.getOrNull()
    }

    private fun JSONObject.nullableString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key)
    }

    private fun JSONObject.nullableInt(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        return optInt(key)
    }

    private fun JSONArray?.stringSet(): Set<String> {
        if (this == null) return emptySet()
        val set = LinkedHashSet<String>()
        for (i in 0 until length()) {
            val v = opt(i) as? String ?: continue
            set.add(v)
        }
        return set
    }

    private inline fun <reified T : Enum<T>> enumOr(name: String?, fallback: T): T =
        runCatching { enumValueOf<T>(name.orEmpty()) }.getOrDefault(fallback)
}
