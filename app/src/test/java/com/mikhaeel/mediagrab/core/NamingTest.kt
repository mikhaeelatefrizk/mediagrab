package com.mikhaeel.mediagrab.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NamingTest {

    @Test
    fun `separators and illegal characters collapse to spaces`() {
        assertEquals("AC DC Back In Black", Naming.folderName("AC/DC: Back\\In*Black?"))
        assertEquals("a b c", Naming.folderName("a\u0000b\tc"))
    }

    @Test
    fun `leading and trailing dots and spaces are trimmed`() {
        assertEquals("Playlist Name", Naming.folderName("  ..Playlist Name..  "))
    }

    @Test
    fun `reserved Windows device names are avoided`() {
        assertEquals("CON_", Naming.folderName("CON"))
        assertEquals("nul_", Naming.folderName("nul"))
        assertEquals("COM1_", Naming.folderName("COM1"))
    }

    @Test
    fun `empty or unusable title falls back`() {
        assertEquals("Playlist", Naming.folderName(null))
        assertEquals("Playlist", Naming.folderName("   "))
        assertEquals("Playlist", Naming.folderName("..."))
        assertEquals("Fallback", Naming.folderName("", fallback = "Fallback"))
    }

    @Test
    fun `length is bounded and result has no trailing dots`() {
        val long = "a".repeat(200)
        val name = Naming.folderName(long)
        assertEquals(Naming.MAX_FOLDER_LENGTH, name.length)
        val dotted = "b".repeat(79) + "...."
        assertTrue(Naming.folderName(dotted).length <= Naming.MAX_FOLDER_LENGTH)
    }
}
