package com.mikhaeel.mediagrab.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YtDlpEngineTest {

    private fun instagramImagePost(): MediaInfo = MediaInfo.parse(
        """
            {
              "_type": "video",
              "title": "Post",
              "extractor_key": "Instagram",
              "formats": [],
              "thumbnails": [
                {"url": "https://cdn.example/full.jpg", "width": 1080, "height": 1350}
              ]
            }
        """.trimIndent()
    )

    private fun youtubePrivateVideo(): MediaInfo = MediaInfo.parse(
        """
            {
              "_type": "video",
              "title": "Private video",
              "extractor_key": "Youtube",
              "formats": [],
              "thumbnails": [{"url": "https://i.ytimg.com/placeholder.jpg"}]
            }
        """.trimIndent()
    )

    @Test
    fun `extractor warnings drop yt-dlp wrapper lines`() {
        val stderr = """
            WARNING: [Instagram] There is no video in this post
            WARNING: No video formats found!
            WARNING: Requested format is not available
        """.trimIndent()

        assertEquals(
            listOf("[Instagram] There is no video in this post"),
            YtDlpEngine.noMediaWarnings(stderr),
        )
    }

    @Test
    fun `yt-dlp version-age notice is not treated as an extractor failure`() {
        val stderr = """
            WARNING: Your yt-dlp version (2026.07.04) is older than 90 days!
                     It is strongly recommended to always use the latest version.
            WARNING: [Instagram] There is no video in this post
            WARNING: No video formats found!
        """.trimIndent()

        assertEquals(
            listOf("[Instagram] There is no video in this post"),
            YtDlpEngine.noMediaWarnings(stderr),
        )
    }

    @Test
    fun `photo is confirmed when extractor says no video or stays silent`() {
        val photo = instagramImagePost()
        assertTrue(photo.isPhotoOnly)

        assertTrue(YtDlpEngine.isConfirmedPhoto(photo, emptyList()))
        assertTrue(
            YtDlpEngine.isConfirmedPhoto(
                photo,
                listOf("[Instagram] There is no video in this post"),
            )
        )
        // A harmless notice printed before the confirmation must not turn a photo post
        // into a failure (only the first warning used to be inspected).
        assertTrue(
            YtDlpEngine.isConfirmedPhoto(
                photo,
                listOf(
                    "[Instagram] some harmless notice",
                    "[Instagram] There is no video in this post",
                ),
            )
        )
    }

    @Test
    fun `photo is not confirmed by rate limit or login warnings`() {
        val photo = instagramImagePost()

        assertFalse(
            YtDlpEngine.isConfirmedPhoto(
                photo,
                listOf("[Instagram] Please wait a few minutes before you try again"),
            )
        )
        assertFalse(YtDlpEngine.isConfirmedPhoto(photo, listOf("[Instagram] login required")))

        // Non-image hosts are never photos, even when the extractor stayed silent.
        val privateVideo = youtubePrivateVideo()
        assertFalse(privateVideo.isPhotoOnly)
        assertFalse(YtDlpEngine.isConfirmedPhoto(privateVideo, emptyList()))
    }
}
