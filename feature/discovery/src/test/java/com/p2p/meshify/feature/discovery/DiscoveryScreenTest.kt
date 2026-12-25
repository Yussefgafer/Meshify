package com.p2p.meshify.feature.discovery

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.p2p.meshify.core.domain.interfaces.WifiStateChecker
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.domain.model.PeerDevice
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.model.TransportType
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.testing.MainDispatcherRule
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiscoveryScreenTest {
    @get:Rule val dispatcherRule = MainDispatcherRule(StandardTestDispatcher())
    @get:Rule val compose = createComposeRule()

    private fun createVm(
        isWifiEnabled: Boolean = true,
        peers: List<PeerDevice> = emptyList(),
        isSearching: Boolean = false,
        error: String? = null,
        isRefreshing: Boolean = false,
        canDiscover: Boolean = true,
        showWifiRequired: Boolean = !isWifiEnabled
    ): DiscoveryViewModel {
        val tm = mockk<TransportManager>(relaxed = true)
        every { tm.getAllEventsFlow() } returns MutableSharedFlow()
        every { tm.discoveredPeers } returns MutableStateFlow(emptyMap())
        val wifi = mockk<WifiStateChecker>(relaxed = true)
        every { wifi.isWifiEnabled } returns isWifiEnabled
        val settings = mockk<ISettingsRepository>(relaxed = true)
        every { settings.transportMode } returns MutableStateFlow(TransportMode.MULTI_PATH)
        every { settings.bleEnabled } returns MutableStateFlow(false)
        val vm = DiscoveryViewModel(tm, wifi, settings)
        injectDiscoveryState(vm, "_uiState", DiscoveryUiState(
            discoveredPeers = peers,
            isSearching = isSearching,
            errorMessage = error,
            isWifiEnabled = isWifiEnabled,
            showWifiRequired = showWifiRequired,
            canDiscover = canDiscover,
            isRefreshing = isRefreshing
        ))
        return vm
    }

    @Test fun wifiDisabledShowsTitle() {
        val vm = createVm(isWifiEnabled = false)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("Wi-Fi is disabled").assertIsDisplayed()
        compose.onNodeWithText("Open Wi-Fi Settings").assertIsDisplayed()
    }

    @Test fun unavailableWhenCannotDiscoverShowsGuidanceInsteadOfEmptyState() {
        val vm = createVm(isWifiEnabled = false, canDiscover = false, showWifiRequired = false)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("Discovery unavailable").assertIsDisplayed()
        compose.onNodeWithText("Turn on Wi-Fi or Bluetooth to find nearby devices").assertIsDisplayed()
        compose.onNodeWithText("Open Settings").assertIsDisplayed()
        compose.onNodeWithText("No devices nearby").assertDoesNotExist()
    }

    @Test fun errorStateShowsRetry() {
        val vm = createVm(error = "Transport error")
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("An error occurred").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
    }

    @Test fun fatalErrorShownOnceNotDuplicatedInSnackbar() {
        val vm = createVm(error = "Transport error")
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onAllNodesWithText("Transport error").assertCountEquals(1)
    }

    @Test fun signalStrengthHasLocalizedContentDescription() {
        val peers = listOf(
            PeerDevice(id = "1", name = "StrongPeer", address = "addr1", rssi = -40, transportType = TransportType.LAN),
            PeerDevice(id = "2", name = "MediumPeer", address = "addr2", rssi = -60, transportType = TransportType.LAN),
            PeerDevice(id = "3", name = "WeakPeer", address = "addr3", rssi = -80, transportType = TransportType.LAN),
            PeerDevice(id = "4", name = "OfflinePeer", address = "addr4", rssi = 0, transportType = TransportType.LAN)
        )
        val vm = createVm(peers = peers)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNode(hasContentDescription("Excellent Signal ●●●"), useUnmergedTree = true).assertExists()
        compose.onNode(hasContentDescription("Good Signal ●●○"), useUnmergedTree = true).assertExists()
        compose.onNode(hasContentDescription("Weak Signal ●○○"), useUnmergedTree = true).assertExists()
        compose.onNode(hasContentDescription("Offline"), useUnmergedTree = true).assertExists()
    }

    @Test fun peerListShowsGroupedSectionTitle() {
        val peers = listOf(
            PeerDevice(id = "1", name = "Alice", address = "192.168.1.2", rssi = -40, transportType = TransportType.LAN)
        )
        val vm = createVm(peers = peers)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("FOUND PEERS").assertIsDisplayed()
    }

    @Test fun searchingWithEmptyShowsCenteredIndicator() {
        val vm = createVm(isSearching = true, peers = emptyList())
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNode(hasContentDescription("Scanning for nearby devices")).assertIsDisplayed()
    }

    @Test fun emptyShowsNoDevices() {
        val vm = createVm(peers = emptyList(), isSearching = false)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("No devices nearby").assertIsDisplayed()
    }

    @Test fun listShowsPeersWithTransportBadges() {
        val peers = listOf(
            PeerDevice(id = "1", name = "Alice", address = "192.168.1.2", rssi = -40, transportType = TransportType.LAN),
            PeerDevice(id = "2", name = "Bob", address = "192.168.1.3", rssi = -60, transportType = TransportType.BLE),
            PeerDevice(id = "3", name = "Carol", address = "192.168.1.4", rssi = -80, transportType = TransportType.BOTH)
        )
        val vm = createVm(peers = peers)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("Alice").assertIsDisplayed()
        compose.onNodeWithText("Bob").assertIsDisplayed()
        compose.onNodeWithText("192.168.1.2").assertIsDisplayed()
        compose.onNodeWithText("BLE").assertIsDisplayed()
        compose.onNodeWithText("LAN").assertIsDisplayed()
        compose.onNodeWithText("Both").assertIsDisplayed()
    }

    @Test fun ipv6LinkLocalWithZoneShowsLocalNetworkSubtitle() {
        val peers = listOf(
            PeerDevice(id = "1", name = "ZonePeer", address = "fe80::8809:9f3a:933b:dd3d%wlan0", transportType = TransportType.LAN)
        )
        val vm = createVm(peers = peers)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("ZonePeer").assertIsDisplayed()
        compose.onNodeWithText("On the same network").assertIsDisplayed()
        compose.onNodeWithText("fe80::8809:9f3a:933b:dd3d%wlan0").assertDoesNotExist()
        compose.onNodeWithText("fe80::8809:9f3a:933b:dd3d").assertDoesNotExist()
    }

    @Test fun emptyAddressShowsUnavailableSubtitle() {
        val peers = listOf(
            PeerDevice(id = "1", name = "NoAddressPeer", address = "", transportType = TransportType.LAN)
        )
        val vm = createVm(peers = peers)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("NoAddressPeer").assertIsDisplayed()
        compose.onNodeWithText("Address unavailable").assertIsDisplayed()
    }

    @Test fun longGlobalIpv6StaysOneLineAndClearOfLanBadgeAtConstrainedWidth() {
        val peers = listOf(
            PeerDevice(id = "1", name = "LongAddressPeer", address = "2001:0db8:85a3:0000:0000:8a2e:0370:7334", transportType = TransportType.LAN)
        )
        compose.setContent {
            DxThemeTestDisc {
                Box(modifier = Modifier.width(280.dp)) {
                    PeerList(peers = peers, onPeerClick = {})
                }
            }
        }
        compose.onNodeWithText("LongAddressPeer").assertIsDisplayed()
        compose.onNodeWithText("LAN").assertIsDisplayed()
        // Unmerged nodes give the actual text bounds instead of the merged clickable row bounds.
        val subtitle = compose.onNodeWithText("2001:0db8:85a3", substring = true, useUnmergedTree = true)
        subtitle.assertIsDisplayed()
        val subtitleBounds = subtitle.fetchSemanticsNode().boundsInRoot
        val nameBounds = compose.onNodeWithText("LongAddressPeer", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val badgeBounds = compose.onNodeWithText("LAN", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        // One line: a single bodySmall line is no taller than the one-line titleSmall name;
        // a wrapped second line would exceed it. Rect bounds are in pixels, so this is density-independent.
        assertTrue(subtitleBounds.height <= nameBounds.height)
        // No overlap: the subtitle ends before the LAN badge begins.
        assertTrue(subtitleBounds.right <= badgeBounds.left)
    }

    @Test fun rtlPeerRowShowsLocalNetworkSubtitle() {
        val peers = listOf(
            PeerDevice(id = "1", name = "RtlPeer", address = "fe80::8809:9f3a:933b:dd3d%wlan0", transportType = TransportType.LAN)
        )
        val vm = createVm(peers = peers)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) }
            }
        }
        compose.onNodeWithText("RtlPeer").assertIsDisplayed()
        compose.onNodeWithText("On the same network").assertIsDisplayed()
        compose.onNodeWithText("fe80::8809:9f3a:933b:dd3d%wlan0").assertDoesNotExist()
    }

    @Test fun refreshEnabledGatingShowsRefreshIcon() {
        val vm = createVm(isRefreshing = false)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNode(hasContentDescription("Refresh")).assertIsDisplayed()
    }

    @Test fun peerClickTriggersCallback() {
        val peers = listOf(PeerDevice(id = "1", name = "ClickMe", address = "addr", transportType = TransportType.LAN))
        val vm = createVm(peers = peers)
        var clicked = false
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = { clicked = true }, onBackClick = {}) } }
        compose.onNodeWithText("ClickMe").performClick()
        assert(clicked)
    }

    @Test fun rtlNoCrash() {
        val vm = createVm(peers = emptyList())
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) }
            }
        }
        compose.onNodeWithText("No devices nearby").assertIsDisplayed()
    }

    @Test fun many60PeersRenders() {
        val peers = (0..59).map { i -> PeerDevice(id = "$i", name = "Peer $i", address = "addr $i", transportType = TransportType.LAN) }
        val vm = createVm(peers = peers)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("Peer 0").assertIsDisplayed()
    }

    @Test fun wifiPriorityOverError() {
        val vm = createVm(isWifiEnabled = false, error = "some error")
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("Wi-Fi is disabled").assertIsDisplayed()
    }

    private fun noSettingsActivityContext(): Context {
        val base = ApplicationProvider.getApplicationContext<Context>()
        return object : ContextWrapper(base) {
            override fun startActivity(intent: Intent) {
                throw ActivityNotFoundException("No activity handles $intent")
            }
        }
    }

    @Test fun wifiSettingsOpenFailureShowsFeedbackInsteadOfCrashing() {
        val vm = createVm(isWifiEnabled = false)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides noSettingsActivityContext()) {
                DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) }
            }
        }
        compose.onNodeWithText("Open Wi-Fi Settings").performClick()
        dispatcherRule.dispatcher.scheduler.advanceUntilIdle()
        compose.onNodeWithText("Could not open Wi-Fi settings").assertIsDisplayed()
    }

    @Test fun systemSettingsOpenFailureShowsFeedbackInsteadOfCrashing() {
        val vm = createVm(isWifiEnabled = false, canDiscover = false, showWifiRequired = false)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides noSettingsActivityContext()) {
                DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) }
            }
        }
        compose.onNodeWithText("Open Settings").performClick()
        dispatcherRule.dispatcher.scheduler.advanceUntilIdle()
        compose.onNodeWithText("Could not open Settings").assertIsDisplayed()
    }

    @Test fun peerRowShrinksOnPress() {
        val peers = listOf(
            PeerDevice(id = "1", name = "PressPeer", address = "192.168.1.2", rssi = -40, transportType = TransportType.LAN)
        )
        val vm = createVm(peers = peers)
        compose.mainClock.autoAdvance = false
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        val row = compose.onNodeWithText("PressPeer")
        val restingWidth = row.fetchSemanticsNode().boundsInRoot.width
        row.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(300)
        val pressedWidth = row.fetchSemanticsNode().boundsInRoot.width
        assertTrue(
            "pressed peer row width ($pressedWidth) must be smaller than resting ($restingWidth)",
            pressedWidth < restingWidth
        )
        row.performTouchInput { up() }
        compose.mainClock.autoAdvance = true
    }

    @Test fun errorStateIsInsetOnlyOnceByScaffoldContentPadding() {
        val vm = createVm(error = "Transport error")
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        val iconBounds = compose.onNodeWithContentDescription("Error", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val retryBounds = compose.onNodeWithText("Retry", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val backBounds = compose.onNodeWithContentDescription("Back", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val screenHeight = compose.onRoot().fetchSemanticsNode().boundsInRoot.height

        // The back button is vertically centered in the 64dp TopAppBar.
        val topBarBottom = backBounds.center.y * 2f
        val expectedContentCenter = (topBarBottom + screenHeight) / 2f
        val errorBlockCenter = (iconBounds.top + retryBounds.bottom) / 2f
        val tolerancePx = with(compose.density) { 8.dp.toPx() }
        assertTrue(
            "error block center ($errorBlockCenter) must match the single-inset content center " +
                "($expectedContentCenter) within $tolerancePx px; a second padding(padding) shifts it by half the top inset",
            kotlin.math.abs(errorBlockCenter - expectedContentCenter) <= tolerancePx
        )
    }
}
