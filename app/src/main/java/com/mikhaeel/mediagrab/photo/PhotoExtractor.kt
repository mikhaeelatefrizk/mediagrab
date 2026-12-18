package com.mikhaeel.mediagrab.photo

import android.util.Log
import com.mikhaeel.mediagrab.core.MediaStoreWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

/** A single extraction attempt: given a page URL and a logger, return whatever media it finds. */
private typealias Strategy = (String, (String) -> Unit) -> List<PhotoExtractor.Found>

/**
 * Direct image extraction for posts that contain no video.
 *
 * This is the **fallback**, not the first choice. Instagram is handled upstream by
 * `YtDlpEngine.downloadImages`, because yt-dlp is the only thing that still gets through
 * Instagram's anonymous defences - it negotiates a session and passes the accessibility
 * check, while every plain-HTTP route is dead (the media API 404s, and both the post page
 * and the `/embed/` endpoint return a JavaScript-only shell containing no media URLs).
 * Instagram-specific scrapers used to live here and were removed once measured: they could
 * never have worked, and only added latency and a misleading "found nothing".
 *
 * What remains covers the sites where a plain request genuinely does return media.
 */
object PhotoExtractor {

    private const val TAG = "PhotoExtractor"

    // A desktop Chrome UA gets markedly better anonymous responses than the OkHttp default.
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    data class Found(val url: String, val extension: String)

    suspend fun download(
        pageUrl: String,
        destination: File,
        log: (String) -> Unit = {},
    ): Result<List<File>> = withContext(Dispatchers.IO) {
        destination.mkdirs()

        val strategies: List<Pair<String, Strategy>> = listOf(
            "twitter-syndication" to ::twitterSyndication,
            "reddit-json" to ::redditJson,
            "opengraph" to ::openGraph,
        )

        for ((name, strategy) in strategies) {
            val found = try {
                strategy(pageUrl, log)
            } catch (e: Exception) {
                log("photo strategy $name errored: ${e.message}")
                emptyList()
            }
            if (found.isEmpty()) {
                log("photo strategy $name found nothing")
                continue
            }

            log("photo strategy $name found ${found.size} item(s)")
            val files = found.mapIndexedNotNull { index, item ->
                runCatching { fetchTo(item, destination, index) }
                    .onFailure { log("could not fetch ${item.url.take(80)}: ${it.message}") }
                    .getOrNull()
            }
            if (files.isNotEmpty()) return@withContext Result.success(files)
        }

        Result.failure(IllegalStateException(describeFailure(pageUrl)))
    }

    private fun describeFailure(pageUrl: String): String = buildString {
        append("No downloadable pictures found on this page.")
        if (pageUrl.contains("instagram.com", true) || pageUrl.contains("facebook.com", true)) {
            append(" Instagram and Facebook block most logged-out requests, so private, ")
            append("age-restricted or rate-limited posts cannot be reached without an account.")
        }
    }

    // ------------------------------------------------------------ strategies

    private fun hostOf(url: String): String =
        runCatching { URI(url).host?.lowercase()?.removePrefix("www.") }.getOrNull().orEmpty()

    /** X/Twitter's syndication endpoint serves public posts without any auth. */
    private fun twitterSyndication(pageUrl: String, log: (String) -> Unit): List<Found> {
        // Compare the parsed host, not a substring: "x.com" is inside dropbox.com and xbox.com.
        if (hostOf(pageUrl) !in setOf("twitter.com", "x.com", "mobile.twitter.com")) return emptyList()
        val id = Regex("""/status/(\d+)""").find(pageUrl)?.groupValues?.get(1) ?: return emptyList()
        val body = get(
            "https://cdn.syndication.twimg.com/tweet-result?id=$id&token=a&lang=en",
            mapOf("Referer" to "https://platform.twitter.com/"),
            log,
        ) ?: return emptyList()

        val root = JSONObject(body)
        val out = mutableListOf<Found>()

        root.optJSONObject("video")?.optJSONArray("variants")?.let { variants ->
            (0 until variants.length())
                .mapNotNull { variants.optJSONObject(it) }
                .filter { it.optString("type") == "video/mp4" }
                .maxByOrNull { it.optInt("bitrate") }
                ?.optString("src")
                ?.takeIf { it.isNotBlank() }
                ?.let { out += Found(it, "mp4") }
        }

        root.optJSONArray("photos")?.let { photos ->
            for (i in 0 until photos.length()) {
                photos.optJSONObject(i)?.optString("url")?.takeIf { it.isNotBlank() }?.let {
                    // ?name=orig returns the full-resolution original.
                    out += Found(if (it.contains("?")) "$it&name=orig" else "$it?name=orig", "jpg")
                }
            }
        }
        return out
    }

