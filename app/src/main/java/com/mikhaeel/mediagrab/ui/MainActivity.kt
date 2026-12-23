package com.mikhaeel.mediagrab.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.net.toUri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil.compose.AsyncImage
import com.mikhaeel.mediagrab.BuildConfig
import com.mikhaeel.mediagrab.core.CheckedOutput
import com.mikhaeel.mediagrab.core.Cookies
import com.mikhaeel.mediagrab.core.Diagnostics
import com.mikhaeel.mediagrab.core.EngineChannel
import com.mikhaeel.mediagrab.core.FailureKind
import com.mikhaeel.mediagrab.core.Failures
import com.mikhaeel.mediagrab.core.JsRuntime
import com.mikhaeel.mediagrab.core.MediaStoreWriter
import com.mikhaeel.mediagrab.core.Settings
import com.mikhaeel.mediagrab.core.TrackedPlaylist
import com.mikhaeel.mediagrab.core.TrackedPlaylists
import com.mikhaeel.mediagrab.core.Urls
import com.mikhaeel.mediagrab.download.DownloadJob
import com.mikhaeel.mediagrab.download.Downloads
import com.mikhaeel.mediagrab.download.JobStatus
import com.mikhaeel.mediagrab.engine.AudioFormat
import com.mikhaeel.mediagrab.engine.DownloadSpec
import com.mikhaeel.mediagrab.engine.MediaInfo
import com.mikhaeel.mediagrab.engine.MediaMode
import com.mikhaeel.mediagrab.engine.PlaylistEntry
import com.mikhaeel.mediagrab.engine.VideoProfile
import com.mikhaeel.mediagrab.engine.YtDlpEngine
import com.mikhaeel.mediagrab.update.AppUpdater
import com.mikhaeel.mediagrab.update.UpdateInstallActivity
import com.mikhaeel.mediagrab.update.UpdateState
import com.mikhaeel.mediagrab.update.UpdateWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MediaGrabTheme { HomeScreen() } }
        // Auto-prompt only while this activity is actually in the foreground: a download that
        // finishes in the background is picked up by onResume / the next RESUMED replay.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    AppUpdater.state.collect { state ->
                        if (state is UpdateState.ReadyToInstall) maybePromptPendingInstall(this@MainActivity)
                    }
                }
                launch {
                    // A waiting update is not prompted while a media download is active; as
                    // soon as the queue goes idle in the foreground, offer it again.
                    Downloads.jobs.collect { jobs ->
                        if (jobs.none { it.isActive }) maybePromptPendingInstall(this@MainActivity)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // If Android's daily background limit parked the queue, opening the app is the
        // recovery path: restart the service for anything still waiting.
        Downloads.resumeIfNeeded(this)
        // Check GitHub if the throttle allows, so bringing the app to the foreground picks up
        // fresh releases; a downloaded, verified update gets the install prompt on open.
        UpdateWorker.checkNowIfDue(this)
        maybePromptPendingInstall(this)
    }
}

/**
 * A manual "Check for updates now" runs from a scope that outlives the Settings sheet, so
 * dismissing the sheet mid-download neither cancels the check nor loses its progress.
 */
private object UpdateChecker {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val checking = MutableStateFlow(false)

    fun start(context: Context) {
        if (!checking.compareAndSet(expect = false, update = true)) return
        val app = context.applicationContext
        scope.launch {
            try {
                AppUpdater.checkAndDownload(app)
            } finally {
                checking.value = false
            }
        }
    }
}

/**
 * Pops Android's install confirmation for a verified update that is waiting on disk. Runs at
 * most once per version, and never on top of an active media download. If the one-time
 * "Install unknown apps" grant is still missing, opens that system page once instead; coming
 * back from it re-enters this function through onResume and starts the installer.
 */
