package com.mikhaeel.mediagrab.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mikhaeel.mediagrab.core.DownloadHistory
import com.mikhaeel.mediagrab.core.Settings
import com.mikhaeel.mediagrab.download.Downloads
import com.mikhaeel.mediagrab.engine.AudioFormat
import com.mikhaeel.mediagrab.engine.DownloadSpec
import com.mikhaeel.mediagrab.engine.MediaInfo
import com.mikhaeel.mediagrab.engine.MediaMode
import com.mikhaeel.mediagrab.engine.PlaylistEntry
import com.mikhaeel.mediagrab.engine.SizeEstimator
import com.mikhaeel.mediagrab.engine.VideoProfile

/** Per-download quality choices taken from Settings or overridden on the share sheet. */
internal data class DownloadOptions(
    val videoProfile: VideoProfile,
    val maxHeight: Int?,
    val audioFormat: AudioFormat,
    val embedSubtitles: Boolean,
) {
    fun spec(
        url: String,
        mode: MediaMode,
        expectedHeight: Int? = null,
        playlistIndex: Int? = null,
        playlistSize: Int? = null,
    ): DownloadSpec = DownloadSpec(
        url = url,
        mode = mode,
        videoProfile = videoProfile,
        maxHeight = maxHeight,
        audioFormat = audioFormat,
        embedSubtitles = embedSubtitles,
        expectedHeight = expectedHeight,
        playlistIndex = playlistIndex,
        playlistSize = playlistSize,
    )

    companion object {
        fun fromSettings(): DownloadOptions = DownloadOptions(
            videoProfile = Settings.videoProfile.value,
            maxHeight = Settings.maxHeightOrNull(),
            audioFormat = Settings.audioFormat.value,
            embedSubtitles = Settings.embedSubtitles.value,
        )
    }
}

internal fun MediaMode.label(): String = when (this) {
    MediaMode.VIDEO -> "Video"
    MediaMode.AUDIO -> "Audio"
    MediaMode.PHOTO -> "Photos"
}

/**
 * Item picker shown before a playlist is queued. Already-saved and already-queued entries
 * are marked and left unselected by default (saved ones can be re-ticked deliberately;
 * queued ones are disabled because the queue already contains them). Supports individual
 * ticks, Select all / Clear and a numeric From/To range, and shows a live size estimate.
 */