    /** Reddit exposes a JSON view of any permalink, including gallery metadata. */
    private fun redditJson(pageUrl: String, log: (String) -> Unit): List<Found> {
        if (!pageUrl.contains("reddit.com", true) && !pageUrl.contains("redd.it", true)) {
            return emptyList()
        }
        val clean = pageUrl.substringBefore('?').trimEnd('/')
        val body = get("$clean.json", mapOf("Accept" to "application/json"), log)
            ?: return emptyList()

        val data = JSONArray(body)
            .optJSONObject(0)?.optJSONObject("data")
            ?.optJSONArray("children")?.optJSONObject(0)
            ?.optJSONObject("data") ?: return emptyList()

        val out = mutableListOf<Found>()

        data.optJSONObject("media_metadata")?.let { meta ->
            // gallery_data preserves the order the poster intended; fall back to key order.
            val order = data.optJSONObject("gallery_data")?.optJSONArray("items")
            val ids = if (order != null) {
                (0 until order.length()).mapNotNull { order.optJSONObject(it)?.optString("media_id") }
            } else {
                meta.keys().asSequence().toList()
            }
            for (id in ids) {
                val source = meta.optJSONObject(id)?.optJSONObject("s") ?: continue
                val url = source.optString("u").ifBlank { source.optString("gif") }
                if (url.isNotBlank()) out += Found(unescapeHtml(url), "jpg")
            }
        }

        if (out.isEmpty()) {
            data.optString("url_overridden_by_dest").takeIf { it.isNotBlank() }?.let {
                out += Found(it, extensionOf(it) ?: "jpg")
            }
        }
        return out
    }

    /** Last resort, and the one that works on an enormous number of ordinary sites. */
    private fun openGraph(pageUrl: String, log: (String) -> Unit): List<Found> {
        val html = get(pageUrl, emptyMap(), log) ?: return emptyList()
        val out = linkedSetOf<Found>()

        fun meta(property: String, ext: String) {
            // Attribute order varies between sites, so try both arrangements.
            listOf(
                """<meta[^>]+(?:property|name)=["']$property["'][^>]+content=["']([^"']+)["']""",
                """<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["']$property["']""",
            ).forEach { pattern ->
                Regex(pattern, RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
                    val url = unescapeHtml(m.groupValues[1])
                    if (url.startsWith("http")) out += Found(url, extensionOf(url) ?: ext)
                }
            }
        }

        meta("og:video:secure_url", "mp4")
        meta("og:video:url", "mp4")
        meta("og:video", "mp4")
        meta("og:image", "jpg")
        meta("twitter:image", "jpg")
        return out.toList()
    }

    // ------------------------------------------------------------ helpers

    /**
     * Returns the body, or null on a non-2xx. The status is logged rather than swallowed:
     * collapsing "blocked with 404" into an empty list is exactly what hid the fact that
     * Instagram's media API had been withdrawn.
     */
    private fun get(url: String, headers: Map<String, String>, log: (String) -> Unit): String? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept-Language", "en-US,en;q=0.9")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()

        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val host = runCatching { java.net.URI(url).host }.getOrNull() ?: url
                log("  HTTP ${response.code} from $host")
                Log.d(TAG, "GET $url -> ${response.code}")
                null
            } else {
                response.body.string()
            }
        }
    }

    private fun fetchTo(item: Found, destination: File, index: Int): File {
        val request = Request.Builder()
            .url(item.url)
            .header("User-Agent", UA)
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            val body = response.body

            // A 200 is not proof of media: an `og:image` URL can answer with an HTML consent
            // page. Saving that as "media_01.html" would then fail at MediaStore with an
            // unhelpful "could not save". Insist on an image or video body.
            val contentType = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            if (!contentType.startsWith("image/") && !contentType.startsWith("video/")) {
                error("not media (Content-Type $contentType)")
            }

            val ext = extensionOf(item.url)
                ?: contentType.substringAfter('/').takeIf { it.length in 2..5 }
                ?: item.extension
            // Locale.ROOT: on an Arabic or Hindi locale, %02d would write localized digits.
            val file = File(destination, String.format(Locale.ROOT, "media_%02d.%s", index + 1, ext))
            file.outputStream().use { out -> body.byteStream().copyTo(out, DEFAULT_BUFFER_SIZE * 8) }
            if (file.length() == 0L || !MediaStoreWriter.isMediaFile(file)) {
                file.delete()
                error("response was not usable media")
            }
            return file
        }
    }

    private fun extensionOf(url: String): String? =
        Regex("""\.(jpe?g|png|webp|gif|heic|mp4|webm)(?:[?&#]|$)""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.get(1)?.lowercase()

    private fun unescapeHtml(raw: String): String =
        raw.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
            .replace("&lt;", "<").replace("&gt;", ">")
}
