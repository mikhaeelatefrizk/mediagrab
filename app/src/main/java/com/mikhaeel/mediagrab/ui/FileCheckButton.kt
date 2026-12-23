package com.mikhaeel.mediagrab.ui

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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mikhaeel.mediagrab.core.FileCheck
import com.mikhaeel.mediagrab.core.SaveIntegrity
import com.mikhaeel.mediagrab.download.DownloadJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Composable
internal fun FileCheckButton(job: DownloadJob) {
    var open by remember(job.id) { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text("File checks") }
    if (!open) return

    val resolver = LocalContext.current.contentResolver
    // The provider can rename a file and a retry can reorder destinations.
    // A result belongs to the checked URI and receipt, never to a list position.
    val results = remember(job.id, job.outputUris, job.receipts) { mutableStateMapOf<String, FileCheck>() }
    var checking by remember(job.id, job.outputUris, job.receipts) { mutableStateOf(false) }
    if (checking) {
        // Leaving the dialog cancels the effect. Keep only one open stream at a time.
        LaunchedEffect(job.id, job.outputUris, job.receipts) {
            for (uri in job.outputUris) {
                results[uri.toString()] = withContext(Dispatchers.IO) {
                    SaveIntegrity.check(
                        receipt = job.receipts[uri.toString()],
                        open = { resolver.openInputStream(uri) },
                        checkCancellation = { ensureActive() },
                    )
                }
            }
            checking = false
        }
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Saved file checks") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                item {
                    Text(
                        if (job.receipts.isEmpty()) {
                            "No original checksums are available for this download."
                        } else {
                            "Compare the saved files with the bytes MediaGrab sent to storage. " +
                                "A match cannot establish authenticity. Cloud folders may use mobile data."
                        },
                    )
                }
                items(job.outputUris.size) { i ->
                    val key = job.outputUris[i].toString()
                    val receipt = job.receipts[key]
                    HorizontalDivider()
                    Text("File ${i + 1} · ${job.outputNames.getOrNull(i).orEmpty()}")
                    if (receipt != null) {
                        Text("${receipt.bytes} bytes · SHA-256 at save")
                        SelectionContainer {
                            Text(receipt.sha256, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Text(
                        when (results[key]) {
                            FileCheck.MATCH -> "Matched at last check"
                            FileCheck.DIFFERENT -> "Different content or size"
                            FileCheck.UNAVAILABLE -> "Could not read the file. Check its location and permissions."
                            FileCheck.NO_RECEIPT -> "Original checksum unavailable"
                            null -> if (receipt == null) "Original checksum unavailable" else "Not checked"
                        },
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        },
        confirmButton = {
            if (job.receipts.isNotEmpty()) {
                TextButton(
                    enabled = !checking,
                    onClick = { results.clear(); checking = true },
                ) {
                    Text(if (checking) "Checking ${results.size}/${job.outputUris.size}" else "Check now")
                }
            }
        },
        dismissButton = { TextButton(onClick = { open = false }) { Text(if (checking) "Stop" else "Close") } },
    )
}
