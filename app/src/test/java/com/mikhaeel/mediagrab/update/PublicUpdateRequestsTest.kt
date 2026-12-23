package com.mikhaeel.mediagrab.update

import com.mikhaeel.mediagrab.BuildConfig
import com.mikhaeel.mediagrab.core.Diagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PublicUpdateRequestsTest {
    private val release = "https://api.github.com/repos/example/project/releases"

    @Test
    fun `only public update coordinates are compiled into the app`() {
        val fields = BuildConfig::class.java.declaredFields.map { it.name }.filter { it.startsWith("UPDATE_") }
        assertEquals(setOf("UPDATE_OWNER", "UPDATE_REPO"), fields.toSet())
    }

    @Test
    fun `feed manifest APK and resumed transfer all start anonymous`() {
        val feed = PublicUpdateRequests.feed("$release/latest")
        val manifest = PublicUpdateRequests.asset("$release/assets/1")
        val apk = PublicUpdateRequests.asset("$release/assets/2", 0L)
        val resumed = PublicUpdateRequests.asset("$release/assets/2", 4_500_000_023L)
        for (request in listOf(feed, manifest, apk, resumed)) {
            assertEquals("GET", request.method)
            assertEquals("MediaGrab-Updater", request.header("User-Agent"))
            assertNull(request.header("Authorization"))
            assertNull(request.header("Cookie"))
            assertNull(request.header("Proxy-Authorization"))
            assertNull(request.url.query)
        }
        assertEquals("application/vnd.github+json", feed.header("Accept"))
        assertEquals("2022-11-28", feed.header("X-GitHub-Api-Version"))
        for (request in listOf(manifest, apk, resumed)) {
            assertEquals("application/octet-stream", request.header("Accept"))
        }
        assertNull(manifest.header("Range"))
        assertNull(apk.header("Range"))
        assertEquals("bytes=4500000023-", resumed.header("Range"))
    }

    @Test
    fun `no credentials query strings or alternate hosts in initial update requests`() {
        for (url in listOf(
            "https://demo:example@api.github.com/releases",
            "http://api.github.com/releases",
            "https://example.invalid/releases",
            "$release/assets/2?private=example",
            "$release/assets/2#example",
        )) {
            assertThrows(IllegalArgumentException::class.java) { PublicUpdateRequests.feed(url) }
            assertThrows(IllegalArgumentException::class.java) { PublicUpdateRequests.asset(url) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            PublicUpdateRequests.asset("$release/assets/2", -1L)
        }
    }

    @Test
    fun `old log fragments are redacted without access to any real credential`() {
        assertEquals(
            "Authorization: [redacted]\n[redacted] [redacted] check OK",
            Diagnostics.redactCredentials("Authorization: bEaReR example\nghp_example github_pat_example check OK"),
        )
    }
}
