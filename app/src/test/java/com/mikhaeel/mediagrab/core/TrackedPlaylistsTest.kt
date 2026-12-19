package com.mikhaeel.mediagrab.core

import com.mikhaeel.mediagrab.engine.AudioFormat
import com.mikhaeel.mediagrab.engine.MediaMode
import com.mikhaeel.mediagrab.engine.VideoProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackedPlaylistsTest {

    @Test
    fun `json round trip keeps every field including enums and nulls`() {
        val full = TrackedPlaylist(
            id = "id-1",
            url = "https://example.com/playlist?list=PL1",
            title = "Full playlist",
            thumbnail = "https://example.com/thumb.jpg",
            mode = MediaMode.VIDEO,
            videoProfile = VideoProfile.COMPATIBLE,
            maxHeight = 1080,
            audioFormat = AudioFormat.MP3_320,
            embedSubtitles = false,
            knownUrls = linkedSetOf("https://example.com/w/1", "https://example.com/w/2"),
            itemCount = 2,
            lastCheckedAt = 1_700_000_000_000L,
            lastError = "HTTP Error 429",
            createdAt = 1_699_000_000_000L,
        )
        val sparse = TrackedPlaylist(
            id = "id-2",
            url = "https://example.com/audio-playlist",
            title = "Sparse playlist",
            thumbnail = null,
            mode = MediaMode.AUDIO,
            videoProfile = VideoProfile.BEST,
            maxHeight = null,
            audioFormat = AudioFormat.ORIGINAL,
            embedSubtitles = true,
            knownUrls = emptySet(),
            itemCount = 0,
            lastCheckedAt = 0L,
            lastError = null,
            createdAt = 0L,
        )
        val raw = TrackedPlaylists.toJson(listOf(full, sparse))
        val back = TrackedPlaylists.fromJson(raw)
        assertEquals(listOf(full, sparse), back)
        assertEquals(
            listOf("https://example.com/w/1", "https://example.com/w/2"),
            back[0].knownUrls.toList(),
        )
        assertNull(back[1].thumbnail)
        assertNull(back[1].maxHeight)
        assertNull(back[1].lastError)
    }

    @Test
    fun `empty list round trips`() {
        assertEquals(
            emptyList<TrackedPlaylist>(),
            TrackedPlaylists.fromJson(TrackedPlaylists.toJson(emptyList())),
        )
    }

    @Test
    fun `malformed json returns empty`() {
        assertTrue(TrackedPlaylists.fromJson(null).isEmpty())
        assertTrue(TrackedPlaylists.fromJson("").isEmpty())
        assertTrue(TrackedPlaylists.fromJson("not json").isEmpty())
        assertTrue(TrackedPlaylists.fromJson("{").isEmpty())
        assertTrue(TrackedPlaylists.fromJson("{\"playlists\":[]}").isEmpty())
    }

    @Test
    fun `unknown enums fall back to video m4a best and bad entries are skipped`() {
        val raw = """
            [
              {"id":"ok","url":"https://example.com/p","title":"T","thumbnail":null,
               "mode":"SOMETHING_NEW","videoProfile":"UNKNOWN","maxHeight":null,
               "audioFormat":"WAV","embedSubtitles":false,
               "knownUrls":["https://example.com/1", 7, null],
               "itemCount":1,"lastCheckedAt":5,"lastError":null,"createdAt":6},
              {"id":"","url":"https://example.com/missing-id","title":"T"},
              {"id":"no-url","title":"T"},
              "not an object",
              null
            ]
        """.trimIndent()
        val list = TrackedPlaylists.fromJson(raw)
        assertEquals(1, list.size)
        val p = list.single()
        assertEquals("ok", p.id)
        assertEquals(MediaMode.VIDEO, p.mode)
        assertEquals(VideoProfile.BEST, p.videoProfile)
        assertEquals(AudioFormat.M4A_BEST, p.audioFormat)
        assertNull(p.maxHeight)
        assertNull(p.lastError)
        assertFalse(p.embedSubtitles)
        assertEquals(setOf("https://example.com/1"), p.knownUrls)
        assertEquals(1, p.itemCount)
        assertEquals(5L, p.lastCheckedAt)
        assertEquals(6L, p.createdAt)
    }

    @Test
    fun `known urls are capped keeping the latest entries in order`() {
        val many = (1..6000).map { "https://example.com/w/$it" }
        val capped = TrackedPlaylists.capKnownUrls(many + "https://example.com/dup/1" + many.first())
        // 6001 distinct entries; the oldest 1001 (w/1 .. w/1001) are dropped.
        assertEquals(TrackedPlaylists.MAX_KNOWN_URLS, capped.size)
        assertEquals("https://example.com/w/1002", capped.first())
        assertEquals("https://example.com/dup/1", capped.last())
        // Small inputs are deduplicated and keep insertion order.
        assertEquals(
            listOf("b", "a"),
            TrackedPlaylists.capKnownUrls(listOf("b", "a", "b")).toList(),
        )
    }
}
