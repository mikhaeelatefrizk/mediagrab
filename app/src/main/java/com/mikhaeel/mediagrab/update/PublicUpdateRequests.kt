package com.mikhaeel.mediagrab.update

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/** Public GitHub API calls only. GitHub may redirect a public asset to its storage host. */
internal object PublicUpdateRequests {
    private fun base(url: String): Request.Builder {
        val endpoint = url.toHttpUrl()
        require(
            endpoint.isHttps && endpoint.host == "api.github.com" && endpoint.port == 443 &&
                endpoint.username.isEmpty() && endpoint.password.isEmpty() &&
                endpoint.query == null && endpoint.fragment == null,
        ) { "Expected a public GitHub update endpoint" }
        return Request.Builder().url(endpoint).header("User-Agent", "MediaGrab-Updater")
    }

    fun feed(url: String): Request = base(url)
        .header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", "2022-11-28")
        .build()

    fun asset(url: String, offset: Long = 0L): Request {
        require(offset >= 0L) { "Invalid download offset" }
        val builder = base(url).header("Accept", "application/octet-stream")
        if (offset > 0) builder.header("Range", "bytes=$offset-")
        return builder.build()
    }
}
