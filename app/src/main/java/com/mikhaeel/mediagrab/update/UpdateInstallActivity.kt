package com.mikhaeel.mediagrab.update

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Invisible trampoline that hands a verified, downloaded update to the system installer.
 *
 * Opened from the "update ready" notification, the Settings sheet, or automatically by
 * [com.mikhaeel.mediagrab.ui.MainActivity] when the app comes to the foreground. It stays
 * resumed while [InstallResultReceiver] launches Android's confirmation dialog, so that
 * launch is allowed from a foreground app; it finishes as soon as the install fails, is
 * cancelled, or needs a permission first.
 */
class UpdateInstallActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Any install problem (missing file, denied "install unknown apps", user cancel)
        // surfaces as Failed: show it once and close the invisible activity.
        lifecycleScope.launch {
            AppUpdater.state.collect { state ->
                if (state is UpdateState.Failed) {
                    Toast.makeText(this@UpdateInstallActivity, state.message, Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }
        // Post to the next loop turn: a transparent activity that immediately opens another
        // screen must not do it from inside onCreate.
        window.decorView.post { AppUpdater.installPending(this) }
    }
}
