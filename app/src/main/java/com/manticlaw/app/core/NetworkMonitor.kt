package com.manticlaw.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Monitors device network connectivity and exposes it as a [StateFlow].
 *
 * Used by [UnifiedLlmClient] to detect when the device goes offline and
 * automatically route LLM requests to the on-device LiteRT model instead
 * of making a network call that will immediately fail with an IOException.
 *
 * Also used by [HaloOverlayService] to display a "⚡ LOCAL" indicator when
 * the agent is running in offline mode.
 *
 * Implementation: registers a [ConnectivityManager.NetworkCallback] that
 * updates [isOnline] on every network capability change. The initial state
 * is determined synchronously via [ConnectivityManager.activeNetwork] so
 * the very first [isCurrentlyOnline] call is accurate even before any
 * callback fires.
 *
 * Thread safety: [MutableStateFlow] updates are thread-safe; [isCurrentlyOnline]
 * reads [_isOnline.value] which is also thread-safe.
 *
 * Lifecycle: the callback is registered permanently for the app's lifetime
 * (it's a @Singleton). This is intentional — we need continuous monitoring,
 * not per-request checks, so the agent loop can react immediately to
 * network state changes between steps.
 */
@Singleton
open class NetworkMonitor @Inject constructor(
    @ApplicationContext private val ctx: Context,
) {

    private val _isOnline = MutableStateFlow(checkCurrentConnectivity())

    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    init {
        if (ctx != null) {
            registerCallback()
        }
    }

    /**
     * Synchronous one-shot check: does the device currently have internet?
     *
     * Use this for inline guard checks in hot paths (e.g. before an LLM call).
     * For reactive observation, collect [isOnline].
     */
    open fun isCurrentlyOnline(): Boolean = _isOnline.value

    // ---- Private / Protected helpers ----

    protected open fun checkCurrentConnectivity(): Boolean {
        return try {
            val cm = ctx?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (e: Throwable) {
            false
        }
    }

    protected open fun registerCallback() {
        try {
            val cm = ctx?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(
                request,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        Log.i(TAG, "Network available: $network")
                        val caps = cm.getNetworkCapabilities(network)
                        val online = caps != null &&
                            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        if (online) {
                            _isOnline.value = true
                        }
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        caps: NetworkCapabilities,
                    ) {
                        // Re-check the ACTIVE network rather than overwriting
                        // state from whichever tracked network happened to
                        // report: several networks can match the request
                        // (Wi-Fi + captive portal, VPN + cell), and a
                        // not-yet-VALIDATED one would spuriously flip us
                        // offline while the active network is fine.
                        _isOnline.value = checkCurrentConnectivity()
                    }

                    override fun onLost(network: Network) {
                        Log.i(TAG, "Network lost: $network")
                        // Re-check: there may be another active network.
                        _isOnline.value = checkCurrentConnectivity()
                    }
                }
            )
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to register network callback: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "NetworkMonitor"
    }
}
