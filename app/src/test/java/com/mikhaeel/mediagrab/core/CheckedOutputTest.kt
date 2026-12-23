package com.mikhaeel.mediagrab.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.time.Instant
import java.util.concurrent.CancellationException

class CheckedOutputTest {
    @get:Rule val folder = TemporaryFolder()

    private val abc = FileReceipt(3L, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")

    private fun outputs(uris: List<Any>, labels: List<Any>): StoredOutputs {
        val json = JSONObject().put("outputUris", JSONArray(uris)).put("outputNames", JSONArray(labels))
        return StoredOutputs(JSONObject(json.toString()))
    }

    @Test fun validLegacyRecordsKeepNamesAndOrder() {
        val stored = outputs(listOf("first", "second"), listOf("صورة.jpg", "photo.jpg"))
        assertEquals(listOf("first", "second"), stored.uris)
        assertEquals(listOf("صورة.jpg", "photo.jpg"), stored.requestedNames)
        assertFalse(stored.incomplete)
        assertFalse(StoredOutputs(JSONObject()).incomplete)
    }

    @Test fun aBadLabelCannotShiftTheNextFilesName() {
        for (bad in listOf("", JSONObject.NULL, false, 42)) {
            val stored = outputs(listOf("first", "second"), listOf(bad, "B.jpg"))
            assertEquals(listOf("first", "second"), stored.uris)
            assertEquals(listOf("", "B.jpg"), stored.requestedNames)
            assertTrue(stored.incomplete)
        }
    }

    @Test fun aMissingDestinationDoesNotDonateItsLabelToTheNextFile() {
        val stored = outputs(listOf(JSONObject.NULL, "second", " "), listOf("A.jpg", "B.jpg", "C.jpg"))
        assertEquals(listOf("second"), stored.uris)
        assertEquals(listOf("B.jpg"), stored.requestedNames)
        assertTrue(stored.incomplete)
        val ambiguous = outputs(listOf("first", "second"), listOf("B.jpg"))
        assertEquals(listOf("", ""), ambiguous.requestedNames)
        assertTrue(ambiguous.incomplete)
    }

    @Test fun currentProviderNameCanChangeWithoutChangingTheBaseline() {
        for (name in listOf("field (1).jpg", "ميدان.jpg")) {
            val output = CheckedOutput.check(abc, { "abc".byteInputStream() }, { name })
            assertEquals(FileCheck.MATCH, output.status)
            assertEquals(name, output.providerName)
        }
    }

    @Test fun onlyThreePortableFieldsAndNoProviderDataAreExported() {
        val start = Instant.now()
        val output = CheckedOutput.check(abc, { "abc".byteInputStream() }, { "private-token-XYZ.jpg" })
        val finish = Instant.now()
        val json = JSONObject(checkNotNull(output.receiptJson()))
        assertEquals(setOf("sha256", "bytes", "checkedAtUtc"), json.keys().asSequence().toSet())
        assertEquals(abc.sha256, json.getString("sha256"))
        assertEquals(3L, json.getLong("bytes"))
        val checked = Instant.parse(json.getString("checkedAtUtc"))
        assertEquals(output.checkedAt, checked)
        assertTrue(checked in start..finish)
        assertFalse(json.toString().contains("private"))
    }

    @Test fun metadataFailureDoesNotInvalidateAMatchingFileOrInventAName() {
        val output = CheckedOutput.check(abc, { "abc".byteInputStream() }, { throw SecurityException("private") })
        assertEquals(FileCheck.MATCH, output.status)
        assertNull(output.providerName)
        assertTrue(output.receiptJson() != null)
        for (invalid in listOf(" ", ".", "..", "/private/name", "a\\b", "https://example.test", "a\nb", "\u202eabc", "x".repeat(513))) {
            assertNull(CheckedOutput.displayLabel(invalid))
        }
    }

    @Test fun legacyUnreadableAndChangedFilesNeverIssueAMatchedReceipt() {
        val legacy = CheckedOutput.check(null, { error("No read") }, { error("No query") })
        val missing = CheckedOutput.check(abc, { null }, { "field.jpg" })
        val changed = CheckedOutput.check(abc, { "xyz".byteInputStream() }, { "field.jpg" })
        assertEquals(FileCheck.NO_RECEIPT, legacy.status)
        assertEquals(FileCheck.UNAVAILABLE, missing.status)
        assertEquals(FileCheck.DIFFERENT, changed.status)
        for (output in listOf(legacy, missing, changed)) {
            assertNull(output.checkedAt)
            assertNull(output.receiptJson())
        }
    }

    @Test fun cancellationOfAMetadataQueryPropagates() {
        assertThrows(CancellationException::class.java) {
            CheckedOutput.check(abc, { "abc".byteInputStream() }, { throw CancellationException() })
        }
    }

    @Test fun receiptExportCannotOverwriteExistingBytesEvenUnderAnotherName() {
        val json = checkNotNull(CheckedOutput.check(abc, { "abc".byteInputStream() }, { null }).receiptJson())
        for (existing in listOf("abc", "x".repeat(json.length), json, json + "older")) {
            val file = folder.newFile().apply { writeText(existing) }
            RandomAccessFile(file, "rw").use { target ->
                val stream = FileOutputStream(target.fd)
                assertThrows(IOException::class.java) {
                    saveCheckReceipt(json, { stream }, { file.inputStream() })
                }
                assertFalse(stream.channel.isOpen)
            }
            assertEquals(existing, file.readText())
        }
    }

    @Test fun aMispositionedEmptyFileIsLeftUntouched() {
        val file = folder.newFile()
        RandomAccessFile(file, "rw").use { target ->
            target.seek(5)
            assertThrows(IOException::class.java) {
                saveCheckReceipt("{}", { FileOutputStream(target.fd) }, { file.inputStream() })
            }
        }
        assertEquals(0L, file.length())
    }

    @Test fun receiptVerificationRequiresExactContentsAndSuccessfulClose() {
        val json = checkNotNull(CheckedOutput.check(abc, { "abc".byteInputStream() }, { null }).receiptJson())
        val file = folder.newFile()
        RandomAccessFile(file, "rw").use { target ->
            saveCheckReceipt(json, { mode ->
                assertEquals("rw", mode)
                FileOutputStream(target.fd)
            }, { file.inputStream() })
        }
        assertEquals(json, file.readText())
        for (invalid in listOf("", json.dropLast(1), json + "extra", "x" + json.drop(1))) {
            assertThrows(IOException::class.java) {
                saveCheckReceipt(json, { folder.newFile().outputStream() }, { invalid.byteInputStream() })
            }
        }
        assertThrows(IOException::class.java) { saveCheckReceipt(json, { null }, { error("No read") }) }
        assertThrows(IOException::class.java) { saveCheckReceipt(json, { folder.newFile().outputStream() }, { null }) }
        val broken = object : FileOutputStream(folder.newFile()) {
            override fun close() {
                super.close()
                throw IOException("Close failed")
            }
        }
        assertThrows(IOException::class.java) { saveCheckReceipt(json, { broken }, { error("No read") }) }
    }
}
