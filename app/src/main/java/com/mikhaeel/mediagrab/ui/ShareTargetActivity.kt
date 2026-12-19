package com.mikhaeel.mediagrab.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.mikhaeel.mediagrab.core.FailureKind
import com.mikhaeel.mediagrab.core.Failures
import com.mikhaeel.mediagrab.core.Settings
import com.mikhaeel.mediagrab.core.Urls
import com.mikhaeel.mediagrab.download.Downloads
import com.mikhaeel.mediagrab.engine.AudioFormat
import com.mikhaeel.mediagrab.engine.DownloadSpec
import com.mikhaeel.mediagrab.engine.MediaInfo
import com.mikhaeel.mediagrab.engine.MediaMode
import com.mikhaeel.mediagrab.engine.PlaylistEntry
import com.mikhaeel.mediagrab.engine.SizeEstimator
import com.mikhaeel.mediagrab.engine.VideoProfile
import com.mikhaeel.mediagrab.engine.YtDlpEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * The share-sheet entry point: the screen you see after tapping "share" in any app.
 *
 * Design rule here is that it must feel instant. The sheet renders and the Video/Audio
 * buttons are live before the metadata probe has finished, because the probe needs a full
 * yt-dlp round trip (several seconds on YouTube, where a JS challenge has to be solved).
 * Probe results only enrich what is already on screen - except when they prove the link
 * is a dead end, in which case the buttons give way to a plain explanation.
 */
class ShareTargetActivity : ComponentActivity() {

    private companion object {
        /**
         * Process-wide scope for the enqueue step. `startDownloads` keeps the sheet alive
         * with a "Starting..." state until this work finishes, so foreground-service start
         * still happens while the activity is in the foreground; the scope exists only so a
         * configuration change or finish cannot cancel an enqueue that already began.
         */
        val enqueueScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        /**
         * Process-wide so a recreated activity (or an old instance's completion) compares
         * against the same sequence number; bumped for every new share so an older enqueue
         * cannot close or toast over a newer sheet.
         */
        private var shareSerial = 0
    }

    // State rather than a val: this activity is singleTask, so a second share while the
    // sheet is open arrives through onNewIntent and must replace what is showing.
    private val urls = mutableStateOf<List<String>>(emptyList())
    /** True while a committed choice is being enqueued (follow-up playlist probe may run). */
    private val busy = mutableStateOf(false)
    /** The follow-up probe of the committed choice, cancelled if a newer share arrives. */
    @Volatile private var followUpProbeId: String? = null
    /** Playlist awaiting item selection before its entries are queued. */
    private val pendingPicker = mutableStateOf<PickerRequest?>(null)

    private data class PickerRequest(
        val url: String,
        val playlist: MediaInfo,
        val mode: MediaMode,
        val options: DownloadOptions,
    )

    private data class PlaylistChoice(
        val url: String,
        val playlist: MediaInfo,
        val entries: List<PlaylistEntry>,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!acceptIntent(intent)) return

