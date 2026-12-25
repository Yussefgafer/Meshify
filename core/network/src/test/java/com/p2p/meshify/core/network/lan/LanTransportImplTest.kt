package com.p2p.meshify.core.network.lan

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.p2p.meshify.core.common.security.SimplePeerIdProvider
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.crypto.DeviceIdentity
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.network.HandshakeProtocol
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.domain.model.Handshake
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.domain.repository.ThemeMode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketTimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LanTransportImplTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var settings: FakeSettings
    private lateinit var peerIdProvider: SimplePeerIdProvider
    private lateinit var deviceIdentity: DeviceIdentity
    private lateinit var peerPublicKeyStore: PeerPublicKeyStore
    private lateinit var socketManager: SocketManager
    private lateinit var incomingFlow: MutableSharedFlow<Pair<String, Payload>>
    private lateinit var nsdManager: NsdManager
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var context: Context

    private class FakeSettings : ISettingsRepository {
        private val _displayName = MutableStateFlow("Tester")
        private val _themeMode = MutableStateFlow(ThemeMode.SYSTEM)
        private val _dynamicColorEnabled = MutableStateFlow(true)
        private val _hapticFeedbackEnabled = MutableStateFlow(true)
        private val _isNetworkVisible = MutableStateFlow(true)
        private val _avatarHash = MutableStateFlow<String?>(null)
        private val _seedColor = MutableStateFlow(0)
        private val _bleEnabled = MutableStateFlow(false)
        private val _transportMode = MutableStateFlow(TransportMode.MULTI_PATH)
        private val _hasCompletedOnboarding = MutableStateFlow(false)
        private val _appLanguage = MutableStateFlow("en")
        private val _fontSizeScale = MutableStateFlow(1f)
        private val _notificationsEnabled = MutableStateFlow(true)
        private val _notificationSound = MutableStateFlow(true)
        private val _notificationVibrate = MutableStateFlow(true)
        var deviceIdValue = "self-device-id"
        override val displayName get() = _displayName.asStateFlow()
        override val themeMode get() = _themeMode.asStateFlow()
        override val dynamicColorEnabled get() = _dynamicColorEnabled.asStateFlow()
        override val hapticFeedbackEnabled get() = _hapticFeedbackEnabled.asStateFlow()
        override val isNetworkVisible get() = _isNetworkVisible.asStateFlow()
        override val avatarHash get() = _avatarHash.asStateFlow()
        override val seedColor get() = _seedColor.asStateFlow()
        override val bleEnabled get() = _bleEnabled.asStateFlow()
        override val transportMode get() = _transportMode.asStateFlow()
        override val hasCompletedOnboarding get() = _hasCompletedOnboarding.asStateFlow()
        override val appLanguage get() = _appLanguage.asStateFlow()
        override val fontSizeScale get() = _fontSizeScale.asStateFlow()
        override val notificationsEnabled get() = _notificationsEnabled.asStateFlow()
        override val notificationSound get() = _notificationSound.asStateFlow()
        override val notificationVibrate get() = _notificationVibrate.asStateFlow()

        override suspend fun getDeviceId(): String = deviceIdValue

        override suspend fun updateDisplayName(name: String): Result<Unit> {
            _displayName.value = name
            return Result.success(Unit)
        }

        override suspend fun setThemeMode(mode: ThemeMode): Result<Unit> {
            _themeMode.value = mode
            return Result.success(Unit)
        }

        override suspend fun setDynamicColor(enabled: Boolean): Result<Unit> {
            _dynamicColorEnabled.value = enabled
            return Result.success(Unit)
        }

        override suspend fun setHapticFeedback(enabled: Boolean): Result<Unit> {
            _hapticFeedbackEnabled.value = enabled
            return Result.success(Unit)
        }

        override suspend fun setNetworkVisibility(visible: Boolean): Result<Unit> {
            _isNetworkVisible.value = visible
            return Result.success(Unit)
        }

        override suspend fun updateAvatarHash(hash: String?): Result<Unit> {
            _avatarHash.value = hash
            return Result.success(Unit)
        }

        override suspend fun setSeedColor(color: Int): Result<Unit> {
            _seedColor.value = color
            return Result.success(Unit)
        }

        override suspend fun setBleEnabled(enabled: Boolean): Result<Unit> {
            _bleEnabled.value = enabled
            return Result.success(Unit)
        }

        override suspend fun setTransportMode(mode: TransportMode): Result<Unit> {
            _transportMode.value = mode
            return Result.success(Unit)
        }

        override suspend fun setOnboardingCompleted(): Result<Unit> {
            _hasCompletedOnboarding.value = true
            return Result.success(Unit)
        }

        override suspend fun resetOnboardingCompleted(): Result<Unit> {
            _hasCompletedOnboarding.value = false
            return Result.success(Unit)
        }

        override suspend fun setAppLanguage(language: String): Result<Unit> {
            _appLanguage.value = language
            return Result.success(Unit)
        }

        override suspend fun setFontSizeScale(scale: Float): Result<Unit> {
            _fontSizeScale.value = scale
            return Result.success(Unit)
        }

        override suspend fun setNotificationsEnabled(enabled: Boolean): Result<Unit> {
            _notificationsEnabled.value = enabled
            return Result.success(Unit)
        }

        override suspend fun setNotificationSound(enabled: Boolean): Result<Unit> {
            _notificationSound.value = enabled
            return Result.success(Unit)
        }

        override suspend fun setNotificationVibrate(enabled: Boolean): Result<Unit> {
            _notificationVibrate.value = enabled
            return Result.success(Unit)
        }

        override suspend fun clearCache(): Result<Unit> = Result.success(Unit)

        override suspend fun exportBackup(): Result<String> = Result.success("{}")

        override suspend fun importBackup(json: String): Result<Unit> = Result.success(Unit)

        override fun getAppVersion(): String = "1.1.5"
    }

    @Before
    fun setUp() {
        settings = FakeSettings()
        settings.deviceIdValue = "self-device-id"

        peerIdProvider = mockk(relaxed = true)
        every { peerIdProvider.getPeerId() } returns "self-peer-id"

        deviceIdentity = mockk(relaxed = true)
        every { deviceIdentity.publicKeyBase64 } returns "test-public-key-base64"

        peerPublicKeyStore = mockk(relaxed = true)

        nsdManager = mockk(relaxed = true)
        connectivityManager = mockk(relaxed = true)

        // replay=1 keeps the payload if the transport's collector is still
        // starting when a test emits — otherwise the event is silently lost
        // under load and the test times out.
        incomingFlow = MutableSharedFlow(replay = 1, extraBufferCapacity = 64)
        socketManager = mockk(relaxed = true)
        every { socketManager.incomingPayloads } returns incomingFlow
        coEvery { socketManager.startListening() } returns Unit
        coEvery { socketManager.stopListening() } returns Unit
        coEvery { socketManager.sendPayload(any(), any()) } returns Result.success(Unit)

        val appContext = mockk<Context>(relaxed = true)
        every { appContext.getSystemService(Context.NSD_SERVICE) } returns nsdManager
        every { appContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        every { appContext.getSystemService(Context.WIFI_SERVICE) } returns mockk(relaxed = true)
        every { appContext.filesDir } returns tmp.newFolder("files")

        context = mockk(relaxed = true)
        every { context.getSystemService(Context.NSD_SERVICE) } returns nsdManager
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        every { context.getSystemService(Context.WIFI_SERVICE) } returns mockk(relaxed = true)
        every { context.applicationContext } returns appContext
        every { context.filesDir } returns appContext.filesDir
    }

    private fun newTransport(): LanTransportImpl =
        LanTransportImpl(context, socketManager, settings, peerIdProvider, deviceIdentity, peerPublicKeyStore)

    @Test
    fun transportMetadata_correct() {
        val t = newTransport()
        assertEquals("lan", t.transportName)
        assertTrue(t.isAvailable)
        assertTrue(t.capabilities.contains(TransportCapability.FILE_TRANSFER))
        assertTrue(t.capabilities.contains(TransportCapability.HIGH_BANDWIDTH))
        assertTrue(t.capabilities.contains(TransportCapability.OFFLINE))
        assertTrue(t.capabilities.contains(TransportCapability.LOW_LATENCY))
        assertEquals(4, t.capabilities.size)
    }

    @Test
    fun onlinePeers_initiallyEmpty() {
        val t = newTransport()
        assertTrue(t.onlinePeers.value.isEmpty())
        assertTrue(t.typingPeers.value.isEmpty())
    }

    @Test
    fun start_idempotent() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(200)
            t.start()
            delay(100)
            t.stop()
            delay(200)
        }

    @Test
    fun stop_beforeStart_doesNotThrow() =
        runTest {
            val t = newTransport()
            t.stop()
        }

    @Test
    fun sendPayload_unknownPeer_returnsFailure() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(250)
            val payload = Payload(senderId = "self-device-id", type = Payload.PayloadType.TEXT, data = "hi".toByteArray())
            val result = t.sendPayload("unknown-peer", payload)
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()!!.message!!.contains("offline", ignoreCase = true))
            t.stop()
            delay(100)
        }

    @Test
    fun sendPayload_knownPeer_successResetsFailure() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(250)
            val peerMapField = LanTransportImpl::class.java.getDeclaredField("peerMap")
            peerMapField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val peerMap = peerMapField.get(t) as java.util.concurrent.ConcurrentHashMap<String, String>
            peerMap["peerA"] = "10.0.0.5"
            val onlineField = LanTransportImpl::class.java.getDeclaredField("_onlinePeers")
            onlineField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val online = onlineField.get(t) as MutableStateFlow<Set<String>>
            online.value = setOf("peerA")

            val payload = Payload(senderId = "self-device-id", type = Payload.PayloadType.TEXT, data = "hello".toByteArray())
            val result = t.sendPayload("peerA", payload)
            assertTrue(result.isSuccess)
            coVerify { socketManager.sendPayload("10.0.0.5", any()) }

            val trackerField = LanTransportImpl::class.java.getDeclaredField("failureTracker")
            trackerField.isAccessible = true
            val tracker = trackerField.get(t) as FailureTracker
            assertEquals(0, tracker.failureCount("peerA"))

            t.stop()
            delay(100)
        }

    @Test
    fun sendPayload_socketTimeout_countsTowardsDeadAndEmitsDeviceLostOnThreshold() =
        runBlocking {
            val t = newTransport()
            coEvery { socketManager.sendPayload(any(), any()) } returns Result.failure(SocketTimeoutException("timeout"))
            t.start()
            delay(300)

            val peerMapField = LanTransportImpl::class.java.getDeclaredField("peerMap")
            peerMapField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val peerMap = peerMapField.get(t) as java.util.concurrent.ConcurrentHashMap<String, String>
            peerMap["victim"] = "10.0.0.99"
            val onlineField = LanTransportImpl::class.java.getDeclaredField("_onlinePeers")
            onlineField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val online = onlineField.get(t) as MutableStateFlow<Set<String>>
            online.value = setOf("victim")

            val payload = Payload(senderId = "self-device-id", type = Payload.PayloadType.TEXT, data = "hi".toByteArray())

            val lostEvents = mutableListOf<TransportEvent>()
            val collector =
                CoroutineScope(Dispatchers.Default).launch {
                    t.events.collect { e ->
                        if (e is TransportEvent.DeviceLost && e.deviceId == "victim") lostEvents.add(e)
                    }
                }
            delay(150)

            repeat(AppConfig.FAILURE_MAX_FAILURES - 1) {
                val r = t.sendPayload("victim", payload)
                assertTrue(r.isFailure)
                assertTrue(lostEvents.isEmpty())
            }
            val final = t.sendPayload("victim", payload)
            assertTrue(final.isFailure)
            withTimeoutOrNull(2000) {
                while (lostEvents.isEmpty()) delay(50)
            }
            assertEquals(1, lostEvents.size)
            assertEquals("victim", (lostEvents.first() as TransportEvent.DeviceLost).deviceId)
            assertFalse(peerMap.containsKey("victim"))
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun sendPayload_connectException_alsoCounts() =
        runBlocking {
            val t = newTransport()
            coEvery { socketManager.sendPayload(any(), any()) } returns Result.failure(ConnectException("refused"))
            t.start()
            delay(300)
            val peerMapField = LanTransportImpl::class.java.getDeclaredField("peerMap")
            peerMapField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val peerMap = peerMapField.get(t) as java.util.concurrent.ConcurrentHashMap<String, String>
            peerMap["peerB"] = "10.0.0.10"
            val payload = Payload(senderId = "self-device-id", type = Payload.PayloadType.TEXT, data = "hi".toByteArray())
            repeat(AppConfig.FAILURE_MAX_FAILURES) {
                t.sendPayload("peerB", payload)
            }
            delay(500)
            assertFalse(peerMap.containsKey("peerB"))
            t.stop()
            delay(100)
        }

    @Test
    fun sendPayload_genericException_doesNotCountTowardsDead() =
        runBlocking {
            val t = newTransport()
            coEvery { socketManager.sendPayload(any(), any()) } returns Result.failure(RuntimeException("generic"))
            t.start()
            delay(300)
            val peerMapField = LanTransportImpl::class.java.getDeclaredField("peerMap")
            peerMapField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val peerMap = peerMapField.get(t) as java.util.concurrent.ConcurrentHashMap<String, String>
            peerMap["peerC"] = "10.0.0.11"
            val payload = Payload(senderId = "self-device-id", type = Payload.PayloadType.TEXT, data = "hi".toByteArray())
            repeat(AppConfig.FAILURE_MAX_FAILURES) {
                t.sendPayload("peerC", payload)
            }
            delay(300)
            assertTrue(peerMap.containsKey("peerC"))
            val trackerField = LanTransportImpl::class.java.getDeclaredField("failureTracker")
            trackerField.isAccessible = true
            val tracker = trackerField.get(t) as FailureTracker
            assertEquals(0, tracker.failureCount("peerC"))
            t.stop()
            delay(100)
        }

    @Test
    fun systemControl_typingUpdatesTypingPeers() =
        runBlocking {
            val t = newTransport()
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            t.start()
            delay(300)
            incomingFlow
                .emit(
                    "192.168.1.10" to
                        Payload(senderId = "peerTypist", type = Payload.PayloadType.SYSTEM_CONTROL, data = "TYPING_ON".toByteArray()),
                )
            withTimeout(2000) { while (!t.typingPeers.value.contains("peerTypist")) delay(50) }
            assertTrue(t.typingPeers.value.contains("peerTypist"))
            // The repository owns the UI-visible typing state; LAN must forward
            // the command as an event, not just update its local set.
            withTimeout(2000) {
                while (
                    synchronized(events) { events.toList() }
                        .filterIsInstance<TransportEvent.PayloadReceived>()
                        .none { it.deviceId == "peerTypist" && String(it.payload.data) == "TYPING_ON" }
                ) {
                    delay(50)
                }
            }
            assertTrue(
                synchronized(events) { events.toList() }
                    .filterIsInstance<TransportEvent.PayloadReceived>()
                    .any { it.deviceId == "peerTypist" && String(it.payload.data) == "TYPING_ON" },
            )

            incomingFlow
                .emit(
                    "192.168.1.10" to
                        Payload(senderId = "peerTypist", type = Payload.PayloadType.SYSTEM_CONTROL, data = "TYPING_OFF".toByteArray()),
                )
            withTimeout(2000) { while (t.typingPeers.value.contains("peerTypist")) delay(50) }
            assertFalse(t.typingPeers.value.contains("peerTypist"))
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun systemControl_pingTriggersPong() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(350)
            val peerMapField = LanTransportImpl::class.java.getDeclaredField("peerMap")
            peerMapField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val peerMap = peerMapField.get(t) as java.util.concurrent.ConcurrentHashMap<String, String>
            peerMap["pinger"] = "192.168.1.20"
            incomingFlow
                .emit(
                    "192.168.1.20" to Payload(senderId = "pinger", type = Payload.PayloadType.SYSTEM_CONTROL, data = "PING".toByteArray()),
                )
            delay(800)
            coVerify(timeout = 2000) {
                socketManager.sendPayload(any(), match { it.type == Payload.PayloadType.SYSTEM_CONTROL && String(it.data) == "PONG" })
            }
            t.stop()
            delay(100)
        }

    @Test
    fun systemControl_unknownCommand_ignored() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(300)
            incomingFlow
                .emit(
                    "192.168.1.20" to
                        Payload(senderId = "someone", type = Payload.PayloadType.SYSTEM_CONTROL, data = "UNKNOWN_CMD".toByteArray()),
                )
            delay(300)
            assertTrue(t.typingPeers.value.isEmpty())
            t.stop()
            delay(100)
        }

    @Test
    fun handshake_validJson_emitsPayloadAndStoresKeyWhenPresent() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(300)
            val handshake = Handshake(name = "Alice", avatarHash = null, publicKeyBase64 = null)
            val payload =
                Payload(senderId = "peerAlice", type = Payload.PayloadType.HANDSHAKE, data = Json.encodeToString(handshake).toByteArray())
            val received = mutableListOf<TransportEvent>()
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { received.add(it) } }
            delay(150)
            incomingFlow.emit("10.0.0.2" to payload)
            withTimeout(3000) {
                while (received.filterIsInstance<TransportEvent.PayloadReceived>().isEmpty()) delay(50)
            }
            val payloadEvents = received.filterIsInstance<TransportEvent.PayloadReceived>()
            assertTrue(payloadEvents.isNotEmpty())
            val last = payloadEvents.last()
            assertEquals("peerAlice", last.deviceId)
            val display = Json.decodeFromString<Handshake>(String(last.payload.data))
            assertEquals("Alice", display.name)
            assertEquals(null, display.avatarHash)
            verify { peerPublicKeyStore.markPeerAsUnsupported("peerAlice") }
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun handshake_withPublicKey_storesKey() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(300)
            val fakeKey = "fake-base64-key"
            val handshake = Handshake(name = "Bob", publicKeyBase64 = fakeKey)
            val payload =
                Payload(senderId = "peerBob", type = Payload.PayloadType.HANDSHAKE, data = Json.encodeToString(handshake).toByteArray())
            incomingFlow.emit("10.0.0.3" to payload)
            delay(700)
            verify { peerPublicKeyStore.applyHandshake("peerBob", fakeKey, null) }
            t.stop()
            delay(100)
        }

    @Test
    fun handshake_legacyHeloFormat_isMalformedAndDoesNotTouchKeyState() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(300)
            val payload = Payload(senderId = "legacyPeer", type = Payload.PayloadType.HANDSHAKE, data = "HELO_LegacyName".toByteArray())
            val received = mutableListOf<TransportEvent>()
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { received.add(it) } }
            delay(150)
            incomingFlow.emit("10.0.0.4" to payload)
            withTimeout(3000) {
                while (received.filterIsInstance<TransportEvent.PayloadReceived>().none { it.deviceId == "legacyPeer" }) delay(50)
            }
            val display =
                received
                    .filterIsInstance<TransportEvent.PayloadReceived>()
                    .first { it.deviceId == "legacyPeer" }
                    .payload
            val parsed = Json.decodeFromString<Handshake>(String(display.data))
            assertEquals(HandshakeProtocol.UNKNOWN_NAME, parsed.name)
            verify(exactly = 0) { peerPublicKeyStore.applyHandshake(any(), any(), any()) }
            verify(exactly = 0) { peerPublicKeyStore.markPeerAsUnsupported(any()) }
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun handshake_duplicatePeer_emitsOnlyOnce() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(300)
            val hs = Handshake(name = "Charlie")
            val p = Payload(senderId = "peerCharlie", type = Payload.PayloadType.HANDSHAKE, data = Json.encodeToString(hs).toByteArray())
            val events = mutableListOf<TransportEvent>()
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            delay(150)
            incomingFlow.emit("10.0.0.5" to p)
            delay(600)
            val afterFirst = events.filterIsInstance<TransportEvent.PayloadReceived>().count { it.deviceId == "peerCharlie" }
            incomingFlow.emit("10.0.0.5" to p)
            delay(600)
            val afterSecond = events.filterIsInstance<TransportEvent.PayloadReceived>().count { it.deviceId == "peerCharlie" }
            assertEquals(afterFirst + 1, afterSecond)
            collector.cancel()
            t.stop()
            delay(100)
        }

    /**
     * Regression: the inbound collector registers the sender in peerMap BEFORE
     * dispatching, and handleHandshake used to gate its answer on
     * `!peerMap.containsKey(senderId)`. That gate was always false, so the
     * initiator never received our public key; its first encrypted message
     * failed with PublicKeyUnavailable and was rolled back ("key pending").
     * A fresh handshake must ALWAYS be answered, directly at the socket
     * address that delivered it.
     */
    @Test
    fun handshake_freshFromPeer_alwaysAnsweredWithKeyAtSourceAddress() =
        runBlocking {
            val sent = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Payload>>())
            val aliceSocket = mockk<SocketManager>(relaxed = true)
            val aliceIncoming = MutableSharedFlow<Pair<String, Payload>>(replay = 1, extraBufferCapacity = 64)
            every { aliceSocket.incomingPayloads } returns aliceIncoming
            coEvery { aliceSocket.startListening() } returns Unit
            coEvery { aliceSocket.stopListening() } returns Unit
            coEvery { aliceSocket.sendPayload(any(), any()) } answers {
                sent.add(firstArg<String>() to secondArg<Payload>())
                Result.success(Unit)
            }

            val aliceSettings = FakeSettings().apply { deviceIdValue = "alice-device-id" }
            val aliceStore = mockk<PeerPublicKeyStore>(relaxed = true)
            val aliceIdentity = mockk<DeviceIdentity>(relaxed = true)
            every { aliceIdentity.publicKeyBase64 } returns "alice-public-key"

            val alice =
                LanTransportImpl(
                    context,
                    aliceSocket,
                    aliceSettings,
                    mockk(relaxed = true),
                    aliceIdentity,
                    aliceStore,
                )
            alice.start()
            delay(300)

            val bobIdentity = mockk<DeviceIdentity>(relaxed = true)
            every { bobIdentity.publicKeyBase64 } returns "bob-public-key"
            val bobHandshake =
                checkNotNull(
                    HandshakeProtocol.buildPayload(
                        senderId = "bob-device-id",
                        name = "Bob",
                        avatarHash = null,
                        identity = bobIdentity,
                        isReply = false,
                    ),
                )

            aliceIncoming.emit("10.0.0.2" to bobHandshake)

            val reply =
                withTimeout(3000) {
                    var found: Pair<String, Payload>? = null
                    while (found == null) {
                        found = sent.firstOrNull { it.second.type == Payload.PayloadType.HANDSHAKE }
                        if (found == null) delay(20)
                    }
                    found
                }

            assertEquals("10.0.0.2", reply.first)
            val parsedReply = HandshakeProtocol.parse(String(reply.second.data))
            assertTrue(parsedReply is HandshakeProtocol.ParsedHandshake.Valid)
            val replyHandshake = (parsedReply as HandshakeProtocol.ParsedHandshake.Valid).handshake
            assertEquals(HandshakeProtocol.VERSION_REPLY, replyHandshake.version)
            assertTrue("The answer must be marked as a reply", !HandshakeProtocol.requiresReply(replyHandshake))
            assertEquals("alice-public-key", replyHandshake.publicKeyBase64)
            verify { aliceStore.applyHandshake("bob-device-id", "bob-public-key", "") }

            alice.stop()
            delay(100)
        }

    @Test
    fun handshake_reply_isNeverAnsweredAgain() =
        runBlocking {
            val sent = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Payload>>())
            val aliceSocket = mockk<SocketManager>(relaxed = true)
            val aliceIncoming = MutableSharedFlow<Pair<String, Payload>>(replay = 1, extraBufferCapacity = 64)
            every { aliceSocket.incomingPayloads } returns aliceIncoming
            coEvery { aliceSocket.startListening() } returns Unit
            coEvery { aliceSocket.stopListening() } returns Unit
            coEvery { aliceSocket.sendPayload(any(), any()) } answers {
                sent.add(firstArg<String>() to secondArg<Payload>())
                Result.success(Unit)
            }

            val alice =
                LanTransportImpl(
                    context,
                    aliceSocket,
                    FakeSettings().apply { deviceIdValue = "alice-device-id" },
                    mockk(relaxed = true),
                    mockk(relaxed = true),
                    mockk(relaxed = true),
                )
            val received = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { alice.events.collect { received.add(it) } }
            alice.start()
            delay(300)

            val replyHandshake =
                checkNotNull(
                    HandshakeProtocol.buildPayload(
                        senderId = "bob-device-id",
                        name = "Bob",
                        avatarHash = null,
                        identity = null,
                        isReply = true,
                    ),
                )
            aliceIncoming.emit("10.0.0.2" to replyHandshake)
            // Positive signal first: a fixed sleep could make this negative
            // assertion vacuous on a slow CI if the collector had not run yet.
            withTimeout(3000) {
                while (received.none { it is TransportEvent.PayloadReceived && it.deviceId == "bob-device-id" }) {
                    delay(20)
                }
            }
            delay(200)

            assertTrue(
                "A reply must never be answered — otherwise two peers ping-pong forever",
                sent.none { it.second.type == Payload.PayloadType.HANDSHAKE },
            )

            collector.cancel()
            alice.stop()
            delay(100)
        }

    @Test
    fun startDiscovery_idempotent() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(300)
            t.startDiscovery()
            delay(200)
            t.startDiscovery()
            delay(200)
            t.stopDiscovery()
            delay(200)
            t.stop()
            delay(100)
        }

    @Test
    fun avatarResponsePayload_emitsPayloadReceived() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(300)
            val payload =
                Payload(
                    senderId = "peerAvatar",
                    type = Payload.PayloadType.AVATAR_RESPONSE,
                    data = "avatar-bytes".toByteArray(),
                )
            val events = mutableListOf<TransportEvent>()
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            delay(150)
            incomingFlow.emit("10.0.0.7" to payload)
            withTimeout(3000) {
                while (events.filterIsInstance<TransportEvent.PayloadReceived>().none { it.deviceId == "peerAvatar" }) delay(50)
            }
            assertTrue(
                events.filterIsInstance<TransportEvent.PayloadReceived>().any {
                    it.deviceId == "peerAvatar" && it.payload.type == Payload.PayloadType.AVATAR_RESPONSE
                },
            )
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun stopDiscovery_beforeStart_doesNotThrow() =
        runTest {
            val t = newTransport()
            t.stopDiscovery()
        }

    @Test
    fun textPayload_emitsPayloadReceived() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(300)
            val payload = Payload(senderId = "peerMsg", type = Payload.PayloadType.TEXT, data = "hello".toByteArray())
            val events = mutableListOf<TransportEvent>()
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            delay(150)
            incomingFlow.emit("10.0.0.6" to payload)
            withTimeout(3000) {
                while (events.filterIsInstance<TransportEvent.PayloadReceived>().none { it.deviceId == "peerMsg" }) delay(50)
            }
            assertTrue(
                events.filterIsInstance<TransportEvent.PayloadReceived>().any {
                    it.deviceId == "peerMsg" && it.payload.type == Payload.PayloadType.TEXT
                },
            )
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun incomingText_addsToPeerMapAndOnlinePeers() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(300)
            val payload = Payload(senderId = "newPeer", type = Payload.PayloadType.TEXT, data = "hi".toByteArray())
            incomingFlow.emit("192.168.1.99" to payload)
            withTimeout(2000) { while (!t.onlinePeers.value.contains("newPeer")) delay(50) }
            assertTrue(t.onlinePeers.value.contains("newPeer"))
            val mapField = LanTransportImpl::class.java.getDeclaredField("peerMap")
            mapField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val map = mapField.get(t) as java.util.concurrent.ConcurrentHashMap<String, String>
            assertEquals("192.168.1.99", map["newPeer"])
            t.stop()
            delay(100)
        }

    // Inbound-source regression coverage: behind a proxy, port forward, or
    // NAT bridge the accepted socket source is the proxy itself (often
    // 127.0.0.1). That source must never overwrite the NSD-resolved peer
    // route, and it must only become a route when no resolved address
    // exists and the source is a usable peer address.

    @Test
    fun isUsablePeerAddress_rejectsLoopbackUnspecifiedMulticastAndNonLiterals() {
        assertFalse(LanTransportImpl.isUsablePeerAddress("127.0.0.1"))
        assertFalse(LanTransportImpl.isUsablePeerAddress("127.0.1.5"))
        assertFalse(LanTransportImpl.isUsablePeerAddress("::1"))
        assertFalse(LanTransportImpl.isUsablePeerAddress("0.0.0.0"))
        assertFalse(LanTransportImpl.isUsablePeerAddress("::"))
        assertFalse(LanTransportImpl.isUsablePeerAddress("224.0.0.1"))
        assertFalse(LanTransportImpl.isUsablePeerAddress("255.255.255.255"))
        assertFalse(LanTransportImpl.isUsablePeerAddress("::127.0.0.1"))
        assertFalse(LanTransportImpl.isUsablePeerAddress("::ffff:127.0.0.1"))
        assertFalse(LanTransportImpl.isUsablePeerAddress("unknown"))
        assertFalse(LanTransportImpl.isUsablePeerAddress(""))
        assertFalse(LanTransportImpl.isUsablePeerAddress("phone.local"))
        assertFalse(LanTransportImpl.isUsablePeerAddress("999.1.1.1"))
        assertTrue(LanTransportImpl.isUsablePeerAddress("192.168.1.5"))
        assertTrue(LanTransportImpl.isUsablePeerAddress("10.0.0.2"))
        assertTrue(LanTransportImpl.isUsablePeerAddress("8.8.8.8"))
        assertTrue(LanTransportImpl.isUsablePeerAddress("fe80::1%wlan0"))
        assertTrue(LanTransportImpl.isUsablePeerAddress("fd00::1"))
        assertTrue(LanTransportImpl.isUsablePeerAddress("::ffff:192.168.1.5"))
    }

    @Test
    fun ingress_loopbackSource_doesNotOverwriteResolvedRoute() =
        runBlocking {
            val t = newTransport()
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            t.start()
            delay(300)
            // Route the peer's real address was resolved to before the
            // proxied payload arrived.
            peerMapOf(t)["peerProxied"] = "192.168.1.5"
            val payload = Payload(senderId = "peerProxied", type = Payload.PayloadType.TEXT, data = "hi".toByteArray())
            incomingFlow.emit("127.0.0.1" to payload)
            withTimeout(3000) {
                while (
                    synchronized(events) { events.toList() }
                        .filterIsInstance<TransportEvent.PayloadReceived>()
                        .none { it.deviceId == "peerProxied" }
                ) {
                    delay(20)
                }
            }
            assertEquals("192.168.1.5", peerMapOf(t)["peerProxied"])
            assertTrue(t.onlinePeers.value.contains("peerProxied"))
            val result =
                t.sendPayload(
                    "peerProxied",
                    Payload(senderId = "self-device-id", type = Payload.PayloadType.TEXT, data = "reply".toByteArray()),
                )
            assertTrue(result.isSuccess)
            coVerify { socketManager.sendPayload("192.168.1.5", any()) }
            coVerify(exactly = 0) { socketManager.sendPayload("127.0.0.1", any()) }
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun ingress_gatewaySource_doesNotOverwriteResolvedRoute() =
        runBlocking {
            val t = newTransport()
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            t.start()
            delay(300)
            peerMapOf(t)["peerProxied"] = "192.168.1.5"
            val payload = Payload(senderId = "peerProxied", type = Payload.PayloadType.TEXT, data = "hi".toByteArray())
            // The LAN gateway address is a well-formed IP literal, so only
            // preserving the resolved route protects against it.
            incomingFlow.emit("192.168.1.1" to payload)
            withTimeout(3000) {
                while (
                    synchronized(events) { events.toList() }
                        .filterIsInstance<TransportEvent.PayloadReceived>()
                        .none { it.deviceId == "peerProxied" }
                ) {
                    delay(20)
                }
            }
            assertEquals("192.168.1.5", peerMapOf(t)["peerProxied"])
            collector.cancel()
            t.stop()
            delay(100)
        }

    /**
     * Documented accepted risk, counterpart to the test above: with no
     * resolved route a gateway/proxy source is a well-formed IP literal
     * indistinguishable from a real peer, so it is pinned as the fallback
     * route. Excluding the DHCP gateway specifically would need live
     * network state in the ingress path. Recovery relies on a later NSD
     * resolution overwriting the route, or on connection failures evicting
     * it through the failure tracker.
     */
    @Test
    fun ingress_gatewaySourceWithoutRoute_becomesFallbackRoute_documentedRisk() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(300)
            val payload = Payload(senderId = "peerViaGateway", type = Payload.PayloadType.TEXT, data = "hi".toByteArray())
            incomingFlow.emit("192.168.1.1" to payload)
            withTimeout(3000) { while (!t.onlinePeers.value.contains("peerViaGateway")) delay(20) }
            assertEquals("192.168.1.1", peerMapOf(t)["peerViaGateway"])
            t.stop()
            delay(100)
        }

    @Test
    fun ingress_loopbackSourceWithoutRoute_createsNoRoute() =
        runBlocking {
            val t = newTransport()
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            t.start()
            delay(300)
            val payload = Payload(senderId = "peerUnknown", type = Payload.PayloadType.TEXT, data = "hi".toByteArray())
            incomingFlow.emit("127.0.0.1" to payload)
            withTimeout(3000) {
                while (
                    synchronized(events) { events.toList() }
                        .filterIsInstance<TransportEvent.PayloadReceived>()
                        .none { it.deviceId == "peerUnknown" }
                ) {
                    delay(20)
                }
            }
            delay(300)
            assertFalse(peerMapOf(t).containsKey("peerUnknown"))
            assertFalse(t.onlinePeers.value.contains("peerUnknown"))
            val result =
                t.sendPayload(
                    "peerUnknown",
                    Payload(senderId = "self-device-id", type = Payload.PayloadType.TEXT, data = "reply".toByteArray()),
                )
            assertTrue(result.isFailure)
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun ingress_usableSourceWithoutRoute_becomesFallbackRoute() =
        runBlocking {
            val t = newTransport()
            t.start()
            delay(300)
            val payload = Payload(senderId = "peerInbound", type = Payload.PayloadType.TEXT, data = "hi".toByteArray())
            incomingFlow.emit("192.168.1.99" to payload)
            withTimeout(3000) { while (!t.onlinePeers.value.contains("peerInbound")) delay(20) }
            assertEquals("192.168.1.99", peerMapOf(t)["peerInbound"])
            val result =
                t.sendPayload(
                    "peerInbound",
                    Payload(senderId = "self-device-id", type = Payload.PayloadType.TEXT, data = "reply".toByteArray()),
                )
            assertTrue(result.isSuccess)
            coVerify { socketManager.sendPayload("192.168.1.99", any()) }
            t.stop()
            delay(100)
        }

    // A route already stored in peerMap is not trusted either: a loopback
    // entry written before route validation existed (or by a resolver on a
    // bridged segment) must be replaced by a usable source, never preserved.
    // Preserving it would route every reply into this device's own listener,
    // where the write succeeds, the failure tracker resets, and eviction
    // never fires.

    @Test
    fun ingress_unusableStoredLoopbackRoute_replacedByUsableSource() =
        runBlocking {
            val t = newTransport()
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            t.start()
            delay(300)
            peerMapOf(t)["peerPoisoned"] = "127.0.0.1"
            val payload = Payload(senderId = "peerPoisoned", type = Payload.PayloadType.TEXT, data = "hi".toByteArray())
            incomingFlow.emit("192.168.1.20" to payload)
            withTimeout(3000) {
                while (
                    synchronized(events) { events.toList() }
                        .filterIsInstance<TransportEvent.PayloadReceived>()
                        .none { it.deviceId == "peerPoisoned" }
                ) {
                    delay(20)
                }
            }
            assertEquals("192.168.1.20", peerMapOf(t)["peerPoisoned"])
            assertTrue(t.onlinePeers.value.contains("peerPoisoned"))
            val result =
                t.sendPayload(
                    "peerPoisoned",
                    Payload(senderId = "self-device-id", type = Payload.PayloadType.TEXT, data = "reply".toByteArray()),
                )
            assertTrue(result.isSuccess)
            coVerify { socketManager.sendPayload("192.168.1.20", any()) }
            coVerify(exactly = 0) { socketManager.sendPayload("127.0.0.1", any()) }
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun ingress_unusableStoredRouteAndSource_entryRemoved() =
        runBlocking {
            val t = newTransport()
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            t.start()
            delay(300)
            peerMapOf(t)["peerPoisoned"] = "127.0.0.1"
            val payload = Payload(senderId = "peerPoisoned", type = Payload.PayloadType.TEXT, data = "hi".toByteArray())
            incomingFlow.emit("127.0.0.1" to payload)
            withTimeout(3000) {
                while (
                    synchronized(events) { events.toList() }
                        .filterIsInstance<TransportEvent.PayloadReceived>()
                        .none { it.deviceId == "peerPoisoned" }
                ) {
                    delay(20)
                }
            }
            delay(300)
            assertFalse(peerMapOf(t).containsKey("peerPoisoned"))
            assertFalse(t.onlinePeers.value.contains("peerPoisoned"))
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun handshake_unusableStoredLoopbackRoute_replacedAndNeverDiscoveredAsLoopback() =
        runBlocking {
            val sent = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Payload>>())
            val aliceSocket = mockk<SocketManager>(relaxed = true)
            val aliceIncoming = MutableSharedFlow<Pair<String, Payload>>(replay = 1, extraBufferCapacity = 64)
            every { aliceSocket.incomingPayloads } returns aliceIncoming
            coEvery { aliceSocket.startListening() } returns Unit
            coEvery { aliceSocket.stopListening() } returns Unit
            coEvery { aliceSocket.sendPayload(any(), any()) } answers {
                sent.add(firstArg<String>() to secondArg<Payload>())
                Result.success(Unit)
            }
            val alice =
                LanTransportImpl(
                    context,
                    aliceSocket,
                    FakeSettings().apply { deviceIdValue = "alice-device-id" },
                    mockk(relaxed = true),
                    mockk(relaxed = true),
                    mockk(relaxed = true),
                )
            peerMapOf(alice)["bob-device-id"] = "127.0.0.1"
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { alice.events.collect { events.add(it) } }
            alice.start()
            delay(300)

            val bobHandshake =
                checkNotNull(
                    HandshakeProtocol.buildPayload(
                        senderId = "bob-device-id",
                        name = "Bob",
                        avatarHash = null,
                        identity = null,
                        isReply = false,
                    ),
                )
            aliceIncoming.emit("192.168.1.20" to bobHandshake)

            withTimeout(3000) {
                while (
                    synchronized(events) { events.toList() }
                        .filterIsInstance<TransportEvent.DeviceDiscovered>()
                        .none { it.deviceId == "bob-device-id" }
                ) {
                    delay(20)
                }
            }
            val discovered =
                synchronized(events) { events.toList() }
                    .filterIsInstance<TransportEvent.DeviceDiscovered>()
                    .filter { it.deviceId == "bob-device-id" }
            assertTrue(discovered.isNotEmpty())
            assertTrue(discovered.all { it.address != "127.0.0.1" })
            assertEquals("192.168.1.20", discovered.first().address)
            assertEquals("192.168.1.20", peerMapOf(alice)["bob-device-id"])

            val reply =
                withTimeout(3000) {
                    var found: Pair<String, Payload>? = null
                    while (found == null) {
                        found = synchronized(sent) { sent.firstOrNull { it.second.type == Payload.PayloadType.HANDSHAKE } }
                        if (found == null) delay(20)
                    }
                    found
                }
            assertEquals("192.168.1.20", reply.first)
            assertTrue(
                synchronized(sent) { sent.toList() }.none { it.first == "127.0.0.1" },
            )

            collector.cancel()
            alice.stop()
            delay(100)
        }

    @Test
    @Suppress("DEPRECATION")
    fun discovery_onServiceResolved_loopbackAddress_ignoredWithoutRouteOrHandshake() =
        runBlocking {
            val resolveListeners =
                java.util.Collections.synchronizedList(mutableListOf<NsdManager.ResolveListener>())
            every {
                nsdManager.resolveService(any<NsdServiceInfo>(), any<NsdManager.ResolveListener>())
            } answers {
                resolveListeners += secondArg<NsdManager.ResolveListener>()
            }
            val t = newTransport()
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            t.start()
            val listener = awaitDiscoveryListener(t)
            listener.onServiceFound(nsdServiceInfo("Meshify_remote-peer-1"))
            withTimeout(3000) {
                while (resolveListeners.isEmpty()) delay(20)
            }
            resolveListeners[0].onServiceResolved(nsdServiceInfo("Meshify_remote-peer-1", "127.0.0.1"))
            delay(600)
            assertFalse(peerMapOf(t).containsKey("remote-peer-1"))
            assertFalse(t.onlinePeers.value.contains("remote-peer-1"))
            assertTrue(
                synchronized(events) { events.toList() }
                    .filterIsInstance<TransportEvent.DeviceDiscovered>()
                    .none { it.deviceId == "remote-peer-1" },
            )
            coVerify(exactly = 0) {
                socketManager.sendPayload(any(), match { it.type == Payload.PayloadType.HANDSHAKE })
            }
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun handshake_loopbackSourceWithResolvedRoute_repliesAndDiscoversAtResolvedAddress() =
        runBlocking {
            val sent = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Payload>>())
            val aliceSocket = mockk<SocketManager>(relaxed = true)
            val aliceIncoming = MutableSharedFlow<Pair<String, Payload>>(replay = 1, extraBufferCapacity = 64)
            every { aliceSocket.incomingPayloads } returns aliceIncoming
            coEvery { aliceSocket.startListening() } returns Unit
            coEvery { aliceSocket.stopListening() } returns Unit
            coEvery { aliceSocket.sendPayload(any(), any()) } answers {
                sent.add(firstArg<String>() to secondArg<Payload>())
                Result.success(Unit)
            }
            val alice =
                LanTransportImpl(
                    context,
                    aliceSocket,
                    FakeSettings().apply { deviceIdValue = "alice-device-id" },
                    mockk(relaxed = true),
                    mockk(relaxed = true),
                    mockk(relaxed = true),
                )
            peerMapOf(alice)["bob-device-id"] = "192.168.1.5"
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { alice.events.collect { events.add(it) } }
            alice.start()
            delay(300)

            val bobIdentity = mockk<DeviceIdentity>(relaxed = true)
            every { bobIdentity.publicKeyBase64 } returns "bob-public-key"
            val bobHandshake =
                checkNotNull(
                    HandshakeProtocol.buildPayload(
                        senderId = "bob-device-id",
                        name = "Bob",
                        avatarHash = null,
                        identity = bobIdentity,
                        isReply = false,
                    ),
                )
            aliceIncoming.emit("127.0.0.1" to bobHandshake)

            withTimeout(3000) {
                while (
                    synchronized(events) { events.toList() }
                        .filterIsInstance<TransportEvent.DeviceDiscovered>()
                        .none { it.deviceId == "bob-device-id" }
                ) {
                    delay(20)
                }
            }
            val discovered =
                synchronized(events) { events.toList() }
                    .filterIsInstance<TransportEvent.DeviceDiscovered>()
                    .first { it.deviceId == "bob-device-id" }
            assertEquals("192.168.1.5", discovered.address)

            val reply =
                withTimeout(3000) {
                    var found: Pair<String, Payload>? = null
                    while (found == null) {
                        found = synchronized(sent) { sent.firstOrNull { it.second.type == Payload.PayloadType.HANDSHAKE } }
                        if (found == null) delay(20)
                    }
                    found
                }
            assertEquals("192.168.1.5", reply.first)
            assertEquals("192.168.1.5", peerMapOf(alice)["bob-device-id"])
            assertTrue(
                synchronized(sent) { sent.toList() }.none { it.first == "127.0.0.1" },
            )

            collector.cancel()
            alice.stop()
            delay(100)
        }

    @Test
    fun handshake_loopbackSourceWithoutRoute_skipsDeviceDiscoveredAndReply() =
        runBlocking {
            val sent = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Payload>>())
            val aliceSocket = mockk<SocketManager>(relaxed = true)
            val aliceIncoming = MutableSharedFlow<Pair<String, Payload>>(replay = 1, extraBufferCapacity = 64)
            every { aliceSocket.incomingPayloads } returns aliceIncoming
            coEvery { aliceSocket.startListening() } returns Unit
            coEvery { aliceSocket.stopListening() } returns Unit
            coEvery { aliceSocket.sendPayload(any(), any()) } answers {
                sent.add(firstArg<String>() to secondArg<Payload>())
                Result.success(Unit)
            }
            val alice =
                LanTransportImpl(
                    context,
                    aliceSocket,
                    FakeSettings().apply { deviceIdValue = "alice-device-id" },
                    mockk(relaxed = true),
                    mockk(relaxed = true),
                    mockk(relaxed = true),
                )
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { alice.events.collect { events.add(it) } }
            alice.start()
            delay(300)

            val bobHandshake =
                checkNotNull(
                    HandshakeProtocol.buildPayload(
                        senderId = "bob-device-id",
                        name = "Bob",
                        avatarHash = null,
                        identity = null,
                        isReply = false,
                    ),
                )
            aliceIncoming.emit("127.0.0.1" to bobHandshake)
            // Positive signal: the handshake was dispatched and displayed.
            withTimeout(3000) {
                while (
                    synchronized(events) { events.toList() }
                        .filterIsInstance<TransportEvent.PayloadReceived>()
                        .none { it.deviceId == "bob-device-id" }
                ) {
                    delay(20)
                }
            }
            delay(500)

            assertTrue(
                synchronized(events) { events.toList() }
                    .filterIsInstance<TransportEvent.DeviceDiscovered>()
                    .none { it.deviceId == "bob-device-id" },
            )
            assertTrue(
                synchronized(sent) { sent.toList() }.none { it.second.type == Payload.PayloadType.HANDSHAKE },
            )
            assertFalse(peerMapOf(alice).containsKey("bob-device-id"))
            collector.cancel()
            alice.stop()
            delay(100)
        }

    // NSD duplicate-name regression coverage: a renamed duplicate of a
    // service must normalize to the same peer id, and a duplicate of the
    // own service must never be resolved, listed, or handshaked with.

    @Suppress("DEPRECATION")
    private fun nsdServiceInfo(
        name: String,
        address: String? = null,
    ): NsdServiceInfo =
        NsdServiceInfo().apply {
            serviceName = name
            serviceType = AppConfig.SERVICE_TYPE
            if (address != null) {
                host = InetAddress.getByName(address)
            }
        }

    @Suppress("UNCHECKED_CAST")
    private fun peerMapOf(transport: LanTransportImpl): java.util.concurrent.ConcurrentHashMap<String, String> {
        val field = LanTransportImpl::class.java.getDeclaredField("peerMap")
        field.isAccessible = true
        return field.get(transport) as java.util.concurrent.ConcurrentHashMap<String, String>
    }

    private suspend fun awaitDiscoveryListener(transport: LanTransportImpl): NsdManager.DiscoveryListener {
        val field = LanTransportImpl::class.java.getDeclaredField("discoveryListener")
        field.isAccessible = true
        return withTimeout(3000) {
            var listener = field.get(transport) as? NsdManager.DiscoveryListener
            while (listener == null) {
                delay(20)
                listener = field.get(transport) as? NsdManager.DiscoveryListener
            }
            checkNotNull(listener)
        }
    }

    @Test
    fun peerIdFromServiceName_duplicateSuffix_normalizesToBaseId() {
        assertEquals("abc-123", LanTransportImpl.peerIdFromServiceName("Meshify_abc-123"))
        assertEquals("abc-123", LanTransportImpl.peerIdFromServiceName("Meshify_abc-123 (2)"))
        assertEquals("abc-123", LanTransportImpl.peerIdFromServiceName("Meshify_abc-123 (12)"))
        assertEquals(null, LanTransportImpl.peerIdFromServiceName("Other_abc-123"))
        assertEquals(null, LanTransportImpl.peerIdFromServiceName("Meshify_"))
        assertEquals(null, LanTransportImpl.peerIdFromServiceName("Meshify_ (2)"))
        assertTrue(LanTransportImpl.isSelfService("Meshify_abc-123", "abc-123"))
        assertTrue(LanTransportImpl.isSelfService("Meshify_abc-123 (2)", "abc-123"))
        assertFalse(LanTransportImpl.isSelfService("Meshify_abc-123 (2)", "someone-else"))
        assertFalse(LanTransportImpl.isSelfService("Meshify_abc-123", ""))
    }

    @Test
    @Suppress("DEPRECATION")
    fun discovery_onServiceFound_selfNames_neverResolved() =
        runBlocking {
            val t = newTransport()
            t.start()
            val listener = awaitDiscoveryListener(t)
            listener.onServiceFound(nsdServiceInfo("Meshify_self-device-id"))
            listener.onServiceFound(nsdServiceInfo("Meshify_self-device-id (2)"))
            delay(500)
            verify(exactly = 0) {
                nsdManager.resolveService(any<NsdServiceInfo>(), any<NsdManager.ResolveListener>())
            }
            t.stop()
            delay(100)
        }

    @Test
    @Suppress("DEPRECATION")
    fun discovery_onServiceResolved_duplicateSelfName_ignoredWithoutHandshake() =
        runBlocking {
            val resolveListeners =
                java.util.Collections.synchronizedList(mutableListOf<NsdManager.ResolveListener>())
            every {
                nsdManager.resolveService(any<NsdServiceInfo>(), any<NsdManager.ResolveListener>())
            } answers {
                resolveListeners += secondArg<NsdManager.ResolveListener>()
            }
            val t = newTransport()
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            t.start()
            val listener = awaitDiscoveryListener(t)
            listener.onServiceFound(nsdServiceInfo("Meshify_other-peer-123 (2)"))
            withTimeout(3000) {
                while (resolveListeners.isEmpty()) delay(20)
            }
            resolveListeners[0].onServiceResolved(nsdServiceInfo("Meshify_self-device-id (2)", "10.0.0.9"))
            delay(700)
            assertFalse(peerMapOf(t).containsKey("self-device-id"))
            assertFalse(peerMapOf(t).containsKey("self-device-id (2)"))
            assertTrue(
                synchronized(events) { events.toList() }
                    .filterIsInstance<TransportEvent.DeviceDiscovered>()
                    .none { it.deviceId.contains("self-device-id") },
            )
            coVerify(exactly = 0) {
                socketManager.sendPayload(any(), match { it.type == Payload.PayloadType.HANDSHAKE })
            }
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    @Suppress("DEPRECATION")
    fun discovery_onServiceResolved_remoteDuplicateSuffix_normalizesToSinglePeer() =
        runBlocking {
            val resolveListeners =
                java.util.Collections.synchronizedList(mutableListOf<NsdManager.ResolveListener>())
            every {
                nsdManager.resolveService(any<NsdServiceInfo>(), any<NsdManager.ResolveListener>())
            } answers {
                resolveListeners += secondArg<NsdManager.ResolveListener>()
            }
            val t = newTransport()
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            t.start()
            val listener = awaitDiscoveryListener(t)
            listener.onServiceFound(nsdServiceInfo("Meshify_other-peer-123 (2)"))
            withTimeout(3000) {
                while (resolveListeners.isEmpty()) delay(20)
            }
            resolveListeners[0].onServiceResolved(nsdServiceInfo("Meshify_other-peer-123 (2)", "10.0.0.9"))
            withTimeout(3000) {
                while (
                    synchronized(events) { events.toList() }
                        .filterIsInstance<TransportEvent.DeviceDiscovered>()
                        .none { it.deviceId == "other-peer-123" }
                ) {
                    delay(20)
                }
            }
            assertEquals("10.0.0.9", peerMapOf(t)["other-peer-123"])
            assertFalse(peerMapOf(t).containsKey("other-peer-123 (2)"))
            coVerify(timeout = 3000) {
                socketManager.sendPayload(
                    "10.0.0.9",
                    match { it.type == Payload.PayloadType.HANDSHAKE && it.senderId == "self-device-id" },
                )
            }
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun discovery_onServiceLost_duplicateSelfName_ignoredAndRemoteDuplicateRemovesNormalizedPeer() =
        runBlocking {
            val t = newTransport()
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            t.start()
            val listener = awaitDiscoveryListener(t)
            peerMapOf(t)["other-peer-123"] = "10.0.0.9"
            listener.onServiceLost(nsdServiceInfo("Meshify_self-device-id (2)"))
            listener.onServiceLost(nsdServiceInfo("Meshify_other-peer-123 (2)"))
            withTimeout(3000) {
                while (
                    synchronized(events) { events.toList() }
                        .filterIsInstance<TransportEvent.DeviceLost>()
                        .none { it.deviceId == "other-peer-123" }
                ) {
                    delay(20)
                }
            }
            delay(300)
            assertFalse(peerMapOf(t).containsKey("other-peer-123"))
            assertTrue(
                synchronized(events) { events.toList() }
                    .filterIsInstance<TransportEvent.DeviceLost>()
                    .none { it.deviceId.contains("self-device-id") },
            )
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun registerService_sameDeviceIdAgain_reusesActiveRegistration() =
        runBlocking {
            val registrationListeners =
                java.util.Collections.synchronizedList(mutableListOf<NsdManager.RegistrationListener>())
            every {
                nsdManager.registerService(
                    any<NsdServiceInfo>(),
                    any(),
                    any<NsdManager.RegistrationListener>(),
                )
            } answers {
                registrationListeners += thirdArg<NsdManager.RegistrationListener>()
            }
            val t = newTransport()
            t.start()
            withTimeout(3000) {
                while (registrationListeners.isEmpty()) delay(20)
            }
            // A display-name change re-emits through the visibility collector,
            // which calls registerService again with the same device id.
            settings.updateDisplayName("Renamed Tester")
            delay(700)
            assertEquals(1, registrationListeners.size)
            verify(exactly = 0) { nsdManager.unregisterService(any<NsdManager.RegistrationListener>()) }
            t.stop()
            delay(100)
        }

    @Test
    fun networkRefresh_unregisterThenRegister_waitsForUnregistrationCallback() =
        runBlocking {
            val registrationListeners =
                java.util.Collections.synchronizedList(mutableListOf<NsdManager.RegistrationListener>())
            val unregisteredListeners =
                java.util.Collections.synchronizedList(mutableListOf<NsdManager.RegistrationListener>())
            val networkCallbacks =
                java.util.Collections.synchronizedList(mutableListOf<ConnectivityManager.NetworkCallback>())
            every {
                nsdManager.registerService(
                    any<NsdServiceInfo>(),
                    any(),
                    any<NsdManager.RegistrationListener>(),
                )
            } answers {
                registrationListeners += thirdArg<NsdManager.RegistrationListener>()
            }
            every { nsdManager.unregisterService(any<NsdManager.RegistrationListener>()) } answers {
                unregisteredListeners += firstArg<NsdManager.RegistrationListener>()
            }
            every {
                connectivityManager.registerNetworkCallback(
                    any<NetworkRequest>(),
                    any<ConnectivityManager.NetworkCallback>(),
                )
            } answers {
                networkCallbacks += secondArg<ConnectivityManager.NetworkCallback>()
            }
            val t = newTransport()
            t.start()
            withTimeout(3000) {
                while (registrationListeners.isEmpty()) delay(20)
            }
            withTimeout(3000) {
                while (networkCallbacks.isEmpty()) delay(20)
            }
            networkCallbacks[0].onAvailable(mockk<Network>(relaxed = true))
            withTimeout(5000) {
                while (unregisteredListeners.isEmpty()) delay(20)
            }
            delay(500)
            assertEquals(
                "Re-registration must wait for the unregistration callback",
                1,
                registrationListeners.size,
            )
            registrationListeners[0].onServiceUnregistered(nsdServiceInfo("Meshify_self-device-id"))
            withTimeout(5000) {
                while (registrationListeners.size < 2) delay(20)
            }
            t.stop()
            delay(100)
        }

    @Test
    fun registration_staleUnregistrationCallback_doesNotUnblockNextCycle() =
        runBlocking {
            val registrationListeners =
                java.util.Collections.synchronizedList(mutableListOf<NsdManager.RegistrationListener>())
            val unregisteredListeners =
                java.util.Collections.synchronizedList(mutableListOf<NsdManager.RegistrationListener>())
            val networkCallbacks =
                java.util.Collections.synchronizedList(mutableListOf<ConnectivityManager.NetworkCallback>())
            every {
                nsdManager.registerService(
                    any<NsdServiceInfo>(),
                    any(),
                    any<NsdManager.RegistrationListener>(),
                )
            } answers {
                registrationListeners += thirdArg<NsdManager.RegistrationListener>()
            }
            every { nsdManager.unregisterService(any<NsdManager.RegistrationListener>()) } answers {
                unregisteredListeners += firstArg<NsdManager.RegistrationListener>()
            }
            every {
                connectivityManager.registerNetworkCallback(
                    any<NetworkRequest>(),
                    any<ConnectivityManager.NetworkCallback>(),
                )
            } answers {
                networkCallbacks += secondArg<ConnectivityManager.NetworkCallback>()
            }
            val t = newTransport()
            t.start()
            withTimeout(3000) {
                while (registrationListeners.isEmpty() || networkCallbacks.isEmpty()) delay(20)
            }
            networkCallbacks[0].onAvailable(mockk<Network>(relaxed = true))
            withTimeout(5000) {
                while (unregisteredListeners.isEmpty()) delay(20)
            }
            registrationListeners[0].onServiceUnregistered(nsdServiceInfo("Meshify_self-device-id"))
            withTimeout(5000) {
                while (registrationListeners.size < 2) delay(20)
            }
            networkCallbacks[0].onAvailable(mockk<Network>(relaxed = true))
            withTimeout(5000) {
                while (unregisteredListeners.size < 2) delay(20)
            }
            // The first listener's late callback must not complete the second cycle.
            registrationListeners[0].onServiceUnregistered(nsdServiceInfo("Meshify_self-device-id"))
            delay(500)
            assertEquals(2, registrationListeners.size)
            registrationListeners[1].onServiceUnregistered(nsdServiceInfo("Meshify_self-device-id"))
            withTimeout(5000) {
                while (registrationListeners.size < 3) delay(20)
            }
            t.stop()
            delay(100)
        }

    @Test
    fun discovery_onServiceLost_oneOfTwoInstances_keepsPeer() =
        runBlocking {
            val t = newTransport()
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            t.start()
            val listener = awaitDiscoveryListener(t)
            listener.onServiceFound(nsdServiceInfo("Meshify_other-peer-123"))
            listener.onServiceFound(nsdServiceInfo("Meshify_other-peer-123 (2)"))
            peerMapOf(t)["other-peer-123"] = "10.0.0.9"
            listener.onServiceLost(nsdServiceInfo("Meshify_other-peer-123 (2)"))
            delay(500)
            assertEquals("10.0.0.9", peerMapOf(t)["other-peer-123"])
            assertTrue(
                synchronized(events) { events.toList() }
                    .filterIsInstance<TransportEvent.DeviceLost>()
                    .none { it.deviceId == "other-peer-123" },
            )
            listener.onServiceLost(nsdServiceInfo("Meshify_other-peer-123"))
            withTimeout(3000) {
                while (
                    synchronized(events) { events.toList() }
                        .filterIsInstance<TransportEvent.DeviceLost>()
                        .none { it.deviceId == "other-peer-123" }
                ) {
                    delay(20)
                }
            }
            assertFalse(peerMapOf(t).containsKey("other-peer-123"))
            collector.cancel()
            t.stop()
            delay(100)
        }

    @Test
    fun ingress_selfPayload_droppedWithoutDispatch() =
        runBlocking {
            val t = newTransport()
            val events = java.util.Collections.synchronizedList(mutableListOf<TransportEvent>())
            val collector = CoroutineScope(Dispatchers.Default).launch { t.events.collect { events.add(it) } }
            t.start()
            delay(300)
            incomingFlow.emit(
                "127.0.0.1" to
                    Payload(
                        senderId = "self-device-id",
                        type = Payload.PayloadType.TEXT,
                        data = "loopback".toByteArray(),
                    ),
            )
            incomingFlow.emit(
                "127.0.0.1" to
                    Payload(
                        senderId = "self-device-id",
                        type = Payload.PayloadType.SYSTEM_CONTROL,
                        data = "TYPING_ON".toByteArray(),
                    ),
            )
            delay(500)
            assertFalse(peerMapOf(t).containsKey("self-device-id"))
            assertTrue(
                synchronized(events) { events.toList() }
                    .filterIsInstance<TransportEvent.PayloadReceived>()
                    .none { it.deviceId == "self-device-id" },
            )
            assertTrue(t.typingPeers.value.isEmpty())
            collector.cancel()
            t.stop()
            delay(100)
        }
}
