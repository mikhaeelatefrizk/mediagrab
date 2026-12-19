package com.mikhaeel.mediagrab.core

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.mikhaeel.mediagrab.engine.MediaMode
import org.json.JSONArray
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * Remembers which (url, mode) pairs were already downloaded so the app can warn before
 * fetching the same media twice.
 *
 * Loaded once per process into a synchronized in-memory set; writes are asynchronous
 * (`apply()`) because losing the very last mark on a crash is harmless while blocking a
 * download worker on disk would not be.
 */
object DownloadHistory {

    private const val FILE = "mediagrab_history"
    private const val KEY_ENTRIES = "entries"
    private const val MAX_ENTRIES = 5000
    private const val MAX_KEY_LENGTH = 4096

    private var prefs: SharedPreferences? = null
    private val entries = LinkedHashSet<String>()

    /** Loads persisted history. Idempotent and safe from any thread. */
    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val app = context.applicationContext ?: context
        val p = app.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val loaded = decode(runCatching { p.getString(KEY_ENTRIES, null) }.getOrNull())
        entries.clear()
        entries.addAll(loaded)
        // Assigned last so a concurrent caller never sees an empty set after init returned.
        prefs = p
    }

    /** Records a completed download; re-marking moves the key to most-recent. */
    @Synchronized
    fun mark(context: Context, url: String, mode: MediaMode) {
        if (prefs == null) init(context)
        val key = key(url, mode)
        if (key.length > MAX_KEY_LENGTH) return
        entries.remove(key)
        entries.add(key)
        while (entries.size > MAX_ENTRIES) {
            val it = entries.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            } else {
                break
            }
        }
        val p = prefs ?: return
        runCatching {
            p.edit { putString(KEY_ENTRIES, encode(entries)) }
        }
    }

    /** False until [init] has run; the app calls it at startup. */
    @Synchronized
    fun isDownloaded(url: String, mode: MediaMode): Boolean {
        if (prefs == null) return false
        val key = key(url, mode)
        if (key.length > MAX_KEY_LENGTH) return false
        return entries.contains(key)
    }

    /** Snapshot copy for UI, most recent last. */
    @Synchronized
    fun downloadedKeys(): Set<String> =
        if (prefs == null) emptySet() else LinkedHashSet(entries)

    private fun key(url: String, mode: MediaMode): String = mode.name + "|" + canonicalUrl(url)

    /**
     * Collapses the common YouTube link spellings (youtu.be, watch?v=, shorts, embed, live,
     * m./music./nocookie hosts, extra query params) to one canonical watch URL so a video
     * saved from a share is still recognised when it later appears in a playlist. Other
     * sites are stored as given (trimmed).
     */
    internal fun canonicalUrl(raw: String): String {
        val url = raw.trim()
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        val host = uri.host?.lowercase(Locale.ROOT) ?: return url
        val bareHost = host.removePrefix("www.").removePrefix("m.")
        val isYouTube = bareHost == "youtu.be" || bareHost == "youtube.com" ||
            bareHost == "music.youtube.com" || bareHost == "youtube-nocookie.com"
        if (!isYouTube) return url
        val segments = uri.path.orEmpty().split('/').filter { it.isNotEmpty() }
        val id = when {
            bareHost == "youtu.be" -> segments.firstOrNull()
            segments.firstOrNull() == "watch" -> queryParam(uri.rawQuery, "v")
            segments.firstOrNull() in setOf("shorts", "embed", "live", "v") -> segments.getOrNull(1)
            else -> null
        }?.takeIf { it.isNotBlank() } ?: return url
        return "https://www.youtube.com/watch?v=$id"
    }

    private fun queryParam(rawQuery: String?, name: String): String? {
        if (rawQuery.isNullOrBlank()) return null
        for (part in rawQuery.split('&')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            if (part.substring(0, eq) != name) continue
            return runCatching { URLDecoder.decode(part.substring(eq + 1), "UTF-8") }.getOrNull()
        }
        return null
    }

    internal fun encode(keys: Collection<String>): String {
        val array = JSONArray()
        for (k in keys) array.put(k)
        return array.toString()
    }

    /**
     * Parses the stored JSON defensively. Keeps order, drops non-strings and oversized keys,
     * moves duplicates to their latest position and trims to the most recent [MAX_ENTRIES].
     */
    internal fun decode(raw: String?): LinkedHashSet<String> {
        val result = LinkedHashSet<String>()
        if (raw.isNullOrBlank()) return result
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return result
        for (i in 0 until array.length()) {
            val value = array.opt(i) as? String ?: continue
            if (value.length > MAX_KEY_LENGTH) continue
            result.remove(value)
            result.add(value)
            while (result.size > MAX_ENTRIES) {
                val it = result.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                } else {
                    break
                }
            }
        }
        return result
    }
}
