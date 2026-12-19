package com.mikhaeel.mediagrab.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SizeEstimatorTest {

    @Test
    fun `extractor size wins over model`() {
        val estimate = SizeEstimator.estimate(
            mode = MediaMode.VIDEO,
            durationSeconds = 100.0,
            bestHeight = 1080,
            maxHeight = null,
            videoProfile = VideoProfile.BEST,
            audioFormat = AudioFormat.M4A_BEST,
            approxBytes = 12_345_678L,
        )
        assertEquals(12_345_678L, estimate)
    }

    @Test
    fun `video estimate respects cap and bitrate model`() {
        val seconds = 100.0
        val at1080 = SizeEstimator.estimate(
            MediaMode.VIDEO, seconds, 2160, 1080, VideoProfile.BEST, AudioFormat.M4A_BEST,
        )!!
        val at720 = SizeEstimator.estimate(
            MediaMode.VIDEO, seconds, 2160, 720, VideoProfile.BEST, AudioFormat.M4A_BEST,
        )!!
        // 100 s at 5000 kbps = 62.5 MB; at 2500 kbps = 31.25 MB.
        assertEquals(62_500_000L, at1080)
        assertEquals(31_250_000L, at720)
        assertTrue(at720 < at1080)
    }

    @Test
    fun `audio estimate follows chosen format`() {
        val m4a = SizeEstimator.estimate(
            MediaMode.AUDIO, 60.0, null, null, VideoProfile.BEST, AudioFormat.M4A_BEST,
        )!!
        val mp3 = SizeEstimator.estimate(
            MediaMode.AUDIO, 60.0, null, null, VideoProfile.BEST, AudioFormat.MP3_320,
        )!!
        assertEquals(1_200_000L, m4a)
        assertEquals(2_400_000L, mp3)
    }

    @Test
    fun `no duration and no extractor size yields null`() {
        assertNull(
            SizeEstimator.estimate(MediaMode.VIDEO, null, 1080, null, VideoProfile.BEST, AudioFormat.M4A_BEST)
        )
        assertNull(SizeEstimator.estimate(MediaMode.PHOTO, 100.0, 1080, null, VideoProfile.BEST, AudioFormat.M4A_BEST))
    }

    @Test
    fun `playlist estimate sums only entries with durations`() {
        val entries = listOf(
            PlaylistEntry("a", "A", durationSeconds = 60.0),
            PlaylistEntry("b", "B", durationSeconds = null),
            PlaylistEntry("c", "C", durationSeconds = 120.0),
        )
        val estimate = SizeEstimator.estimatePlaylist(
            entries, MediaMode.AUDIO, null, VideoProfile.BEST, AudioFormat.M4A_BEST,
        )!!
        // 180 s * 160 kbps / 8 = 3.6 MB.
        assertEquals(3_600_000L, estimate)
        assertNull(
            SizeEstimator.estimatePlaylist(
                listOf(PlaylistEntry("a", "A")), MediaMode.AUDIO, null, VideoProfile.BEST, AudioFormat.M4A_BEST,
            )
        )
    }

    @Test
    fun `byte formatting is locale independent`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            assertEquals("1.5 MB", SizeEstimator.formatBytes(1_500_000L))
            assertEquals("900 KB", SizeEstimator.formatBytes(900_000L))
            assertEquals("2.50 GB", SizeEstimator.formatBytes(2_500_000_000L))
            assertEquals("0 B", SizeEstimator.formatBytes(-5))
        } finally {
            Locale.setDefault(previous)
        }
    }
}
