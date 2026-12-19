package com.mikhaeel.mediagrab.core

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.mikhaeel.mediagrab.R
import com.mikhaeel.mediagrab.download.DownloadJob
import com.mikhaeel.mediagrab.download.JobStatus
import com.mikhaeel.mediagrab.ui.MainActivity
import com.mikhaeel.mediagrab.update.UpdateInstallActivity

object Notifications {

    const val CHANNEL_PROGRESS = "downloads_progress"
    const val CHANNEL_DONE = "downloads_done"
    const val CHANNEL_UPDATES = "app_updates"
    const val FOREGROUND_ID = 1001
    private const val PAUSED_ID = 1002
    const val UPDATE_ID = 1003

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_PROGRESS,
                "Downloads in progress",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shown while media is downloading"
                setShowBadge(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_DONE,
                "Finished downloads",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = "Shown when a download finishes or fails" }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_UPDATES,
                "App updates",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = "Shown when a new MediaGrab version has been downloaded" }
        )
    }

    /** A verified app update is waiting for the one-tap system install confirmation. */
    fun notifyUpdateReady(context: Context, versionName: String) {
        val intent = Intent(context, UpdateInstallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val contentIntent = PendingIntent.getActivity(
            context,
            UPDATE_ID,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("MediaGrab $versionName is ready")
            .setContentText("Tap to install the update.")
            .setAutoCancel(true)
            // Re-posting the same ready notification every 15 minutes must not alert again.
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .build()
        post(context, UPDATE_ID, notification)
    }

    /**
     * The one place a notification is posted.
     *
     * `POST_NOTIFICATIONS` is a runtime permission from Android 13, and every `notify()` must
     * be preceded by the check *in the same method* for the OS contract (and lint) to be
     * satisfied. Routing all four call sites through here keeps that check in one place.
     */
    fun post(context: Context, id: Int, notification: Notification) {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        runCatching { manager.notify(id, notification) }
    }

    fun cancel(context: Context, id: Int) {
        runCatching { NotificationManagerCompat.from(context).cancel(id) }
    }

    private fun openAppIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    fun progressNotification(context: Context, jobs: List<DownloadJob>): Notification =
        NotificationCompat.Builder(context, CHANNEL_PROGRESS).apply {
            val active = jobs.filter { it.isActive }
            val lead = active.firstOrNull()
            val playlistGroup = lead?.playlistId?.let { pid -> jobs.filter { it.playlistId == pid } }
            setSmallIcon(R.drawable.ic_download)
            setOngoing(true)
            setOnlyAlertOnce(true)
            setContentIntent(openAppIntent(context))
            setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            if (lead != null && playlistGroup != null) {
                val total = playlistGroup.size
                val saved = playlistGroup.count { it.status == JobStatus.COMPLETED }
                val overall = playlistGroup.sumOf { job ->
                    when {
                        job.status == JobStatus.COMPLETED -> 100.0
                        job.isActive -> job.progress.toDouble()
                        else -> 0.0
                    }
                } / total
                setContentTitle(lead.playlistTitle ?: "Playlist")
                setContentText("$saved of $total saved · ${lead.statusLine}")
                when {
                    lead.status == JobStatus.WAITING -> setProgress(0, 0, false)
                    overall > 0.0 -> setProgress(100, overall.toInt().coerceIn(0, 100), false)
                    else -> setProgress(0, 0, true)
                }
            } else {
                setContentTitle(
                    when {
                        active.size > 1 -> "Downloading ${active.size} items"
                        lead != null -> lead.title
                        else -> "Working..."
                    }
                )
                setContentText(lead?.statusLine ?: "Preparing")
                when {
                    lead != null && lead.status == JobStatus.RUNNING && lead.progress > 0f ->
                        setProgress(100, lead.progress.toInt().coerceIn(0, 100), false)
                    // A parked job shows no spinner: nothing is happening until the network or
                    // the backoff timer says so, and a spinning bar would imply otherwise.
                    lead != null && lead.status == JobStatus.WAITING -> setProgress(0, 0, false)
                    else -> setProgress(0, 0, true)
                }
            }
        }.build()

    /**
     * Shown when Android's six-hour foreground-service cap stops us mid-queue. The jobs are
     * parked as WAITING, and opening the app restarts them (`Downloads.resumeIfNeeded`).
     */
    fun notifyPaused(context: Context) {
        val notification = NotificationCompat.Builder(context, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("Downloads paused")
            .setContentText("Android's daily background limit was reached. Tap to resume.")
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))
            .build()
        post(context, PAUSED_ID, notification)
    }

    fun notifyFinished(context: Context, job: DownloadJob) {
        val builder = NotificationCompat.Builder(context, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_download)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))

        when (job.status) {
            JobStatus.COMPLETED -> builder
                .setContentTitle("Saved")
                .setContentText(job.outputNames.firstOrNull() ?: job.title)
                .setStyle(NotificationCompat.BigTextStyle().bigText(job.outputNames.joinToString("\n")))

            JobStatus.FAILED -> builder
                .setContentTitle("Download failed")
                .setContentText(job.error ?: job.title)
                .setStyle(NotificationCompat.BigTextStyle().bigText(job.error ?: job.title))

            else -> return
        }

        post(context, job.id.hashCode(), builder.build())
    }

    /** One summary notification once every entry of a playlist has finished. */
    fun notifyPlaylistFinished(
        context: Context,
        playlistId: String,
        title: String,
        total: Int,
        saved: Int,
        failed: Int,
        cancelled: Int = 0,
        firstError: String?,
    ) {
        val headline = when {
            failed == 0 && cancelled == 0 -> "Playlist saved"
            failed == 0 && saved > 0 -> "Playlist finished"
            saved > 0 -> "Playlist finished with issues"
            else -> "Playlist failed"
        }
        val summary = buildString {
            append("$saved of $total items saved to ${MediaStoreWriter.ALBUM}")
            if (failed > 0) append(" · $failed failed")
            if (cancelled > 0) append(" · $cancelled cancelled")
        }
        val details = buildString {
            append(summary)
            firstError?.takeIf { it.isNotBlank() }?.let { append("\n").append(it) }
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_download)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))
            .setContentTitle(headline)
            .setContentText("$title · $summary")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("$title\n$details")
            )
            .build()
        post(context, playlistId.hashCode(), notification)
    }
}
