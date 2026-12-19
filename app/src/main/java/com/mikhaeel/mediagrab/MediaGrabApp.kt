package com.mikhaeel.mediagrab

import android.app.Application
import android.util.Log
import com.mikhaeel.mediagrab.core.Diagnostics
import com.mikhaeel.mediagrab.core.DownloadHistory
import com.mikhaeel.mediagrab.core.Notifications
import com.mikhaeel.mediagrab.core.Connectivity
import com.mikhaeel.mediagrab.core.Settings
import com.mikhaeel.mediagrab.core.TrackedPlaylists
import com.mikhaeel.mediagrab.download.Downloads
import com.mikhaeel.mediagrab.engine.YtDlpEngine
import com.mikhaeel.mediagrab.update.AppUpdater
import com.mikhaeel.mediagrab.update.UpdateWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

class MediaGrabApp : Application() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        Settings.init(this)
        Diagnostics.init(this)
        Diagnostics.installCrashHandler(this)
        Diagnostics.event(TAG, "app start v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        DownloadHistory.init(this)
        TrackedPlaylists.init(this)
        Notifications.ensureChannels(this)

        // Must come before anything can fail on a dead network.
        Connectivity.start(this)

        // Bring back anything Android killed mid-download and restart it. Ordered before the
        // purge so a resumable job's partial file is recognised and kept.
        Downloads.restore(this)

        // Self-update: pick up an update downloaded in an earlier process, then make sure the
        // periodic GitHub check is scheduled (and queue one now if the last check is stale).
        AppUpdater.restorePending(this)
        UpdateWorker.schedule(this)
        scope.launch {
            // The moment the phone regains internet while this process is alive, check for a
            // fresh release instead of waiting for the next 15-minute WorkManager window.
            Connectivity.online.drop(1).collect { online ->
                if (online) UpdateWorker.checkNowIfDue(this@MediaGrabApp)
            }
        }

        scope.launch {
            // Only genuinely orphaned scratch directories are reclaimed here.
            Downloads.purgeStaleWorkDirs(this@MediaGrabApp)

            // Unpacking the Python payload takes a few seconds on first launch; doing it here
            // means the share sheet is usually ready before the user ever opens it.
            // ensureInitialized logs the engine and JS-runtime versions itself.
            YtDlpEngine.ensureInitialized(this@MediaGrabApp)
                .onSuccess {
                    Diagnostics.event(TAG, "engine ready: ${YtDlpEngine.engineVersion(this@MediaGrabApp) ?: "unknown"}")
                    maybeUpdateEngine()
                }
                .onFailure {
                    Log.e(TAG, "engine init failed", it)
                    Diagnostics.event(TAG, "engine init failed: ${it.message}")
                }
        }
    }

    /**
     * Sites change constantly and yt-dlp ships fixes almost daily. Refreshing the engine in
     * the background is the single highest-value reliability measure in the app, so it is on
     * by default and throttled to once a day.
     */
    private suspend fun maybeUpdateEngine() {
        if (!Settings.autoUpdateEngine.value) return
        val elapsed = System.currentTimeMillis() - Settings.lastEngineUpdate
        if (elapsed < TimeUnit.DAYS.toMillis(1)) return

        // Through Downloads so the refresh cannot overlap a restored download's transfer.
        Downloads.updateEngine(this)
            .onSuccess {
                Settings.lastEngineUpdate = System.currentTimeMillis()
                Log.i(TAG, "engine update: $it")
            }
            .onFailure { Log.w(TAG, "engine update failed: ${it.message}") }
    }

    companion object {
        private const val TAG = "MediaGrabApp"
    }
}
