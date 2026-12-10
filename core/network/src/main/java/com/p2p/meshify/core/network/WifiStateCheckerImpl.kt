package com.p2p.meshify.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.p2p.meshify.core.domain.interfaces.WifiStateChecker

/**
 * Android implementation of [WifiStateChecker].
 *
 * Uses the active network rather than [android.net.wifi.WifiManager.isWifiEnabled],
 * which is deprecated and returns false to apps targeting API 29+ even when Wi-Fi
 * is on. LAN discovery needs an active Wi-Fi/Ethernet connection, so checking the
 * transport of the active network is both accurate and correct for the use case.
 */
class WifiStateCheckerImpl(
    private val context: Context
) : WifiStateChecker {

    private val connectivityManager: ConnectivityManager by lazy {
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    override val isWifiEnabled: Boolean
        get() {
            val network = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
            return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }
}
