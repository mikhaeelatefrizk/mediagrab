package com.mikhaeel.mediagrab.update

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Invisible trampoline that hands a verified, downloaded update to the system installer.
 *
 * Opened from the "update ready" notification, the Settings sheet, or automatically by
 * [com.mikhaeel.mediagrab.ui.MainActivity] when the app comes to the foreground. It stays
 * resumed while [InstallResultReceiver] launches Android's confirmation dialog, so that
 * launch is allowed from a foreground app. It closes itself once the install cannot proceed
 * (missing permission, missing file) or after the installer reports a failure.
 */
class UpdateInstallActivity : ComponentActivity() {

    private var closed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The system installer runs in another process and reports back through
        // InstallResultReceiver; a later failure arrives here as a state change. drop(1)
        // ignores whatever state was left over from an earlier attempt.
        lifecycleScope.launch {
            AppUpdater.state.drop(1).collect { state ->
                if (state is UpdateState.Failed) fail(state.message)
            }
        }
        // Start on the next loop turn: the transparent activity must be attached and resumed
        // before it hands off to the system installer.
        window.decorView.post {
            if (closed || isFinishing) return@post
            lifecycleScope.launch {
                AppUpdater.installPending(this@UpdateInstallActivity).onFailure { error ->
                    fail(error.message ?: "Could not start the update")
                }
            }
        }
    }

    private fun fail(message: String) {
        if (closed) return
        closed = true
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }
}
