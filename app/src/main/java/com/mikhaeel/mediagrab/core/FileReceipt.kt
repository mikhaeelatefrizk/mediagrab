package com.mikhaeel.mediagrab.core

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** Bytes sent to the storage provider. A match requires a separate, fresh read of that URI. */
data class FileReceipt(val bytes: Long, val sha256: String)

internal enum class FileCheck { MATCH, DIFFERENT, UNAVAILABLE, NO_RECEIPT }

internal object SaveIntegrity {
    private val digestFormat = Regex("[0-9a-f]{64}")

    /** A partial set or a provider reusing a destination must never set the history's Saved flag. */
    fun complete(expected: Int, destinations: List<String>, receipts: Map<String, FileReceipt>): Boolean =
        expected > 0 && destinations.size == expected && receipts.size == expected &&
            destinations.toSet() == receipts.keys

    /** Own and close both streams before exposing a MediaStore row or issuing a receipt. */
    fun copy(
        expectedBytes: Long,
        input: () -> InputStream,
        output: () -> OutputStream?,
        expectedReceipt: FileReceipt? = null,
        publish: (() -> Int)? = null,
    ): FileReceipt {
        if (expectedBytes <= 0L) throw IOException("The source file is empty or unavailable.")
        val receipt = input().use { source ->
            val target = output() ?: throw IOException("Could not open the destination.")
            target.use { fingerprint(source, expectedBytes, it) {} }
        } ?: throw IOException("The file size changed while saving.")
        if (expectedReceipt != null && expectedReceipt != receipt) {
            throw IOException("The file changed after the retry check.")
        }
        if (publish != null && publish() != 1) throw IOException("Android could not publish the saved file.")
        return receipt
    }

    /** Use the same bounded read for a retry candidate without opening a destination. */
    fun measure(source: InputStream, expectedBytes: Long, checkCancellation: () -> Unit): FileReceipt =
        source.use {
            if (expectedBytes <= 0L) throw IOException("Empty retry candidate.")
            fingerprint(it, expectedBytes, null, checkCancellation)
                ?: throw IOException("The file size changed during the retry check.")
        }

    /** A cloud-backed picker can use data. Only read it after an explicit user request. */
    fun check(
        receipt: FileReceipt?,
        open: () -> InputStream?,
        checkCancellation: () -> Unit = {},
    ): FileCheck {
        if (receipt == null) return FileCheck.NO_RECEIPT
        return try {
            val input = open() ?: return FileCheck.UNAVAILABLE
            val actual = input.use { fingerprint(it, receipt.bytes, null, checkCancellation) }
            if (actual == receipt) FileCheck.MATCH else FileCheck.DIFFERENT
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            FileCheck.UNAVAILABLE
        } catch (_: RuntimeException) {
            // Includes revoked SAF permissions and provider failures. Never print a private URI.
            FileCheck.UNAVAILABLE
        }
    }

    /** Fixed memory, even for large videos. Stop at the first block beyond the expected size. */
    private fun fingerprint(
        source: InputStream,
        expectedBytes: Long,
        target: OutputStream?,
        checkCancellation: () -> Unit,
    ): FileReceipt? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var count = 0L
        while (true) {
            checkCancellation()
            val n = source.read(buffer)
            if (n < 0) break
            if (n == 0) throw IOException("Storage stopped responding.")
            if (n > expectedBytes - count) return null
            target?.write(buffer, 0, n)
            digest.update(buffer, 0, n)
            count += n
        }
        if (count != expectedBytes) return null
        return FileReceipt(count, digest.digest().toHexString())
    }

    // Join on the URI, never the filename or array index. A malformed entry must not
    // shift the digest of every following file, or prevent the queue from loading.
    fun encode(receipts: Map<String, FileReceipt>) = JSONObject().apply {
        receipts.forEach { (uri, receipt) ->
            put(uri, JSONObject().put("bytes", receipt.bytes).put("sha256", receipt.sha256))
        }
    }

    fun decode(data: JSONObject?, uris: List<String>): Map<String, FileReceipt> = buildMap {
        if (data == null) return@buildMap
        for (uri in uris) {
            val item = data.optJSONObject(uri) ?: continue
            val bytes = when (val value = item.opt("bytes")) {
                is Int -> value.toLong()
                is Long -> value
                else -> continue
            }
            val sha256 = item.opt("sha256") as? String ?: continue
            if (bytes > 0 && digestFormat.matches(sha256)) put(uri, FileReceipt(bytes, sha256))
        }
    }
}
