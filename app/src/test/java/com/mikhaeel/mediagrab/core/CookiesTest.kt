package com.mikhaeel.mediagrab.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CookiesTest {

    private val formatError = "That file doesn't look like a Netscape cookies.txt export"

    private fun line(vararg fields: String): String = fields.joinToString("\t")

    private fun assertRejected(text: String) {
        val ex = assertThrows(IllegalArgumentException::class.java) {
            Cookies.validateAndCount(text)
        }
        assertEquals(formatError, ex.message)
    }

    @Test
    fun `valid export counts cookie lines including httponly`() {
        val text = listOf(
            "# Netscape HTTP Cookie File",
            "# https://curl.se/docs/http-cookies.html",
            "",
            line(".youtube.com", "TRUE", "/", "TRUE", "1893456000", "VISITOR_INFO1_LIVE", "abc123"),
            line("#HttpOnly_.instagram.com", "TRUE", "/", "TRUE", "1893456000", "sessionid", "secret"),
            line(".example.com", "FALSE", "/", "FALSE", "0", "empty_value", ""),
        ).joinToString("\r\n")
        assertEquals(3, Cookies.validateAndCount(text))
    }

    @Test
    fun `httponly line is a cookie not a comment`() {
        val text = "#HttpOnly_.example.com\tTRUE\t/\tTRUE\t0\tNAME\tvalue"
        assertEquals(1, Cookies.validateAndCount(text))
    }

    @Test
    fun `leading bom is tolerated`() {
        val text = "\uFEFF# Netscape HTTP Cookie File\n" +
            line(".example.com", "TRUE", "/", "TRUE", "0", "NAME", "value")
        assertEquals(1, Cookies.validateAndCount(text))
    }

    @Test
    fun `too few or too many fields are rejected`() {
        assertRejected(line(".example.com", "TRUE", "/", "TRUE", "0", "NAME"))
        assertRejected(line(".example.com", "TRUE", "/", "TRUE", "0", "NAME", "value", "extra"))
        assertRejected(
            "# Netscape HTTP Cookie File\n" +
                line(".example.com", "TRUE", "/", "TRUE", "0", "NAME", "value") + "\n" +
                line("broken", "line"),
        )
    }

    @Test
    fun `empty domain or name is rejected`() {
        assertRejected(line("", "TRUE", "/", "TRUE", "0", "NAME", "value"))
        assertRejected(line("#HttpOnly_", "TRUE", "/", "TRUE", "0", "NAME", "value"))
        assertRejected(line(".example.com", "TRUE", "/", "TRUE", "0", "", "value"))
    }

    @Test
    fun `file with only comments or blank lines is rejected`() {
        assertRejected("# Netscape HTTP Cookie File\n# another comment\n\n   \n")
        assertRejected("#HttpOnly_\n")
    }

    @Test
    fun `empty file is rejected`() {
        assertRejected("")
        assertRejected("\n\n")
    }
}
