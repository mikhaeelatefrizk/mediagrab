package com.mikhaeel.mediagrab.core

import org.json.JSONObject
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.util.concurrent.CancellationException

/** Decode the two legacy arrays together, before removing any missing destinations. */
internal class StoredOutputs(job: JSONObject) {
    private val destinations = job.optJSONArray("outputUris")
    private val labels = job.optJSONArray("outputNames")
    private val count = destinations?.length() ?: 0
    private val aligned = count == (labels?.length() ?: 0)
    private val slots = (0 until count).mapNotNull { index ->
        val uri = (destinations?.opt(index) as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        // Different lengths give no evidence of which slot is missing.
        val name = if (aligned) labels?.opt(index) as? String else null
        uri to name.orEmpty()
    }
    val uris = slots.map { it.first }
    val requestedNames = slots.map { it.second }
    // Keep the existing incomplete-record guard in force on a later retry.
    val incomplete = (job.has("outputUris") && destinations == null) || !aligned ||
        uris.size != count || requestedNames.any { it.isBlank() }
}

/** A name is provider metadata at check time, never an identity or proof of origin. */
internal class CheckedOutput private constructor(
    val status: FileCheck,
    val providerName: String?,
    private val matched: FileReceipt?,
    val checkedAt: Instant?,
) {
    // Construct from a strict allowlist. Even a filename can contain private data.
    fun receiptJson(): String? {
        if (matched == null || checkedAt == null) return null
        return JSONObject()
            .put("sha256", matched.sha256)
            .put("bytes", matched.bytes)
            .put("checkedAtUtc", checkedAt.toString())
            .toString(2)
    }

    companion object {
        fun check(
            receipt: FileReceipt?,
            open: () -> InputStream?,
            readName: () -> String?,
            checkCancellation: () -> Unit = {},
        ): CheckedOutput {
            val status = SaveIntegrity.check(receipt, open, checkCancellation)
            val match = receipt.takeIf { status == FileCheck.MATCH }
            val checkedAt = match?.let { Instant.now() }
            checkCancellation()
            // Metadata can be unavailable even when a destination is readable.
            val name = if (receipt == null) null else try {
                displayLabel(readName())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            return CheckedOutput(status, name, match, checkedAt)
        }

        fun displayLabel(value: String?): String? = value?.takeIf { name ->
            name.isNotBlank() && name.length <= 512 && name !in listOf(".", "..") &&
                name.none { it.isISOControl() || it == '/' || it == '\\' || it in '\u202a'..'\u202e' ||
                    it in '\u2066'..'\u2069' || it == '\u2028' || it == '\u2029' }
        }
    }
}

/** Request a non-truncating descriptor. A picker URI can alias an existing file. */
internal fun saveCheckReceipt(json: String, output: (String) -> FileOutputStream?, reopen: () -> InputStream?) {
    val bytes = json.toByteArray(Charsets.UTF_8)
    val failure = "Could not confirm receipt contents."
    (output("rw") ?: throw IOException(failure)).use { target ->
        // Check the handle we will actually write. Refuse non-seekable providers too.
        if (target.channel.position() != 0L || target.channel.size() != 0L) {
            throw IOException("Choose a new, empty receipt file.")
        }
        target.write(bytes)
    }
    (reopen() ?: throw IOException(failure)).buffered().use { input ->
        if (bytes.any { input.read() != (it.toInt() and 0xff) } || input.read() != -1) throw IOException(failure)
    }
}
