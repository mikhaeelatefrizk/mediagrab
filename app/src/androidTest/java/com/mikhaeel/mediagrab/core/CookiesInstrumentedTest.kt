package com.mikhaeel.mediagrab.core

import android.content.Context
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream

/** On-device checks for the real file I/O around the Netscape cookies.txt store. */
@RunWith(AndroidJUnit4::class)
class CookiesInstrumentedTest {

    private lateinit var context: Context

    private val valid = buildString {
        append("example.com\tTRUE\t/\tFALSE\t0\tsid\tabc123\n")
        append("#HttpOnly_example.com\tTRUE\t/\tTRUE\t0\ttok\txyz\n")
        append("# a comment\n")
        append("\n")
    }.toByteArray(Charsets.UTF_8)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Cookies.clear(context)
    }

    @After
    fun tearDown() {
        Cookies.clear(context)
    }

    @Test
    fun importValidFile_isPresentOwnerOnlyAndStoredInNoBackup() {
        val result = Cookies.import(context, ByteArrayInputStream(valid))
        assertEquals(2, result.getOrThrow())
        assertTrue(Cookies.isPresent(context))

        val file = Cookies.file(context)
        assertTrue(file.isFile)
        assertTrue(file.absolutePath.contains("no_backup"))
        assertTrue(Cookies.label(context).startsWith("Cookies imported"))
        assertTrue(file.readBytes().contentEquals(valid))

        // The jar must not be readable by other apps: no group/other permission bits.
        val mode = Os.stat(file.absolutePath).st_mode and 0x1FF
        assertEquals("expected 0600, got ${Integer.toOctalString(mode)}", 0x180, mode)
    }

    @Test
    fun invalidReplacement_leavesPreviousJarUntouched() {
        assertEquals(2, Cookies.import(context, ByteArrayInputStream(valid)).getOrThrow())

        val bad = "this is not a netscape cookie file\n".toByteArray()
        val result = Cookies.import(context, ByteArrayInputStream(bad))
        assertTrue(result.isFailure)
        assertTrue(Cookies.isPresent(context))
        assertTrue(Cookies.file(context).readBytes().contentEquals(valid))
    }

    @Test
    fun oversizedFile_isRejectedWithoutReplacingExisting() {
        assertEquals(2, Cookies.import(context, ByteArrayInputStream(valid)).getOrThrow())

        val huge = ByteArray(5 * 1024 * 1024 + 64) { '#'.code.toByte() }
        val result = Cookies.import(context, ByteArrayInputStream(huge))
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("too large"))
        assertTrue(Cookies.file(context).readBytes().contentEquals(valid))
    }

    @Test
    fun clear_removesFileAndResetsLabel() {
        Cookies.import(context, ByteArrayInputStream(valid)).getOrThrow()
        assertTrue(Cookies.clear(context))
        assertFalse(Cookies.isPresent(context))
        assertFalse(Cookies.file(context).exists())
        assertEquals("No cookies imported", Cookies.label(context))
    }

    @Test
    fun bomPrefixedExport_isAcceptedButStoredWithoutBom() {
        val withBom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + valid
        val result = Cookies.import(context, ByteArrayInputStream(withBom))
        assertEquals(2, result.getOrThrow())
        assertTrue(Cookies.isPresent(context))
        // yt-dlp/Python's cookie loader needs the first line to start with '#' or a domain;
        // a stored BOM would make every --cookies run fail.
        val stored = Cookies.file(context).readBytes()
        assertTrue(stored.contentEquals(valid))
        assertFalse(stored.take(3) == listOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
    }
}
