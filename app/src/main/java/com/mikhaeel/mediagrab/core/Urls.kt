package com.mikhaeel.mediagrab.core

object Urls {

    private val URL_PATTERN = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

    /**
     * Shared text is rarely a bare link - apps append titles, hashtags and "shared via"
     * boilerplate - so pull the URLs out rather than trusting the whole string.
     */
    fun extractAll(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        return URL_PATTERN.findAll(text)
            .map { it.value.trimEnd('.', ',', ')', ']', '"', '\'') }
            .distinct()
            .toList()
    }

    fun extractFirst(text: String?): String? = extractAll(text).firstOrNull()

    /** Short, readable label for a link before we know anything else about it. */
    fun prettyHost(url: String): String = runCatching {
        java.net.URI(url).host.orEmpty().removePrefix("www.").ifBlank { url }
    }.getOrDefault(url)

    private fun hostOf(url: String): String = runCatching {
        java.net.URI(url).host?.lowercase()?.removePrefix("www.")
    }.getOrNull().orEmpty()

    private fun queryParam(url: String, key: String): String? = runCatching {
        java.net.URI(url).rawQuery
            ?.split('&')
            ?.firstOrNull { it.startsWith("$key=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun pathOf(url: String): String = runCatching {
        java.net.URI(url).path.orEmpty()
    }.getOrDefault("")

    private fun isYouTubeHost(host: String): Boolean =
        host == "youtube.com" || host == "m.youtube.com" ||
            host == "music.youtube.com" || host == "youtu.be"

    /**
     * A YouTube link that carries both one video and a playlist (`watch?v=...&list=...`).
     * yt-dlp's default for these is the single video; we probe the playlist too so the
     * share sheet can offer either.
     */
    fun isVideoInPlaylist(url: String): Boolean {
        val host = hostOf(url)
        if (!isYouTubeHost(host)) return false
        if (queryParam(url, "list") == null) return false
        return queryParam(url, "v") != null ||
            host == "youtu.be" ||
            pathOf(url).startsWith("/shorts/")
    }

    /**
     * A URL that can only resolve to a playlist: a YouTube playlist page (`/playlist?list=...`)
     * or a SoundCloud set (`/<user>/sets/<name>`). Used to make sure such links always go
     * through the playlist probe instead of the single-job fallback.
     */
    fun looksLikePurePlaylist(url: String): Boolean {
        val host = hostOf(url)
        if (isYouTubeHost(host)) return pathOf(url).startsWith("/playlist")
        if (host == "soundcloud.com" || host.endsWith(".soundcloud.com")) {
            return pathOf(url).contains("/sets/")
        }
        return false
    }
}
