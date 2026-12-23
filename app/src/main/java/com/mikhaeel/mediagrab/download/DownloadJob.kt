package com.mikhaeel.mediagrab.download

import android.net.Uri
import com.mikhaeel.mediagrab.core.FileReceipt
import com.mikhaeel.mediagrab.engine.DownloadSpec

enum class JobStatus {
    QUEUED,
    RUNNING,
    /** Parked: offline, backing off, or paused by Android's background limit. Not a failure. */
    WAITING,
    SAVING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

data class DownloadJob(
    val id: String,
    val spec: DownloadSpec,
    val title: String,
    val thumbnail: String? = null,
    val status: JobStatus = JobStatus.QUEUED,
    val progress: Float = 0f,
    val statusLine: String = "Queued",
    val error: String? = null,
    val outputUris: List<Uri> = emptyList(),
    val outputNames: List<String> = emptyList(),
    /** How many times this job has been retried, for exponential backoff. */
    val attempts: Int = 0,
    /** Wall-clock millis when a backing-off job will try again; 0 when not backing off. */
    val resumeAt: Long = 0L,
    /** Last ~400 engine output lines, kept so a failure can be diagnosed without a rebuild. */
    val log: List<String> = emptyList(),
    /** Shared id for all entries of one playlist; null for an ordinary single-link job. */
    val playlistId: String? = null,
    /** Title of the playlist this job belongs to, for the grouped card and notification. */
    val playlistTitle: String? = null,
    /** 1-based position of this entry in its playlist; 0 for single jobs. */
    val playlistIndex: Int = 0,
    /** Total number of entries in the playlist; 0 for single jobs. */
    val playlistCount: Int = 0,
    /** Title is the "Item N" placeholder for a flat playlist entry with no title. */
    val titleIsPlaceholder: Boolean = false,
    /** Keyed by the destination URI. Empty for jobs saved before receipts were supported. */
    val receipts: Map<String, FileReceipt> = emptyMap(),
) {
    val isPlaylistEntry: Boolean get() = playlistId != null

    val isTerminal: Boolean
        get() = status == JobStatus.COMPLETED || status == JobStatus.FAILED || status == JobStatus.CANCELLED

    /**
     * WAITING counts as active on purpose: the foreground service must stay alive while a
     * job is parked for connectivity, or nothing would ever resume it.
     */
    val isActive: Boolean
        get() = status == JobStatus.RUNNING || status == JobStatus.SAVING ||
            status == JobStatus.QUEUED || status == JobStatus.WAITING
}
