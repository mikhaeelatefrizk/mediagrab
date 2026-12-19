package com.mikhaeel.mediagrab.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mikhaeel.mediagrab.engine.AudioFormat
import com.mikhaeel.mediagrab.engine.MediaMode
import com.mikhaeel.mediagrab.engine.VideoProfile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** On-device checks for AtomicFile-backed tracked playlist persistence. */
@RunWith(AndroidJUnit4::class)
class TrackedPlaylistsInstrumentedTest {

    private lateinit var context: Context
    private val url = "https://example.test/playlist/${UUID.randomUUID()}"
    private var id: String? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TrackedPlaylists.init(context)
    }

    @After
    fun tearDown() {
        id?.let { TrackedPlaylists.remove(context, it) }
    }

    @Test
    fun trackUpdateAndRemove_roundTripThroughDisk() {
        val added = TrackedPlaylists.track(
            context = context,
            url = url,
            title = "Instrumented List",
            thumbnail = null,
            mode = MediaMode.AUDIO,
            videoProfile = VideoProfile.BEST,
            maxHeight = 1080,
            audioFormat = AudioFormat.MP3_320,
            embedSubtitles = false,
            entryUrls = listOf("$url/a", "$url/b"),
        )
        id = added.id
        assertEquals("Instrumented List", added.title)
        assertEquals(setOf("$url/a", "$url/b"), added.knownUrls)

        val file = File(context.filesDir, "tracked_playlists.json")
        assertTrue("expected tracked_playlists.json on disk", file.isFile)
        assertTrue(file.readText().contains("Instrumented List"))

        // Re-tracking unions URLs instead of losing earlier ones.
        val again = TrackedPlaylists.track(
            context = context,
            url = url,
            title = "Instrumented List v2",
            thumbnail = "https://example.test/t.jpg",
            mode = MediaMode.AUDIO,
            videoProfile = VideoProfile.BEST,
            maxHeight = 720,
            audioFormat = AudioFormat.MP3_320,
            embedSubtitles = false,
            entryUrls = listOf("$url/b", "$url/c"),
        )
        assertEquals(added.id, again.id)
        assertEquals("Instrumented List v2", again.title)
        assertEquals(setOf("$url/a", "$url/b", "$url/c"), again.knownUrls)

        TrackedPlaylists.updateChecked(
            context = context,
            id = added.id,
            error = "boom",
            currentEntryUrls = listOf("$url/a", "$url/b", "$url/c", "$url/d"),
            updateKnown = true,
            itemCount = 4,
        )
        val updated = TrackedPlaylists.find(url, MediaMode.AUDIO)
        assertNotNull(updated)
        assertEquals("boom", updated!!.lastError)
        assertEquals(4, updated.itemCount)
        assertTrue(updated.lastCheckedAt > 0L)
        assertEquals(
            setOf("$url/a", "$url/b", "$url/c", "$url/d"),
            updated.knownUrls,
        )
        assertNull(TrackedPlaylists.find(url, MediaMode.VIDEO))
    }
}
