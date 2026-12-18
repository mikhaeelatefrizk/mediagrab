package com.mikhaeel.mediagrab.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * Tracks whether the phone actually has usable internet.
 *
 * This exists so that losing signal never turns into a failed download. A job that hits a
 * transport error while offline is parked rather than failed, and [awaitOnline] releases it
 * the moment connectivity comes back.
 */
object Connectivity {

    private const val TAG = "Connectivity"

    private val _online = MutableStateFlow(true)
    val online: StateFlow<Boolean> = _online.asStateFlow()

    @Volatile
    private var started = false

    fun start(context: Context) {
        if (started) return
        started = true
        val cm = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return

        _online.value = hasInternet(cm)

        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // Availability alone is not enough - a captive portal is "available".
                    _online.value = hasInternet(cm)
                    Log.i(TAG, "network available (online=${_online.value})")
                }

                override fun onLost(network: Network) {
                    _online.value = hasInternet(cm)
                    Log.i(TAG, "network lost (online=${_online.value})")
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    caps: NetworkCapabilities,
                ) {
                    _online.value = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                }
            })
        }.onFailure { Log.w(TAG, "could not register network callback: ${it.message}") }
    }

    private fun hasInternet(cm: ConnectivityManager): Boolean {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    fun isOnline(): Boolean = _online.value

    /** Suspends until the phone is back online. Returns immediately if it already is. */
    suspend fun awaitOnline() {
        if (_online.value) return
        online.first { it }
    }
}