        setContent {
            MediaGrabTheme {
                val current by urls
                val working by busy
                val picker = pendingPicker.value
                ShareSheet(
                    urls = current,
                    busy = working,
                    showSheet = picker == null,
                    onDismiss = { if (!working) finish() },
                    onChoose = { mode, info, options ->
                        // Live state, not the captured composition value: two taps in one frame
                        // must not launch two enqueues.
                        if (!busy.value) {
                            val first = current.firstOrNull()
                            val chosen = info
                            val playlistChoice = mode != MediaMode.PHOTO &&
                                chosen != null && chosen.isPlaylist && !chosen.isPhotoOnly &&
                                chosen.playlistEntries.isNotEmpty()
                            if (first != null && playlistChoice) {
                                pendingPicker.value = PickerRequest(first, chosen, mode, options)
                            } else {
                                startDownloads(current, mode, info, options)
                            }
                        }
                    },
                )
                if (picker != null && !working) {
                    PlaylistPickerSheet(
                        playlist = picker.playlist,
                        mode = picker.mode,
                        options = picker.options,
                        onDismiss = { pendingPicker.value = null },
                        onConfirm = { selected ->
                            pendingPicker.value = null
                            startDownloads(
                                urls = current,
                                mode = picker.mode,
                                info = picker.playlist,
                                options = picker.options,
                                playlistChoice = PlaylistChoice(picker.url, picker.playlist, selected),
                            )
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptIntent(intent)
    }

    override fun onDestroy() {
        followUpProbeId?.let { YtDlpEngine.cancel(it) }
        super.onDestroy()
    }

    /** Loads the shared links into state; finishes with a toast when there are none. */
    private fun acceptIntent(intent: Intent?): Boolean {
        // A new share supersedes whatever the sheet was showing, including an older enqueue
        // or its follow-up probe; bump the serial first so the old coroutine stays silent even
        // when this share turns out to have no link.
        shareSerial++
        busy.value = false
        pendingPicker.value = null
        followUpProbeId?.let { YtDlpEngine.cancel(it) }
        followUpProbeId = null
        val found = extractUrls(intent)
        if (found.isEmpty()) {
            Toast.makeText(this, "No link found in that share", Toast.LENGTH_SHORT).show()
            finish()
            return false
        }
        urls.value = found
        return true
    }

    private fun extractUrls(intent: Intent?): List<String> {
        if (intent == null) return emptyList()
        val candidates = buildList {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let(::add)
            intent.getStringExtra(Intent.EXTRA_SUBJECT)?.let(::add)
            intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.let(::add)
            intent.dataString?.let(::add)
            // CharSequence, not String: a SEND_MULTIPLE sender may put SpannableStrings in
            // the list, and getStringArrayListExtra would throw a ClassCastException.
            intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)?.forEach { add(it.toString()) }
        }
        return candidates.flatMap { Urls.extractAll(it) }.distinct()
    }

    private fun startDownloads(
        urls: List<String>,
        mode: MediaMode,
        info: MediaInfo?,
        options: DownloadOptions,
        playlistChoice: PlaylistChoice? = null,
    ) {
        // Guard on the live state: a double tap before recomposition must not enqueue twice.
        if (busy.value) return
        // Keep the sheet on screen, but swap its buttons for a "Starting..." state until
        // the enqueue is done. That blocks a second tap, blocks swipe/back dismissal, and
        // keeps the app in the foreground while a follow-up probe runs - so the foreground
        // service is started while Android still permits it. The work itself runs on the
        // process-wide scope; if this activity goes away anyway, the enqueue still finishes.
        val app = applicationContext
        val serial = shareSerial
        busy.value = true
        // The sheet only probed the first link. A pure-playlist link later in the share, or
        // a pure-playlist URL whose first probe failed transiently, is probed here so it
        // still becomes a proper per-entry playlist. Falling through to the single-job path
        // with a playlist URL would let yt-dlp expand the whole list inside one job: no
        // ordering prefix, no per-entry retry/failure isolation and no grouped card.
        enqueueScope.launch {
            var singles = 0
            var playlistItems = 0
            var playlistSkipped = 0
            var unreadPlaylists = 0

            fun singleSpec(url: String, probed: MediaInfo?, singleMode: MediaMode) =
                options.spec(url, singleMode, expectedHeight = probed?.bestHeight)

            suspend fun addPlaylist(url: String, playlist: MediaInfo) {
                val choice = playlistChoice?.takeIf { it.url == url }
                val entries = choice?.entries ?: playlist.playlistEntries
                // Queue persistence and tracked-playlist JSON are file writes: keep them off
                // the main thread so a large playlist cannot jank the sheet animation.
                val result = withContext(Dispatchers.IO) {
                    Downloads.enqueuePlaylist(
                        context = app,
                        baseSpec = options.spec(url, mode),
                        playlistTitle = playlist.title,
                        thumbnail = playlist.thumbnail,
                        entries = entries,
                        playlistUrl = url,
                        // The picker already excluded saved entries by default; a saved item the
                        // user deliberately ticked should be downloaded again. Unpicked playlists
                        // (follow-up probes, multi-link shares) keep the automatic skip.
                        skipAlreadyDownloaded = choice == null,
                        trackedEntryUrls = playlist.playlistEntries.map { it.url },
                        playlistTotal = playlist.playlistEntries.size,
                    )
                }
                playlistItems += result.added
                playlistSkipped += result.skipped
            }

            urls.forEachIndexed { index, url ->
                val probed = info?.takeIf { index == 0 }
                // PHOTO is a single post-level job (e.g. "Save pictures instead" on a mixed
                // carousel): it must not be expanded into one photo job per playlist entry.
                val playlist = probed?.takeIf {
                    mode != MediaMode.PHOTO && it.isPlaylist && !it.isPhotoOnly &&
                        it.playlistEntries.isNotEmpty()
                }
                if (playlist != null) {
                    addPlaylist(url, playlist)
                    return@forEachIndexed
                }
                if (probed == null && Urls.looksLikePurePlaylist(url)) {
                    // A pure-playlist URL always resolves to a list, so it must never become
                    // one plain job (yt-dlp would expand the whole list inside it). Re-probe
                    // now that the choice is committed. In PHOTO mode only a probe that
                    // actually found pictures may be enqueued - never one thumbnail per
                    // playlist entry.
                    val probeId = "shareprobe-${UUID.randomUUID()}"
                    followUpProbeId = probeId
                    val retry = YtDlpEngine.probe(app, url, processId = probeId).getOrNull()
                    if (followUpProbeId == probeId) followUpProbeId = null
                    // A newer share superseded this one while the probe ran (the probe was
                    // cancelled in acceptIntent, or finished just before it): stop silently
                    // instead of enqueuing the old link or toasting over the new sheet.
                    if (serial != shareSerial || isDestroyed) return@launch
                    if (mode != MediaMode.PHOTO) {
                        val retryPlaylist = retry?.takeIf {
                            it.isPlaylist && !it.isPhotoOnly && it.playlistEntries.isNotEmpty()
                        }
                        if (retryPlaylist != null) addPlaylist(url, retryPlaylist) else unreadPlaylists++
                    } else {
                        val photoOnly = retry?.takeIf { it.isPhotoOnly }
                        if (photoOnly != null && photoOnly.imageUrls.isNotEmpty()) {
                            withContext(Dispatchers.IO) {
                                Downloads.enqueue(
                                    app,
                                    singleSpec(url, photoOnly, MediaMode.PHOTO),
                                    title = photoOnly.title.ifBlank { Urls.prettyHost(url) },
                                    thumbnail = photoOnly.thumbnail,
                                )
                            }
                            singles++
                        } else {
                            unreadPlaylists++
                        }
                    }
                    return@forEachIndexed
                }
                // Unprobed single links are enqueued without a floor; the engine's ladder
                // still finds the best available for them.
                withContext(Dispatchers.IO) {
                    Downloads.enqueue(
                        app,
                        singleSpec(url, probed, mode),
                        title = probed?.title ?: Urls.prettyHost(url),
                        thumbnail = probed?.thumbnail,
                    )
                }
                singles++
            }
            val message = when {
                playlistItems > 0 && singles == 0 && playlistSkipped == 0 && unreadPlaylists == 0 ->
                    "Downloading playlist ($playlistItems items)..."
                playlistItems > 0 && singles == 0 && unreadPlaylists == 0 ->
                    "Downloading playlist ($playlistItems new, $playlistSkipped already saved/queued)..."
                playlistItems > 0 && singles == 0 && unreadPlaylists > 0 ->
                    "Downloading playlist ($playlistItems items) · couldn't read another playlist"
                playlistItems > 0 && singles > 0 && unreadPlaylists > 0 ->
                    "Downloading playlist ($playlistItems items) and $singles more · couldn't read a playlist"
                playlistItems > 0 ->
                    "Downloading playlist ($playlistItems items) and $singles more..."
                singles > 0 && unreadPlaylists > 0 ->
                    "Downloading $singles links · couldn't read a playlist"
                unreadPlaylists > 0 && playlistSkipped > 0 ->
                    "Items already saved/queued · couldn't read another playlist"
                unreadPlaylists > 0 ->
                    "Couldn't read that playlist. Check your connection and try again."
                playlistSkipped > 0 ->
                    "Those playlist items are already saved or queued"
                singles == 1 -> "Downloading..."
                else -> "Downloading $singles links..."
            }
            // If a newer share replaced this one while the probe ran, do not close or toast
            // over it; the serial was bumped in acceptIntent.
            if (serial == shareSerial) {
                Toast.makeText(
                    app,
                    message,
                    if (unreadPlaylists > 0) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
                ).show()
                busy.value = false
                if (!isFinishing && !isDestroyed) finish()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ShareSheet(
    urls: List<String>,
    busy: Boolean,
    showSheet: Boolean = true,
    onDismiss: () -> Unit,
    onChoose: (MediaMode, MediaInfo?, DownloadOptions) -> Unit,
) {
    if (urls.isEmpty()) return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val first = urls.first()

    // Observed, not read via .value: a StateFlow read in composition does not recompose
    // when the setting changes, and Compose lint rightly flags it.
    val audioFormatSetting by Settings.audioFormat.collectAsState()
    val maxHeightSetting by Settings.maxHeight.collectAsState()
    val videoProfileSetting by Settings.videoProfile.collectAsState()
    val embedSubtitles by Settings.embedSubtitles.collectAsState()

    // Per-share overrides: the user can pick a different quality/format for this download
    // without changing the global Settings. Initialised from Settings each time the sheet
    // opens for a new link.
    // Key on the whole URL list, not just the first link: onNewIntent can replace [u1] with
    // [u1, u2] in this singleTask activity, and remember(first) would keep the old state.
    var chosenAudioFormat by remember(urls) { mutableStateOf(audioFormatSetting) }
    var chosenMaxHeight by remember(urls) { mutableStateOf(maxHeightSetting) }
    var chosenVideoProfile by remember(urls) { mutableStateOf(videoProfileSetting) }
    val options = DownloadOptions(
        videoProfile = chosenVideoProfile,
        maxHeight = chosenMaxHeight.takeIf { it > 0 },
        audioFormat = chosenAudioFormat,
        embedSubtitles = embedSubtitles,
    )
    val cap = options.maxHeight

    var info by remember(urls) { mutableStateOf<MediaInfo?>(null) }
    var probing by remember(urls) { mutableStateOf(true) }
    var probeError by remember(urls) { mutableStateOf<String?>(null) }

    // A processId lets us kill the yt-dlp probe if the user decides before it finishes;
    // otherwise it would run to completion and compete with the real download.
    val probeId = remember(urls) { "probe-${UUID.randomUUID()}" }
    LaunchedEffect(urls) {
        YtDlpEngine.probe(context, first, processId = probeId)
            .onSuccess { info = it }
            .onFailure { probeError = it.message }
        probing = false
    }

    // A watch?v=...&list=... link carries one video and a playlist. The probe above returns
    // the single video (the historical behaviour), so probe the playlist separately, in
    // parallel, and offer downloading the whole list as an extra choice.
    val wantPlaylistProbe = remember(urls) { urls.size == 1 && Urls.isVideoInPlaylist(first) }
    var playlistInfo by remember(urls) { mutableStateOf<MediaInfo?>(null) }
    var playlistProbing by remember(urls) { mutableStateOf(wantPlaylistProbe) }
    val playlistProbeId = remember(urls) { "probepl-${UUID.randomUUID()}" }
    LaunchedEffect(urls, wantPlaylistProbe) {
        if (!wantPlaylistProbe) return@LaunchedEffect
        YtDlpEngine.probe(context, first, processId = playlistProbeId, forcePlaylist = true)
            .onSuccess { result ->
                if (result.isPlaylist && result.playlistEntries.isNotEmpty()) playlistInfo = result
            }
        playlistProbing = false
    }

    DisposableEffect(probeId, playlistProbeId, wantPlaylistProbe) {
        onDispose {
            YtDlpEngine.cancel(probeId)
            if (wantPlaylistProbe) YtDlpEngine.cancel(playlistProbeId)
        }
    }

    val photoOnly = info?.isPhotoOnly == true
    val primaryPlaylist = info?.takeIf {
        it.isPlaylist && !it.isPhotoOnly && it.playlistEntries.isNotEmpty()
    }
    val extraPlaylist = playlistInfo?.takeIf {
        it.isPlaylist && !it.isPhotoOnly && it.playlistEntries.isNotEmpty()
    }
    val awaitingPlaylist = probing && Urls.looksLikePurePlaylist(first)
    // Age gates, private posts and deleted content are decided server-side against the
    // viewer's account or simply no longer exist. Say so plainly instead of offering
    // buttons that are guaranteed to fail. The probe covers the first link only, so a wall
    // applies to a single-link share.
    val mainWall = !probing && urls.size == 1 && primaryPlaylist == null && !photoOnly &&
        Failures.isHardWall(probeError)
    // An unsupported page is walled for video only: its pictures may still be reachable.
    val unsupported = mainWall && Failures.isUnsupported(probeError)

    // While a committed choice is being enqueued the sheet must stay up: dismiss gestures
    // and back are ignored until the enqueue finished and the activity finishes itself.
    // When the playlist item picker is open we hide this sheet (the composable stays in
    // composition so probe results are not lost) instead of stacking two ModalBottomSheets.
    if (showSheet) {
    ModalBottomSheet(onDismissRequest = { if (!busy) onDismiss() }, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
        ) {
            Preview(urls = urls, info = info, probing = probing, probeError = probeError)

            if (!busy && !mainWall && !photoOnly && !awaitingPlaylist) {
                Spacer(Modifier.height(14.dp))
                QuickQualityPicker(
                    options = options,
                    onChange = { updated ->
                        chosenAudioFormat = updated.audioFormat
                        chosenMaxHeight = updated.maxHeight ?: 0
                        chosenVideoProfile = updated.videoProfile
                    },
                )
            }

            Spacer(Modifier.height(18.dp))

            when {
                busy -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "Starting download...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                awaitingPlaylist -> Text(
                    text = "Reading playlist...",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                mainWall -> Text(
                    text = Failures.userMessage(FailureKind.PERMANENT, probeError),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                photoOnly -> {
                    val count = info?.photoCount ?: 0
                    BigChoiceButton(
                        icon = Icons.Filled.Image,
                        label = if (count > 1) "Save $count photos" else "Save photo",
                        onClick = { onChoose(MediaMode.PHOTO, info, options) },
                    )
                }

                primaryPlaylist != null -> Column {
                    val count = primaryPlaylist.playlistEntries.size
                    val videoEst = SizeEstimator.estimatePlaylist(
                        primaryPlaylist.playlistEntries, MediaMode.VIDEO,
                        options.maxHeight, options.videoProfile, options.audioFormat,
                    )
                    val audioEst = SizeEstimator.estimatePlaylist(
                        primaryPlaylist.playlistEntries, MediaMode.AUDIO,
                        options.maxHeight, options.videoProfile, options.audioFormat,
                    )
                    Text(
                        "Choose items next · ${count} items",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        BigChoiceButton(
                            icon = Icons.Filled.Videocam,
                            label = "Video",
                            sublabel = buildString {
                                append("$count items")
                                videoEst?.let { append(" · ~${SizeEstimator.formatBytes(it)}") }
                            },
                            onClick = { onChoose(MediaMode.VIDEO, primaryPlaylist, options) },
                            modifier = Modifier.weight(1f),
                        )
                        BigChoiceButton(
                            icon = Icons.Filled.MusicNote,
                            label = "Audio",
                            sublabel = buildString {
                                append("$count items")
                                audioEst?.let { append(" · ~${SizeEstimator.formatBytes(it)}") }
                            },
                            onClick = { onChoose(MediaMode.AUDIO, primaryPlaylist, options) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                else -> Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    // The promise on the button must respect the chosen resolution cap.
                    val offered = info?.bestHeight?.let { best -> cap?.let { minOf(best, it) } ?: best }
                    val videoEst = info?.let {
                        SizeEstimator.estimate(
                            MediaMode.VIDEO, it.durationSeconds, it.bestHeight, cap,
                            options.videoProfile, options.audioFormat, it.approxVideoBytes,
                        )
                    }
                    val audioEst = info?.let {
                        SizeEstimator.estimate(
                            MediaMode.AUDIO, it.durationSeconds, it.bestHeight, cap,
                            options.videoProfile, options.audioFormat, it.approxAudioBytes,
                        )
                    }
                    BigChoiceButton(
                        icon = Icons.Filled.Videocam,
                        label = "Video",
                        sublabel = listOfNotNull(
                            offered?.let { "up to ${it}p" } ?: "best quality",
                            videoEst?.let { "~${SizeEstimator.formatBytes(it)}" },
                        ).joinToString(" · "),
                        onClick = { onChoose(MediaMode.VIDEO, info, options) },
                        modifier = Modifier.weight(1f),
                    )
                    BigChoiceButton(
                        icon = Icons.Filled.MusicNote,
                        label = "Audio",
                        sublabel = listOfNotNull(
                            options.audioFormat.extension.ifBlank { "original" }.uppercase(),
                            audioEst?.let { "~${SizeEstimator.formatBytes(it)}" },
                        ).joinToString(" · "),
                        onClick = { onChoose(MediaMode.AUDIO, info, options) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            if (busy) {
                // The choice is committed; the button area is replaced by "Starting download...".
            } else if (extraPlaylist != null && primaryPlaylist == null && !photoOnly && !awaitingPlaylist) {
                Spacer(Modifier.height(16.dp))
                PlaylistOptionCard(
                    playlist = extraPlaylist,
                    options = options,
                    onChoose = onChoose,
                )
            } else if (wantPlaylistProbe && playlistProbing && !probing) {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Checking for a playlist...",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (!busy) {
                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Escape hatch, shown only when it can mean something: the probe found
                    // pictures alongside video, the probe failed and pictures might still work
                    // on an ordinary page, or the site has no video extractor at all (Reddit
                    // picture posts land here). A playlist-like link is excluded unless the
                    // probe actually found pictures: "Save pictures instead" on an unreadable
                    // playlist would otherwise ask yt-dlp to save every entry's thumbnail.
                    val playlistLike = Urls.looksLikePurePlaylist(first) || Urls.isVideoInPlaylist(first)
                    val hasPictures = info?.imageUrls?.isNotEmpty() == true
                    // A mixed image-host carousel can arrive as a playlist that also has video
                    // formats; keep the photo option when the probe actually saw pictures.
                    val offerPhotos = (!playlistLike && unsupported) ||
                        (!mainWall && !photoOnly && (primaryPlaylist == null || hasPictures) &&
                            (hasPictures || (probeError != null && !playlistLike)))
                    when {
                        photoOnly && !mainWall -> TextButton(onClick = {
                            onChoose(MediaMode.VIDEO, info, options)
                        }) {
                            Text("Try as video instead")
                        }
                        offerPhotos -> TextButton(onClick = {
                            onChoose(MediaMode.PHOTO, info, options)
                        }) {
                            Text("Save pictures instead")
                        }
                        else -> Spacer(Modifier.width(1.dp))
                    }
                    TextButton(onClick = onDismiss) { Text(if (mainWall && !unsupported) "Close" else "Cancel") }
                }
            }
        }
    }
    }
}

/** Compact per-share quality/format overrides, without touching global Settings. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickQualityPicker(
    options: DownloadOptions,
    onChange: (DownloadOptions) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            "Video quality",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(0 to "Best", 2160 to "4K", 1080 to "1080p", 720 to "720p").forEach { (value, label) ->
                FilterChip(
                    selected = (options.maxHeight ?: 0) == value,
                    onClick = { onChange(options.copy(maxHeight = value.takeIf { it > 0 })) },
                    label = { Text(label) },
                )
            }
            FilterChip(
                selected = options.videoProfile == VideoProfile.COMPATIBLE,
                onClick = {
                    onChange(
                        options.copy(
                            videoProfile = if (options.videoProfile == VideoProfile.COMPATIBLE) {
                                VideoProfile.BEST
                            } else {
                                VideoProfile.COMPATIBLE
                            },
                        )
                    )
                },
                label = { Text("H.264") },
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Audio format",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AudioFormat.entries.forEach { format ->
                FilterChip(
                    selected = options.audioFormat == format,
                    onClick = { onChange(options.copy(audioFormat = format)) },
                    label = {
                        Text(
                            when (format) {
                                AudioFormat.M4A_BEST -> "M4A"
                                AudioFormat.MP3_320 -> "MP3 320"
                                AudioFormat.ORIGINAL -> "Original"
                            }
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun PlaylistOptionCard(
    playlist: MediaInfo,
    options: DownloadOptions,
    onChoose: (MediaMode, MediaInfo?, DownloadOptions) -> Unit,
) {
    val count = playlist.playlistEntries.size
    val videoEst = SizeEstimator.estimatePlaylist(
        playlist.playlistEntries, MediaMode.VIDEO,
        options.maxHeight, options.videoProfile, options.audioFormat,
    )
    val audioEst = SizeEstimator.estimatePlaylist(
        playlist.playlistEntries, MediaMode.AUDIO,
        options.maxHeight, options.videoProfile, options.audioFormat,
    )
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(
                "Or download the whole playlist",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                buildString {
                    append(playlist.title)
                    append(" · $count items")
                    playlist.playlistDurationLabel?.let { append(" · ").append(it) }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val estimates = listOfNotNull(
                videoEst?.let { "Video ~${SizeEstimator.formatBytes(it)}" },
                audioEst?.let { "Audio ~${SizeEstimator.formatBytes(it)}" },
            ).joinToString(" · ")
            if (estimates.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    estimates,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { onChoose(MediaMode.VIDEO, playlist, options) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(options.maxHeight?.let { "Video ≤${it}p" } ?: "Video", maxLines = 1)
                }
                OutlinedButton(
                    onClick = { onChoose(MediaMode.AUDIO, playlist, options) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        "Audio ${options.audioFormat.extension.ifBlank { "orig" }.uppercase()}",
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun Preview(
    urls: List<String>,
    info: MediaInfo?,
    probing: Boolean,
    probeError: String?,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        val thumb = info?.thumbnail
        if (thumb != null) {
            AsyncImage(
                model = thumb,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(width = 96.dp, height = 64.dp)
                    .clip(RoundedCornerShape(10.dp)),
            )
            Spacer(Modifier.width(14.dp))
        }

        Column(Modifier.weight(1f)) {
            Text(
                text = info?.title ?: Urls.prettyHost(urls.first()),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = buildString {
                    val playlist = info?.takeIf {
                        it.isPlaylist && !it.isPhotoOnly && it.playlistEntries.isNotEmpty()
                    }
                    when {
                        probing -> append("Reading link...")
                        playlist != null -> {
                            playlist.uploader?.let { append(it).append(" · ") }
                            append("Playlist · ${playlist.playlistEntries.size} items")
                            playlist.playlistDurationLabel?.let { append(" · ").append(it) }
                        }
                        Failures.isAgeGate(probeError) -> append("Age-restricted")
                        Failures.isUnsupported(probeError) -> append("No video found")
                        Failures.isHardWall(probeError) -> append("Not available")
                        probeError != null -> append("Couldn't read details - you can still try")
                        else -> {
                            info?.uploader?.let { append(it) }
                            info?.durationLabel?.let {
                                if (isNotEmpty()) append(" · ")
                                append(it)
                            }
                            info?.bestHeight?.let {
                                if (isNotEmpty()) append(" · ")
                                append("${it}p")
                            }
                            if (isEmpty()) append(Urls.prettyHost(urls.first()))
                        }
                    }
                    if (urls.size > 1) append("  (+${urls.size - 1} more links)")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        AnimatedVisibility(visible = probing) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
        }
    }
}

@Composable
private fun BigChoiceButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    sublabel: String? = null,
) {
    Button(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .height(72.dp),
        shape = RoundedCornerShape(18.dp),
        contentPadding = ButtonDefaults.ContentPadding,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null)
            Spacer(Modifier.width(10.dp))
            Column {
                Text(label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (sublabel != null) {
                    Text(
                        sublabel,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
