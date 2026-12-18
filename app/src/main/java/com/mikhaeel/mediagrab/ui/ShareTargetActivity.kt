package com.mikhaeel.mediagrab.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import com.mikhaeel.mediagrab.engine.DownloadSpec
import com.mikhaeel.mediagrab.engine.MediaInfo
import com.mikhaeel.mediagrab.engine.MediaMode
import com.mikhaeel.mediagrab.engine.YtDlpEngine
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

    // State rather than a val: this activity is singleTask, so a second share while the
    // sheet is open arrives through onNewIntent and must replace what is showing.
    private val urls = mutableStateOf<List<String>>(emptyList())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!acceptIntent(intent)) return

        setContent {
            MediaGrabTheme {
                val current by urls
                ShareSheet(
                    urls = current,
                    onDismiss = { finish() },
                    onChoose = { mode, info -> startDownloads(current, mode, info) },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptIntent(intent)
    }

    /** Loads the shared links into state; finishes with a toast when there are none. */
    private fun acceptIntent(intent: Intent?): Boolean {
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

    private fun startDownloads(urls: List<String>, mode: MediaMode, info: MediaInfo?) {
        urls.forEachIndexed { index, url ->
            // The probe only ran on the first link; the rest are enqueued without a floor,
            // and the engine's ladder still finds the best available for them.
            val probed = info?.takeIf { index == 0 }
            val spec = DownloadSpec(
                url = url,
                mode = mode,
                videoProfile = Settings.videoProfile.value,
                maxHeight = Settings.maxHeightOrNull(),
                audioFormat = Settings.audioFormat.value,
                embedSubtitles = Settings.embedSubtitles.value,
                expectedHeight = probed?.bestHeight,
            )
            Downloads.enqueue(
                this,
                spec,
                title = probed?.title ?: Urls.prettyHost(url),
                thumbnail = probed?.thumbnail,
            )
        }
        Toast.makeText(
            this,
            if (urls.size == 1) "Downloading..." else "Downloading ${urls.size} links...",
            Toast.LENGTH_SHORT,
        ).show()
        finish()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShareSheet(
    urls: List<String>,
    onDismiss: () -> Unit,
    onChoose: (MediaMode, MediaInfo?) -> Unit,
) {
    if (urls.isEmpty()) return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val first = urls.first()

    // Observed, not read via .value: a StateFlow read in composition does not recompose
    // when the setting changes, and Compose lint rightly flags it.
    val audioFormat by Settings.audioFormat.collectAsState()
    val maxHeightSetting by Settings.maxHeight.collectAsState()
    val cap = maxHeightSetting.takeIf { it > 0 }

    var info by remember(first) { mutableStateOf<MediaInfo?>(null) }
    var probing by remember(first) { mutableStateOf(true) }
    var probeError by remember(first) { mutableStateOf<String?>(null) }

    // A processId lets us kill the yt-dlp probe if the user decides before it finishes;
    // otherwise it would run to completion and compete with the real download.
    val probeId = remember(first) { "probe-${UUID.randomUUID()}" }
    LaunchedEffect(first) {
        YtDlpEngine.probe(context, first, processId = probeId)
            .onSuccess { info = it }
            .onFailure { probeError = it.message }
        probing = false
    }
    DisposableEffect(probeId) {
        onDispose { YtDlpEngine.cancel(probeId) }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
        ) {
            Preview(urls = urls, info = info, probing = probing, probeError = probeError)

            Spacer(Modifier.height(24.dp))

            val photoOnly = info?.isPhotoOnly == true
            // Age gates, private posts and deleted content are decided server-side against
            // the viewer's account or simply no longer exist. Say so plainly instead of
            // offering buttons that are guaranteed to fail.
            // The probe covers the first link only, so a wall applies to a single-link share;
            // with several links the others must still get their chance.
            val wall = !probing && urls.size == 1 && Failures.isHardWall(probeError)
            // An unsupported page is walled for video only: its pictures may still be reachable.
            val unsupported = wall && Failures.isUnsupported(probeError)

            when {
                wall -> Text(
                    text = Failures.userMessage(FailureKind.PERMANENT, probeError),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                photoOnly -> {
                    val count = info?.photoCount ?: 0
                    BigChoiceButton(
                        icon = Icons.Filled.Image,
                        label = if (count > 1) "Save $count photos" else "Save photo",
                        onClick = { onChoose(MediaMode.PHOTO, info) },
                    )
                }

                else -> Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    // The promise on the button must respect the user's resolution cap.
                    val offered = info?.bestHeight?.let { best -> cap?.let { minOf(best, it) } ?: best }
                    BigChoiceButton(
                        icon = Icons.Filled.Videocam,
                        label = "Video",
                        sublabel = offered?.let { "up to ${it}p" } ?: "best quality",
                        onClick = { onChoose(MediaMode.VIDEO, info) },
                        modifier = Modifier.weight(1f),
                    )
                    BigChoiceButton(
                        icon = Icons.Filled.MusicNote,
                        label = "Audio",
                        sublabel = audioFormat.extension.ifBlank { "original" }.uppercase(),
                        onClick = { onChoose(MediaMode.AUDIO, info) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Escape hatch, shown only when it can mean something: the probe found
                // pictures alongside video, the probe failed and pictures might still work, or
                // the site has no video extractor at all (Reddit picture posts land here).
                val hasPictures = info?.imageUrls?.isNotEmpty() == true
                val offerPhotos = unsupported || (!wall && !photoOnly && (hasPictures || probeError != null))
                when {
                    photoOnly && !wall -> TextButton(onClick = { onChoose(MediaMode.VIDEO, info) }) {
                        Text("Try as video instead")
                    }
                    offerPhotos -> TextButton(onClick = { onChoose(MediaMode.PHOTO, info) }) {
                        Text("Save pictures instead")
                    }
                    else -> Spacer(Modifier.width(1.dp))
                }
                TextButton(onClick = onDismiss) { Text(if (wall && !unsupported) "Close" else "Cancel") }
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
                    when {
                        probing -> append("Reading link...")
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
                Text(label, style = MaterialTheme.typography.titleMedium)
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
