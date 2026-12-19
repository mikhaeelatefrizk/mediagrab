package com.mikhaeel.mediagrab.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FailuresTest {

    @Test
    fun `rate limit beats permanent-looking words`() {
        assertEquals(FailureKind.TRANSIENT, Failures.classify("ERROR: login required: HTTP Error 429: Too Many Requests"))
        assertEquals(FailureKind.TRANSIENT, Failures.classify("Sign in to confirm you're not a bot"))
        assertFalse(Failures.isHardWall("Sign in to confirm you're not a bot"))
    }

    @Test
    fun `age gate and private posts are permanent walls`() {
        assertEquals(FailureKind.PERMANENT, Failures.classify("ERROR: [Instagram] This post isn't available to everyone"))
        assertTrue(Failures.isHardWall("This post isn't available to everyone"))
        assertTrue(Failures.isAgeGate("age-restricted"))
        assertEquals(FailureKind.PERMANENT, Failures.classify("ERROR: Private video. Sign in if you've been granted access"))
    }

    @Test
    fun `geo block and offline are distinct`() {
        assertEquals(FailureKind.GEO_BLOCKED, Failures.classify("The uploader has not made this video available in your country"))
        assertEquals(FailureKind.OFFLINE, Failures.classify("Temporary failure in name resolution"))
    }

    @Test
    fun `empty playlist message is a hard wall`() {
        val msg = "This playlist has no downloadable items."
        assertEquals(FailureKind.PERMANENT, Failures.classify(msg))
        assertTrue(Failures.isHardWall(msg))
        assertEquals(msg, Failures.userMessage(FailureKind.PERMANENT, msg))
    }

    @Test
    fun `user message strips extractor prefix and boilerplate`() {
        val raw = "[youtube] abc: Video unavailable; please report this issue on github"
        val text = Failures.userMessage(FailureKind.PERMANENT, raw)
        assertTrue(text.contains("deleted") || text.contains("no longer available") || text.contains("unavailable"))
        assertFalse(text.contains("please report"))
    }
}
