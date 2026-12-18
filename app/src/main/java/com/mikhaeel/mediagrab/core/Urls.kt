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
}
