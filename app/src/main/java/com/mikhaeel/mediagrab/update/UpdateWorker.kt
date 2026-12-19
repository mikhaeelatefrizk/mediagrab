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
import java.io.IOException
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

        val result = AppUpdater.checkAndDownload(applicationContext)
        val state = result.getOrNull()
        if (state is UpdateState.ReadyToInstall && Settings.notifiedUpdateCode != state.versionCode) {
            // Post once per version so a dismissed notification is not re-posted every period.
            Settings.notifiedUpdateCode = state.versionCode
            Notifications.notifyUpdateReady(applicationContext, state.versionName)
        }
        // Network hiccups are worth a quick retry; permanent failures (bad token, bad
        // manifest) wait for the next periodic run instead of burning battery/API quota.
        val error = result.exceptionOrNull()
        if (state == null && error is IOException && runAttemptCount < MAX_NETWORK_RETRIES) {
            return Result.retry()
        }
        return Result.success()
    }

    companion object {
        private const val PERIODIC_WORK = "app-update-periodic"
        private const val NOW_WORK = "app-update-now"
        const val CHECK_INTERVAL_MINUTES = 15L
        private const val BACKOFF_MINUTES = 5L
        private const val MAX_NETWORK_RETRIES = 3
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

        /**
         * Queues a check if the throttle allows it. Called at launch, whenever the phone
         * regains internet while the app process is alive, and when the app comes to the
         * foreground, so an edit pushed to GitHub is noticed as soon as possible.
         */
        fun checkNowIfDue(context: Context) {
            if (!AppUpdater.isConfigured || !Settings.autoUpdateApp.value) return
            val elapsed = System.currentTimeMillis() - Settings.lastAppUpdateCheck
            if (elapsed > MIN_CHECK_GAP_MS) checkNow(context)
        }
    }
}
