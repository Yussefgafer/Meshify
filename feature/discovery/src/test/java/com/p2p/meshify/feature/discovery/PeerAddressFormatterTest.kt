package com.p2p.meshify.feature.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PeerAddressFormatterTest {
    @Test
    fun `IPv4 address is shown unchanged`() {
        assertEquals(
            PeerAddressDisplay.Address("192.168.1.42"),
            formatPeerAddressForDisplay("192.168.1.42"),
        )
    }

    @Test
    fun `IPv4 address is trimmed`() {
        assertEquals(
            PeerAddressDisplay.Address("10.0.0.20"),
            formatPeerAddressForDisplay("  10.0.0.20  "),
        )
    }

    @Test
    fun `IPv6 link-local with zone shows local network label`() {
        assertEquals(
            PeerAddressDisplay.LocalNetwork,
            formatPeerAddressForDisplay("fe80::8809:9f3a:933b:dd3d%wlan0"),
        )
    }

    @Test
    fun `IPv6 link-local with uppercase zone shows local network label`() {
        assertEquals(
            PeerAddressDisplay.LocalNetwork,
            formatPeerAddressForDisplay("FE80::1FF:FE23:4567%WLAN0"),
        )
    }

    @Test
    fun `IPv6 link-local without zone shows local network label`() {
        assertEquals(
            PeerAddressDisplay.LocalNetwork,
            formatPeerAddressForDisplay("fe80::1"),
        )
    }

    @Test
    fun `expanded IPv6 link-local shows local network label`() {
        assertEquals(
            PeerAddressDisplay.LocalNetwork,
            formatPeerAddressForDisplay("febf:0000:0000:0000:0000:0000:0000:0001%eth0"),
        )
    }

    @Test
    fun `global IPv6 without zone is shown unchanged`() {
        assertEquals(
            PeerAddressDisplay.Address("2001:db8::1"),
            formatPeerAddressForDisplay("2001:db8::1"),
        )
    }

    @Test
    fun `global IPv6 zone suffix is stripped`() {
        assertEquals(
            PeerAddressDisplay.Address("2001:db8::1"),
            formatPeerAddressForDisplay("2001:db8::1%wlan0"),
        )
    }

    @Test
    fun `IPv4 zone suffix is stripped`() {
        assertEquals(
            PeerAddressDisplay.Address("192.168.1.2"),
            formatPeerAddressForDisplay("192.168.1.2%eth0"),
        )
    }

    @Test
    fun `BLE MAC address is shown unchanged`() {
        assertEquals(
            PeerAddressDisplay.Address("AA:BB:CC:DD:EE:FF"),
            formatPeerAddressForDisplay("AA:BB:CC:DD:EE:FF"),
        )
    }

    @Test
    fun `empty address is unavailable`() {
        assertEquals(
            PeerAddressDisplay.Unavailable,
            formatPeerAddressForDisplay(""),
        )
    }

    @Test
    fun `blank address is unavailable`() {
        assertEquals(
            PeerAddressDisplay.Unavailable,
            formatPeerAddressForDisplay("   "),
        )
    }

    @Test
    fun `unknown address is unavailable`() {
        assertEquals(
            PeerAddressDisplay.Unavailable,
            formatPeerAddressForDisplay("unknown"),
        )
        assertEquals(
            PeerAddressDisplay.Unavailable,
            formatPeerAddressForDisplay("UNKNOWN"),
        )
    }

    @Test
    fun `zone-only address is unavailable`() {
        assertEquals(
            PeerAddressDisplay.Unavailable,
            formatPeerAddressForDisplay("%wlan0"),
        )
    }

    @Test
    fun `bracketed link-local with zone shows local network label`() {
        assertEquals(
            PeerAddressDisplay.LocalNetwork,
            formatPeerAddressForDisplay("[fe80::8809:9f3a:933b:dd3d%wlan0]"),
        )
    }

    @Test
    fun `bracketed link-local with zone and port shows local network label`() {
        assertEquals(
            PeerAddressDisplay.LocalNetwork,
            formatPeerAddressForDisplay("[fe80::8809:9f3a:933b:dd3d%wlan0]:8080"),
        )
    }

    @Test
    fun `bracketed global IPv6 with zone shows stripped address`() {
        assertEquals(
            PeerAddressDisplay.Address("2001:db8::1"),
            formatPeerAddressForDisplay("[2001:db8::1%wlan0]"),
        )
    }

    @Test
    fun `unknown with zone suffix is unavailable`() {
        assertEquals(
            PeerAddressDisplay.Unavailable,
            formatPeerAddressForDisplay("unknown%wlan0"),
        )
    }

    @Test
    fun `fec0 just above link-local range shows stripped address`() {
        assertEquals(
            PeerAddressDisplay.Address("fec0::1"),
            formatPeerAddressForDisplay("fec0::1%wlan0"),
        )
    }

    @Test
    fun `fe7f just below link-local range shows stripped address`() {
        assertEquals(
            PeerAddressDisplay.Address("fe7f::1"),
            formatPeerAddressForDisplay("fe7f::1%wlan0"),
        )
    }

    @Test
    fun `no formatted result contains a zone separator`() {
        val inputs =
            listOf(
                "fe80::8809:9f3a:933b:dd3d%wlan0",
                "2001:db8::1%wlan0",
                "192.168.1.2%eth0",
                "%wlan0",
            )
        inputs.forEach { input ->
            val result = formatPeerAddressForDisplay(input)
            if (result is PeerAddressDisplay.Address) {
                assertFalse(result.text.contains('%'))
            }
        }
    }
}
