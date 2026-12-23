package com.mikhaeel.mediagrab.ui

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mikhaeel.mediagrab.core.CheckedOutput
import com.mikhaeel.mediagrab.core.FileCheck
import com.mikhaeel.mediagrab.core.saveCheckReceipt
import com.mikhaeel.mediagrab.download.DownloadJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private object CreateLocalReceipt : ActivityResultContracts.CreateDocument("application/json") {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

@Composable
internal fun FileCheckButton(job: DownloadJob) {
    var open by rememberSaveable(job.id) { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text("File checks") }
    if (!open) return

    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    // Retain just the selected, name-free snapshot while Android shows its picker.
    var pending by rememberSaveable(job.id) { mutableStateOf<String?>(null) }
    var saving by remember(job.id) { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(CreateLocalReceipt) { uri ->
        val snapshot = pending
        pending = null
        if (snapshot != null && uri != null) {
            saving = true
            scope.launch {
                val success = try {
                    withContext(Dispatchers.IO) {
                        require(uri.scheme == ContentResolver.SCHEME_CONTENT && uri !in job.outputUris)
                        saveCheckReceipt(
                            snapshot,
                            output = { mode ->
                                resolver.openFileDescriptor(uri, mode)?.let { ParcelFileDescriptor.AutoCloseOutputStream(it) }
                            },
                            reopen = { resolver.openInputStream(uri) },
                        )
                    }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                } finally {
                    saving = false
                }
                val message = if (success) "Check receipt saved" else "Could not verify receipt. Choose a new file in a local folder."
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        }
    }
    // The provider can rename a file and a retry can reorder destinations.
    // A result belongs to the checked URI and receipt, never to a list position.
    val results = remember(job.id, job.outputUris, job.receipts) { mutableStateMapOf<String, CheckedOutput>() }
    var checking by remember(job.id, job.outputUris, job.receipts) { mutableStateOf(false) }
    if (checking) {
        // Leaving the dialog cancels the effect. Keep only one open stream at a time.
        LaunchedEffect(job.id, job.outputUris, job.receipts) {
            for (uri in job.outputUris) {
                results[uri.toString()] = withContext(Dispatchers.IO) {
                    CheckedOutput.check(
                        receipt = job.receipts[uri.toString()],
                        open = { resolver.openInputStream(uri) },
                        readName = {
                            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
                            }
                        },
                        checkCancellation = { ensureActive() },
                    )
                }
            }
            checking = false
        }
    }
    AlertDialog(
        onDismissRequest = { if (!saving) open = false },
        title = { Text("Saved file checks") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                item {
                    Text(
                        if (job.receipts.isEmpty()) {
                            "No original checksums are available for this download."
                        } else {
                            "Compare the saved files with the bytes MediaGrab sent to storage. " +
                                "A match cannot establish authenticity. Cloud folders may use mobile data. " +
                                "A receipt contains only SHA-256, byte count and UTC check time. Choose a new local file for each receipt."
                        },
                    )
                }
                items(job.outputUris.size) { i ->
                    val key = job.outputUris[i].toString()
                    val receipt = job.receipts[key]
                    val checked = results[key]
                    val requested = CheckedOutput.displayLabel(job.outputNames.getOrNull(i))
                    HorizontalDivider()
                    Text("File ${i + 1}", fontWeight = FontWeight.SemiBold)
                    if (checked?.providerName != null) {
                        Text("Name at check: ${checked.providerName}")
                    } else {
                        Text("Saved name unconfirmed")
                    }
                    if (requested != null && requested != checked?.providerName) Text("Requested name: $requested")
                    if (receipt != null) {
                        Text("${receipt.bytes} bytes · SHA-256 at save")
                        SelectionContainer {
                            Text(receipt.sha256, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Text(
                        when (checked?.status) {
                            FileCheck.MATCH -> "Matched at last check"
                            FileCheck.DIFFERENT -> "Different content or size"
                            FileCheck.UNAVAILABLE -> "Could not read the file. Check its location and permissions."
                            FileCheck.NO_RECEIPT -> "Original checksum unavailable"
                            null -> if (receipt == null) "Original checksum unavailable" else "Not checked"
                        },
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (checked?.checkedAt != null) {
                        Text("Checked at ${checked.checkedAt} (UTC)")
                        TextButton(
                            enabled = !checking && !saving && pending == null,
                            onClick = {
                                pending = checked.receiptJson()
                                try {
                                    export.launch("MediaGrab-check-${i + 1}.json")
                                } catch (_: Exception) {
                                    pending = null
                                    Toast.makeText(context, "Could not open the document picker", Toast.LENGTH_SHORT).show()
                                }
                            },
                        ) { Text("Save check receipt") }
                    }
                }
            }
        },
        confirmButton = {
            if (job.receipts.isNotEmpty()) {
                TextButton(
                    enabled = !checking && !saving && pending == null,
                    onClick = { results.clear(); checking = true },
                ) {
                    Text(if (checking) "Checking ${results.size}/${job.outputUris.size}" else "Check now")
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = { open = false }) {
                Text(if (checking) "Stop" else if (saving) "Saving…" else "Close")
            }
        },
    )
}
