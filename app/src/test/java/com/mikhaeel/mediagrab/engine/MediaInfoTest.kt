package com.mikhaeel.mediagrab.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class MediaInfoTest {

    @Test
    fun `flat playlist is parsed into entries in order`() {
        val json = """
            {
              "_type": "playlist",
              "title": "My Playlist",
              "extractor_key": "Youtube",
              "extractor": "youtube",
              "uploader": "Some Channel",
              "thumbnails": [
                {"url": "https://i.ytimg.com/playlist-small.jpg", "width": 168, "height": 94},
                {"url": "https://i.ytimg.com/playlist-large.jpg", "width": 1280, "height": 720}
              ],
              "entries": [
                {
                  "_type": "url",
                  "id": "abc123",
                  "ie_key": "Youtube",
                  "url": "https://www.youtube.com/watch?v=abc123",
                  "title": "First Video",
                  "duration": 235,
                  "uploader": "Uploader One",
                  "thumbnails": [
                    {"url": "https://i.ytimg.com/vi/abc123/hqdefault.jpg", "width": 168, "height": 94},
                    {"url": "https://i.ytimg.com/vi/abc123/maxresdefault.jpg", "width": 1280, "height": 720}
                  ]
                },
                {
                  "_type": "url",
                  "id": "def456",
                  "ie_key": "Youtube",
                  "url": "https://www.youtube.com/watch?v=def456",
                  "title": "Second Video",
                  "duration": 61
                }
              ]
            }
        """.trimIndent()

        val info = MediaInfo.parse(json)

        assertTrue(info.isPlaylist)
        assertEquals("My Playlist", info.title)
        assertEquals("youtube", info.extractorKey.lowercase())
        assertEquals("https://i.ytimg.com/playlist-large.jpg", info.thumbnail)
        assertEquals(2, info.playlistEntries.size)

        val first = info.playlistEntries[0]
        assertEquals("https://www.youtube.com/watch?v=abc123", first.url)
        assertEquals("First Video", first.title)
        assertEquals(235.0, first.durationSeconds!!, 0.001)
        assertEquals("https://i.ytimg.com/vi/abc123/maxresdefault.jpg", first.thumbnail)
        assertEquals("Uploader One", first.uploader)

        assertEquals("Second Video", info.playlistEntries[1].title)
        assertNull(info.playlistEntries[1].thumbnail)

        // A flat YouTube playlist must not look like 182 photos or a playable single video.
        assertFalse(info.isPhotoOnly)
        assertTrue(info.imageUrls.isEmpty())
        assertTrue(info.playlistDurationLabel != null)
    }

    @Test
    fun `playlist entry without url falls back to YouTube watch url`() {
        val json = """
            {
              "_type": "playlist",
              "title": "Fallback",
              "extractor_key": "Youtube",
              "entries": [
                {"_type": "url", "id": "xyz789", "ie_key": "Youtube", "title": "No URL"}
              ]
            }
        """.trimIndent()

        val info = MediaInfo.parse(json)

        assertEquals(1, info.playlistEntries.size)
        assertEquals("https://www.youtube.com/watch?v=xyz789", info.playlistEntries[0].url)
        assertEquals("No URL", info.playlistEntries[0].title)
        assertFalse(info.playlistEntries[0].titleIsFallback)
    }

    @Test
    fun `playlist entry without title is flagged as a placeholder`() {
        val json = """
            {
              "_type": "playlist",
              "title": "Untitled set",
              "extractor_key": "SoundcloudSet",
              "entries": [
                {"_type": "url", "id": "1", "url": "https://soundcloud.com/a/track-one"},
                {"_type": "url", "id": "2", "title": "Item 5 review", "url": "https://soundcloud.com/a/track-two"}
              ]
            }
        """.trimIndent()

        val info = MediaInfo.parse(json)

        assertEquals(2, info.playlistEntries.size)
        assertEquals("Item 1", info.playlistEntries[0].title)
        assertTrue(info.playlistEntries[0].titleIsFallback)
        // A genuine title that happens to start with "Item " is not a placeholder.
        assertEquals("Item 5 review", info.playlistEntries[1].title)
        assertFalse(info.playlistEntries[1].titleIsFallback)
    }

    @Test
    fun `single video keeps formats and heights`() {
        val json = """
            {
              "_type": "video",
              "id": "abc123",
              "title": "A Video",
              "extractor_key": "Youtube",
              "thumbnail": "https://example.com/thumb.jpg",
              "duration": 125.5,
              "uploader": "Uploader",
              "formats": [
                {"vcodec": "avc1.640028", "acodec": "none", "height": 1080, "ext": "mp4"},
                {"vcodec": "avc1.64001f", "acodec": "none", "height": 720, "ext": "mp4"},
                {"vcodec": "none", "acodec": "mp4a.40.2", "ext": "m4a"},
                {"vcodec": null, "acodec": "opus", "height": null, "ext": "webm"}
              ]
            }
        """.trimIndent()

        val info = MediaInfo.parse(json)

        assertFalse(info.isPlaylist)
        assertTrue(info.playlistEntries.isEmpty())
        assertTrue(info.hasVideoStream)
        assertTrue(info.hasAudioStream)
        assertEquals(listOf(1080, 720), info.availableHeights)
        assertEquals(1080, info.bestHeight)
        assertEquals("2:05", info.durationLabel)
        assertEquals("https://example.com/thumb.jpg", info.thumbnail)
        assertFalse(info.hasNoMedia)
        assertFalse(info.isPhotoOnly)
    }

    @Test
    fun `instagram image post with thumbnails only is photo only`() {
        val json = """
            {
              "_type": "video",
              "title": "Video by someone",
              "extractor_key": "Instagram",
              "formats": [],
              "thumbnails": [
                {"url": "https://cdn.example/small.jpg", "width": 320, "height": 320},
                {"url": "https://cdn.example/full.jpg", "width": 1080, "height": 1350}
              ]
            }
        """.trimIndent()

        val info = MediaInfo.parse(json)

        assertTrue(info.hasNoMedia)
        assertTrue(info.isPhotoOnly)
        assertEquals(1, info.photoCount)
        assertEquals("https://cdn.example/full.jpg", info.imageUrls.first())
        assertFalse(info.isPlaylist)
    }

    @Test
    fun `non-image host with no formats is not offered as a photo`() {
        val json = """
            {
              "_type": "video",
              "title": "Private video",
              "extractor_key": "Youtube",
              "formats": [],
              "thumbnails": [{"url": "https://i.ytimg.com/placeholder.jpg"}]
            }
        """.trimIndent()

        val info = MediaInfo.parse(json)

        assertTrue(info.hasNoMedia)
        assertFalse(info.isPhotoOnly)
        assertTrue(info.imageUrls.isEmpty())
    }

    @Test
    fun `playlist entries carry one-based original positions`() {
        val json = """
            {
              "_type": "playlist",
              "title": "Positions",
              "extractor_key": "Youtube",
              "entries": [
                {"_type": "url", "id": "a", "ie_key": "Youtube", "url": "https://www.youtube.com/watch?v=a", "title": "A"},
                {"_type": "url", "id": "b", "ie_key": "Youtube", "url": "https://www.youtube.com/watch?v=b", "title": "B"},
                {"_type": "url", "id": "c", "ie_key": "Youtube", "url": "https://www.youtube.com/watch?v=c", "title": "C"}
              ]
            }
        """.trimIndent()

        val entries = MediaInfo.parse(json).playlistEntries
        assertEquals(listOf(1, 2, 3), entries.map { it.index })
    }

    @Test
    fun `separate video and audio stream sizes are summed`() {
        val json = """
            {
              "_type": "video",
              "id": "abc",
              "title": "Sized Video",
              "extractor_key": "Youtube",
              "duration": 100,
              "formats": [
                {"vcodec": "avc1", "acodec": "none", "height": 1080, "ext": "mp4", "filesize": 50000000},
                {"vcodec": "avc1", "acodec": "none", "height": 720, "ext": "mp4", "filesize": 25000000},
                {"vcodec": "none", "acodec": "mp4a", "ext": "m4a", "abr": 128, "filesize": 4000000},
                {"vcodec": "none", "acodec": "opus", "ext": "webm", "abr": 64, "filesize": 2000000}
              ]
            }
        """.trimIndent()

        val info = MediaInfo.parse(json)
        assertEquals(54_000_000L, info.approxVideoBytes)
        assertEquals(4_000_000L, info.approxAudioBytes)
    }

    @Test
    fun `approximate sizes are used when exact filesize is missing`() {
        val json = """
            {
              "_type": "video",
              "id": "abc",
              "title": "Approx Video",
              "extractor_key": "Vimeo",
              "formats": [
                {"vcodec": "avc1", "acodec": "mp4a", "height": 720, "ext": "mp4", "filesize_approx": 12345678}
              ]
            }
        """.trimIndent()

        val info = MediaInfo.parse(json)
        assertEquals(12_345_678L, info.approxVideoBytes)
        // Combined-only streams must not be reported as the audio size; the UI estimates
        // audio from duration x bitrate instead.
        assertNull(info.approxAudioBytes)
    }

    @Test
    fun `empty formats falls back to root filesize for video only`() {
        val json = """
            {
              "_type": "video",
              "id": "abc",
              "title": "Root Size",
              "extractor_key": "Generic",
              "formats": [],
              "filesize": 9000
            }
        """.trimIndent()

        val info = MediaInfo.parse(json)
        assertEquals(9000L, info.approxVideoBytes)
        assertNull(info.approxAudioBytes)
    }

    @Test
    fun `duration formatting`() {
        assertEquals("0:05", MediaInfo.formatDuration(5.2))
        assertEquals("2:05", MediaInfo.formatDuration(125.0))
        assertEquals("1:02:05", MediaInfo.formatDuration(3725.0))
        assertNull(MediaInfo.formatDuration(0.0))
        assertNull(MediaInfo.formatDuration(null))
    }

    @Test
    fun `duration formatting keeps ASCII digits in non-Latin locales`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            assertEquals("2:05", MediaInfo.formatDuration(125.0))
            assertEquals("1:02:05", MediaInfo.formatDuration(3725.0))
        } finally {
            Locale.setDefault(previous)
        }
    }
}
