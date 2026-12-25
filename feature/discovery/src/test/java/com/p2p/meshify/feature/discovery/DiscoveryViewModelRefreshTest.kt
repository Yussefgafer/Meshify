package com.p2p.meshify.feature.discovery

import com.p2p.meshify.core.domain.interfaces.WifiStateChecker
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.domain.model.PeerDevice
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.model.TransportType
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoveryViewModelRefreshTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var transportManager: TransportManager
    private lateinit var wifiStateChecker: WifiStateChecker
    private lateinit var settings: ISettingsRepository
    private lateinit var eventsFlow: MutableSharedFlow<TransportEvent>

    @Before
    fun setUp() {
        eventsFlow = MutableSharedFlow(extraBufferCapacity = 64)
        transportManager = mockk(relaxed = true)
        wifiStateChecker = mockk(relaxed = true)
        settings = mockk(relaxed = true)
        every { transportManager.getAllEventsFlow() } returns eventsFlow
        every { transportManager.discoveredPeers } returns MutableStateFlow(emptyMap())
        every { wifiStateChecker.isWifiEnabled } returns true
        every { settings.transportMode } returns MutableStateFlow(TransportMode.MULTI_PATH)
        every { settings.bleEnabled } returns MutableStateFlow(false)
        coEvery { transportManager.startDiscoveryOnAll() } returns true
    }

    @Test
    fun refresh_setsRefreshingAndSearchingBeforeStoppingDiscovery() = runTest {
        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        viewModel.refresh()
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.isRefreshing)
        assertTrue(viewModel.uiState.value.isSearching)
        coVerify(exactly = 1) { transportManager.stopDiscoveryOnAll() }
        coVerify(exactly = 0) { transportManager.startDiscoveryOnAll() }
    }

    @Test
    fun refresh_restartsDiscoveryAfterCleanupDelay() = runTest {
        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        viewModel.refresh()
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        mainDispatcherRule.dispatcher.scheduler.advanceTimeBy(199L)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        coVerify(exactly = 0) { transportManager.startDiscoveryOnAll() }

        mainDispatcherRule.dispatcher.scheduler.advanceTimeBy(1L)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        coVerify(exactly = 1) { transportManager.startDiscoveryOnAll() }
    }

    @Test
    fun refresh_finishesLifecycleAfterScanDelay() = runTest {
        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        // Let the init fallback elapse so it is not conflated with refresh's own
        // DISCOVERY_SCAN_DELAY_MS window.
        mainDispatcherRule.dispatcher.scheduler.advanceTimeBy(2_500L)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        viewModel.refresh()
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.isRefreshing)
        assertTrue(viewModel.uiState.value.isSearching)

        mainDispatcherRule.dispatcher.scheduler.advanceTimeBy(200L)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        coVerify(exactly = 1) { transportManager.startDiscoveryOnAll() }

        mainDispatcherRule.dispatcher.scheduler.advanceTimeBy(1_999L)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.isRefreshing)

        mainDispatcherRule.dispatcher.scheduler.advanceTimeBy(1L)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.uiState.value.isRefreshing)
        assertFalse(viewModel.uiState.value.isSearching)
        coVerify(exactly = 1) { transportManager.stopDiscoveryOnAll() }
    }

    @Test
    fun refresh_clearsErrorMessagesBeforeRestartingDiscovery() = runTest {
        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(TransportEvent.Error("previous fatal error"))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        assertEquals("previous fatal error", viewModel.uiState.value.errorMessage)

        viewModel.refresh()
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        assertNull(viewModel.uiState.value.errorMessage)
        assertNull(viewModel.uiState.value.errorMessageRes)
        assertNull(viewModel.uiState.value.nonFatalError)
        assertNull(viewModel.uiState.value.nonFatalErrorRes)
        assertTrue(viewModel.uiState.value.isRefreshing)

        // Also verify the non-fatal lane is cleared on a subsequent refresh cycle
        mainDispatcherRule.dispatcher.scheduler.advanceTimeBy(2_500L)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(discovered("seed", "Seed", -60, TransportType.LAN))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(TransportEvent.Error("transport warning"))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        assertEquals("transport warning", viewModel.uiState.value.nonFatalError)

        viewModel.refresh()
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        assertNull(viewModel.uiState.value.nonFatalError)
    }

    @Test
    fun refresh_checksWifiStateAndDoesNotRestartWhenDiscoveryUnavailable() = runTest {
        every { wifiStateChecker.isWifiEnabled } returns false
        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        viewModel.refresh()
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.uiState.value.isWifiEnabled)
        assertFalse(viewModel.uiState.value.canDiscover)
        assertFalse(viewModel.uiState.value.isRefreshing)
        coVerify(exactly = 0) { transportManager.stopDiscoveryOnAll() }
        coVerify(exactly = 0) { transportManager.startDiscoveryOnAll() }
    }

    @Test
    fun mergeAcrossThreeDiscoveriesKeepsStrongestNameAndBothTransports() = runTest {
        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        eventsFlow.emit(discovered("shared", "Peer_abcd", -80, TransportType.LAN))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(discovered("other", "Temporary", -45, TransportType.BLE))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(TransportEvent.DeviceLost("other", TransportType.BLE))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(discovered("shared", "Alice", -55, TransportType.BLE))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        val peer = viewModel.uiState.value.discoveredPeers.single()
        assertEquals("shared", peer.id)
        assertEquals("Alice", peer.name)
        assertEquals(-55, peer.rssi)
        assertEquals(TransportType.BOTH, peer.transportType)
        assertEquals(1, viewModel.uiState.value.discoveredPeers.size)
    }

    @Test
    fun deviceLostForOneTransportDoesNotRemovePeerDiscoveredOnAnotherTransport() = runTest {
        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        eventsFlow.emit(discovered("shared", "Alice", -70, TransportType.LAN))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(discovered("shared", "Alice", -65, TransportType.BLE))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(TransportEvent.DeviceLost("shared", TransportType.BLE))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(discovered("shared", "Alice", -60, TransportType.LAN))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        val peer = viewModel.uiState.value.discoveredPeers.single()
        assertEquals("shared", peer.id)
        assertEquals("Alice", peer.name)
        assertEquals(-60, peer.rssi)
        assertEquals(TransportType.LAN, peer.transportType)
    }

    @Test
    fun discoveredPeerSeedsFromTransportManagerAtInitialization() = runTest {
        val seededPeer = PeerDevice(
            id = "seeded",
            name = "Seed",
            address = "10.0.0.20",
            rssi = -58,
            transportType = TransportType.LAN
        )
        every { transportManager.discoveredPeers } returns MutableStateFlow(mapOf("seeded" to seededPeer))

        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        assertEquals(listOf(seededPeer), viewModel.uiState.value.discoveredPeers)
    }

    @Test
    fun seededDualTransportPeerSurvivesSingleTransportLost() = runTest {
        val seededPeer = PeerDevice(
            id = "seeded",
            name = "Seed",
            address = "10.0.0.20",
            rssi = -58,
            transportType = TransportType.BOTH
        )
        every { transportManager.discoveredPeers } returns MutableStateFlow(mapOf("seeded" to seededPeer))

        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        assertEquals(listOf(seededPeer), viewModel.uiState.value.discoveredPeers)

        eventsFlow.emit(TransportEvent.DeviceLost("seeded", TransportType.LAN))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        val survivingPeer = viewModel.uiState.value.discoveredPeers.single()
        assertEquals(TransportType.BLE, survivingPeer.transportType)
        assertEquals("10.0.0.20", survivingPeer.address)
        assertEquals(-58, survivingPeer.rssi)

        eventsFlow.emit(TransportEvent.DeviceLost("seeded", TransportType.BLE))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.discoveredPeers.isEmpty())
    }

    @Test
    fun deviceLostRecomputesAddressAndRssiFromSurvivingTransport() = runTest {
        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        eventsFlow.emit(discoveredAt("shared", "Alice", "192.168.1.50", -40, TransportType.LAN))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(discoveredAt("shared", "Alice", "AA:BB:CC:DD:EE:FF", -70, TransportType.BLE))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        var peer = viewModel.uiState.value.discoveredPeers.single()
        assertEquals(TransportType.BOTH, peer.transportType)
        assertEquals("192.168.1.50", peer.address)
        assertEquals(-40, peer.rssi)

        eventsFlow.emit(TransportEvent.DeviceLost("shared", TransportType.LAN))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        peer = viewModel.uiState.value.discoveredPeers.single()
        assertEquals(TransportType.BLE, peer.transportType)
        assertEquals("AA:BB:CC:DD:EE:FF", peer.address)
        assertEquals(-70, peer.rssi)

        eventsFlow.emit(TransportEvent.DeviceLost("shared", TransportType.BLE))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.discoveredPeers.isEmpty())
    }

    @Test
    fun deviceDiscoveredOnSameTransportReplacesAddressAndRssi() = runTest {
        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        eventsFlow.emit(discoveredAt("shared", "Alice", "192.168.1.50", -40, TransportType.LAN))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(discoveredAt("shared", "Alice", "192.168.1.51", -75, TransportType.LAN))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        val peer = viewModel.uiState.value.discoveredPeers.single()
        assertEquals(TransportType.LAN, peer.transportType)
        assertEquals("192.168.1.51", peer.address)
        assertEquals(-75, peer.rssi)
    }

    @Test
    fun refresh_doesNotRestartDiscoveryWhenBleOnlyIsUnavailable() = runTest {
        every { settings.transportMode } returns MutableStateFlow(TransportMode.BLE_ONLY)
        every { settings.bleEnabled } returns MutableStateFlow(false)

        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.uiState.value.canDiscover)
        assertFalse(viewModel.uiState.value.showWifiRequired)

        viewModel.refresh()
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        mainDispatcherRule.dispatcher.scheduler.advanceTimeBy(2_500L)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.uiState.value.isRefreshing)
        assertNull(viewModel.uiState.value.errorMessage)
        coVerify(exactly = 0) { transportManager.stopDiscoveryOnAll() }
        coVerify(exactly = 0) { transportManager.startDiscoveryOnAll() }
    }

    @Test
    fun refresh_startFailureBooleanSurfacesErrorWhenNoPeers() = runTest {
        coEvery { transportManager.startDiscoveryOnAll() } returns false

        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        viewModel.refresh()
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        mainDispatcherRule.dispatcher.scheduler.advanceTimeBy(200L)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        assertNull(viewModel.uiState.value.errorMessage)
        assertEquals(
            R.string.discovery_refresh_failed,
            viewModel.uiState.value.errorMessageRes
        )
        assertNull(viewModel.uiState.value.nonFatalError)
        assertNull(viewModel.uiState.value.nonFatalErrorRes)

        mainDispatcherRule.dispatcher.scheduler.advanceTimeBy(2_000L)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        assertFalse(viewModel.uiState.value.isRefreshing)
        assertFalse(viewModel.uiState.value.isSearching)
    }

    @Test
    fun refresh_startFailureBooleanSurfacesNonFatalErrorAndKeepsPeers() = runTest {
        coEvery { transportManager.startDiscoveryOnAll() } returns false

        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(discovered("seed", "Seed", -60, TransportType.LAN))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        viewModel.refresh()
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        mainDispatcherRule.dispatcher.scheduler.advanceTimeBy(200L)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        assertNull(viewModel.uiState.value.errorMessage)
        assertNull(viewModel.uiState.value.errorMessageRes)
        assertNull(viewModel.uiState.value.nonFatalError)
        assertEquals(
            R.string.discovery_refresh_failed,
            viewModel.uiState.value.nonFatalErrorRes
        )
        assertEquals(listOf("seed"), viewModel.uiState.value.discoveredPeers.map { it.id })
    }

    @Test
    fun blankLanAddressFallsBackToBleAddress() = runTest {
        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        eventsFlow.emit(discoveredAt("shared", "Alice", "", -70, TransportType.LAN))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(discoveredAt("shared", "Alice", "AA:BB:CC:DD:EE:FF", -65, TransportType.BLE))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        val peer = viewModel.uiState.value.discoveredPeers.single()
        assertEquals("AA:BB:CC:DD:EE:FF", peer.address)
        assertEquals(TransportType.BOTH, peer.transportType)
        assertEquals(-65, peer.rssi)
    }

    @Test
    fun identicalNonFatalErrorsEachIncrementTokenAndStaleClearDoesNotClearNewer() = runTest {
        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        eventsFlow.emit(discovered("seed", "Seed", -60, TransportType.LAN))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        eventsFlow.emit(TransportEvent.Error("ble transport down"))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        val firstToken = viewModel.uiState.value.nonFatalErrorToken
        assertEquals("ble transport down", viewModel.uiState.value.nonFatalError)

        eventsFlow.emit(TransportEvent.Error("ble transport down"))
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        val secondToken = viewModel.uiState.value.nonFatalErrorToken
        assertEquals(firstToken + 1, secondToken)
        assertEquals("ble transport down", viewModel.uiState.value.nonFatalError)

        viewModel.clearNonFatalError(firstToken)
        assertEquals("ble transport down", viewModel.uiState.value.nonFatalError)

        viewModel.clearNonFatalError(secondToken)
        assertNull(viewModel.uiState.value.nonFatalError)
    }

    @Test
    fun hasLoadedSettingsStaysFalseUntilBothSettingsFlowsEmit() = runTest {
        val modeFlow = MutableSharedFlow<TransportMode>()
        val bleFlow = MutableSharedFlow<Boolean>()
        every { settings.transportMode } returns modeFlow
        every { settings.bleEnabled } returns bleFlow
        every { wifiStateChecker.isWifiEnabled } returns false

        val viewModel = DiscoveryViewModel(transportManager, wifiStateChecker, settings)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        assertFalse(viewModel.uiState.value.hasLoadedSettings)

        modeFlow.emit(TransportMode.BLE_ONLY)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        assertFalse(viewModel.uiState.value.hasLoadedSettings)

        bleFlow.emit(true)
        mainDispatcherRule.dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.hasLoadedSettings)
        assertTrue(viewModel.uiState.value.canDiscover)
    }

    private fun discovered(
        deviceId: String,
        deviceName: String,
        rssi: Int,
        transportType: TransportType
    ) = TransportEvent.DeviceDiscovered(
        deviceId = deviceId,
        deviceName = deviceName,
        address = "10.0.0.$deviceId",
        rssi = rssi,
        transportType = transportType
    )

    private fun discoveredAt(
        deviceId: String,
        deviceName: String,
        address: String,
        rssi: Int,
        transportType: TransportType
    ) = TransportEvent.DeviceDiscovered(
        deviceId = deviceId,
        deviceName = deviceName,
        address = address,
        rssi = rssi,
        transportType = transportType
    )
}