@Composable
internal fun PlaylistPickerContent(
    playlist: MediaInfo,
    mode: MediaMode,
    options: DownloadOptions,
    onDismiss: () -> Unit,
    onConfirm: (List<PlaylistEntry>) -> Unit,
) {
    val entries = remember(playlist) { playlist.playlistEntries }
    val jobs by Downloads.jobs.collectAsState()
    val queuedUrls = remember(jobs, mode) {
        jobs.asSequence()
            .filter { it.isActive && it.spec.mode == mode }
            .map { it.spec.url }
            .toSet()
    }
    val savedUrls = remember(playlist, mode) {
        entries.asSequence()
            .map { it.url }
            .filter { DownloadHistory.isDownloaded(it, mode) }
            .toSet()
    }
    // Initialise once for this playlist/mode. Do NOT key on queuedUrls/jobs: unrelated queue
    // changes while the picker is open would reset the user's ticks and range selection.
    var selected by remember(playlist, mode) {
        mutableStateOf(
            entries.indices.filter { i ->
                val url = entries[i].url
                url !in queuedUrls && url !in savedUrls
            }.toSet()
        )
    }
    // ON by default: saved/queued entries start unchecked and saved ones are locked until
    // the user turns this off; queued entries are always locked (the queue dedups them).
    var skipSaved by remember(playlist, mode) { mutableStateOf(true) }
    var rangeFrom by remember(playlist) { mutableStateOf("") }
    var rangeTo by remember(playlist) { mutableStateOf("") }
    var rangeError by remember(playlist) { mutableStateOf<String?>(null) }

    // If an entry becomes queued while the picker is open, drop it from the selection
    // without disturbing everything else the user ticked.
    LaunchedEffect(queuedUrls) {
        val pruned = selected.filter { entries[it].url !in queuedUrls }.toSet()
        if (pruned.size != selected.size) selected = pruned
    }

    fun displayIndex(index: Int): Int =
        entries[index].index.takeIf { it > 0 } ?: (index + 1)

    fun selectable(index: Int, skip: Boolean): Boolean {
        val url = entries[index].url
        if (url in queuedUrls) return false
        if (skip && url in savedUrls) return false
        return true
    }

    val chosenEntries = selected.sorted().map { entries[it] }
    val estimate = SizeEstimator.estimatePlaylist(
        entries = chosenEntries,
        mode = mode,
        maxHeight = options.maxHeight,
        videoProfile = options.videoProfile,
        audioFormat = options.audioFormat,
    )
    val savedCount = entries.count { it.url in savedUrls }
    val queuedCount = entries.count { it.url in queuedUrls }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 16.dp),
    ) {
        Text(
            playlist.title.ifBlank { "Playlist" },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            buildString {
                append(mode.label()).append(" · ").append(entries.size).append(" items")
                if (savedCount > 0) append(" · ").append(savedCount).append(" saved")
                if (queuedCount > 0) append(" · ").append(queuedCount).append(" queued")
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (savedCount > 0 || queuedCount > 0) {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .toggleable(
                        value = skipSaved,
                        role = Role.Switch,
                        onValueChange = { skip ->
                            skipSaved = skip
                            // Keep the user's manual ticks; turning skip ON only drops the
                            // now-locked saved entries, turning it OFF unlocks them (Select
                            // all can tick everything in one tap).
                            selected = selected.filter { selectable(it, skip) }.toSet()
                        },
                    )
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Skip already downloaded/queued",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "$savedCount saved · $queuedCount queued",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                androidx.compose.material3.Switch(checked = skipSaved, onCheckedChange = null)
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "${selected.size} selected" + (estimate?.let { " · ~${SizeEstimator.formatBytes(it)}" } ?: ""),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row {
                TextButton(onClick = {
                    selected = entries.indices.filter { selectable(it, skipSaved) }.toSet()
                }) { Text("Select all") }
                TextButton(onClick = { selected = emptySet() }) { Text("Clear") }
            }
        }

        // Numeric range selection: useful for a 200-item playlist where ticking one by one
        // is painful. Positions are 1-based playlist positions.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = rangeFrom,
                onValueChange = { rangeFrom = it.filter(Char::isDigit).take(4); rangeError = null },
                label = { Text("From", maxLines = 1) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = rangeTo,
                onValueChange = { rangeTo = it.filter(Char::isDigit).take(4); rangeError = null },
                label = { Text("To", maxLines = 1) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = {
                val from = rangeFrom.toIntOrNull()
                val to = rangeTo.toIntOrNull()
                // Match the numbers shown on the rows: original playlist positions. This
                // matters for tracked "new items" (rows may show 11, 12) and playlists where
                // unreadable entries left gaps.
                val maxPosition = entries.indices.maxOfOrNull { displayIndex(it) } ?: entries.size
                if (from == null || to == null || from < 1 || to < from || from > maxPosition) {
                    rangeError = "Enter a valid range (1-$maxPosition)"
                } else {
                    val matched = entries.indices.filter { i ->
                        val pos = displayIndex(i)
                        pos in from..to && selectable(i, skipSaved)
                    }
                    if (matched.isEmpty()) {
                        rangeError = "No selectable items in positions $from-$to"
                    } else {
                        selected = matched.toSet()
                        rangeError = null
                    }
                }
            }) { Text("Select range") }
        }
        rangeError?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        Spacer(Modifier.height(6.dp))
        if (entries.isEmpty()) {
            Text("This playlist has no downloadable items.", style = MaterialTheme.typography.bodyMedium)
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 340.dp),
            ) {
                itemsIndexed(entries, key = { i, e -> "${e.url}#$i" }) { i, entry ->
                    val queued = entry.url in queuedUrls
                    val saved = entry.url in savedUrls
                    val checked = i in selected
                    val enabled = selectable(i, skipSaved)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .toggleable(
                                value = checked,
                                enabled = enabled,
                                role = Role.Checkbox,
                                onValueChange = { on ->
                                    selected = if (on) selected + i else selected - i
                                },
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            displayIndex(i).toString(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(28.dp),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                entry.title,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                color = if (!enabled) MaterialTheme.colorScheme.onSurfaceVariant
                                else MaterialTheme.colorScheme.onSurface,
                            )
                            val meta = buildList {
                                MediaInfo.formatDuration(entry.durationSeconds)?.let(::add)
                                if (saved) add("Saved")
                                if (queued) add("Queued")
                            }.joinToString(" · ")
                            if (meta.isNotEmpty()) {
                                Text(
                                    meta,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (saved || queued) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (savedCount > 0 || queuedCount > 0) {
            Spacer(Modifier.height(4.dp))
            Text(
                if (skipSaved) {
                    "Turn off \"Skip already downloaded/queued\" to download saved items again."
                } else {
                    "Saved items can be ticked to download them again; queued items stay locked."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss) { Text("Cancel") }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = { onConfirm(chosenEntries) },
                enabled = chosenEntries.isNotEmpty(),
            ) {
                Text(
                    if (chosenEntries.isEmpty()) "Download" else "Download ${chosenEntries.size}",
                )
            }
        }
    }
}

/** Sheet wrapper used from the home screen's paste flow. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaylistPickerSheet(
    playlist: MediaInfo,
    mode: MediaMode,
    options: DownloadOptions,
    onDismiss: () -> Unit,
    onConfirm: (List<PlaylistEntry>) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        PlaylistPickerContent(
            playlist = playlist,
            mode = mode,
            options = options,
            onDismiss = onDismiss,
            onConfirm = onConfirm,
        )
    }
}
