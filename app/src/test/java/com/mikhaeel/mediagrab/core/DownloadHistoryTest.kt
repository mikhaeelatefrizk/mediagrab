package com.mikhaeel.mediagrab.core

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadHistoryTest {

    @Test
    fun `encode and decode round trip preserves order`() {
        val keys = linkedSetOf(
            "VIDEO|https://example.com/watch?v=1",
            "AUDIO|https://example.com/watch?v=2",
            "PHOTO|https://example.com/p/3",
        )
        val raw = DownloadHistory.encode(keys)
        assertEquals(3, JSONArray(raw).length())
        val decoded = DownloadHistory.decode(raw)
        assertEquals(keys, decoded)
        assertEquals(keys.toList(), decoded.toList())
    }

    @Test
    fun `decode handles missing or malformed input`() {
        assertTrue(DownloadHistory.decode(null).isEmpty())
        assertTrue(DownloadHistory.decode("").isEmpty())
        assertTrue(DownloadHistory.decode("   ").isEmpty())
        assertTrue(DownloadHistory.decode("not json").isEmpty())
        assertTrue(DownloadHistory.decode("{\"entries\":[]}").isEmpty())
        assertTrue(DownloadHistory.decode("[]").isEmpty())
    }

    @Test
    fun `decode keeps only valid strings and moves duplicates to the end`() {
        val raw = """["VIDEO|a", 5, null, {"x":1}, "AUDIO|b", "VIDEO|a"]"""
        assertEquals(listOf("AUDIO|b", "VIDEO|a"), DownloadHistory.decode(raw).toList())
    }

    @Test
    fun `decode drops oversized keys`() {
        val ok = "VIDEO|https://example.com/ok"
        val tooLong = "VIDEO|" + "x".repeat(4096)
        val raw = DownloadHistory.encode(listOf(ok, tooLong))
        assertEquals(listOf(ok), DownloadHistory.decode(raw).toList())
    }

    @Test
    fun `decode caps at the 5000 most recent keys`() {
        val array = JSONArray()
        for (i in 0 until 5005) array.put("VIDEO|$i")
        val decoded = DownloadHistory.decode(array.toString())
        assertEquals(5000, decoded.size)
        assertEquals("VIDEO|5", decoded.first())
        assertEquals("VIDEO|5004", decoded.last())
    }

    @Test
    fun `youtube url spellings collapse to one canonical key`() {
        val expected = "https://www.youtube.com/watch?v=abc123"
        listOf(
            "https://youtu.be/abc123",
            "https://youtu.be/abc123?si=shareToken",
            "https://www.youtube.com/watch?v=abc123",
            "https://www.youtube.com/watch?v=abc123&list=PLxyz&index=4",
            "https://m.youtube.com/watch?v=abc123&t=30",
            "https://music.youtube.com/watch?v=abc123",
            "https://www.youtube.com/shorts/abc123",
            "https://www.youtube.com/embed/abc123?start=5",
            "https://www.youtube.com/live/abc123",
            "  https://youtu.be/abc123  ",
        ).forEach { url ->
            assertEquals("failed for $url", expected, DownloadHistory.canonicalUrl(url))
        }
        // Other hosts are stored as given; unparseable or id-less links are left alone.
        assertEquals(
            "https://example.com/watch?v=abc123",
            DownloadHistory.canonicalUrl("https://example.com/watch?v=abc123"),
        )
        assertEquals("https://www.youtube.com/", DownloadHistory.canonicalUrl("https://www.youtube.com/"))
    }
}
