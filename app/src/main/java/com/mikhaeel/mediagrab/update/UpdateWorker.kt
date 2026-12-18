package com.mikhaeel.mediagrab.update

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.mikhaeel.mediagrab.core.Notifications
import com.mikhaeel.mediagrab.core.Settings
import com.mikhaeel.mediagrab.download.Downloads
import java.util.concurrent.TimeUnit

/**
 * Background self-update: runs every 15 minutes while the phone has a network, and once when
 * the app process starts (throttled). Never competes with an active media download - if the
 * queue is busy the check is simply retried later.
 */
class UpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // WorkManager's startup initializer can run a worker before Application.onCreate,
        // which is where Settings is normally initialized. init() is idempotent.
        Settings.init(applicationContext)
        if (!Settings.autoUpdateApp.value || !AppUpdater.isConfigured) return Result.success()

        if (Downloads.jobs.value.any { it.isActive }) {
            // A media download owns the connection right now; come back after the backoff.
            return Result.retry()
        }

        val state = AppUpdater.checkAndDownload(applicationContext).getOrNull()
        if (state is UpdateState.ReadyToInstall && Settings.notifiedUpdateCode != state.versionCode) {
            // Post once per version so a dismissed notification is not re-posted every period.
            Settings.notifiedUpdateCode = state.versionCode
            Notifications.notifyUpdateReady(applicationContext, state.versionName)
        }
        // Transient failures (offline, GitHub hiccup) are not retried aggressively: the next
        // periodic run picks them up, and manual "Check now" is always available in Settings.
        return Result.success()
    }

    companion object {
        private const val PERIODIC_WORK = "app-update-periodic"
        private const val NOW_WORK = "app-update-now"
        const val CHECK_INTERVAL_MINUTES = 15L
        private const val BACKOFF_MINUTES = 10L
        private const val MIN_CHECK_GAP_MS = 5 * 60 * 1000L

        private val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /** Ensures the periodic worker exists and queues an immediate check when due. */
        fun schedule(context: Context) {
            val app = context.applicationContext
            val periodic = PeriodicWorkRequestBuilder<UpdateWorker>(CHECK_INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.LINEAR, BACKOFF_MINUTES, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(app)
                .enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, periodic)
            if (AppUpdater.isConfigured && Settings.autoUpdateApp.value) checkNowIfDue(app)
        }

        /** Queues an immediate one-off check; used on launch when due and by manual checks. */
        fun checkNow(context: Context) {
            val work = OneTimeWorkRequestBuilder<UpdateWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.LINEAR, BACKOFF_MINUTES, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(NOW_WORK, ExistingWorkPolicy.KEEP, work)
        }

        private fun checkNowIfDue(context: Context) {
            val elapsed = System.currentTimeMillis() - Settings.lastAppUpdateCheck
            if (elapsed > MIN_CHECK_GAP_MS) checkNow(context)
        }
    }
}
