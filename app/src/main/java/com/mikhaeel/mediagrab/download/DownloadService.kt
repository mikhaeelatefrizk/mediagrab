package com.mikhaeel.mediagrab.download

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.mikhaeel.mediagrab.core.Notifications
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps downloads running while the phone is doing anything else - including after the app
 * that shared the link, and MediaGrab itself, have been closed.
 *
 * Three things make that true, and all three are needed:
 *  - a foreground service, so Android does not reclaim the process;
 *  - a partial **wake lock**, so the CPU does not suspend with the screen off mid-transfer;
 *  - a **persisted queue** (see `JobStore`), so even a hard kill resumes on next launch.
 *
 * (A Wi-Fi lock used to be held too. On Android 14+ `WIFI_MODE_FULL_HIGH_PERF` is ignored or
 * downgraded to a mode that only applies while the screen is on - i.e. it did nothing for
 * the screen-off transfer it existed to protect - so it was removed.)
 */
class DownloadService : LifecycleService() {

    private var started = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastSignature = ""

    // Set by onTimeout: the dataSync quota is exhausted, so the collector must not call
    // startForeground()/notify() again until a fresh start command arrives (which resets it).
    @Volatile private var timedOut = false

    override fun onCreate() {
        super.onCreate()
        lifecycleScope.launch {
            // A StateFlow only ever hands a slow collector its latest value, so pairing it
            // with a delay gives at most one refresh per second, always current. Progress
            // ticks arrive many times a second, and re-posting on each one made Android
            // shed our notifications ("Package enqueue rate ... Shedding").
            Downloads.jobs.collect { jobs ->
                if (!timedOut) {
                    if (serviceNeeded(jobs)) {
                        acquireWakeLock()
                        refreshNotification(jobs)
                    } else {
                        releaseWakeLock()
                        if (started) {
                            clearForeground()
                            stopSelf()
                        }
                    }
                }
                delay(1_000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        timedOut = false

        // A sticky restart after a kill arrives with a null intent. If the restored queue
        // has nothing that needs the service (including a manually paused queue), the
        // collector above has already consumed its one idle emission and will never fire
        // again - promoting here would leave a permanent "Working..." foreground service.
        val jobs = Downloads.jobs.value
        if (!serviceNeeded(jobs)) {
            releaseWakeLock()
            clearForeground()
            stopSelf()
            return START_NOT_STICKY
        }

        // Android 14+ demands startForeground() within seconds of the service starting.
        // Calling it again on later starts is cheap and keeps the FGS contract honest.
        promote(jobs)
        // STICKY so the system brings us back after a low-memory kill; the persisted queue
        // is what gives the restarted service something to actually resume.
        return START_STICKY
    }

    /**
     * The user swiped the app away from Recents. Downloads must continue - that is the whole
     * point of a background downloader - so this deliberately does not stop the service.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (serviceNeeded(Downloads.jobs.value)) {
            Log.i(TAG, "task removed but downloads are active - staying alive")
            promote(Downloads.jobs.value)
        } else {
            stopSelf()
        }
    }

    /**
     * A manually paused queue needs no foreground service or wake lock; only a job that is
     * already copying into MediaStore (cannot be interrupted) must finish under protection.
     */
    private fun serviceNeeded(jobs: List<DownloadJob>): Boolean =
        jobs.any { it.status == JobStatus.SAVING } ||
            (!Downloads.paused.value && jobs.any { it.isActive })

    /**
     * Android 15 caps `dataSync` foreground services at six hours per day. Reaching it is
     * plausible on a slow connection, and an unhandled timeout is an ANR. Stop the transfers
     * cleanly, mark them resumable, and tell the user - opening the app restarts them via
     * `Downloads.resumeIfNeeded`.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "foreground service timed out (Android 15 dataSync cap)")
        timedOut = true
        Downloads.pauseForSystemLimit()
        Notifications.notifyPaused(this)
        releaseWakeLock()
        clearForeground()
        stopSelf()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            // No timeout: the service's own lifecycle bounds it, and releaseWakeLock() runs
            // whenever the queue drains, so it cannot outlive the work.
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MediaGrab:download")
                .apply { setReferenceCounted(false); acquire() }
            Log.i(TAG, "wake lock acquired")
        }.onFailure { Log.w(TAG, "could not acquire wake lock: ${it.message}") }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    /**
     * `startForeground()` on first promotion; every later change goes through `notify()`,
     * and only when something the user can actually see has changed.
     */
    private fun refreshNotification(jobs: List<DownloadJob>) {
        if (!started) {
            promote(jobs)
            return
        }
        val signature = jobs.filter { it.isActive }
            .joinToString("|") { "${it.id}:${it.status}:${it.progress.toInt()}:${it.statusLine}" }
        if (signature == lastSignature) return
        lastSignature = signature
        Notifications.post(this, Notifications.FOREGROUND_ID, Notifications.progressNotification(this, jobs))
    }

    private fun promote(jobs: List<DownloadJob>) {
        val notification = Notifications.progressNotification(this, jobs)
        try {
            ServiceCompat.startForeground(
                this,
                Notifications.FOREGROUND_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
            started = true
        } catch (e: Exception) {
            // Can happen if the app lost foreground privileges mid-flight; downloads
            // continue, they just lose foreground protection. Post a plain notification so
            // the user still sees progress - and clearForeground() knows to remove it.
            Log.w(TAG, "startForeground refused: ${e.message}")
            Notifications.post(this, Notifications.FOREGROUND_ID, notification)
        }
    }

    /** Removes the ongoing notification whether it was posted as foreground or plainly. */
    private fun clearForeground() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        Notifications.cancel(this, Notifications.FOREGROUND_ID)
        started = false
        lastSignature = ""
    }

    override fun onDestroy() {
        releaseWakeLock()
        Notifications.cancel(this, Notifications.FOREGROUND_ID)
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    private companion object {
        const val TAG = "DownloadService"
    }
}
