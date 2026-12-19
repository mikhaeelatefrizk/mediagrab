package com.mikhaeel.mediagrab.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlsTest {

    @Test
    fun `extracts links from share text and trims trailing punctuation`() {
        val found = Urls.extractAll("Look at this: https://youtu.be/abc123, also https://example.com/x?q=1.")
        assertEquals(listOf("https://youtu.be/abc123", "https://example.com/x?q=1"), found)
    }

    @Test
    fun `watch with list is both a video and a playlist`() {
        val url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLFgquLnL59alCl_2TQvOiD5Vgm1hCaGSI"
        assertTrue(Urls.isVideoInPlaylist(url))
        assertFalse(Urls.looksLikePurePlaylist(url))
    }

    @Test
    fun `pure playlist url is detected`() {
        val url = "https://www.youtube.com/playlist?list=PLFgquLnL59alCl_2TQvOiD5Vgm1hCaGSI"
        assertTrue(Urls.looksLikePurePlaylist(url))
        assertFalse(Urls.isVideoInPlaylist(url))
    }

    @Test
    fun `plain video is not a playlist`() {
        assertFalse(Urls.isVideoInPlaylist("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(Urls.looksLikePurePlaylist("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(Urls.isVideoInPlaylist("https://example.com/watch?v=x&list=y"))
    }

    @Test
    fun `soundcloud set is a pure playlist`() {
        assertTrue(Urls.looksLikePurePlaylist("https://soundcloud.com/boom-library/sets/mechanicals"))
        assertTrue(Urls.looksLikePurePlaylist("https://m.soundcloud.com/artist/sets/demos"))
        assertFalse(Urls.looksLikePurePlaylist("https://soundcloud.com/artist/some-track"))
    }
}
