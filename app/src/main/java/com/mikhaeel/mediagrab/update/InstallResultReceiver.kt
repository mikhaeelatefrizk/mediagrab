package com.mikhaeel.mediagrab.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import androidx.core.content.IntentCompat
import com.mikhaeel.mediagrab.core.Notifications

/**
 * Receives the status of a PackageInstaller session started by [AppUpdater.installPending].
 *
 * [PackageInstaller.STATUS_PENDING_USER_ACTION] carries the system confirmation Intent; the
 * user approves the install there. Android then replaces the app in place and kills this
 * process, so [PackageInstaller.STATUS_SUCCESS] is mostly a chance to tidy up.
 */
class InstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_RESULT) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Log.i(TAG, "install status=$status message=$message")

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(confirm) }
                        .onFailure { Log.w(TAG, "could not launch the installer UI: ${it.message}") }
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                Notifications.cancel(context, Notifications.UPDATE_ID)
                AppUpdater.clearPending(context)
            }

            else -> AppUpdater.installFailed(context, message)
        }
    }

    companion object {
        private const val TAG = "InstallResultReceiver"
        const val ACTION_INSTALL_RESULT = "com.mikhaeel.mediagrab.action.INSTALL_RESULT"
    }
}
