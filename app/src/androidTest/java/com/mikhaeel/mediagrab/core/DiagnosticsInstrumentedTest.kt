package com.mikhaeel.mediagrab.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mikhaeel.mediagrab.download.DownloadJob
import com.mikhaeel.mediagrab.download.JobStatus
import com.mikhaeel.mediagrab.engine.DownloadSpec
import com.mikhaeel.mediagrab.engine.MediaMode
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File

/** On-device checks for the crash/event store and the exportable diagnostics report. */
@RunWith(AndroidJUnit4::class)
class DiagnosticsInstrumentedTest {

    private lateinit var context: Context
    private val eventsFile get() = File(context.filesDir, "diagnostics/events.log")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Diagnostics.init(context)
        Cookies.clear(context)
    }

    @After
    fun tearDown() {
        Cookies.clear(context)
    }

    @Test
    fun event_writesSanitizedSingleLine() {
        val marker = "inst-${System.nanoTime()}"
        Diagnostics.event("TestTag", "line one\nline two\r\n$marker")
        val text = eventsFile.readText(Charsets.UTF_8)
        assertTrue(text.contains(marker))
        val line = text.lines().last { it.contains(marker) }
        assertFalse("newlines must be collapsed", line.contains("\r"))
        assertTrue(line.contains("[TestTag] line one line two"))
    }

    @Test
    fun buildReport_containsVersionsSettingsAndEvents_withoutCookieSecrets() {
        val marker = "inst-${System.nanoTime()}"
        Diagnostics.event("TestTag", "event $marker")

        val secret = "SUPERSECRETCOOKIEVALUE${System.nanoTime()}"
        val jar = "example.com\tTRUE\t/\tFALSE\t0\tsession\t$secret\n".toByteArray()
        assertTrue(Cookies.import(context, ByteArrayInputStream(jar)).isSuccess)
        assertTrue(Cookies.isPresent(context))

        val report = Diagnostics.buildReport(context, emptyList(), extra = "Extra: $marker")
        assertTrue(report.startsWith("MediaGrab diagnostics"))
        assertTrue(report.contains("--- Settings ---"))
        assertTrue(report.contains("Wi-Fi only:"))
        assertTrue(report.contains("--- Queue ---"))
        assertTrue(report.contains("event $marker"))
        assertTrue(report.contains("Extra: $marker"))
        assertTrue("report should stay bounded", report.toByteArray(Charsets.UTF_8).size < 220 * 1024)
        assertFalse("cookies must never leak into diagnostics", report.contains(secret))
    }

    @Test
    fun buildReport_redactsUrlsFromJobLogsAndErrors() {
        val secretPath = "private-video-${System.nanoTime()}"
        val url = "https://example.test/$secretPath"
        val job = DownloadJob(
            id = "job-1",
            spec = DownloadSpec(url = url, mode = MediaMode.VIDEO),
            title = "Log job",
            status = JobStatus.FAILED,
            error = "Unsupported URL: $url",
            log = listOf(
                "[generic] Extracting URL: $url",
                "ERROR: failed for $url or HTTPS://EXAMPLE.TEST/${secretPath}-upper",
            ),
        )
        val report = Diagnostics.buildReport(context, listOf(job))
        assertFalse("job URL must be redacted", report.contains(secretPath))
        assertTrue("report should keep the structure with [url]", report.contains("[url]"))
        assertTrue(report.contains("Log job"))
    }
}
