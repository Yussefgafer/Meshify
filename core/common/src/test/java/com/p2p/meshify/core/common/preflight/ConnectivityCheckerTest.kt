package com.p2p.meshify.core.common.preflight

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.util.ReflectionHelpers

/**
 * Unit tests for [ConnectivityChecker].
 *
 * Two layers are covered:
 * - Pure logic on [ConnectivityResult] (`allPassed`, `isOnLocalSubnet`) — no
 *   Android interaction, can be asserted directly with synthetic values.
 * - Live [ConnectivityChecker.checkConnectivity] under Robolectric — verifies
 *   that the method runs to completion on a shadowed device (no
 *   `Context.getSystemService` NPE), and that a missing WiFi/network produces
 *   the documented `issues` list.
 *
 * Note: the live check uses Robolectric defaults (WiFi off, no active network)
 * which exercises the "all checks fail" path. The IPv4 / socket branches run
 * but produce no IP, so `canReachLocalPort` is `false` — matching real-device
 * behavior on a freshly-booted emulator.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ConnectivityCheckerTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        connectivityShadow().clearAllNetworks()
        connectivityShadow().setActiveNetworkInfo(null)
    }

    private fun connectivityShadow(): ShadowConnectivityManager {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return shadowOf(manager)
    }

    private fun registerNetwork(
        type: Int,
        transport: Int,
        vararg addresses: String
    ): Network {
        val network = ShadowNetwork.newInstance(type)
        val info = ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED, type, 0, true, true
        )
        connectivityShadow().addNetwork(network, info)
        // ShadowConnectivityManager copies capabilities with the copy
        // constructor, so real framework objects are needed here; the mutator
        // methods are hidden from the compile SDK stub.
        val capabilities = NetworkCapabilities()
        ReflectionHelpers.callInstanceMethod<Any>(
            capabilities,
            "addTransportType",
            ReflectionHelpers.ClassParameter.from(Int::class.java, transport)
        )
        ReflectionHelpers.callInstanceMethod<Any>(
            capabilities,
            "addCapability",
            ReflectionHelpers.ClassParameter.from(
                Int::class.java,
                NetworkCapabilities.NET_CAPABILITY_INTERNET
            )
        )
        connectivityShadow().setNetworkCapabilities(network, capabilities)

        val linkProperties = LinkProperties()
        addresses.forEach { ip ->
            val linkAddress = ReflectionHelpers.callConstructor(
                LinkAddress::class.java,
                ReflectionHelpers.ClassParameter.from(String::class.java, ip)
            )
            ReflectionHelpers.callInstanceMethod<Any>(
                linkProperties,
                "addLinkAddress",
                ReflectionHelpers.ClassParameter.from(LinkAddress::class.java, linkAddress)
            )
        }
        connectivityShadow().setLinkProperties(network, linkProperties)
        return network
    }

    // ---- ConnectivityResult — pure logic ----

    @Test
    fun `allPassed — true only when every boolean field is true`() {
        val ok = ConnectivityResult(
            wifiEnabled = true,
            wifiConnected = true,
            hasIpAddress = true,
            ipAddress = "192.168.1.42",
            canReachLocalPort = true
        )
        assertTrue(ok.allPassed)

        // Each field flip must drop allPassed to false.
        assertFalse(ok.copy(wifiEnabled = false).allPassed)
        assertFalse(ok.copy(wifiConnected = false).allPassed)
        assertFalse(ok.copy(hasIpAddress = false).allPassed)
        assertFalse(ok.copy(canReachLocalPort = false).allPassed)
    }

    @Test
    fun `allPassed — false even when canReachLocalPort is the only false`() {
        val r = ConnectivityResult(
            wifiEnabled = true,
            wifiConnected = true,
            hasIpAddress = true,
            ipAddress = "192.168.0.10",
            canReachLocalPort = false
        )
        assertFalse(r.allPassed)
    }

    @Test
    fun `isOnLocalSubnet — common private subnets match`() {
        listOf(
            "192.168.0.1",
            "192.168.255.254",
            "10.0.0.1",
            "10.255.255.255",
            "172.16.0.1",
            "172.31.255.254"
        ).forEach { ip ->
            assertTrue("expected $ip to be a local-subnet IP", ConnectivityResult(
                wifiEnabled = true,
                wifiConnected = true,
                hasIpAddress = true,
                ipAddress = ip,
                canReachLocalPort = true
            ).isOnLocalSubnet)
        }
    }

    @Test
    fun `isOnLocalSubnet — public IPs and null do not match`() {
        listOf(
            "8.8.8.8",
            "1.1.1.1",
            "169.254.0.1", /* link-local */
            "172.217.14.206", /* public: outside 172.16.0.0/12 */
            "172.15.0.1", /* public: just below the private range */
            "172.32.0.1" /* public: just above the private range */
        ).forEach { ip ->
            assertFalse(
                "expected $ip to NOT be a local-subnet IP",
                ConnectivityResult(
                    wifiEnabled = true,
                    wifiConnected = true,
                    hasIpAddress = true,
                    ipAddress = ip,
                    canReachLocalPort = false
                ).isOnLocalSubnet
            )
        }

        // null IP -> false.
        assertFalse(ConnectivityResult(
            wifiEnabled = true,
            wifiConnected = true,
            hasIpAddress = false,
            ipAddress = null,
            canReachLocalPort = false
        ).isOnLocalSubnet)
    }

    @Test
    fun `isOnLocalSubnet — malformed addresses do not match`() {
        listOf(
            "10.0.0", "172.16.0.1.5", "10.example.com", "999.168.0.1", "",
            "x.10.0.0.1", "10.0.0.1.x", "10.0.0.+1"
        ).forEach { ip ->
            assertFalse(
                "expected '$ip' to NOT be a local-subnet IP",
                ConnectivityResult(
                    wifiEnabled = true,
                    wifiConnected = true,
                    hasIpAddress = true,
                    ipAddress = ip,
                    canReachLocalPort = false
                ).isOnLocalSubnet
            )
        }
    }

    @Test
    fun `issues — defaults to empty when not provided`() {
        val r = ConnectivityResult(
            wifiEnabled = true,
            wifiConnected = true,
            hasIpAddress = true,
            ipAddress = "192.168.1.1",
            canReachLocalPort = true
        )
        assertTrue(r.issues.isEmpty())
    }

    // ---- Live ConnectivityChecker.checkConnectivity (Robolectric) ----

    /**
     * Smoke-test that [ConnectivityChecker.checkConnectivity] runs to completion
     * on a shadowed device (no `Context.getSystemService` NPE).
     *
     * Why we only pin [ConnectivityResult.wifiConnected] and the issue list:
     *
     * - `wifiConnected` requires an active `Network` with `TRANSPORT_WIFI` +
     *   `NET_CAPABILITY_INTERNET` — neither exists in a fresh Robolectric
     *   sandbox, so this is reliably `false`.
     * - `hasIpAddress` / `ipAddress` are NOT pinned: the WiFi address comes
     *   from the link properties of a TRANSPORT_WIFI network, which the
     *   shadow does not provide, so no address is found here.
     * - `canReachLocalPort` depends on `hasIpAddress` and is likewise not
     *   pinned.
     */
    @Test
    fun `checkConnectivity — runs under Robolectric and populates result`() {
        val checker = ConnectivityChecker(context, testPort = 1) // unused port
        // Must not throw on a shadowed device (no real ConnectivityManager/WifiManager).
        val result = checker.checkConnectivity()

        // Without a real active network in Robolectric's sandbox, allPassed is
        // necessarily false — wifiConnected is reliably false.
        assertFalse(
            "no real TRANSPORT_WIFI network in Robolectric sandbox — allPassed must be false",
            result.allPassed
        )
        assertEquals(false, result.wifiConnected)

        // The issues list must capture the WiFi-not-connected failure.
        assertTrue(
            "expected non-empty issues when off-network, got ${result.issues}",
            result.issues.isNotEmpty()
        )
        assertTrue(
            "expected 'Not connected to WiFi' in issues, got ${result.issues}",
            result.issues.any { it.contains("WiFi", ignoreCase = true) }
        )
    }

    @Test
    fun `checkConnectivity — selects the WiFi link address over a cellular address`() {
        connectivityShadow().setActiveNetworkInfo(
            ShadowNetworkInfo.newInstance(
                NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_WIFI,
                0,
                true,
                true
            )
        )
        registerNetwork(
            ConnectivityManager.TYPE_WIFI,
            NetworkCapabilities.TRANSPORT_WIFI,
            "192.168.1.42/24"
        )
        registerNetwork(
            ConnectivityManager.TYPE_MOBILE,
            NetworkCapabilities.TRANSPORT_CELLULAR,
            "10.0.0.5/24"
        )

        val result = ConnectivityChecker(context, testPort = 1).checkConnectivity()
        assertTrue(result.wifiConnected)
        assertTrue(result.hasIpAddress)
        assertEquals("192.168.1.42", result.ipAddress)
    }

    @Test
    fun `checkConnectivity — cellular-only network reports no WiFi address`() {
        connectivityShadow().setActiveNetworkInfo(
            ShadowNetworkInfo.newInstance(
                NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_MOBILE,
                0,
                true,
                true
            )
        )
        registerNetwork(
            ConnectivityManager.TYPE_MOBILE,
            NetworkCapabilities.TRANSPORT_CELLULAR,
            "10.0.0.5/24"
        )

        val result = ConnectivityChecker(context, testPort = 1).checkConnectivity()
        assertFalse(result.hasIpAddress)
        assertEquals(null, result.ipAddress)
    }
}
