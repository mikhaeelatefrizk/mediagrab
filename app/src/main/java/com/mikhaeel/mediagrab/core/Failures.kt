package com.mikhaeel.mediagrab.core

/**
 * What kind of failure happened, and therefore what to do about it.
 *
 * This classification is the whole basis of "you should never see an error you can't act
 * on". Most download failures are recoverable by waiting or retrying; only a genuinely
 * unrecoverable one deserves to reach the user.
 */
enum class FailureKind {
    /** No usable network. Wait for connectivity - never fail. */
    OFFLINE,

    /** Timeout, reset, rate limit or server hiccup. Retry with backoff. */
    TRANSIENT,

    /** The extractor could not parse the site. A newer yt-dlp usually fixes it. */
    EXTRACTION,

    /** Region locked even with geo-bypass (always on). Terminal. */
    GEO_BLOCKED,

    /** Deleted, private, age-gated or unsupported. Nothing retrying can do. */
    PERMANENT,
}

object Failures {

    /**
     * Checked FIRST. These messages also contain words from the permanent list ("login
     * required", "unavailable") but describe something temporary - a per-IP rate limit, a
     * server hiccup, or YouTube's anonymous bot check. Misfiling them as permanent was the
     * single biggest source of false "this post is private" errors.
     */
    private val TRANSIENT_FIRST_SIGNS = listOf(
        "rate-limit",
        "rate limit",
        "try again later",
        "confirm you’re not a bot",   // yt-dlp emits the curly apostrophe
        "confirm you're not a bot",
        "http error 429",
        "too many requests",
    )

    /**
     * Instagram's and YouTube's age / sensitive-content gates. Enforced server-side against
     * the viewer's *account*, so an anonymous session can never pass them - every
     * open-source downloader (yt-dlp, cobalt, gallery-dl, instaloader) confirms this in
     * writing. Recognised separately so the user gets a plain explanation.
     */
    private val AGE_GATE_SIGNS = listOf(
        "isn't available to everyone",
        "can't be seen by certain audiences",
        "unavailable for certain audiences",
        "may be inappropriate",
        "age-restricted",
        "age restricted",
        "restricted video",
        "restricted profile",
        "must be 18",
        "sign in to confirm your age",
    )

    private val PERMANENT_SIGNS = AGE_GATE_SIGNS + listOf(
        "private video",
        "this video is private",
        "login required",
        "requested content is not available",
        "video unavailable",
        // YouTube's current wordings; neither contains "video unavailable".
        "video is unavailable",
        "isn't available anymore",
        "is not available anymore",
        "has been removed",
        "account has been terminated",
        "this post is not available",
        "members-only",
        "no longer available",
        "video has been deleted",
        "unsupported url",
        "this playlist has no downloadable items",
    )

    private val GEO_SIGNS = listOf(
        "available in your country",
        "geo restricted",
        "geo-restricted",
        "blocked it in your country",
        "not available from your location",
        "not available in your region",
    )

    /** Genuinely no network. "Connection refused" is NOT here: that is a server refusing. */
    private val OFFLINE_SIGNS = listOf(
        "temporary failure in name resolution",
        "network is unreachable",
        "no address associated with hostname",
        "name or service not known",
        "nodename nor servname provided",
        "failed to establish a new connection",
    )

    private val EXTRACTION_SIGNS = listOf(
        "unable to extract",
        "failed to extract",
        "failed to parse json",
        "unable to recognize",
        "cannot parse data",
        "signature extraction failed",
        "nsig extraction failed",
    )

    private val TRANSIENT_SIGNS = listOf(
        "timed out",
        "connection reset",
        "connection aborted",
        "connection broken",
        "connection refused",
        "unable to connect to proxy",
        "incomplete read",
        "http error 500",
        "http error 502",
        "http error 503",
        "http error 504",
        "remote end closed connection",
        "unable to download video data",
        "giving up after",
        "content too short",
        // A missing first DASH/HLS fragment is a CDN hiccup, not a dead post.
        "not found, unable to continue",
        "fragment retries",
    )

