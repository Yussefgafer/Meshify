package com.p2p.meshify.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WifiStateCheckerImplTest {

    @Before
    fun setUp() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkStatic(android.util.Log::class)
    }

    private fun capabilities(wifi: Boolean = false, ethernet: Boolean = false): NetworkCapabilities {
        val caps = mockk<NetworkCapabilities>(relaxed = true)
        every { caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns wifi
        every { caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) } returns ethernet
        return caps
    }

    private fun mockContext(
        network: Network?,
        caps: NetworkCapabilities?
    ): Context {
        val connectivityManager = mockk<ConnectivityManager>(relaxed = true)
        every { connectivityManager.activeNetwork } returns network
        if (network != null && caps != null) {
            every { connectivityManager.getNetworkCapabilities(network) } returns caps
        }
        val appContext = mockk<Context>(relaxed = true)
        every { appContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns appContext
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        return context
    }

    @Test
    fun isWifiEnabled_whenOnWifi_returnsTrue() {
        val network = mockk<Network>(relaxed = true)
        val checker = WifiStateCheckerImpl(mockContext(network, capabilities(wifi = true)))
        assertTrue(checker.isWifiEnabled)
    }

    @Test
    fun isWifiEnabled_whenOnEthernet_returnsTrue() {
        val network = mockk<Network>(relaxed = true)
        val checker = WifiStateCheckerImpl(mockContext(network, capabilities(ethernet = true)))
        assertTrue(checker.isWifiEnabled)
    }

    @Test
    fun isWifiEnabled_whenNoNetwork_returnsFalse() {
        val checker = WifiStateCheckerImpl(mockContext(null, null))
        assertFalse(checker.isWifiEnabled)
    }

    @Test
    fun isWifiEnabled_whenNotOnLan_returnsFalse() {
        val network = mockk<Network>(relaxed = true)
        val checker = WifiStateCheckerImpl(mockContext(network, capabilities()))
        assertFalse(checker.isWifiEnabled)
    }

    @Test
    fun isWifiEnabled_checksActiveNetworkEachTime() {
        val network = mockk<Network>(relaxed = true)
        val connectivityManager = mockk<ConnectivityManager>(relaxed = true)
        every { connectivityManager.activeNetwork } returnsMany listOf<Network?>(network, null, network)
        every { connectivityManager.getNetworkCapabilities(network) } returns capabilities(wifi = true)
        val appContext = mockk<Context>(relaxed = true)
        every { appContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns appContext

        val checker = WifiStateCheckerImpl(context)
        assertTrue(checker.isWifiEnabled)
        assertFalse(checker.isWifiEnabled)
        assertTrue(checker.isWifiEnabled)
    }
}
