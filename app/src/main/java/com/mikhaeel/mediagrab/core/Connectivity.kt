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

    /** True when the active network is not metered (normally Wi-Fi, or unmetered Ethernet). */
    private val _unmetered = MutableStateFlow(true)
    val unmetered: StateFlow<Boolean> = _unmetered.asStateFlow()

    @Volatile
    private var started = false

    fun start(context: Context) {
        if (started) return
        started = true
        val cm = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return

        refresh(cm)

        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // Availability alone is not enough - a captive portal is "available".
                    refresh(cm)
                    Log.i(TAG, "network available (online=${_online.value}, unmetered=${_unmetered.value})")
                }

                override fun onLost(network: Network) {
                    refresh(cm)
                    Log.i(TAG, "network lost (online=${_online.value}, unmetered=${_unmetered.value})")
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    caps: NetworkCapabilities,
                ) {
                    _online.value = hasInternet(caps)
                    _unmetered.value = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                }
            })
        }.onFailure { Log.w(TAG, "could not register network callback: ${it.message}") }
    }

    private fun refresh(cm: ConnectivityManager) {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        _online.value = caps != null && hasInternet(caps)
        _unmetered.value = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun hasInternet(caps: NetworkCapabilities): Boolean =
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

    fun isOnline(): Boolean = _online.value

    fun isUnmetered(): Boolean = _unmetered.value

    /** True when a transfer is allowed under the current network and Wi-Fi-only setting. */
    fun isAllowed(wifiOnly: Boolean): Boolean = _online.value && (!wifiOnly || _unmetered.value)

    /** Suspends until the phone is back online. Returns immediately if it already is. */
    suspend fun awaitOnline() {
        if (_online.value) return
        online.first { it }
    }
}
