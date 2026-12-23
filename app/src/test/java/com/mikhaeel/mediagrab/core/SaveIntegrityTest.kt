package com.mikhaeel.mediagrab.core

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

class SaveIntegrityTest {
    // Published SHA-256 test vector for "abc", independent of the implementation.
    private val abc = FileReceipt(3L, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")

    @Test
    fun `closes the stream before publishing and returns the expected digest`() {
        var closed = false
        var publishes = 0
        val target = object : ByteArrayOutputStream() {
            override fun close() { super.close(); closed = true }
        }
        val receipt = SaveIntegrity.copy(3L, { "abc".byteInputStream() }, { target }) {
            assertTrue(closed)
            publishes++
            1
        }
        assertEquals(1, publishes)
        assertEquals(abc, receipt)
        assertArrayEquals("abc".toByteArray(), target.toByteArray())
        assertEquals(FileCheck.MATCH, SaveIntegrity.check(receipt, { target.toByteArray().inputStream() }))
    }

    @Test
    fun `successful copy alone cannot prove that a provider saved the bytes`() {
        val sink = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) = super.write(b, off, len - 1)
        }
        val receipt = SaveIntegrity.copy(3L, { "abc".byteInputStream() }, { sink })
        assertEquals(abc, receipt)
        assertEquals(FileCheck.DIFFERENT, SaveIntegrity.check(receipt, { sink.toByteArray().inputStream() }))
    }

    @Test
    fun `detects a one byte edit as well as shorter and longer files`() {
        for (text in listOf("abC", "ab", "abcd", "")) {
            assertEquals(FileCheck.DIFFERENT, SaveIntegrity.check(abc, { text.byteInputStream() }))
        }
    }

    @Test
    fun `empty or changing source and unavailable destination never publish`() {
        for (length in listOf(0L, 1L, 7L, 1L shl 33)) {
            assertThrows(IOException::class.java) {
                SaveIntegrity.copy(length, { "abc".byteInputStream() }, { ByteArrayOutputStream() }) {
                    error("Must not publish")
                }
            }
        }
        assertThrows(IOException::class.java) {
            SaveIntegrity.copy(3L, { "abc".byteInputStream() }, { null })
        }
    }

    @Test
    fun `close failure never publishes and rejected MediaStore publish never issues a receipt`() {
        val failing = object : ByteArrayOutputStream() {
            override fun close() { throw IOException("Full") }
        }
        assertThrows(IOException::class.java) {
            SaveIntegrity.copy(3L, { "abc".byteInputStream() }, { failing }) { error("Must not publish") }
        }
        for (rows in listOf(0, 2)) {
            assertThrows(IOException::class.java) {
                SaveIntegrity.copy(3L, { "abc".byteInputStream() }, { ByteArrayOutputStream() }) { rows }
            }
        }
    }

    @Test
    fun `legacy missing and revoked files cannot be reported as matches`() {
        assertEquals(FileCheck.NO_RECEIPT, SaveIntegrity.check(null, { error("Must not open") }))
        assertEquals(FileCheck.UNAVAILABLE, SaveIntegrity.check(abc, { null }))
        assertEquals(FileCheck.UNAVAILABLE, SaveIntegrity.check(abc, { throw SecurityException() }))
        assertEquals(FileCheck.UNAVAILABLE, SaveIntegrity.check(abc, { throw IOException() }))
        val stalled = object : InputStream() {
            override fun read(): Int = error("Use block reads")
            override fun read(buffer: ByteArray): Int = 0
        }
        assertEquals(FileCheck.UNAVAILABLE, SaveIntegrity.check(abc, { stalled }))
    }

    @Test
    fun `checks a large stream in bounded chunks and releases cancelled reads`() {
        val bytes = ByteArray(1024 * 1024 + 1) { (it % 251).toByte() }
        var reads = 0
        var closed = false
        val source = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                assertTrue(len <= 64 * 1024)
                return super.read(b, off, minOf(len, 33_333))
            }
            override fun close() { closed = true }
        }
        val target = ByteArrayOutputStream()
        val receipt = SaveIntegrity.copy(bytes.size.toLong(), { source }, { target })
        assertTrue(reads > 30)
        assertTrue(closed)
        assertArrayEquals(bytes, target.toByteArray())
        assertEquals(FileCheck.MATCH, SaveIntegrity.check(receipt, { bytes.inputStream() }))
        closed = false
        source.reset()
        var checks = 0
        assertThrows(CancellationException::class.java) {
            SaveIntegrity.check(receipt, { source }) {
                if (++checks == 3) throw CancellationException()
            }
        }
        assertTrue(closed)
    }

    @Test
    fun `queue round trip preserves 64 bit lengths and matches URI after reorder`() {
        val large = abc.copy(bytes = 5L * 1024 * 1024 * 1024 + 7)
        val receipts = mapOf("content://files/1" to abc, "content://files/2" to large)
        val json = JSONObject(SaveIntegrity.encode(receipts).toString())
        assertEquals(receipts, SaveIntegrity.decode(json, receipts.keys.reversed()))
        assertEquals(mapOf("content://files/2" to large), SaveIntegrity.decode(json, listOf("content://files/2")))
    }

    @Test
    fun `corruption in one record preserves other receipts and legacy jobs`() {
        val uris = listOf("one", "two")
        assertTrue(SaveIntegrity.decode(null, uris).isEmpty())
        val json = SaveIntegrity.encode(uris.associateWith { abc })
        val expected = mapOf("two" to abc)
        for (bad in listOf(0, -1, 1.5, "3", JSONObject.NULL)) {
            json.getJSONObject("one").put("bytes", bad)
            assertEquals(expected, SaveIntegrity.decode(json, uris))
        }
        json.getJSONObject("one").put("bytes", 3)
        for (bad in listOf("a".repeat(63), "g".repeat(64), "a".repeat(65), 42)) {
            json.getJSONObject("one").put("sha256", bad)
            assertEquals(expected, SaveIntegrity.decode(json, uris))
        }
    }

    @Test
    fun `only a complete set with distinct destinations can mark a download saved`() {
        val uris = listOf("one", "two")
        val receipts = uris.associateWith { abc }
        assertTrue(SaveIntegrity.complete(2, uris, receipts))
        assertFalse(SaveIntegrity.complete(0, emptyList(), emptyMap()))
        assertFalse(SaveIntegrity.complete(3, uris, receipts))
        assertFalse(SaveIntegrity.complete(2, listOf("one", "one"), mapOf("one" to abc)))
        assertFalse(SaveIntegrity.complete(2, listOf("one", "other"), receipts))
    }
}