private fun maybePromptPendingInstall(context: Context) {
    val ready = AppUpdater.state.value as? UpdateState.ReadyToInstall ?: return
    if (Settings.promptedUpdateCode == ready.versionCode) return
    if (Downloads.jobs.value.any { it.isActive }) return
    if (!context.packageManager.canRequestPackageInstalls()) {
        if (Settings.permissionPromptedCode == ready.versionCode) return
        runCatching {
            context.startActivity(
                Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${context.packageName}".toUri(),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onSuccess {
            // Only mark as prompted once the settings page actually opened, so a blocked
            // launch is retried on the next resume instead of silently disappearing.
            Settings.permissionPromptedCode = ready.versionCode
        }
        return
    }
    runCatching {
        context.startActivity(
            Intent(context, UpdateInstallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.onSuccess {
        Settings.promptedUpdateCode = ready.versionCode
    }
}

/**
 * Runs an engine update from a scope that outlives the Settings sheet, so dismissing the
 * sheet mid-update neither cancels the work nor loses its result, and a double-tap cannot
 * start two updates at once.
 */
private object EngineUpdater {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val updating = MutableStateFlow(false)
    val status = MutableStateFlow<String?>(null)

    fun start(context: Context) {
        if (!updating.compareAndSet(expect = false, update = true)) return
        status.value = "Updating..."
        val app = context.applicationContext
        scope.launch {
            Downloads.updateEngine(app)
                .onSuccess {
                    // A manual update counts for the daily throttle too.
                    Settings.lastEngineUpdate = System.currentTimeMillis()
                    status.value = "Updated: $it"
                }
                .onFailure { status.value = "Update failed: ${it.message}" }
            updating.value = false
        }
    }
}

private data class PendingPicker(
    val url: String,
    val playlist: MediaInfo,
    val mode: MediaMode,
    val options: DownloadOptions,
)

private data class TrackedNewItems(
    val tracked: TrackedPlaylist,
    val current: MediaInfo,
    val fresh: List<PlaylistEntry>,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val jobs by Downloads.jobs.collectAsState()
    val paused by Downloads.paused.collectAsState()
    val tracked by TrackedPlaylists.playlists.collectAsState()
    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var expandedPlaylists by remember { mutableStateOf(setOf<String>()) }
    var pendingPicker by remember { mutableStateOf<PendingPicker?>(null) }
    var newItems by remember { mutableStateOf<TrackedNewItems?>(null) }
    var checkingTrackedId by remember { mutableStateOf<String?>(null) }
    val rows = remember(jobs, expandedPlaylists) { buildHomeRows(jobs, expandedPlaylists) }

    // Downloads run in a foreground service; without this permission on Android 13+ the
    // progress notification is silently suppressed. Asked once, ever; the battery prompt is
    // chained behind the answer so two system dialogs never stack on first launch.
    val notifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { requestBatteryExemptionOnce(context) }

    LaunchedEffect(Unit) {
        val needsAsk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !Settings.askedNotifications &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (needsAsk) {
            Settings.askedNotifications = true
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestBatteryExemptionOnce(context)
        }
    }

    fun start(mode: MediaMode) {
        val link = Urls.extractFirst(url) ?: return
        scope.launch {
            busy = true
            var openedPicker = false
            probeAndEnqueue(context, link, mode) { playlist ->
                openedPicker = true
                newItems = null
                pendingPicker = PendingPicker(
                    url = link,
                    playlist = playlist,
                    mode = mode,
                    options = DownloadOptions.fromSettings(),
                )
            }
            busy = false
            if (!openedPicker) url = ""
        }
    }

    fun checkTracked(trackedPlaylist: TrackedPlaylist) {
        if (checkingTrackedId != null) return
        checkingTrackedId = trackedPlaylist.id
        scope.launch {
            try {
                val result = YtDlpEngine.probe(context, trackedPlaylist.url, forcePlaylist = true)
                // The user may have removed (or re-added) this tracked playlist while the
                // probe ran; never resurrect state or show a picker for a removed item.
                val stillTracked = TrackedPlaylists.find(trackedPlaylist.url, trackedPlaylist.mode)
                    ?.id == trackedPlaylist.id
                if (!stillTracked) {
                    Toast.makeText(context, "Playlist is no longer tracked", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val info = result.getOrNull()
                if (info == null || !info.isPlaylist || info.playlistEntries.isEmpty()) {
                    val message = result.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                        ?: "No items found in this playlist"
                    withContext(Dispatchers.IO) {
                        TrackedPlaylists.updateChecked(context, trackedPlaylist.id, error = message)
                    }
                    Toast.makeText(context, "Couldn't check playlist", Toast.LENGTH_SHORT).show()
                } else {
                    val currentUrls = info.playlistEntries.map { it.url }
                    val known = TrackedPlaylists.find(trackedPlaylist.url, trackedPlaylist.mode)?.knownUrls
                        ?: trackedPlaylist.knownUrls
                    val fresh = info.playlistEntries.filter { it.url !in known }
                    if (fresh.isEmpty()) {
                        withContext(Dispatchers.IO) {
                            TrackedPlaylists.updateChecked(
                                context, trackedPlaylist.id,
                                error = null,
                                currentEntryUrls = currentUrls,
                                updateKnown = true,
                                title = info.title,
                                thumbnail = info.thumbnail,
                                itemCount = info.playlistEntries.size,
                            )
                        }
                        Toast.makeText(context, "No new items in ${info.title}", Toast.LENGTH_SHORT).show()
                    } else {
                        withContext(Dispatchers.IO) {
                            TrackedPlaylists.updateChecked(
                                context, trackedPlaylist.id,
                                error = null,
                                title = info.title,
                                thumbnail = info.thumbnail,
                                itemCount = info.playlistEntries.size,
                            )
                        }
                        // Only one ModalBottomSheet at a time; do not close a paste-link
                        // picker the user opened while this check was running. Known URLs
                        // are untouched, so the fresh items are offered again on next check.
                        if (pendingPicker != null) {
                            Toast.makeText(
                                context,
                                "Found ${fresh.size} new item(s) — check again after closing this picker",
                                Toast.LENGTH_LONG,
                            ).show()
                        } else {
                            newItems = TrackedNewItems(trackedPlaylist, info, fresh)
                        }
                    }
                }
            } finally {
                if (checkingTrackedId == trackedPlaylist.id) checkingTrackedId = null
            }
        }
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("MediaGrab") },
                actions = {
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Filled.Settings, contentDescription = "Settings")
                    }
                },
            )
        }
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
        ) {
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Paste a link") },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { start(MediaMode.VIDEO) }),
                trailingIcon = {
                    IconButton(onClick = { readClipboard(context)?.let { url = it } }) {
                        Icon(Icons.Filled.ContentPaste, contentDescription = "Paste from clipboard")
                    }
                },
            )

            Spacer(Modifier.height(10.dp))

            val canStart = !busy && Urls.extractFirst(url) != null
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = { start(MediaMode.VIDEO) },
                    enabled = canStart,
                    modifier = Modifier.weight(1f),
                ) {
                    if (busy) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Filled.Videocam, contentDescription = null)
                    }
                    Spacer(Modifier.width(8.dp))
                    Text("Video")
                }
                OutlinedButton(
                    onClick = { start(MediaMode.AUDIO) },
                    enabled = canStart,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.MusicNote, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Audio")
                }
            }

            Spacer(Modifier.height(16.dp))

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                if (tracked.isNotEmpty()) {
                    item(key = "tracked_header") {
                        Text("Tracked playlists", style = MaterialTheme.typography.titleMedium)
                    }
                    items(tracked, key = { "tracked:${it.id}" }) { item ->
                        TrackedPlaylistCard(
                            tracked = item,
                            checking = checkingTrackedId == item.id,
                            checkBusy = checkingTrackedId != null,
                            onCheck = { checkTracked(item) },
                            onRemove = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        TrackedPlaylists.remove(context, item.id)
                                    }
                                }
                            },
                        )
                    }
                    item(key = "tracked_gap") { Spacer(Modifier.height(4.dp)) }
                }
                if (jobs.isEmpty()) {
                    item(key = "empty") { EmptyState() }
                } else {
                    item(key = "downloads_header") {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Downloads",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f),
                            )
                            if (jobs.any { it.isActive }) {
                                TextButton(onClick = {
                                    if (paused) Downloads.resumeAll(context) else Downloads.pauseAll(context)
                                }) { Text(if (paused) "Resume all" else "Pause all") }
                            }
                            TextButton(onClick = { Downloads.clearFinished() }) { Text("Clear finished") }
                        }
                    }
                    items(rows, key = { it.key }) { row ->
                        when (row) {
                            is HomeRow.Single -> JobCard(row.job)
                            is HomeRow.Entry -> JobCard(row.job)
                            is HomeRow.PlaylistHeader -> PlaylistCard(
                                jobs = row.jobs,
                                expanded = row.playlistId in expandedPlaylists,
                                onToggle = {
                                    expandedPlaylists = if (row.playlistId in expandedPlaylists) {
                                        expandedPlaylists - row.playlistId
                                    } else {
                                        expandedPlaylists + row.playlistId
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSettings) {
        SettingsSheet(onDismiss = { showSettings = false })
    }

    pendingPicker?.let { request ->
        PlaylistPickerSheet(
            playlist = request.playlist,
            mode = request.mode,
            options = request.options,
            onDismiss = { pendingPicker = null },
            onConfirm = { selected ->
                pendingPicker = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        Downloads.enqueuePlaylist(
                            context = context,
                            baseSpec = request.options.spec(request.url, request.mode),
                            playlistTitle = request.playlist.title,
                            thumbnail = request.playlist.thumbnail,
                            entries = selected,
                            playlistUrl = request.url,
                            // The picker already excluded saved/queued items by default; an
                            // explicitly ticked saved item is intentionally downloaded again.
                            skipAlreadyDownloaded = false,
                            trackedEntryUrls = request.playlist.playlistEntries.map { it.url },
                            playlistTotal = request.playlist.playlistEntries.size,
                        )
                    }
                    val message = when {
                        result.added > 0 && result.skipped > 0 ->
                            "Downloading playlist (${result.added} new, ${result.skipped} already queued)..."
                        result.added > 0 -> "Downloading playlist (${result.added} items)..."
                        else -> "Those playlist items are already in the queue"
                    }
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                    url = ""
                }
            },
        )
    }

    newItems?.let { pending ->
        val preview = remember(pending) {
            pending.current.copy(
                title = pending.current.title.ifBlank { pending.tracked.title },
                playlistEntries = pending.fresh,
            )
        }
        val options = remember(pending) {
            DownloadOptions(
                videoProfile = pending.tracked.videoProfile,
                maxHeight = pending.tracked.maxHeight,
                audioFormat = pending.tracked.audioFormat,
                embedSubtitles = pending.tracked.embedSubtitles,
            )
        }
        PlaylistPickerSheet(
            playlist = preview,
            mode = pending.tracked.mode,
            options = options,
            onDismiss = { newItems = null },
            onConfirm = { selected ->
                newItems = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        Downloads.enqueuePlaylist(
                            context = context,
                            baseSpec = options.spec(pending.tracked.url, pending.tracked.mode),
                            playlistTitle = pending.current.title.ifBlank { pending.tracked.title },
                            thumbnail = pending.current.thumbnail,
                            entries = selected,
                            playlistUrl = pending.tracked.url,
                            skipAlreadyDownloaded = false,
                            // Known URLs are updated explicitly below with only the items the
                            // user chose, so unselected new items are still offered next check.
                            track = false,
                            playlistTotal = pending.current.playlistEntries.size,
                        )
                    }
                    withContext(Dispatchers.IO) {
                        val latest = TrackedPlaylists.find(pending.tracked.url, pending.tracked.mode)
                        val baseKnown = latest?.knownUrls ?: pending.tracked.knownUrls
                        TrackedPlaylists.updateChecked(
                            context, pending.tracked.id,
                            error = null,
                            currentEntryUrls = baseKnown + selected.map { it.url },
                            updateKnown = true,
                            title = pending.current.title,
                            thumbnail = pending.current.thumbnail,
                            itemCount = pending.current.playlistEntries.size,
                        )
                    }
                    val message = when {
                        result.added > 0 && result.skipped > 0 ->
                            "Downloading ${result.added} new items (${result.skipped} already queued)..."
                        result.added > 0 -> "Downloading ${result.added} new items..."
                        else -> "Those items are already in the queue"
                    }
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
}

@Composable
private fun EmptyState() {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Nothing downloading", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text(
            "Share any link to MediaGrab, or paste one above.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private sealed interface HomeRow {
    val key: String

    data class Single(val job: DownloadJob) : HomeRow {
        override val key: String get() = job.id
    }

    data class PlaylistHeader(val playlistId: String, val jobs: List<DownloadJob>) : HomeRow {
        override val key: String get() = "playlist:$playlistId"
    }

    data class Entry(val job: DownloadJob) : HomeRow {
        override val key: String get() = job.id
    }
}

/**
 * Flattens the job list into home-screen rows: single jobs stay as cards, playlist entries
 * collapse under one [HomeRow.PlaylistHeader] until the user expands that playlist. Keeping
 * expanded entries as top-level rows (instead of nesting a Column inside one item) keeps a
 * 500-item playlist lazily rendered.
 */
private fun buildHomeRows(jobs: List<DownloadJob>, expanded: Set<String>): List<HomeRow> {
    val ordered = jobs.asReversed()
    val groups = ordered.filter { it.playlistId != null }.groupBy { it.playlistId!! }
    val seen = mutableSetOf<String>()
    val rows = ArrayList<HomeRow>(ordered.size)
    for (job in ordered) {
        val playlistId = job.playlistId
        if (playlistId == null) {
            rows += HomeRow.Single(job)
            continue
        }
        if (!seen.add(playlistId)) continue
        val groupJobs = groups[playlistId].orEmpty().sortedBy { it.playlistIndex }
        rows += HomeRow.PlaylistHeader(playlistId, groupJobs)
        if (playlistId in expanded) groupJobs.forEach { rows += HomeRow.Entry(it) }
    }
    return rows
}

@Composable
private fun RetryButton(
    label: String,
    needsCheck: Boolean,
    unconfirmed: String? = null,
    retry: (Boolean) -> Unit,
) {
    var confirm by remember(needsCheck, unconfirmed) { mutableStateOf(false) }
    IconButton(onClick = { if (needsCheck || unconfirmed != null) confirm = true else retry(false) }) {
        Icon(Icons.Filled.Refresh, contentDescription = label)
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(if (unconfirmed == null) "Check saved files and retry?" else "Check the folder first") },
            text = {
                Text(buildString {
                    if (unconfirmed != null) {
                        append("Saving “$unconfirmed” was interrupted. It may already exist. ")
                        append("Check the original folder. Cancel if you found the file or are unsure.\n\n")
                    }
                    append("Retry fetches the set again and reads previous saves to check their size and SHA-256. ")
                    append("Cloud folders may use mobile data. Matching files stay in place. ")
                    append("New files go to your current save folder.")
                })
            },
            confirmButton = {
                TextButton(onClick = { confirm = false; retry(true) }) {
                    Text(if (unconfirmed == null) "Check and retry" else "File missing. Retry")
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PlaylistCard(
    jobs: List<DownloadJob>,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val context = LocalContext.current
    val playlistId = jobs.firstOrNull()?.playlistId ?: return
    val title = jobs.firstOrNull()?.playlistTitle ?: "Playlist"
    val total = jobs.size
    val completed = jobs.count { it.status == JobStatus.COMPLETED }
    val failed = jobs.count { it.status == JobStatus.FAILED }
    val retryable = jobs.filter { it.canRetry && it.unconfirmedOutput == null }
    val cancelled = jobs.count { it.status == JobStatus.CANCELLED }
    val active = jobs.filter { it.isActive }
    val lead = active.firstOrNull()
    val savedUris = jobs.flatMap { it.outputUris }
    val allTerminal = active.isEmpty()
    val allFailed = allTerminal && completed == 0 && failed > 0
    val overall = (jobs.sumOf { job ->
        when {
            job.status == JobStatus.COMPLETED -> 100.0
            job.isActive -> job.progress.toDouble()
            else -> 0.0
        }
    } / total).toFloat()
    val firstError = jobs.firstOrNull { it.status == JobStatus.FAILED }?.error
    val thumb = jobs.firstNotNullOfOrNull { it.thumbnail }

    val secondary = if (allTerminal) {
        buildList {
            add("$completed of $total saved")
            if (failed > 0) add("$failed failed")
            if (cancelled > 0) add("$cancelled cancelled")
        }.joinToString(" · ")
    } else if (lead != null) {
        val index = lead.playlistIndex.coerceAtLeast(1)
        "$completed of $total saved · item $index: ${lead.statusLine}"
    } else {
        "$completed of $total saved"
    }
    val textColor = if (allFailed) MaterialTheme.colorScheme.onErrorContainer
    else MaterialTheme.colorScheme.onSurfaceVariant

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (allFailed) MaterialTheme.colorScheme.errorContainer
            else MaterialTheme.colorScheme.surfaceVariant
        ),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                thumb?.let { url ->
                    AsyncImage(
                        model = url,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(width = 64.dp, height = 44.dp)
                            .clip(RoundedCornerShape(8.dp)),
                    )
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.AutoMirrored.Filled.PlaylistPlay,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            "Playlist · $total items",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        secondary,
                        style = MaterialTheme.typography.bodySmall,
                        color = textColor,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (allTerminal && failed > 0 && firstError != null) {
                        Text(
                            firstError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                // Same left-to-right safety rule as JobCard: destructive Remove sits to the
                // left of Retry, so a spot that was Cancel a moment ago never turns into
                // "remove the whole playlist" under a second tap.
                IconButton(onClick = onToggle) {
                    Icon(
                        if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = if (expanded) "Hide items" else "Show items",
                    )
                }
                if (!allTerminal) {
                    IconButton(onClick = { Downloads.cancelPlaylist(playlistId) }) {
                        Icon(Icons.Filled.Close, contentDescription = "Cancel playlist")
                    }
                } else {
                    IconButton(onClick = { Downloads.removePlaylist(playlistId) }) {
                        Icon(Icons.Outlined.Delete, contentDescription = "Remove playlist")
                    }
                }
                if (retryable.isNotEmpty()) {
                    RetryButton("Retry failed items", retryable.any { it.outputUris.isNotEmpty() }) {
                        Downloads.retryFailedPlaylist(context, playlistId, verifySaved = it)
                    }
                }
            }

            if (jobs.any { it.canRetry && it.unconfirmedOutput != null }) {
                Text("Show items to review interrupted saves individually.", style = MaterialTheme.typography.bodySmall)
            }
            if (!allTerminal) {
                Spacer(Modifier.height(8.dp))
                if (overall > 0f) {
                    LinearProgressIndicator(
                        progress = { overall / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Row {
                    TextButton(onClick = { Downloads.move(jobs.first().id, up = true) }) {
                        Icon(Icons.Filled.KeyboardArrowUp, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("Move up")
                    }
                    TextButton(onClick = { Downloads.move(jobs.first().id, up = false) }) {
                        Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("Move down")
                    }
                }
            }

            if (completed > 0 && savedUris.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Row {
                    TextButton(onClick = { openMedia(context, savedUris.first()) }) { Text("Open") }
                    TextButton(onClick = { shareMedia(context, savedUris) }) { Text("Share all") }
                }
            }
        }
    }
}

@Composable
private fun TrackedPlaylistCard(
    tracked: TrackedPlaylist,
    checking: Boolean,
    checkBusy: Boolean,
    onCheck: () -> Unit,
    onRemove: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                tracked.thumbnail?.let { thumb ->
                    AsyncImage(
                        model = thumb,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(width = 64.dp, height = 44.dp)
                            .clip(RoundedCornerShape(8.dp)),
                    )
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.AutoMirrored.Filled.PlaylistPlay,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            "Tracked · ${tracked.mode.label()}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        tracked.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "${tracked.itemCount} items · checked ${formatRelativeTime(tracked.lastCheckedAt)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    tracked.lastError?.let { error ->
                        Text(
                            error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                IconButton(onClick = onRemove) {
                    Icon(Icons.Outlined.Delete, contentDescription = "Stop tracking playlist")
                }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = onCheck, enabled = !checkBusy) {
                if (checking) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Checking...")
                } else {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Check for new items")
                }
            }
        }
    }
}

private fun formatRelativeTime(timestamp: Long, now: Long = System.currentTimeMillis()): String {
    if (timestamp <= 0L) return "never"
    val diff = (now - timestamp).coerceAtLeast(0L)
    return when {
        diff < 60_000L -> "just now"
        diff < 3_600_000L -> "${diff / 60_000L}m ago"
        diff < 86_400_000L -> "${diff / 3_600_000L}h ago"
        else -> "${diff / 86_400_000L}d ago"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JobCard(job: DownloadJob) {
    val context = LocalContext.current
    var showLog by remember { mutableStateOf(false) }
    val failed = job.status == JobStatus.FAILED

    // A live countdown for a backing-off job, instead of a frozen "Retrying in 8m 0s".
    // Ticks once a second only while there is a deadline to count down to.
    var now by remember(job.id) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(job.id, job.resumeAt) {
        while (job.resumeAt > System.currentTimeMillis()) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
        now = System.currentTimeMillis()
    }

    val secondary = when {
        failed -> job.error ?: job.statusLine
        job.status == JobStatus.WAITING && job.resumeAt > now ->
            "Retrying in ${formatSeconds((job.resumeAt - now) / 1000)}"
        job.status == JobStatus.COMPLETED && job.outputUris.isNotEmpty() -> {
            val requested = CheckedOutput.displayLabel(job.outputNames.firstOrNull())
            val label = if (requested != null) "Requested name: $requested" else "Saved name unconfirmed"
            label + if (job.outputUris.size > 1) "  (+${job.outputUris.size - 1} more)" else ""
        }
        else -> job.statusLine
    }
    val textColor = if (failed) MaterialTheme.colorScheme.onErrorContainer
    else MaterialTheme.colorScheme.onSurfaceVariant

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (failed) MaterialTheme.colorScheme.errorContainer
            else MaterialTheme.colorScheme.surfaceVariant
        ),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                job.thumbnail?.let { thumb ->
                    AsyncImage(
                        model = thumb,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(width = 64.dp, height = 44.dp)
                            .clip(RoundedCornerShape(8.dp)),
                    )
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        job.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        secondary,
                        style = MaterialTheme.typography.bodySmall,
                        color = textColor,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // A completed job that lost some of its files says so on its own line
                    // rather than replacing the success message.
                    if (job.status == JobStatus.COMPLETED && job.error != null) {
                        Text(
                            job.error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                // Cancel cannot interrupt the MediaStore copy, so do not offer it there.
                if (job.isActive && job.status != JobStatus.SAVING) {
                    IconButton(onClick = { Downloads.cancel(job.id) }) {
                        Icon(Icons.Filled.Close, contentDescription = "Cancel")
                    }
                }
                // Every finished card can be dismissed on its own. A failure that retrying
                // cannot fix (a deleted or age-gated post) must not need "Clear finished".
                // Remove sits left of Retry with its own icon, so the spot where Cancel was a
                // moment ago never turns into "delete this card" under a second tap.
                if (job.isTerminal) {
                    IconButton(onClick = { Downloads.remove(job.id) }) {
                        Icon(Icons.Outlined.Delete, contentDescription = "Remove")
                    }
                }
                if (job.canRetry) {
                    RetryButton("Retry", job.outputUris.isNotEmpty(), job.unconfirmedOutput) {
                        Downloads.retry(context, job.id, verifySaved = it, checkedOutput = job.unconfirmedOutput)
                    }
                }
            }

            if (job.status == JobStatus.RUNNING || job.status == JobStatus.SAVING) {
                Spacer(Modifier.height(8.dp))
                if (job.progress > 0f) {
                    LinearProgressIndicator(
                        progress = { job.progress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            // Reorder controls apply to whole queue rows. A playlist entry inside an
            // expanded playlist moves with its playlist from the playlist card instead.
            if (job.isActive && job.playlistId == null) {
                Row {
                    TextButton(onClick = { Downloads.move(job.id, up = true) }) {
                        Icon(Icons.Filled.KeyboardArrowUp, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("Move up")
                    }
                    TextButton(onClick = { Downloads.move(job.id, up = false) }) {
                        Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("Move down")
                    }
                }
            }

            if (job.isTerminal && job.outputUris.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                if (job.canRetry) {
                    Text(
                        "Retry verifies earlier saves before writing missing files. Keep this card for recovery.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                FlowRow {
                    TextButton(onClick = { openMedia(context, job.outputUris.first()) }) { Text("Open") }
                    TextButton(onClick = { shareMedia(context, job.outputUris) }) { Text("Share") }
                    FileCheckButton(job)
                }
            }

            if (job.log.isNotEmpty()) {
                TextButton(onClick = { showLog = !showLog }) {
                    Text(if (showLog) "Hide log" else "Show log")
                }
                AnimatedVisibility(visible = showLog) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            job.log.joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SettingsSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val audioFormat by Settings.audioFormat.collectAsState()
    val videoProfile by Settings.videoProfile.collectAsState()
    val maxHeight by Settings.maxHeight.collectAsState()
    val embedSubs by Settings.embedSubtitles.collectAsState()
    val autoUpdate by Settings.autoUpdateEngine.collectAsState()
    val channel by Settings.engineChannel.collectAsState()
    val updating by EngineUpdater.updating.collectAsState()
    val engineStatus by EngineUpdater.status.collectAsState()
    val wifiOnly by Settings.wifiOnly.collectAsState()
    val outputTreeUri by Settings.outputTreeUri.collectAsState()
    val outputFolderLabel by Settings.outputFolderLabel.collectAsState()
    var cookiesLabel by remember { mutableStateOf(Cookies.label(context)) }
    var cookiesError by remember { mutableStateOf<String?>(null) }

    // Both reads do I/O (the JS-runtime check executes a process); never in composition.
    val engineInfo by produceState("Checking engine...") {
        value = withContext(Dispatchers.IO) {
            "yt-dlp ${YtDlpEngine.engineVersion(context) ?: "not ready"}\n" +
                "JavaScript runtime: ${JsRuntime.describe(context)}"
        }
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            if (MediaStoreWriter.takeTreePermission(context, uri)) {
                val label = MediaStoreWriter.describeTree(context, uri)
                val old = Settings.outputTreeUri.value
                if (old != null && old != uri.toString()) {
                    MediaStoreWriter.releaseTreePermission(context, old)
                }
                Settings.setOutputFolder(uri.toString(), label)
                Diagnostics.event("Settings", "custom save folder set: $label")
                Toast.makeText(context, "Saving to $label", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "Couldn't keep access to that folder", Toast.LENGTH_LONG).show()
            }
        }
    }

    val cookiePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                // Up to 5 MB of SAF read + validation + temp file + fsync: never on main.
                val imported = withContext(Dispatchers.IO) {
                    runCatching {
                        val input = context.contentResolver.openInputStream(uri)
                            ?: error("Couldn't open the selected file")
                        input.use { stream -> Cookies.import(context, stream).getOrThrow() }
                    }
                }
                imported.onSuccess { count ->
                    cookiesLabel = Cookies.label(context)
                    cookiesError = null
                    Diagnostics.event("Settings", "cookies imported ($count cookies)")
                    Toast.makeText(context, "Imported $count cookies", Toast.LENGTH_SHORT).show()
                }.onFailure { e ->
                    cookiesLabel = Cookies.label(context)
                    cookiesError = e.message ?: "Couldn't import that cookies file"
                    Toast.makeText(context, cookiesError, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val diagnosticsSaver = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val saved = withContext(Dispatchers.IO) {
                    runCatching {
                        val engine = "yt-dlp ${YtDlpEngine.engineVersion(context) ?: "not ready"}\n" +
                            "JavaScript runtime: ${JsRuntime.describe(context)}"
                        val report = Diagnostics.buildReport(context, Downloads.jobs.value, extra = "Engine:\n$engine")
                        context.contentResolver.openOutputStream(uri, "w")?.use {
                            it.write(report.toByteArray(Charsets.UTF_8))
                        } ?: error("Couldn't open the selected file")
                    }
                }
                Toast.makeText(
                    context,
                    if (saved.isSuccess) "Diagnostics saved"
                    else "Couldn't save diagnostics: ${saved.exceptionOrNull()?.message}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    fun close() {
        scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 620.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp)
        ) {
            Text("Settings", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(16.dp))

            Text("Audio format", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AudioFormat.entries.forEach { format ->
                    FilterChip(
                        selected = audioFormat == format,
                        onClick = { Settings.setAudioFormat(format) },
                        label = {
                            Text(
                                when (format) {
                                    AudioFormat.M4A_BEST -> "M4A (best)"
                                    AudioFormat.MP3_320 -> "MP3 320"
                                    AudioFormat.ORIGINAL -> "Original"
                                }
                            )
                        },
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                when (audioFormat) {
                    AudioFormat.M4A_BEST ->
                        "Keeps the original AAC stream untouched, so nothing is re-encoded. Plays in cars and on every speaker."
                    AudioFormat.MP3_320 ->
                        "Maximum compatibility with old hardware, but re-encodes lossy audio again - slightly worse than M4A."
                    AudioFormat.ORIGINAL ->
                        "Highest possible fidelity (usually Opus). Will not play on many car stereos."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(20.dp))
            Text("Video quality", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = videoProfile == VideoProfile.BEST,
                    onClick = { Settings.setVideoProfile(VideoProfile.BEST) },
                    label = { Text("Best available") },
                )
                FilterChip(
                    selected = videoProfile == VideoProfile.COMPATIBLE,
                    onClick = { Settings.setVideoProfile(VideoProfile.COMPATIBLE) },
                    label = { Text("Universal H.264") },
                )
            }

            Spacer(Modifier.height(12.dp))
            Text("Resolution cap", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(6.dp))
            // FlowRow: four chips would clip in a plain Row on a 360 dp screen.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to "No limit", 2160 to "4K", 1080 to "1080p", 720 to "720p").forEach { (value, label) ->
                    FilterChip(
                        selected = maxHeight == value,
                        onClick = { Settings.setMaxHeight(value) },
                        label = { Text(label) },
                    )
                }
            }

            Spacer(Modifier.height(20.dp))
            SettingToggle("Embed subtitles", embedSubs) { Settings.setEmbedSubtitles(it) }
            SettingToggle("Auto-update the download engine daily", autoUpdate) {
                Settings.setAutoUpdateEngine(it)
            }

            Spacer(Modifier.height(20.dp))
            Text("Network & data", style = MaterialTheme.typography.titleSmall)
            SettingToggle("Download only on Wi-Fi (unmetered)", wifiOnly) { enabled ->
                Settings.setWifiOnly(enabled)
                if (enabled) Downloads.enforceNetworkPolicy()
                Diagnostics.event("Settings", "wifi-only=$enabled")
            }
            Text(
                "Metered mobile data is never used. Running transfers pause and resume automatically when unmetered Wi-Fi returns.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(20.dp))
            Text("Save location", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            Text(
                outputFolderLabel?.let { "Custom folder: $it" }
                    ?: "Default: MediaGrab in Movies, Music and Pictures",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { folderPicker.launch(null) }) {
                    Text(if (outputTreeUri == null) "Choose folder..." else "Change folder...")
                }
                if (outputTreeUri != null) {
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = {
                        val old = Settings.outputTreeUri.value
                        Settings.setOutputFolder(null, null)
                        if (old != null) MediaStoreWriter.releaseTreePermission(context, old)
                        Diagnostics.event("Settings", "custom save folder cleared")
                    }) { Text("Reset to default") }
                }
            }
            Text(
                "Playlist entries are saved in a subfolder named after the playlist.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(20.dp))
            Text("Account cookies (optional)", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            Text(
                cookiesLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            cookiesError?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { cookiePicker.launch(arrayOf("*/*")) }) {
                    Text(if (cookiesLabel.startsWith("No cookies")) "Import cookies.txt" else "Replace cookies.txt")
                }
                if (!cookiesLabel.startsWith("No cookies")) {
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = {
                        Cookies.clear(context)
                        cookiesLabel = Cookies.label(context)
                        cookiesError = null
                        Diagnostics.event("Settings", "cookies removed")
                        Toast.makeText(context, "Cookies removed", Toast.LENGTH_SHORT).show()
                    }) { Text("Remove cookies") }
                }
            }
            Text(
                "Optional Netscape-format cookies.txt exported from a browser where you are signed in. Lets yt-dlp reach age-restricted or private posts you can already view. Stored privately inside the app, excluded from backups, and never logged.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(12.dp))
            Text("Engine updates", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EngineChannel.entries.forEach { option ->
                    FilterChip(
                        selected = channel == option,
                        onClick = {
                            if (channel != option) {
                                Settings.setEngineChannel(option)
                                // Take effect now, not at the next cold start.
                                EngineUpdater.start(context)
                            }
                        },
                        label = { Text(if (option == EngineChannel.NIGHTLY) "Nightly" else "Stable") },
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                when (channel) {
                    EngineChannel.NIGHTLY ->
                        "Recommended. When a site changes, the fix arrives in days instead of weeks."
                    EngineChannel.STABLE ->
                        "Only tested releases. A broken site can stay broken for weeks."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(20.dp))
            Text("Engine", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            Text(
                engineInfo,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            engineStatus?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = { EngineUpdater.start(context) },
                enabled = !updating,
            ) {
                if (updating) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (updating) "Updating..." else "Update engine now")
            }

            Spacer(Modifier.height(20.dp))
            AppUpdatesSection()

            Spacer(Modifier.height(20.dp))
            Text("Diagnostics", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            Text(
                "Export versions, settings, queue status, recent errors and crash logs. Links are redacted. Review the report for private titles before sharing.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = {
                diagnosticsSaver.launch("mediagrab-diagnostics-${System.currentTimeMillis()}.txt")
            }) { Text("Export diagnostics...") }

            Spacer(Modifier.height(16.dp))
            TextButton(onClick = { close() }) { Text("Done") }
        }
    }
}

/**
 * Self-update controls: toggles the background GitHub check, shows what it is doing, and
 * offers a manual check / install. A manual check survives closing this sheet (UpdateChecker).
 */
@Composable
private fun AppUpdatesSection() {
    val context = LocalContext.current
    val autoUpdateApp by Settings.autoUpdateApp.collectAsState()
    val updateState by AppUpdater.state.collectAsState()
    val checking by UpdateChecker.checking.collectAsState()

    Text("App updates", style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(4.dp))
    Text(
        "Version ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))
    SettingToggle("Auto-update app from GitHub", autoUpdateApp) { enabled ->
        Settings.setAutoUpdateApp(enabled)
        if (enabled) UpdateWorker.checkNow(context)
    }
    Spacer(Modifier.height(4.dp))
    Text(
        AppUpdater.describe(updateState),
        style = MaterialTheme.typography.bodySmall,
        color = if (updateState is UpdateState.Failed) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(6.dp))
    val working = checking || updateState is UpdateState.Checking || updateState is UpdateState.Downloading
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = { UpdateChecker.start(context) },
            enabled = !working && AppUpdater.isConfigured,
        ) {
            if (working) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
            }
            Text(if (working) "Checking..." else "Check for updates now")
        }
        // Keep the install button after a cancelled/failed attempt while the verified APK
        // is still on disk, so the user can retry without waiting for the next check.
        if (updateState is UpdateState.ReadyToInstall ||
            (updateState is UpdateState.Failed && AppUpdater.hasPendingApk())
        ) {
            OutlinedButton(
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(context, UpdateInstallActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            ) { Text("Install update") }
        }
    }
}

/** A labelled switch whose whole row toggles, and which TalkBack reads as one control. */
@Composable
private fun SettingToggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
}

// ---------------------------------------------------------------- helpers

/**
 * The paste path gets the same probe as the share sheet. Without it the engine has no idea
 * what resolution to expect and cannot tell a 360p downgrade from a 360p-only video, so a
 * low-resolution link would fail five strict rungs before the permissive one succeeded.
 */
private suspend fun probeAndEnqueue(
    context: Context,
    url: String,
    mode: MediaMode,
    onPlaylist: (MediaInfo) -> Unit = {},
) {
    val probe = YtDlpEngine.probe(context, url)
    val info = probe.getOrNull()
    val error = probe.exceptionOrNull()?.message

    if (info == null && Failures.isHardWall(error)) {
        Toast.makeText(context, Failures.userMessage(FailureKind.PERMANENT, error), Toast.LENGTH_LONG).show()
        return
    }

    // A pure-playlist URL that could not be read must not fall through to the single-job
    // path: yt-dlp ignores --no-playlist on those URLs and would expand the whole list in
    // one job, losing per-entry ordering, retries and failure isolation. Surface the probe
    // failure instead (transient errors leave the link intact for another try).
    if (info == null && Urls.looksLikePurePlaylist(url)) {
        Toast.makeText(
            context,
            "Couldn't read this playlist. Check your connection and try again.",
            Toast.LENGTH_LONG,
        ).show()
        return
    }

    // A pasted playlist link opens the item picker (saved/queued entries pre-skipped).
    if (info != null && info.isPlaylist && !info.isPhotoOnly && info.playlistEntries.isNotEmpty()) {
        onPlaylist(info)
        return
    }

    val effectiveMode = if (mode == MediaMode.VIDEO && info?.isPhotoOnly == true) MediaMode.PHOTO else mode
    Downloads.enqueue(
        context,
        DownloadSpec(
            url = url,
            mode = effectiveMode,
            videoProfile = Settings.videoProfile.value,
            maxHeight = Settings.maxHeightOrNull(),
            audioFormat = Settings.audioFormat.value,
            embedSubtitles = Settings.embedSubtitles.value,
            expectedHeight = info?.bestHeight,
        ),
        title = info?.title ?: Urls.prettyHost(url),
        thumbnail = info?.thumbnail,
    )
}

private fun readClipboard(context: Context): String? {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val text = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
    return Urls.extractFirst(text)
}

private fun openMedia(context: Context, uri: Uri) {
    try {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "No app can open this file", Toast.LENGTH_SHORT).show()
    }
}

/** Shares every produced file - a carousel is several pictures, not just the first. */
private fun shareMedia(context: Context, uris: List<Uri>) {
    if (uris.isEmpty()) return
    val intent = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).apply {
            type = context.contentResolver.getType(uris.first()) ?: "*/*"
            putExtra(Intent.EXTRA_STREAM, uris.first())
        }
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
    }.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    try {
        context.startActivity(Intent.createChooser(intent, "Share"))
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "No app can share this file", Toast.LENGTH_SHORT).show()
    }
}

private fun formatSeconds(seconds: Long): String = when {
    seconds >= 3600 -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
    seconds >= 60 -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds.coerceAtLeast(0)}s"
}

/**
 * One UI is unusually aggressive about killing background work, so a long 4K download can be
 * terminated with the screen off even with a foreground service running. Asking once for a
 * battery exemption is the difference between reliable and flaky on Samsung hardware.
 *
 * Asked exactly once, ever - if the user declines, that is their answer.
 */
private fun requestBatteryExemptionOnce(context: Context) {
    if (Settings.askedBatteryExemption) return
    val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
    if (power.isIgnoringBatteryOptimizations(context.packageName)) return
    Settings.askedBatteryExemption = true
    runCatching {
        context.startActivity(
            Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData("package:${context.packageName}".toUri())
        )
    }
}
