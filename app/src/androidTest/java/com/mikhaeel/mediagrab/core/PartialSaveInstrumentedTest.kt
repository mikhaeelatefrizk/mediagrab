package com.mikhaeel.mediagrab.core

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mikhaeel.mediagrab.download.DownloadJob
import com.mikhaeel.mediagrab.download.JobStatus
import com.mikhaeel.mediagrab.engine.DownloadSpec
import com.mikhaeel.mediagrab.engine.MediaMode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises Android URI and JSON handling in memory without reading the installed queue. */
@RunWith(AndroidJUnit4::class)
class PartialSaveInstrumentedTest {
    private val uri = Uri.parse("content://example.test/outputs/1")
    private val job = DownloadJob(
        "example",
        DownloadSpec("https://example.test/item", MediaMode.VIDEO),
        "Example",
        status = JobStatus.FAILED,
        outputUris = listOf(uri),
        outputNames = listOf("example.bin"),
        receipts = mapOf(uri.toString() to FileReceipt(12, "a".repeat(64))),
        expectedOutputCount = 2,
    )

    @Test fun interruptedPartialSaveRestoresAsExplicitRetryWithAllReceipts() {
        for (status in listOf(JobStatus.QUEUED, JobStatus.WAITING, JobStatus.RUNNING, JobStatus.SAVING)) {
            val serialized = JobStore.toJson(job.copy(status = status)).toString()
            val restored = checkNotNull(JobStore.fromJson(JSONObject(serialized)))
            assertEquals(JobStatus.FAILED, restored.status)
            assertTrue(restored.canRetry)
            assertFalse(restored.permitsRetry(false, null))
            assertTrue(restored.permitsRetry(true, null))
            assertEquals(job.expectedOutputCount, restored.expectedOutputCount)
            assertEquals(job.outputUris, restored.outputUris)
            assertEquals(job.outputNames, restored.outputNames)
            assertEquals(job.receipts, restored.receipts)
        }
    }

    @Test fun interruptedFirstWriteCannotReturnToTheQueueWithoutAnIndividualFolderCheck() {
        val active = job.copy(
            status = JobStatus.SAVING, outputUris = emptyList(), outputNames = emptyList(),
            receipts = emptyMap(), expectedOutputCount = null, unconfirmedOutput = "example.bin",
        )
        val restored = checkNotNull(JobStore.fromJson(JSONObject(JobStore.toJson(active).toString())))
        assertEquals(JobStatus.FAILED, restored.status)
        assertEquals("example.bin", restored.unconfirmedOutput)
        assertFalse(restored.permitsRetry(true, null))
        assertTrue(restored.permitsRetry(true, "example.bin"))
    }

    @Test fun legacyAndMalformedCountsAreDifferentAndUnstartedDownloadsKeepResuming() {
        val serialized = JobStore.toJson(job.copy(expectedOutputCount = null))
        assertNull(checkNotNull(JobStore.fromJson(serialized)).expectedOutputCount)
        serialized.put("expectedOutputCount", 2.5)
        assertEquals(-1, JobStore.fromJson(serialized)?.expectedOutputCount)
        val clean = job.copy(
            status = JobStatus.RUNNING, outputUris = emptyList(), outputNames = emptyList(),
            receipts = emptyMap(), expectedOutputCount = null,
        )
        assertEquals(JobStatus.QUEUED, JobStore.fromJson(JobStore.toJson(clean))?.status)
    }

    @Test fun missingLabelsNeverReassignAnotherDestinationsNameAcrossRestarts() {
        val second = Uri.parse("content://example.test/outputs/2")
        val original = job.copy(
            outputUris = listOf(uri, second),
            outputNames = listOf("", "second.bin"),
            receipts = job.receipts + (second.toString() to FileReceipt(3, "b".repeat(64))),
        )
        var queue = JobStore.toJson(original)
        repeat(2) {
            val restored = checkNotNull(JobStore.fromJson(JSONObject(queue.toString())))
            assertEquals(original.outputNames, restored.outputNames)
            assertEquals(original.outputUris, restored.outputUris)
            assertEquals(original.receipts, restored.receipts)
            assertEquals(-1, restored.expectedOutputCount)
            queue = JobStore.toJson(restored)
        }
    }

    @Test fun missingDestinationDoesNotTriggerBlindResume() {
        val queue = JobStore.toJson(job.copy(status = JobStatus.SAVING))
            .put("outputUris", JSONArray().put(JSONObject.NULL))
        val restored = checkNotNull(JobStore.fromJson(queue))
        assertEquals(JobStatus.FAILED, restored.status)
        assertTrue(restored.outputUris.isEmpty())
        assertTrue(restored.outputNames.isEmpty())
        assertTrue(restored.needsRecovery)
        assertEquals(-1, restored.expectedOutputCount)
    }
}
