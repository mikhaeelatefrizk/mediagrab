package com.mikhaeel.mediagrab.core

import com.mikhaeel.mediagrab.download.DownloadJob
import com.mikhaeel.mediagrab.download.JobStatus
import com.mikhaeel.mediagrab.download.retainQueue
import com.mikhaeel.mediagrab.engine.DownloadSpec
import com.mikhaeel.mediagrab.engine.MediaMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

/** Synthetic files only. No Android storage, networking or external media. */
class SaveBatchTest {
    @get:Rule val folder = TemporaryFolder()
    private val writes = mutableListOf<String>()
    private val reads = mutableListOf<String>()
    private val snapshots = mutableListOf<List<SavedFile>>()
    private val markers = mutableListOf<String?>()
    private val failures = mutableListOf<String>()
    private val copies = mutableMapOf<String, String>()

    private fun file(name: String, content: String) = folder.newFile(name).apply { writeText(content) }

    private fun stored(uri: String, content: String): SavedFile {
        copies[uri] = content
        return SavedFile(uri, "old-$uri", SaveIntegrity.measure(content.byteInputStream(), content.length.toLong()) {})
    }

    private fun save(
        files: List<File>,
        prior: List<SavedFile> = emptyList(),
        total: Int? = if (prior.isEmpty()) null else files.size,
        receipts: Map<String, FileReceipt> = prior.associate { it.uri to it.receipt },
        read: (String) -> InputStream? = { copies[it]?.byteInputStream() },
        check: () -> Unit = {},
        persist: (List<SavedFile>, String?) -> Unit = { _, _ -> },
        write: (File) -> String = { it.name },
    ) = SaveBatch.save(
        files, prior.map { it.uri }, prior.map { it.name }, receipts, total,
        open = { reads += it; read(it) },
        checkCancellation = check,
        publish = { file, reserved, expected ->
            val uri = write(file)
            SaveBatch.requireNewDestination(uri, reserved)
            writes += uri
            val bytes = ByteArrayOutputStream()
            val digest = SaveIntegrity.copy(file.length(), { file.inputStream() }, { bytes }, expected)
            copies[uri] = bytes.toString("UTF-8")
            SavedFile(uri, file.name, digest)
        },
        checkpoint = { saved, pending ->
            persist(saved, pending)
            markers += pending
            if (pending == null) snapshots += saved
        },
        onFailure = { failures += it },
    )

    @Test fun partialSaveThenReorderedRetryWritesOnlyTheMissingFile() {
        val files = listOf(file("a", "aaa"), file("b", "bbb"), file("c", "ccc"))
        val first = save(files, write = {
            if (it.name == "b") throw IOException("Synthetic failure")
            it.name
        })
        assertEquals(listOf("a", "c"), writes)
        assertEquals(listOf("a", "c"), first.map { it.uri })
        assertEquals(listOf(1, 1, 2), snapshots.map { it.size })
        assertEquals(listOf("a", null, "b", null, "c", null), markers)
        assertEquals(1, failures.size)
        assertTrue(reads.isEmpty())
        val onDisk = SaveIntegrity.encode(first.associate { it.uri to it.receipt })
        val receipts = SaveIntegrity.decode(JSONObject(onDisk.toString()), first.map { it.uri })
        val result = save(files.reversed(), first, receipts = receipts)
        assertEquals(listOf("a", "c", "b"), writes)
        assertEquals(listOf("c", "a"), reads)
        assertEquals(listOf("c", "b", "a"), result.map { it.uri })
        assertEquals(first[1], result[0])
        assertEquals(first[0], result[2])
        assertTrue(SaveIntegrity.complete(3, result.map { it.uri }, result.associate { it.uri to it.receipt }))
    }

    @Test fun identicalContentKeepsMultiplicityAndUsesEachPriorReceiptOnce() {
        val prior = listOf(stored("first", "same"), stored("second", "same"))
        val result = save(listOf(file("x", "same"), file("y", "same"), file("z", "same")), prior)
        assertEquals(listOf("first", "second", "z"), result.map { it.uri })
        assertEquals(listOf("z"), writes)
        assertEquals(prior.map { it.name }, result.take(2).map { it.name })
    }

    @Test fun knownCompleteCheckpointRequiresVerificationAndNoMoreWrites() {
        val prior = listOf(stored("old", "a"))
        assertEquals(prior, save(listOf(file("renamed", "a")), prior))
        assertEquals(listOf("old"), reads)
        assertTrue(writes.isEmpty())
    }