    /**
     * Classify a failure message. Precedence is deliberate: transient-looking phrases that
     * happen to contain permanent words win first; then the specific categories; then
     * generic transport errors; and an expired CDN link (404/403 on the media URL) counts as
     * transient because the progressive ladder rung can still beat it.
     */
    fun classify(message: String?): FailureKind {
        val text = message?.lowercase().orEmpty()
        if (text.isBlank()) return FailureKind.TRANSIENT

        if (TRANSIENT_FIRST_SIGNS.any { it in text }) return FailureKind.TRANSIENT
        if (PERMANENT_SIGNS.any { it in text }) return FailureKind.PERMANENT
        if (GEO_SIGNS.any { it in text }) return FailureKind.GEO_BLOCKED
        if (OFFLINE_SIGNS.any { it in text }) return FailureKind.OFFLINE
        if (EXTRACTION_SIGNS.any { it in text }) return FailureKind.EXTRACTION
        if (TRANSIENT_SIGNS.any { it in text }) return FailureKind.TRANSIENT
        if ("http error 404" in text || "http error 403" in text) return FailureKind.TRANSIENT

        return FailureKind.PERMANENT
    }

    /**
     * True when yt-dlp has no extractor for the page - or was redirected to a bare image, as
     * Reddit does for picture posts. Not a dead end: the picture chain (Reddit/X JSON, Open
     * Graph) exists for exactly these pages, so the share sheet still offers it.
     */
    fun isUnsupported(message: String?): Boolean =
        message?.lowercase()?.contains("unsupported url") == true

    private fun isRateLimited(text: String): Boolean {
        val t = text.lowercase()
        return listOf("rate-limit", "rate limit", "too many requests", "http error 429").any { it in t }
    }

    private fun isBotCheck(text: String): Boolean {
        val t = text.lowercase()
        return "not a bot" in t
    }

    /** True when the message is a site's age gate. */
    fun isAgeGate(message: String?): Boolean {
        val text = message?.lowercase() ?: return false
        return AGE_GATE_SIGNS.any { it in text }
    }

    /**
     * True when a probe failure means the content is *definitely* unreachable - age-gated,
     * private, deleted, or an unsupported site - as opposed to a temporary problem that a
     * download attempt with retries might still get past. The share sheet uses this to show
     * a plain explanation instead of buttons that cannot succeed.
     */
    fun isHardWall(message: String?): Boolean {
        val text = message?.lowercase() ?: return false
        if (TRANSIENT_FIRST_SIGNS.any { it in text }) return false
        return PERMANENT_SIGNS.any { it in text }
    }

    /**
     * yt-dlp prefixes every error with `[Extractor] id: ` (warnings carry only the
     * `[Extractor] ` part). Useful in the log, noise on the card - but the extractor name
     * tells us which *site* to blame in the message.
     */
    private val EXTRACTOR_PREFIX = Regex("""^\[([^\]]+)\]\s*(?:[^\s:]+:\s*)?""")

    private fun stripPrefix(raw: String): String = raw.replace(EXTRACTOR_PREFIX, "").trim()

    /** Human name for the site named in the extractor prefix, or a neutral fallback. */
    private fun siteName(raw: String?): String {
        val key = raw?.let { EXTRACTOR_PREFIX.find(it)?.groupValues?.get(1) }?.lowercase() ?: ""
        return when {
            "instagram" in key -> "Instagram"
            "youtube" in key -> "YouTube"
            "facebook" in key -> "Facebook"
            "tiktok" in key -> "TikTok"
            "twitter" in key -> "X"
            else -> "This site"
        }
    }

    /** Plain-language text for a failure the user actually needs to see. */
    fun userMessage(kind: FailureKind, raw: String?): String {
        val detail = raw?.let(::stripPrefix)?.takeIf { it.isNotBlank() }
        return when (kind) {
            FailureKind.PERMANENT -> when {
                detail == null -> "This link can't be downloaded."
                isAgeGate(detail) ->
                    "${siteName(raw)} restricts this post to signed-in adults, so it can't be downloaded without an account."
                detail.contains("private", true) || detail.contains("login", true) ->
                    "This post is private, so it can't be reached without signing in."
                detail.contains("removed", true) || detail.contains("deleted", true) ||
                    detail.contains("unavailable", true) || detail.contains("no longer", true) ||
                    detail.contains("available anymore", true) ->
                    "This post has been deleted or is no longer available."
                detail.contains("unsupported url", true) ->
                    "This site isn't supported for video."
                else -> detail
            }
            FailureKind.GEO_BLOCKED -> "Blocked in this country, and bypassing it didn't work."
            FailureKind.OFFLINE -> "Waiting for a connection"
            FailureKind.EXTRACTION ->
                "${siteName(raw)} changed and the downloader couldn't read it, even after updating."
            FailureKind.TRANSIENT -> when {
                detail == null -> "Temporary problem, giving up after retries."
                isRateLimited(detail) ->
                    "${siteName(raw)} is rate-limiting this phone right now. Try again in a while."
                isBotCheck(detail) ->
                    "YouTube wants this phone to prove it isn't a bot. Try again in a while."
                else -> detail
            }
        }
    }
}
