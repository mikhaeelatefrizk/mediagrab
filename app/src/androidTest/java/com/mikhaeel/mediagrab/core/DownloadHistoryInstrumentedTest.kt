package com.mikhaeel.mediagrab.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mikhaeel.mediagrab.engine.MediaMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** On-device checks that downloaded history really persists in SharedPreferences. */
@RunWith(AndroidJUnit4::class)
class DownloadHistoryInstrumentedTest {

    private lateinit var context: Context
    private val prefix = "https://example.test/instrumented-${UUID.randomUUID()}"
    private val prefsName = "mediagrab_history"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        // Isolate from real history on the test app: the object caches entries in memory,
        // so tests use unique URLs and only assert about those.
        DownloadHistory.init(context)
    }

    @After
    fun tearDown() {
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun markAndQuery_isPerUrlAndPerMode() {
        val videoUrl = "$prefix/video"
        val audioUrl = "$prefix/audio"
        assertFalse(DownloadHistory.isDownloaded(videoUrl, MediaMode.VIDEO))

        DownloadHistory.mark(context, videoUrl, MediaMode.VIDEO)
        assertTrue(DownloadHistory.isDownloaded(videoUrl, MediaMode.VIDEO))
        assertFalse("audio is a separate download", DownloadHistory.isDownloaded(videoUrl, MediaMode.AUDIO))
        assertFalse(DownloadHistory.isDownloaded(audioUrl, MediaMode.VIDEO))

        // Mark is idempotent and moves the key to most-recent without duplicating it.
        DownloadHistory.mark(context, videoUrl, MediaMode.VIDEO)
        assertEquals(1, DownloadHistory.downloadedKeys().count { it.endsWith(videoUrl) })
    }

    @Test
    fun mark_persistsIntoSharedPreferences() {
        val url = "$prefix/persisted"
        DownloadHistory.mark(context, url, MediaMode.AUDIO)
        val raw = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .getString("entries", null)
        assertTrue("raw=$raw", raw.orEmpty().contains("AUDIO|"))
        // org.json escapes '/' as '\/', so compare through the same decoder the app uses.
        assertTrue("raw=$raw", DownloadHistory.decode(raw).contains("AUDIO|$url"))
    }

    @Test
    fun youtuBeMark_isRecognisedAsWatchUrl() {
        val id = "yt-${UUID.randomUUID().toString().take(8)}"
        DownloadHistory.mark(context, "https://youtu.be/$id?si=abc", MediaMode.VIDEO)
        assertTrue(
            DownloadHistory.isDownloaded(
                "https://www.youtube.com/watch?v=$id&list=PLtest",
                MediaMode.VIDEO,
            )
        )
    }

    @Test
    fun oversizedUrl_isIgnored() {
        val huge = "$prefix/" + "x".repeat(5000)
        DownloadHistory.mark(context, huge, MediaMode.VIDEO)
        assertFalse(DownloadHistory.isDownloaded(huge, MediaMode.VIDEO))
    }
}
