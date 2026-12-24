package com.p2p.meshify.core.network

import android.content.Context
import android.net.nsd.NsdManager
import app.cash.turbine.test
import com.p2p.meshify.core.common.security.SimplePeerIdProvider
import com.p2p.meshify.core.crypto.DeviceIdentity
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.network.lan.LanTransportImpl
import com.p2p.meshify.domain.model.PeerDevice
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.model.TransportType
import com.p2p.meshify.domain.repository.ISettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Mocks IMeshTransport to simulate LAN/BLE peer discovery. Limitations:
 * this test verifies the TransportManager's own merging/fan-in logic, not the
 * real LAN or BLE transports — on-device transport behavior must still be
 * validated on real hardware.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransportManagerTest {
    private class FakeTransport(
        override val transportName: String,
        override val isAvailable: Boolean = true,
        override val capabilities: Set<TransportCapability> = emptySet(),
    ) : IMeshTransport {
        val eventsFlow = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 64)
        private val _online = MutableStateFlow<Set<String>>(emptySet())
        private val _typing = MutableStateFlow<Set<String>>(emptySet())
        private val _runtime = MutableStateFlow(false)

        override val events: kotlinx.coroutines.flow.Flow<TransportEvent> = eventsFlow
        override val onlinePeers = _online
        override val typingPeers = _typing
        override val runtimeActive = _runtime

        fun setOnlinePeers(peers: Set<String>) {
            _online.value = peers
        }

        fun setRuntimeActive(active: Boolean) {
            _runtime.value = active
        }

        suspend fun emit(event: TransportEvent) {
            eventsFlow.emit(event)
        }

        override suspend fun start() {}

        override suspend fun stop() {}

        override suspend fun startDiscovery() {}

        override suspend fun stopDiscovery() {}

        override suspend fun sendPayload(
            targetDeviceId: String,
            payload: com.p2p.meshify.domain.model.Payload,
        ): Result<Unit> = Result.success(Unit)
    }

    private fun makeManager(scheduler: TestCoroutineScheduler): Pair<TransportManager, TestScope> {
        val context = mockk<android.content.Context>(relaxed = true)
        val settings = mockk<ISettingsRepository>(relaxed = true)
        every { settings.transportMode } returns MutableStateFlow(TransportMode.MULTI_PATH)
        val scope = TestScope(UnconfinedTestDispatcher(scheduler))
        val manager =
            TransportManager(
                context = context,
                settingsRepository = settings,
                injectedManagerScope = scope,
            )
        return manager to scope
    }

    @Test
    fun registerTransport_mergesDiscoveredPeersIntoStateFlow() =
        runTest {
            val (manager, scope) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            manager.registerTransport("lan", lan)

            manager.discoveredPeers.test {
                assertEquals(emptyMap<String, PeerDevice>(), awaitItem())

                lan.emit(
                    TransportEvent.DeviceDiscovered(
                        deviceId = "peerA",
                        deviceName = "Alice",
                        address = "10.0.0.2",
                        rssi = -55,
                        transportType = TransportType.LAN,
                    ),
                )
                scope.advanceUntilIdle()
                val first = awaitItem()
                assertEquals(1, first.size)
                val peerA = first["peerA"]!!
                assertEquals("Alice", peerA.name)
                assertEquals(TransportType.LAN, peerA.transportType)
                assertEquals(-55, peerA.rssi)

                lan.emit(
                    TransportEvent.DeviceDiscovered(
                        deviceId = "peerB",
                        deviceName = "Bob",
                        address = "10.0.0.3",
                        transportType = TransportType.LAN,
                    ),
                )
                scope.advanceUntilIdle()
                val second = awaitItem()
                assertEquals(2, second.size)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun deviceLost_removesPeer() =
        runTest {
            val (manager, scope) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            manager.registerTransport("lan", lan)

            manager.discoveredPeers.test {
                assertEquals(emptyMap<String, PeerDevice>(), awaitItem())
                lan.emit(TransportEvent.DeviceDiscovered("peerA", "Alice", "10.0.0.2"))
                scope.advanceUntilIdle()
                awaitItem()
                lan.emit(TransportEvent.DeviceLost("peerA", TransportType.LAN))
                scope.advanceUntilIdle()
                assertEquals(emptyMap<String, PeerDevice>(), awaitItem())
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun deviceLost_onOneTransport_keepsPeerReachableOnOtherTransport() =
        runTest {
            val (manager, scope) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            val ble = FakeTransport("ble")
            manager.registerTransport("lan", lan)
            manager.registerTransport("ble", ble)

            lan.emit(
                TransportEvent.DeviceDiscovered(
                    deviceId = "peerA",
                    deviceName = "Alice",
                    address = "10.0.0.2",
                    transportType = TransportType.LAN,
                ),
            )
            ble.emit(
                TransportEvent.DeviceDiscovered(
                    deviceId = "peerA",
                    deviceName = "Alice",
                    address = "AA:BB:CC:DD:EE:FF",
                    transportType = TransportType.BLE,
                ),
            )
            scope.advanceUntilIdle()

            assertEquals(1, manager.discoveredPeers.value.size)
            assertEquals(TransportType.BOTH, manager.discoveredPeers.value["peerA"]?.transportType)

            // Losing BLE must not drop a peer still reachable over LAN.
            ble.emit(TransportEvent.DeviceLost("peerA", TransportType.BLE))
            scope.advanceUntilIdle()

            assertEquals(1, manager.discoveredPeers.value.size)
            assertEquals(TransportType.LAN, manager.discoveredPeers.value["peerA"]?.transportType)

            // Losing the last transport removes the peer.
            lan.emit(TransportEvent.DeviceLost("peerA", TransportType.LAN))
            scope.advanceUntilIdle()

            assertTrue(manager.discoveredPeers.value.isEmpty())
        }

    @Test
    fun deviceLost_recomputesAddressAndRssiFromSurvivingTransport() =
        runTest {
            val (manager, scope) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            val ble = FakeTransport("ble")
            manager.registerTransport("lan", lan)
            manager.registerTransport("ble", ble)

            lan.emit(
                TransportEvent.DeviceDiscovered(
                    deviceId = "peerA",
                    deviceName = "Alice",
                    address = "10.0.0.2",
                    rssi = -60,
                    transportType = TransportType.LAN,
                ),
            )
            ble.emit(
                TransportEvent.DeviceDiscovered(
                    deviceId = "peerA",
                    deviceName = "Alice",
                    address = "AA:BB:CC:DD:EE:FF",
                    rssi = -45,
                    transportType = TransportType.BLE,
                ),
            )
            scope.advanceUntilIdle()

            val both = manager.discoveredPeers.value.getValue("peerA")
            assertEquals(TransportType.BOTH, both.transportType)
            assertEquals("10.0.0.2", both.address)
            assertEquals(-45, both.rssi)

            // Losing LAN must expose the surviving BLE address and signal.
            lan.emit(TransportEvent.DeviceLost("peerA", TransportType.LAN))
            scope.advanceUntilIdle()

            val bleOnly = manager.discoveredPeers.value.getValue("peerA")
            assertEquals(TransportType.BLE, bleOnly.transportType)
            assertEquals("AA:BB:CC:DD:EE:FF", bleOnly.address)
            assertEquals(-45, bleOnly.rssi)
        }

    @Test
    fun deviceLost_strongerLostTransport_dropsStaleRssi() =
        runTest {
            val (manager, scope) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            val ble = FakeTransport("ble")
            manager.registerTransport("lan", lan)
            manager.registerTransport("ble", ble)

            lan.emit(
                TransportEvent.DeviceDiscovered(
                    deviceId = "peerA",
                    deviceName = "Alice",
                    address = "10.0.0.2",
                    rssi = -60,
                    transportType = TransportType.LAN,
                ),
            )
            ble.emit(
                TransportEvent.DeviceDiscovered(
                    deviceId = "peerA",
                    deviceName = "Alice",
                    address = "AA:BB:CC:DD:EE:FF",
                    rssi = -45,
                    transportType = TransportType.BLE,
                ),
            )
            scope.advanceUntilIdle()

            ble.emit(TransportEvent.DeviceLost("peerA", TransportType.BLE))
            scope.advanceUntilIdle()

            val lanOnly = manager.discoveredPeers.value.getValue("peerA")
            assertEquals(TransportType.LAN, lanOnly.transportType)
            assertEquals("10.0.0.2", lanOnly.address)
            assertEquals(-60, lanOnly.rssi)
        }

    @Test
    fun deviceDiscovered_both_tracksBothTransportsAndSurvivesSingleLoss() =
        runTest {
            val (manager, scope) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            manager.registerTransport("lan", lan)

            lan.emit(
                TransportEvent.DeviceDiscovered(
                    deviceId = "peerA",
                    deviceName = "Alice",
                    address = "10.0.0.2",
                    rssi = -50,
                    transportType = TransportType.BOTH,
                ),
            )
            scope.advanceUntilIdle()
            assertEquals(TransportType.BOTH, manager.discoveredPeers.value.getValue("peerA").transportType)

            lan.emit(TransportEvent.DeviceLost("peerA", TransportType.BLE))
            scope.advanceUntilIdle()
            val lanOnly = manager.discoveredPeers.value.getValue("peerA")
            assertEquals(TransportType.LAN, lanOnly.transportType)
            assertEquals("10.0.0.2", lanOnly.address)

            lan.emit(TransportEvent.DeviceLost("peerA", TransportType.LAN))
            scope.advanceUntilIdle()
            assertTrue(manager.discoveredPeers.value.isEmpty())
        }

    @Test
    fun unregisterTransport_dropsOnlyPeersFromThatTransport() =
        runTest {
            val (manager, scope) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            val ble = FakeTransport("ble")
            manager.registerTransport("lan", lan)
            manager.registerTransport("ble", ble)

            lan.emit(
                TransportEvent.DeviceDiscovered(
                    deviceId = "peerA",
                    deviceName = "Alice",
                    address = "10.0.0.2",
                    rssi = -60,
                    transportType = TransportType.LAN,
                ),
            )
            ble.emit(
                TransportEvent.DeviceDiscovered(
                    deviceId = "peerA",
                    deviceName = "Alice",
                    address = "AA:BB:CC:DD:EE:FF",
                    rssi = -45,
                    transportType = TransportType.BLE,
                ),
            )
            ble.emit(
                TransportEvent.DeviceDiscovered(
                    deviceId = "peerB",
                    deviceName = "Bob",
                    address = "AA:BB:CC:DD:EE:01",
                    rssi = -50,
                    transportType = TransportType.BLE,
                ),
            )
            scope.advanceUntilIdle()
            assertEquals(2, manager.discoveredPeers.value.size)

            manager.unregisterTransport("ble")
            scope.advanceUntilIdle()

            assertNull(manager.discoveredPeers.value["peerB"])
            val lanOnly = manager.discoveredPeers.value.getValue("peerA")
            assertEquals(TransportType.LAN, lanOnly.transportType)
            assertEquals("10.0.0.2", lanOnly.address)
            assertEquals(-60, lanOnly.rssi)
        }

    @Test
    fun deviceLost_forTransportThatNeverDiscoveredPeer_keepsPeer() =
        runTest {
            val (manager, scope) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            manager.registerTransport("lan", lan)

            lan.emit(
                TransportEvent.DeviceDiscovered(
                    deviceId = "peerA",
                    deviceName = "Alice",
                    address = "10.0.0.2",
                    transportType = TransportType.LAN,
                ),
            )
            scope.advanceUntilIdle()
            assertEquals(1, manager.discoveredPeers.value.size)

            lan.emit(TransportEvent.DeviceLost("peerA", TransportType.BLE))
            scope.advanceUntilIdle()

            assertEquals(1, manager.discoveredPeers.value.size)
            assertEquals(TransportType.LAN, manager.discoveredPeers.value["peerA"]?.transportType)
        }

    @Test
    fun bleRuntimeActiveForwarder_reRegistrationAndUnregistrationCancelPreviousForwarder() =
        runTest {
            val (manager, scope) = makeManager(testScheduler)
            val bleFirst = FakeTransport("ble")
            manager.registerTransport("ble", bleFirst)
            scope.advanceUntilIdle()

            bleFirst.setRuntimeActive(true)
            scope.advanceUntilIdle()
            assertTrue(manager.bleRuntimeActive.value)

            // Re-registering BLE replaces the forwarder: the new transport's
            // initial value wins, and the old transport can no longer write.
            val bleSecond = FakeTransport("ble")
            manager.registerTransport("ble", bleSecond)
            scope.advanceUntilIdle()
            assertFalse(manager.bleRuntimeActive.value)

            bleSecond.setRuntimeActive(true)
            scope.advanceUntilIdle()
            assertTrue(manager.bleRuntimeActive.value)

            bleFirst.setRuntimeActive(false)
            scope.advanceUntilIdle()
            assertTrue("cancelled forwarder must not write state", manager.bleRuntimeActive.value)

            // Unregistration cancels the current forwarder as well.
            manager.unregisterTransport("ble")
            scope.advanceUntilIdle()
            assertFalse(manager.bleRuntimeActive.value)

            bleSecond.setRuntimeActive(true)
            scope.advanceUntilIdle()
            assertFalse(manager.bleRuntimeActive.value)
        }

    @Test
    fun connectionEvents_doNotChangeDiscoveredPeers() =
        runTest {
            val (manager, scope) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            manager.registerTransport("lan", lan)

            manager.discoveredPeers.test {
                assertEquals(emptyMap<String, PeerDevice>(), awaitItem())
                lan.emit(TransportEvent.DeviceDiscovered("peerA", "Alice", "10.0.0.2"))
                scope.advanceUntilIdle()
                awaitItem()
                lan.emit(TransportEvent.ConnectionEstablished("peerA"))
                lan.emit(TransportEvent.PayloadReceived("peerA", mockk(relaxed = true)))
                scope.advanceUntilIdle()
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun selectBestTransport_multiPath_returnsAllOnlinePeers() =
        runTest {
            val (manager, _) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            val ble = FakeTransport("ble")
            lan.setOnlinePeers(setOf("peerA"))
            ble.setOnlinePeers(setOf("peerA"))
            manager.registerTransport("lan", lan)
            manager.registerTransport("ble", ble)
            manager.setTransportMode(TransportMode.MULTI_PATH)

            val chosen = manager.selectBestTransport("peerA")
            assertEquals(2, chosen.size)
        }

    @Test
    fun selectBestTransport_lanOnly_returnsLanOnly() =
        runTest {
            val (manager, _) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            val ble = FakeTransport("ble")
            lan.setOnlinePeers(setOf("peerA"))
            ble.setOnlinePeers(setOf("peerA"))
            manager.registerTransport("lan", lan)
            manager.registerTransport("ble", ble)
            manager.setTransportMode(TransportMode.LAN_ONLY)

            val chosen = manager.selectBestTransport("peerA")
            assertEquals(1, chosen.size)
            assertEquals("lan", chosen.first().transportName)
        }

    @Test
    fun selectBestTransport_bleOnly_returnsBleOnly() =
        runTest {
            val (manager, _) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            val ble = FakeTransport("ble")
            lan.setOnlinePeers(setOf("peerA"))
            ble.setOnlinePeers(setOf("peerA"))
            manager.registerTransport("lan", lan)
            manager.registerTransport("ble", ble)
            manager.setTransportMode(TransportMode.BLE_ONLY)

            val chosen = manager.selectBestTransport("peerA")
            assertEquals(1, chosen.size)
            assertEquals("ble", chosen.first().transportName)
        }

    @Test
    fun selectBestTransport_auto_prefersTransportWithPeerOnline() =
        runTest {
            val (manager, _) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            val ble = FakeTransport("ble")
            lan.setOnlinePeers(setOf("peerA"))
            ble.setOnlinePeers(emptySet())
            manager.registerTransport("lan", lan)
            manager.registerTransport("ble", ble)
            manager.setTransportMode(TransportMode.AUTO)

            val chosen = manager.selectBestTransport("peerA")
            assertEquals(1, chosen.size)
            assertEquals("lan", chosen.first().transportName)
        }

    @Test
    fun ble_runtimeActive_mirrorsBleTransport() =
        runTest {
            val (manager, scope) = makeManager(testScheduler)
            val lan = FakeTransport("lan")
            val ble = FakeTransport("ble")
            manager.registerTransport("lan", lan)
            manager.registerTransport("ble", ble)
            scope.advanceUntilIdle()

            assertFalse(manager.bleRuntimeActive.value)
            ble.setRuntimeActive(true)
            scope.advanceUntilIdle()
            manager.bleRuntimeActive.test {
                assertTrue(awaitItem())
                cancelAndIgnoreRemainingEvents()
            }

            manager.unregisterTransport("ble")
            scope.advanceUntilIdle()
            assertFalse(manager.bleRuntimeActive.value)
        }

    @Test
    fun getAllTransports_returnsRegisteredNames() {
        val (manager, _) = makeManager(TestCoroutineScheduler())
        val lan = FakeTransport("lan")
        manager.registerTransport("lan", lan)
        assertEquals(1, manager.getAllTransports().size)
        manager.unregisterTransport("lan")
        assertEquals(0, manager.getAllTransports().size)
    }

    @Test
    fun unregisterUnknown_returnsNoop() {
        val (manager, _) = makeManager(TestCoroutineScheduler())
        manager.unregisterTransport("nonexistent")
        // No exception
    }

    /**
     * createDefault is the production DI seam: if the device identity or the
     * key store is dropped here, the LAN transport cannot answer handshakes
     * with a key and every peer stays encryption-unsupported.
     */
    @Test
    fun createDefault_wiresIdentityAndKeyStoreIntoLanTransport() {
        val context = mockk<Context>(relaxed = true)
        every { context.getSystemService(Context.NSD_SERVICE) } returns mockk<NsdManager>(relaxed = true)
        val settings = mockk<ISettingsRepository>(relaxed = true)
        every { settings.transportMode } returns MutableStateFlow(TransportMode.MULTI_PATH)
        val peerIds = mockk<SimplePeerIdProvider>(relaxed = true)
        val identity = mockk<DeviceIdentity>(relaxed = true)
        val store = mockk<PeerPublicKeyStore>(relaxed = true)

        val manager = TransportManager.createDefault(context, settings, peerIds, identity, store)
        val lan = manager.getTransport("lan") as LanTransportImpl

        val identityField =
            LanTransportImpl::class.java
                .getDeclaredField("deviceIdentity")
                .apply { isAccessible = true }
        val storeField =
            LanTransportImpl::class.java
                .getDeclaredField("peerPublicKeyStore")
                .apply { isAccessible = true }
        assertSame(identity, identityField.get(lan))
        assertSame(store, storeField.get(lan))
    }
}
