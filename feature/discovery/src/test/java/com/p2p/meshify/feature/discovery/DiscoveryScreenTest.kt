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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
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
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.p2p.meshify.core.domain.interfaces.WifiStateChecker
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.model.PeerDevice
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.model.TransportType
import com.p2p.meshify.testing.MainDispatcherRule
import com.p2p.meshify.testing.SettingsRepositoryFake
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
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

    private class FakeWifiChecker(override var isWifiEnabled: Boolean) : WifiStateChecker

    private class FakeDiscoveryTransport : IMeshTransport {
        override val transportName = "lan"
        override val isAvailable = true
        override val capabilities: Set<TransportCapability> = emptySet()
        val eventsFlow = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 64)
        override val events: Flow<TransportEvent> = eventsFlow
        override val onlinePeers = MutableStateFlow(emptySet<String>())
        override val typingPeers = MutableStateFlow(emptySet<String>())

        fun emit(event: TransportEvent) {
            check(eventsFlow.tryEmit(event))
        }

        override suspend fun start() = Unit
        override suspend fun stop() = Unit
        override suspend fun startDiscovery() = Unit
        override suspend fun stopDiscovery() = Unit
        override suspend fun sendPayload(
            targetDeviceId: String,
            payload: Payload
        ): Result<Unit> = Result.success(Unit)
    }

    private class DiscoveryTestFixture(
        val vm: DiscoveryViewModel,
        val transport: FakeDiscoveryTransport,
        val managerScope: TestScope
    )

    private var fixture: DiscoveryTestFixture? = null

    @After
    fun tearDownFixture() {
        fixture?.let {
            it.vm.viewModelScope.cancel()
            it.managerScope.cancel()
        }
        fixture = null
    }

    private fun createVm(
        isWifiEnabled: Boolean = true,
        peers: List<PeerDevice> = emptyList(),
        isSearching: Boolean = false,
        error: String? = null,
        isRefreshing: Boolean = false,
        showWifiRequired: Boolean = !isWifiEnabled,
        hasLoadedSettings: Boolean = true,
        transportMode: TransportMode? = null,
        bleEnabled: Boolean = false
    ): DiscoveryViewModel {
        val settings = SettingsRepositoryFake()
        runBlocking {
            settings.setTransportMode(
                transportMode ?: if (showWifiRequired) TransportMode.LAN_ONLY else TransportMode.MULTI_PATH
            )
            settings.setBleEnabled(bleEnabled)
        }
        val managerScope = TestScope(dispatcherRule.dispatcher)
        val manager = TransportManager(
            context = ApplicationProvider.getApplicationContext<Context>(),
            settingsRepository = settings,
            injectedManagerScope = managerScope
        )
        val transport = FakeDiscoveryTransport()
        manager.registerTransport("lan", transport)
        val vm = DiscoveryViewModel(manager, FakeWifiChecker(isWifiEnabled), settings)
        fixture = DiscoveryTestFixture(vm, transport, managerScope)

        if (hasLoadedSettings) {
            dispatcherRule.dispatcher.scheduler.runCurrent()
            peers.forEach { peer ->
                transport.emit(
                    TransportEvent.DeviceDiscovered(
                        deviceId = peer.id,
                        deviceName = peer.name,
                        address = peer.address,
                        rssi = peer.rssi,
                        transportType = peer.transportType
                    )
                )
            }
            error?.let { transport.emit(TransportEvent.Error(it)) }
            if (!isSearching) {
                dispatcherRule.dispatcher.scheduler.advanceUntilIdle()
            } else {
                dispatcherRule.dispatcher.scheduler.runCurrent()
            }
            if (isRefreshing) {
                vm.refresh()
                dispatcherRule.dispatcher.scheduler.runCurrent()
            }
        }
        return vm
    }

    @Test fun wifiDisabledShowsTitle() {
        val vm = createVm(isWifiEnabled = false)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("Wi-Fi is disabled").assertIsDisplayed()
        compose.onNodeWithText("Open Wi-Fi Settings").assertIsDisplayed()
    }

    @Test fun unavailableWhenCannotDiscoverShowsGuidanceInsteadOfEmptyState() {
        val vm = createVm(isWifiEnabled = false, showWifiRequired = false)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("Discovery unavailable").assertIsDisplayed()
        compose.onNodeWithText("Turn on Wi-Fi or Bluetooth to find nearby devices").assertIsDisplayed()
        compose.onNodeWithText("Open Settings").assertIsDisplayed()
        compose.onNodeWithText("No devices nearby").assertDoesNotExist()
    }

    @Test fun unavailableDoesNotHideRetainedPeers() {
        val peers = listOf(
            PeerDevice(id = "1", name = "RetainedPeer", address = "192.168.1.2", rssi = -40, transportType = TransportType.LAN)
        )
        val vm = createVm(isWifiEnabled = false, peers = peers, showWifiRequired = false)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("RetainedPeer").assertIsDisplayed()
        compose.onNodeWithText("Discovery unavailable").assertDoesNotExist()
    }

    @Test fun wifiRequiredDoesNotHideRetainedPeers() {
        val peers = listOf(
            PeerDevice(id = "1", name = "RetainedPeer", address = "192.168.1.2", rssi = -40, transportType = TransportType.LAN)
        )
        val vm = createVm(isWifiEnabled = false, peers = peers, showWifiRequired = true)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("RetainedPeer").assertIsDisplayed()
        compose.onNodeWithText("Wi-Fi is disabled").assertDoesNotExist()
    }

    @Test fun unavailableDoesNotHideFatalError() {
        val vm = createVm(isWifiEnabled = false, error = "Transport error", showWifiRequired = false)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("An error occurred").assertIsDisplayed()
        compose.onNodeWithText("Transport error").assertIsDisplayed()
        compose.onNodeWithText("Discovery unavailable").assertDoesNotExist()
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
        compose.onNode(hasContentDescription("Refresh")).assertIsDisplayed().assertIsEnabled()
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

    @Test fun fatalErrorPriorityOverWifiDisabled() {
        val vm = createVm(isWifiEnabled = false, error = "some error")
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNodeWithText("An error occurred").assertIsDisplayed()
        compose.onNodeWithText("some error").assertIsDisplayed()
        compose.onNodeWithText("Wi-Fi is disabled").assertDoesNotExist()
    }

    @Test fun blockedStatesNotShownBeforeSettingsLoad() {
        val vm = createVm(
            isWifiEnabled = false,
            isSearching = true,
            hasLoadedSettings = false,
            showWifiRequired = true
        )
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNode(hasContentDescription("Scanning for nearby devices")).assertIsDisplayed()
        compose.onNodeWithText("Wi-Fi is disabled").assertDoesNotExist()
        compose.onNodeWithText("Discovery unavailable").assertDoesNotExist()
    }

    @Test fun refreshButtonDisabledWhenCannotDiscover() {
        val vm = createVm(isWifiEnabled = false, showWifiRequired = false)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNode(hasContentDescription("Refresh")).assertIsNotEnabled()
    }

    @Test fun refreshButtonDisabledWhileRefreshing() {
        val vm = createVm(isRefreshing = true)
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        compose.onNode(hasContentDescription("Refresh")).assertIsNotEnabled()
    }

    @Test fun refreshIconTintBranches() {
        val refreshing = Color(0xFF111111)
        val disabled = Color(0xFF222222)
        val enabled = Color(0xFF333333)
        assertEquals(
            refreshing,
            discoveryRefreshIconTint(true, false, refreshing, disabled, enabled)
        )
        assertEquals(
            refreshing,
            discoveryRefreshIconTint(true, true, refreshing, disabled, enabled)
        )
        assertEquals(
            disabled,
            discoveryRefreshIconTint(false, false, refreshing, disabled, enabled)
        )
        assertEquals(
            enabled,
            discoveryRefreshIconTint(false, true, refreshing, disabled, enabled)
        )
    }

    @Test fun peerRowPressStateFollowsPeerIdWhenListReorders() {
        val first = PeerDevice(id = "1", name = "FirstPeer", address = "192.168.1.2", rssi = -40, transportType = TransportType.LAN)
        val second = PeerDevice(id = "2", name = "SecondPeer", address = "192.168.1.3", rssi = -40, transportType = TransportType.LAN)
        val vm = createVm(peers = listOf(first, second))
        val fakeTransport = fixture!!.transport
        compose.mainClock.autoAdvance = false
        compose.setContent { DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) } }
        val row = compose.onNodeWithText("SecondPeer")
        val restingWidth = row.fetchSemanticsNode().boundsInRoot.width
        row.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(300)

        // Reorder by driving the real TransportManager and DiscoveryViewModel:
        // losing and rediscovering the first peer moves it behind the pressed one.
        fakeTransport.emit(TransportEvent.DeviceLost(first.id, first.transportType))
        dispatcherRule.dispatcher.scheduler.runCurrent()
        fakeTransport.emit(
            TransportEvent.DeviceDiscovered(
                deviceId = first.id,
                deviceName = first.name,
                address = first.address,
                rssi = first.rssi,
                transportType = first.transportType
            )
        )
        dispatcherRule.dispatcher.scheduler.runCurrent()
        compose.mainClock.advanceTimeBy(300)
        assertTrue(
            "SecondPeer must move above FirstPeer after rediscovery",
            compose.onNodeWithText("SecondPeer").fetchSemanticsNode().boundsInRoot.top <
                compose.onNodeWithText("FirstPeer").fetchSemanticsNode().boundsInRoot.top
        )
        val pressedWidth = compose.onNodeWithText("SecondPeer").fetchSemanticsNode().boundsInRoot.width
        assertTrue(
            "pressed peer row width ($pressedWidth) must stay smaller than resting ($restingWidth) after reorder",
            pressedWidth < restingWidth
        )
        compose.onNodeWithText("SecondPeer").performTouchInput { up() }
        compose.mainClock.autoAdvance = true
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
        val vm = createVm(isWifiEnabled = false, showWifiRequired = false)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides noSettingsActivityContext()) {
                DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) }
            }
        }
        compose.onNodeWithText("Open Settings").performClick()
        dispatcherRule.dispatcher.scheduler.advanceUntilIdle()
        compose.onNodeWithText("Could not open Settings").assertIsDisplayed()
    }

    @Test fun fatalErrorWithWifiRequiredOffersOpenWifiSettingsAction() {
        val vm = createVm(isWifiEnabled = false, error = "Transport error", showWifiRequired = true)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides noSettingsActivityContext()) {
                DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) }
            }
        }
        compose.onNodeWithText("An error occurred").assertIsDisplayed()
        compose.onNodeWithText("Transport error").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("Open Wi-Fi Settings").performClick()
        dispatcherRule.dispatcher.scheduler.advanceUntilIdle()
        compose.onNodeWithText("Could not open Wi-Fi settings").assertIsDisplayed()
    }

    @Test fun fatalErrorWithBleOnlyDisabledOffersOpenSettingsAction() {
        val vm = createVm(
            isWifiEnabled = true,
            error = "Transport error",
            transportMode = TransportMode.BLE_ONLY,
            bleEnabled = false
        )
        compose.setContent {
            CompositionLocalProvider(LocalContext provides noSettingsActivityContext()) {
                DxThemeTestDisc { DiscoveryScreen(viewModel = vm, onPeerClick = {}, onBackClick = {}) }
            }
        }
        compose.onNodeWithText("An error occurred").assertIsDisplayed()
        compose.onNodeWithText("Transport error").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertDoesNotExist()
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
