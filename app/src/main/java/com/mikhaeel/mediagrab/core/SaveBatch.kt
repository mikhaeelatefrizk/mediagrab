package com.mikhaeel.mediagrab.core

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

internal data class SavedFile(val uri: String, val name: String, val receipt: FileReceipt)

/** A retry must reconcile every known destination before creating even one new file. */
internal object SaveBatch {
    class UnconfirmedWrite : IOException("Could not confirm cleanup. Check the original folder before retrying.")
    // Call immediately after allocation and OUTSIDE any cleanup block. A provider returning
    // an existing document must never cause us to open it for writing or delete it.
    fun requireNewDestination(uri: String, reserved: Set<String>) {
        if (uri.isBlank() || uri in reserved) throw IOException("The folder reused a destination.")
    }

    fun save(
        files: List<File>,
        previousUris: List<String>,
        previousNames: List<String>,
        receipts: Map<String, FileReceipt>,
        previousCount: Int?,
        open: (String) -> InputStream?,
        checkCancellation: () -> Unit,
        publish: (File, Set<String>, FileReceipt?) -> SavedFile,
        checkpoint: (saved: List<SavedFile>, pendingName: String?) -> Unit,
        onFailure: (String) -> Unit,
    ): List<SavedFile> {
        val saved = sortedMapOf<Int, SavedFile>()
        val reserved = previousUris.toMutableSet()
        val candidates = mutableListOf<FileReceipt>()
        if (previousUris.size != reserved.size || previousUris.size > files.size ||
            previousNames.size != previousUris.size || receipts.keys != reserved ||
            (previousCount != null && previousUris.isEmpty())
        ) {
            throw IOException("Incomplete save record. Keep your files and start a separate job if needed.")
        }
        if (previousUris.isNotEmpty()) {
            // Older releases retained no total. A partial retry must at least contain
            // another item, otherwise a truncated response could turn into "Saved".
            val countMatches = previousCount?.let { files.size == it } ?: (files.size > previousUris.size)
            if (!countMatches) {
                throw IOException("The file count changed. Check the original set before starting a new job.")
            }
            // Match by bytes, never by name, order or length alone. Consume one slot per
            // receipt so an intentional repeated item still gets a distinct destination.
            val slots = mutableMapOf<FileReceipt, ArrayDeque<Int>>()
            for ((i, file) in files.withIndex()) {
                checkCancellation()
                val length = file.length()
                val digest = try {
                    SaveIntegrity.measure(file.inputStream(), length, checkCancellation)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IOException) {
                    throw IOException("Could not read the new files. Retry when the full set is available.")
                }
                candidates.add(digest)
                slots.getOrPut(digest) { ArrayDeque() }.addLast(i)
            }
            for ((index, uri) in previousUris.withIndex()) {
                val receipt = receipts.getValue(uri)
                val slot = slots[receipt]?.removeFirstOrNull()
                    ?: throw IOException("The new set differs from the saved files. Check the original set.")
                saved[slot] = SavedFile(uri, previousNames[index], receipt)
            }
            for (item in saved.values) {
                checkCancellation()
                when (SaveIntegrity.check(item.receipt, { open(item.uri) }, checkCancellation)) {
                    FileCheck.MATCH -> Unit
                    FileCheck.DIFFERENT -> throw IOException("A saved file changed. Check the original copy.")
                    else -> throw IOException("Could not read a saved file. Restore access and retry.")
                }
            }
        }
        for ((i, file) in files.withIndex()) {
            if (i in saved) continue
            checkCancellation()
            // Keep checkpoint failures outside the publication catch. If persistence
            // fails, stop this batch before the next storage side effect.
            checkpoint(saved.values.toList(), file.name)
            checkCancellation()
            val output = try {
                val result = publish(file, reserved, candidates.getOrNull(i))
                requireNewDestination(result.uri, reserved)
                result
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnconfirmedWrite) {
                throw e // Keep the marker. The provider may still have a copy.
            } catch (e: Exception) {
                onFailure(e.message ?: "Could not save a file.")
                checkpoint(saved.values.toList(), null)
                continue
            }
            reserved.add(output.uri)
            saved[i] = output
            // Snapshot, don't share the mutable map with the queue writer.
            checkpoint(saved.values.toList(), null)
        }
        return saved.values.toList()
    }
}
