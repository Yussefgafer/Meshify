package com.p2p.meshify.core.data.repository

import android.content.Context
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.model.TransportType
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Integration of [TransportManager]'s merged flow with real [ChatRepositoryImpl]
 * ingestion: the test forwards events the way MeshifyApp does, so a regression in
 * TransportManager or in the repository breaks these assertions. The app-side
 * forwarder itself is covered separately by `MeshifyAppTest` in :app.
 *
 * This test lives in :core:data rather than :core:network because :core:network must
 * not depend on :core:data; the alternative would invert the module dependency graph.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransportManagerIngestionIntegrationTest {
    private class FakeTransport(
        override val transportName: String,
    ) : IMeshTransport {
        private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 64)
        override val events: Flow<TransportEvent> = _events.asSharedFlow()
        override val isAvailable = true
        override val capabilities = setOf(TransportCapability.LOW_LATENCY)
        override val onlinePeers = MutableStateFlow<Set<String>>(emptySet())
        override val typingPeers = MutableStateFlow<Set<String>>(emptySet())

        override suspend fun start() = Unit

        override suspend fun stop() = Unit

        override suspend fun startDiscovery() = Unit

        override suspend fun stopDiscovery() = Unit

        override suspend fun sendPayload(
            targetDeviceId: String,
            payload: Payload,
        ) = Result.success(Unit)

        suspend fun emit(event: TransportEvent) {
            _events.emit(event)
        }
    }

    private lateinit var context: Context
    private lateinit var database: MeshifyDatabase
    private lateinit var chatDao: ChatDao
    private lateinit var messageDao: MessageDao
    private lateinit var pendingMessageDao: PendingMessageDao
    private lateinit var fileManager: IFileManager
    private lateinit var notificationHelper: NotificationHelper
    private lateinit var settingsRepository: ISettingsRepository

    @Before
    fun setUp() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0

        context = mockk(relaxed = true)
        every { context.applicationContext } returns context
        database = mockk(relaxed = true)
        chatDao = mockk(relaxed = true)
        messageDao = mockk(relaxed = true)
        pendingMessageDao = mockk(relaxed = true)
        fileManager = mockk(relaxed = true)
        notificationHelper = mockk(relaxed = true)
        settingsRepository = mockk(relaxed = true)
        every { settingsRepository.notificationsEnabled } returns flowOf(false)
        every { settingsRepository.notificationSound } returns flowOf(false)
        every { settingsRepository.notificationVibrate } returns flowOf(false)
        coEvery { settingsRepository.getDeviceId() } returns "self-id"
    }

    @After
    fun tearDown() {
        unmockkStatic(android.util.Log::class)
    }

    private fun newManager(scope: CoroutineScope): TransportManager = TransportManager(context, settingsRepository, scope)

    private fun newRepo(manager: TransportManager): ChatRepositoryImpl =
        ChatRepositoryImpl(
            context = context,
            database = database,
            chatDao = chatDao,
            messageDao = messageDao,
            pendingMessageDao = pendingMessageDao,
            transportManager = manager,
            fileManager = fileManager,
            notificationHelper = notificationHelper,
            settingsRepository = settingsRepository,
            messageCipher = null,
        )

    private fun typingPayload(senderId: String) =
        Payload(
            senderId = senderId,
            type = Payload.PayloadType.SYSTEM_CONTROL,
            data = "TYPING_ON".toByteArray(),
        )

    @Test
    fun `LAN payload received reaches ChatRepositoryImpl ingestion`() =
        runTest {
            val manager = newManager(TestScope(UnconfinedTestDispatcher(testScheduler)))
            val lan = FakeTransport("lan")
            manager.registerTransport("lan", lan)
            val repo = newRepo(manager)

            val forwarder =
                launch {
                    manager.getAllEventsFlow().collect { event ->
                        if (event is TransportEvent.PayloadReceived) {
                            repo.handleIncomingPayload(event.deviceId, event.payload)
                        }
                    }
                }

            runCurrent() // let the collector subscribe before the first event
            val payload = typingPayload("peer-a")
            lan.emit(TransportEvent.PayloadReceived("peer-a", payload))
            advanceUntilIdle()

            // The repository was really invoked: its typing state is derived
            // from the forwarded (deviceId, payload) pair, not from the flow.
            assertTrue("peer-a" in repo.typingPeers.value)
            forwarder.cancel()
            repo.close()
        }

    @Test
    fun `BLE registered after LAN delivers events through the same merged flow`() =
        runTest {
            val manager = newManager(TestScope(UnconfinedTestDispatcher(testScheduler)))
            val lan = FakeTransport("lan")
            val ble = FakeTransport("ble")
            manager.registerTransport("lan", lan)
            manager.registerTransport("ble", ble)
            val repo = newRepo(manager)
            val forwarder =
                manager
                    .getAllEventsFlow()
                    .onEach { event ->
                        if (event is TransportEvent.PayloadReceived) {
                            repo.handleIncomingPayload(event.deviceId, event.payload)
                        }
                    }.launchIn(this)

            runCurrent() // let the collector subscribe before the first event
            val lanPayload = typingPayload("lan-peer")
            val blePayload = typingPayload("ble-peer")
            lan.emit(TransportEvent.PayloadReceived("lan-peer", lanPayload))
            ble.emit(TransportEvent.PayloadReceived("ble-peer", blePayload))
            advanceUntilIdle()

            assertTrue("lan-peer" in repo.typingPeers.value)
            assertTrue("ble-peer" in repo.typingPeers.value)
            forwarder.cancel()
            repo.close()
        }

    @Test
    fun `unregistering BLE stops its events while LAN keeps flowing`() =
        runTest {
            val manager = newManager(TestScope(UnconfinedTestDispatcher(testScheduler)))
            val lan = FakeTransport("lan")
            val ble = FakeTransport("ble")
            manager.registerTransport("lan", lan)
            manager.registerTransport("ble", ble)
            val repo = newRepo(manager)
            val forwarder =
                manager
                    .getAllEventsFlow()
                    .onEach { event ->
                        if (event is TransportEvent.PayloadReceived) {
                            repo.handleIncomingPayload(event.deviceId, event.payload)
                        }
                    }.launchIn(this)

            manager.unregisterTransport("ble")
            runCurrent() // let the forwarder subscribe before the first event
            val blePayload = typingPayload("ble-peer")
            ble.emit(TransportEvent.PayloadReceived("ble-peer", blePayload))
            val lanPayload = typingPayload("lan-peer")
            lan.emit(TransportEvent.PayloadReceived("lan-peer", lanPayload))
            advanceUntilIdle()

            assertTrue("ble-peer" !in repo.typingPeers.value)
            assertTrue("lan-peer" in repo.typingPeers.value)
            forwarder.cancel()
            repo.close()
        }

    @Test
    fun `discovered and lost peers update the retained discoveredPeers state`() =
        runTest {
            val manager = newManager(TestScope(UnconfinedTestDispatcher(testScheduler)))
            val lan = FakeTransport("lan")
            manager.registerTransport("lan", lan)

            lan.emit(
                TransportEvent.DeviceDiscovered(
                    deviceId = "peer-a",
                    deviceName = "Alice",
                    address = "10.0.0.5",
                    transportType = TransportType.LAN,
                ),
            )
            advanceUntilIdle()
            assertTrue("peer-a" in manager.discoveredPeers.value)

            lan.emit(TransportEvent.DeviceLost("peer-a", TransportType.LAN))
            advanceUntilIdle()
            assertTrue("peer-a" !in manager.discoveredPeers.value)
        }
}