    @Test fun changedIncomingBytesEvenAtSameSizeStopBeforeAnyWriteOrProviderRead() {
        val prior = listOf(stored("a", "one"))
        assertThrows(IOException::class.java) {
            save(listOf(file("b", "new"), file("a", "two")), prior)
        }
        assertTrue(reads.isEmpty())
        assertTrue(writes.isEmpty())
        assertEquals("one", copies["a"])
    }

    @Test fun verificationOfAllCopiesPrecedesEvenTheFirstMissingOutput() {
        val prior = listOf(stored("a", "one"), stored("b", "two"))
        val files = listOf(file("z", "new"), file("y", "one"), file("x", "two"))
        for (changed in listOf("TWO", "t", "twoextra", null)) {
            assertThrows(IOException::class.java) {
                save(files, prior, read = { if (it == "b") changed?.byteInputStream() else "one".byteInputStream() })
            }
        }
        val error = assertThrows(IOException::class.java) {
            save(files, prior, read = { throw SecurityException("sensitive provider detail") })
        }
        assertFalse(error.message.orEmpty().contains("sensitive"))
        assertTrue(writes.isEmpty())
        assertTrue(snapshots.isEmpty())
    }

    @Test fun inconsistentCountDuplicateUrisMissingReceiptsAndMissingSourceStopBeforeWriting() {
        val old = stored("saved", "a")
        val files = listOf(file("a", "a"), file("b", "b"))
        for (count in listOf(-1, 0, 1, 3)) {
            assertThrows(IOException::class.java) { save(files, listOf(old), total = count) }
        }
        assertThrows(IOException::class.java) { save(files.take(1), listOf(old), total = null) }
        assertThrows(IOException::class.java) { save(files, total = 2) }
        assertThrows(IOException::class.java) { save(files, listOf(old, old)) }
        assertThrows(IOException::class.java) { save(files, listOf(old), receipts = emptyMap()) }
        assertThrows(IOException::class.java) { save(files + File(folder.root, "missing"), listOf(old)) }
        assertTrue(writes.isEmpty())
        assertTrue(reads.isEmpty())
    }

    @Test fun legacyPartialWithoutCountCanReuseCheckedFilesForALargerSet() {
        val first = stored("old", "a")
        val result = save(listOf(file("x", "a"), file("b", "b")), listOf(first), total = null)
        assertEquals(first, result.first())
        assertEquals(listOf("b"), writes)
    }

    @Test fun providerReusingPriorOrNewDestinationCannotOverwriteOrClaimSuccess() {
        val old = stored("saved", "a")
        val files = listOf(file("a", "a"), file("b", "b"), file("c", "c"), file("d", "d"))
        val result = save(files, listOf(old), write = { if (it.name == "b") "saved" else "new" })
        assertEquals(listOf("new"), writes)
        assertEquals("a", copies["saved"])
        assertEquals("c", copies["new"])
        assertEquals(2, failures.size)
        assertFalse(SaveIntegrity.complete(4, result.map { it.uri }, result.associate { it.uri to it.receipt }))
        val retry = save(files, result)
        assertEquals(listOf("new", "b", "d"), writes)
        assertEquals(listOf("saved", "b", "new", "d"), retry.map { it.uri })
    }

    @Test fun cancellationDuringReadIsNotConvertedToFailureOrPermissionToWrite() {
        val old = stored("saved", "a")
        val files = listOf(file("a", "a"), file("b", "b"))
        assertThrows(CancellationException::class.java) {
            save(files, listOf(old), check = { if (reads.isNotEmpty()) throw CancellationException() })
        }
        assertTrue(writes.isEmpty())
        assertTrue(failures.isEmpty())
    }

    @Test fun changedCandidateDuringCopyCannotBePublishedEvenAtSameLength() {
        val digest = stored("old", "one").receipt
        var published = false
        assertThrows(IOException::class.java) {
            SaveIntegrity.copy(3L, { "two".byteInputStream() }, { ByteArrayOutputStream() }, digest) {
                published = true
                1
            }
        }
        assertFalse(published)
    }

    @Test fun beforeWriteCheckpointFailureCannotCreateAnOutput() {
        val files = listOf(file("first", "one"), file("second", "two"))
        assertThrows(IOException::class.java) {
            save(files, persist = { _, pending ->
                assertEquals("first", pending)
                throw IOException("Disk full")
            })
        }
        assertTrue(writes.isEmpty())
    }

    @Test fun replacementAfterPreflightCannotInheritThePreviousSourceReceipt() {
        val old = stored("saved", "one")
        val files = listOf(file("existing", "one"), file("replacement", "two"))
        val result = save(files, listOf(old), write = { candidate ->
            candidate.writeText("new")
            candidate.name
        })
        assertEquals(listOf(old), result)
        assertEquals(mapOf("saved" to "one"), copies)
        assertEquals(1, failures.size)
        assertFalse(SaveIntegrity.complete(2, result.map { it.uri }, result.associate { it.uri to it.receipt }))
    }

