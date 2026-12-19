package com.mikhaeel.mediagrab.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mikhaeel.mediagrab.download.Downloads
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** On-device checks for the new persisted settings and pause/resume queue state. */
@RunWith(AndroidJUnit4::class)
class SettingsStateInstrumentedTest {

    private lateinit var context: Context
    private var oldWifiOnly = false
    private var oldPaused = false
    private var oldTreeUri: String? = null
    private var oldFolderLabel: String? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Settings.init(context)
        oldWifiOnly = Settings.wifiOnly.value
        oldPaused = Settings.queuePaused.value
        oldTreeUri = Settings.outputTreeUri.value
        oldFolderLabel = Settings.outputFolderLabel.value
    }

    @After
    fun tearDown() {
        Settings.setWifiOnly(oldWifiOnly)
        Settings.setQueuePaused(oldPaused)
        Settings.setOutputFolder(oldTreeUri, oldFolderLabel)
        if (oldPaused && !Downloads.paused.value) {
            Downloads.pauseAll(context)
        } else if (!oldPaused && Downloads.paused.value) {
            Downloads.resumeAll(context)
        }
    }

    @Test
    fun wifiOnlyAndCustomFolder_persistInSharedPreferences() {
        Settings.setWifiOnly(true)
        assertTrue(Settings.wifiOnly.value)
        Settings.setOutputFolder("content://example.test/tree/primary%3ADownload", "Download/Test")
        assertEquals("content://example.test/tree/primary%3ADownload", Settings.outputTreeUri.value)
        assertEquals("Download/Test", Settings.outputFolderLabel.value)

        val prefs = context.getSharedPreferences("mediagrab_settings", Context.MODE_PRIVATE)
        assertTrue(prefs.getBoolean("wifi_only", false))
        assertEquals(
            "content://example.test/tree/primary%3ADownload",
            prefs.getString("output_tree_uri", null),
        )
        assertEquals("Download/Test", prefs.getString("output_folder_label", null))

        Settings.setOutputFolder(null, null)
        assertNull(Settings.outputTreeUri.value)
        assertNull(Settings.outputFolderLabel.value)
        assertNull(prefs.getString("output_tree_uri", null))
    }

    @Test
    fun pauseAllAndResumeAll_flipStateAndPersistFlag() {
        val prefs = context.getSharedPreferences("mediagrab_settings", Context.MODE_PRIVATE)

        Downloads.pauseAll(context)
        assertTrue(Downloads.paused.value)
        assertTrue(Settings.queuePaused.value)
        assertTrue(prefs.getBoolean("queue_paused", false))

        Downloads.pauseAll(context) // idempotent
        assertTrue(Downloads.paused.value)

        Downloads.resumeAll(context)
        assertFalse(Downloads.paused.value)
        assertFalse(Settings.queuePaused.value)
        assertFalse(prefs.getBoolean("queue_paused", true))
    }
}