    @Test fun failureToCommitPublishedReceiptLeavesMarkerAndStopsBeforeNextFile() {
        val files = listOf(file("first", "one"), file("second", "two"))
        assertThrows(IOException::class.java) {
            save(files, persist = { saved, pending ->
                if (pending == null) {
                    assertEquals(listOf("first"), saved.map { it.uri })
                    throw IOException("Interrupted queue write")
                }
            })
        }
        assertEquals(listOf("first"), markers)
        assertEquals(listOf("first"), writes)
        assertEquals("one", copies["first"])
    }

    @Test fun failedCleanupStopsTheBatchWithOnlyTheUncertainOutputMarked() {
        val files = listOf(file("a", "aaa"), file("b", "bbb"), file("c", "ccc"))
        assertThrows(SaveBatch.UnconfirmedWrite::class.java) {
            save(files, write = { if (it.name == "b") throw SaveBatch.UnconfirmedWrite() else it.name })
        }
        assertEquals(listOf("a", null, "b"), markers)
        assertEquals(listOf("a"), writes)
        assertEquals(listOf("a"), snapshots.single().map { it.uri })
    }

    @Test fun interruptedSecondWritePreservesFirstReceiptForExplicitRecovery() {
        val files = listOf(file("first", "one"), file("next", "two"))
        assertThrows(CancellationException::class.java) {
            save(files, write = { if (it.name == "next") throw CancellationException() else it.name })
        }
        assertEquals(listOf("first", null, "next"), markers)
        val prior = snapshots.single()
        val recovered = save(files, prior)
        assertEquals(listOf("first", "next"), writes)
        assertEquals(prior.single(), recovered.first())
        assertEquals(listOf("first"), reads)
        assertEquals(recovered, snapshots.last())
    }

    @Test fun unresolvedSaveNeedsSpecificApprovalAndCannotStartFromCompletedOrActiveJob() {
        val plain = DownloadJob(
            "fake-id", DownloadSpec("https://example.test/item", MediaMode.VIDEO), "Example",
            status = JobStatus.FAILED,
        )
        assertTrue(plain.permitsRetry(false, null))
        val interrupted = plain.copy(unconfirmedOutput = "first")
        assertFalse(interrupted.permitsRetry(false, null))
        assertFalse(interrupted.permitsRetry(true, null))
        assertFalse(interrupted.permitsRetry(false, "first"))
        assertFalse(interrupted.permitsRetry(true, "different"))
        assertTrue(interrupted.permitsRetry(true, "first"))
        for (status in JobStatus.entries) {
            if (status == JobStatus.CANCELLED || status == JobStatus.FAILED) continue
            assertFalse(interrupted.copy(status = status).permitsRetry(true, "first"))
        }
    }

    @Test fun historyLimitAndClearFinishedProtectRecoveryRecordsAndTheirPlaylists() {
        val ordinary = DownloadJob(
            "ordinary", DownloadSpec("https://example.test/item", MediaMode.VIDEO), "Example",
            status = JobStatus.COMPLETED, outputNames = listOf("complete.bin"), expectedOutputCount = 1,
        )
        val pending = ordinary.copy(
            id = "pending", status = JobStatus.FAILED, outputNames = emptyList(),
            expectedOutputCount = null, unconfirmedOutput = "not-confirmed.bin",
        )
        val partial = ordinary.copy(
            id = "partial", status = JobStatus.FAILED, playlistId = "recover",
            expectedOutputCount = 2, receipts = mapOf("saved" to stored("saved", "first").receipt),
        )
        val cancelled = partial.copy(id = "cancelled", status = JobStatus.CANCELLED, playlistId = null)
        val active = ordinary.copy(id = "active", status = JobStatus.RUNNING, playlistId = "busy")
        val protected = listOf(
            pending, ordinary.copy(id = "saved-sibling", playlistId = "recover"), partial, cancelled,
            active, ordinary.copy(id = "busy-sibling", playlistId = "busy"),
        )
        val history = List(1002) { ordinary.copy(id = "finished-$it") }
        val oldFailure = pending.copy(id = "failure", unconfirmedOutput = null)
        val jobs = listOf(oldFailure) + protected + history
        assertEquals(protected + history.takeLast(1000), jobs.retainQueue(1000))
        assertEquals(protected, jobs.retainQueue(0))
        assertEquals(protected, jobs.retainQueue(1000).retainQueue(0))
        assertEquals(listOf(pending, cancelled, active, protected.last()), jobs.filterNot { it == partial }.retainQueue(0))
    }
}
