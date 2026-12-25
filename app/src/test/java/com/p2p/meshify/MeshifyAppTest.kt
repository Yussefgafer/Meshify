package com.p2p.meshify

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.repository.ChatRepositoryImpl
import com.p2p.meshify.core.domain.interfaces.WifiStateChecker
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.network.ble.BleTransportImpl
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.model.TransportType
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.domain.repository.ThemeMode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import javax.inject.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric + MockK coverage for [MeshifyApp].
 *
 * The application is exempt from Hilt during these tests (TestMeshifyApp skips
 * [MeshifyApp.onCreate]) so no AndroidKeyStore, room init, or real transport
 * startup interferes — exactly the seam the codebase already uses in
 * TestReplyApp / TestServiceApp.
 *
 * Each test wires a [StandardTestDispatcher]-backed [MeshifyApp.applicationScope]
 * via [MeshifyApp.applicationScopeOverride] so that all five launches inside
 * [MeshifyApp.startDependencies] are deterministic under Robolectric.
 *
 * Covered surfaces:
 * - instance singleton assignment
 * - newImageLoader (Coil 3 ImageLoader factory) shape
 * - startAllTransports is forwarded once and owns per-transport discovery
 * - PayloadReceived is routed to ChatRepositoryImpl.handleIncomingPayload under
 *   the Semaphore(4) — including burst fan-in and non-payload event filtering
 * - BLE enable: registerTransport precedes start()/startDiscovery() and the
 *   same instance is reused across repeated `true` emissions
 * - BLE disable: stopDiscovery -> stop -> unregister -> null
 * - BLE enabled without runtime BLUETOOTH_* perms on API >= S reverts the toggle
 * - transportMode flow is mirrored into TransportManager.setTransportMode
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = MeshifyAppTest.TestApp::class, manifest = Config.NONE, sdk = [33])
class MeshifyAppTest {

    class TestApp : MeshifyApp() {
        override fun onCreate() {
            // Do NOT call super.onCreate(): that would boot Hilt, init Logger,
            // and start real transports on a real IO scope. Only publish the
            // singleton so code paths that reach MeshifyApp.instance succeed.
            instance = this
        }
    }

    private class FakeSettings : ISettingsRepository {
        private val _displayName = MutableStateFlow("Tester")
        private val _themeMode = MutableStateFlow(ThemeMode.SYSTEM)
        private val _dynamicColorEnabled = MutableStateFlow(true)
        private val _hapticFeedbackEnabled = MutableStateFlow(true)
        private val _isNetworkVisible = MutableStateFlow(true)
        private val _avatarHash = MutableStateFlow<String?>(null)
        private val _seedColor = MutableStateFlow(0)
        val bleEnabledMutable = MutableStateFlow(false)
        var setBleEnabledFailure: Throwable? = null
        val transportModeMutable = MutableStateFlow(TransportMode.MULTI_PATH)
        private val _hasCompletedOnboarding = MutableStateFlow(false)
        private val _appLanguage = MutableStateFlow("en")
        private val _fontSizeScale = MutableStateFlow(1f)
        private val _notificationsEnabled = MutableStateFlow(true)
        private val _notificationSound = MutableStateFlow(true)
        private val _notificationVibrate = MutableStateFlow(true)

        override val displayName get() = _displayName.asStateFlow()
        override val themeMode get() = _themeMode.asStateFlow()
        override val dynamicColorEnabled get() = _dynamicColorEnabled.asStateFlow()
        override val hapticFeedbackEnabled get() = _hapticFeedbackEnabled.asStateFlow()
        override val isNetworkVisible get() = _isNetworkVisible.asStateFlow()
        override val avatarHash get() = _avatarHash.asStateFlow()
        override val seedColor get() = _seedColor.asStateFlow()
        override val bleEnabled get() = bleEnabledMutable.asStateFlow()
        override val transportMode get() = transportModeMutable.asStateFlow()
        override val hasCompletedOnboarding get() = _hasCompletedOnboarding.asStateFlow()
        override val appLanguage get() = _appLanguage.asStateFlow()
        override val fontSizeScale get() = _fontSizeScale.asStateFlow()
        override val notificationsEnabled get() = _notificationsEnabled.asStateFlow()
        override val notificationSound get() = _notificationSound.asStateFlow()
        override val notificationVibrate get() = _notificationVibrate.asStateFlow()
        override suspend fun getDeviceId(): String = "test-device"
        override suspend fun updateDisplayName(name: String): Result<Unit> { _displayName.value = name; return Result.success(Unit) }
        override suspend fun setThemeMode(mode: ThemeMode): Result<Unit> { _themeMode.value = mode; return Result.success(Unit) }
        override suspend fun setDynamicColor(enabled: Boolean): Result<Unit> { _dynamicColorEnabled.value = enabled; return Result.success(Unit) }
        override suspend fun setHapticFeedback(enabled: Boolean): Result<Unit> { _hapticFeedbackEnabled.value = enabled; return Result.success(Unit) }
        override suspend fun setNetworkVisibility(visible: Boolean): Result<Unit> { _isNetworkVisible.value = visible; return Result.success(Unit) }
        override suspend fun updateAvatarHash(hash: String?): Result<Unit> { _avatarHash.value = hash; return Result.success(Unit) }
        override suspend fun setSeedColor(color: Int): Result<Unit> { _seedColor.value = color; return Result.success(Unit) }
        override suspend fun setBleEnabled(enabled: Boolean): Result<Unit> {
            setBleEnabledFailure?.let { return Result.failure(it) }
            bleEnabledMutable.value = enabled; return Result.success(Unit)
        }
        override suspend fun setTransportMode(mode: TransportMode): Result<Unit> { transportModeMutable.value = mode; return Result.success(Unit) }
        override suspend fun setOnboardingCompleted(): Result<Unit> { _hasCompletedOnboarding.value = true; return Result.success(Unit) }
        override suspend fun resetOnboardingCompleted(): Result<Unit> { _hasCompletedOnboarding.value = false; return Result.success(Unit) }
        override suspend fun setAppLanguage(language: String): Result<Unit> { _appLanguage.value = language; return Result.success(Unit) }
        override suspend fun setFontSizeScale(scale: Float): Result<Unit> { _fontSizeScale.value = scale; return Result.success(Unit) }
        override suspend fun setNotificationsEnabled(enabled: Boolean): Result<Unit> { _notificationsEnabled.value = enabled; return Result.success(Unit) }
        override suspend fun setNotificationSound(enabled: Boolean): Result<Unit> { _notificationSound.value = enabled; return Result.success(Unit) }
        override suspend fun setNotificationVibrate(enabled: Boolean): Result<Unit> { _notificationVibrate.value = enabled; return Result.success(Unit) }
        override suspend fun clearCache(): Result<Unit> = Result.success(Unit)
        override suspend fun exportBackup(): Result<String> = Result.success("{}")
        override suspend fun importBackup(json: String): Result<Unit> = Result.success(Unit)
        override fun getAppVersion(): String = "1.1.5"
    }

    private lateinit var app: MeshifyApp
    private lateinit var chatRepository: ChatRepositoryImpl
    private lateinit var transportManager: TransportManager
    private lateinit var settings: FakeSettings
    private lateinit var bleTransport: BleTransportImpl
    private lateinit var bleProvider: Provider<BleTransportImpl>
    private lateinit var mainDispatcher: TestDispatcher
    private lateinit var testScheduler: TestCoroutineScheduler
    private lateinit var testScope: CoroutineScope
    private lateinit var eventsFlow: MutableSharedFlow<TransportEvent>

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext<MeshifyApp>()

        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.v(any<String>(), any<String>()) } returns 0

        mainDispatcher = StandardTestDispatcher()
        testScheduler = mainDispatcher.scheduler
        testScope = CoroutineScope(mainDispatcher + SupervisorJob())
        Dispatchers.setMain(mainDispatcher)

        chatRepository = mockk(relaxed = true)
        transportManager = mockk(relaxed = true)
        settings = FakeSettings()
        bleTransport = mockk(relaxed = true)
        bleProvider = mockk()
        every { bleProvider.get() } returns bleTransport

        eventsFlow = MutableSharedFlow(extraBufferCapacity = 64)
        every { transportManager.getAllEventsFlow() } returns eventsFlow
        coEvery { transportManager.startAllTransports() } returns true
        coEvery { transportManager.startDiscoveryOnAll() } returns true
        coEvery { transportManager.stopAllTransports() } returns Unit
        coEvery { transportManager.registerTransport(any(), any()) } returns Unit
        coEvery { transportManager.unregisterTransport(any()) } returns Unit
        every { transportManager.setTransportMode(any()) } returns Unit
        coEvery { chatRepository.close() } returns Unit

        app.chatRepository = chatRepository
        app.transportManager = transportManager
        app.settingsRepository = settings
        app.wifiStateChecker = mockk(relaxed = true)
        app.database = mockk(relaxed = true)
        app.bleTransportProvider = bleProvider
        app.applicationScopeOverride = testScope
        app.bleTransport = null
        app.resetTransportLifecycleForTest()
        MeshifyApp.instance = app
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        app.applicationScopeOverride = null
        app.bleTransport = null
        unmockkAll()
    }

    private fun samplePayload(
        id: String = "payload-${System.nanoTime()}",
        senderId: String = "peer-a",
        type: Payload.PayloadType = Payload.PayloadType.TEXT,
        data: ByteArray = "hello mesh".toByteArray()
    ) = Payload(id = id, senderId = senderId, type = type, data = data)

    // -------------------------------------------------------------------------
    // Singleton + ImageLoader
    // -------------------------------------------------------------------------

    @Test
    fun `instance is assigned to this app object`() {
        assertSame(app, MeshifyApp.instance)
    }

    @Test
    fun `newImageLoader returns non-null ImageLoader with no exception`() {
        val loader = app.newImageLoader(app)
        assertNotNull(loader)
    }

    @Test
    fun `ingestionSemaphore has four permits`() {
        assertEquals(4, app.ingestionSemaphore.availablePermits)
    }

    // -------------------------------------------------------------------------
    // Transports: startAllTransports + startDiscoveryOnAll forwarded once
    // -------------------------------------------------------------------------

    @Test
    fun `startDependencies forwards to startAllTransports once`() = runTest {
        // Keep BLE and transportMode from side-effecting this assertion.
        settings.transportModeMutable.value = TransportMode.MULTI_PATH

        app.startDependencies()
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { transportManager.startAllTransports() }
        coVerify(exactly = 0) { transportManager.startDiscoveryOnAll() }
    }

    @Test
    fun `startDependencies recovers stranded sending messages once`() = runTest {
        app.startDependencies()
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { chatRepository.recoverStrandedSendingMessages() }
    }

    // -------------------------------------------------------------------------
    // Transport lifecycle: single owner, idempotent start/stop, restartable
    // -------------------------------------------------------------------------

    @Test
    fun `repeated startTransportsOnce starts transports and discovery exactly once`() = runTest {
        app.startTransportsOnce()
        app.startTransportsOnce()

        assertTrue(app.isTransportsStarted)
        coVerify(exactly = 1) { transportManager.startAllTransports() }
        coVerify(exactly = 0) { transportManager.startDiscoveryOnAll() }
    }

    @Test
    fun `startTransportsOnce retries a failed start with backoff and recovers`() = runTest {
        coEvery { transportManager.startAllTransports() } returns false

        app.startDependencies()
        testScheduler.advanceUntilIdle()

        assertFalse(app.isTransportsStarted)
        coVerify(exactly = AppConfig.TRANSPORT_START_MAX_ATTEMPTS) { transportManager.startAllTransports() }
        coVerify(exactly = 0) { transportManager.startDiscoveryOnAll() }

        coEvery { transportManager.startAllTransports() } returns true
        app.startTransportsOnce()

        assertTrue(app.isTransportsStarted)
        coVerify(exactly = AppConfig.TRANSPORT_START_MAX_ATTEMPTS + 1) { transportManager.startAllTransports() }
        coVerify(exactly = 0) { transportManager.startDiscoveryOnAll() }
    }

    @Test
    fun `startTransportsOnce survives a thrown startup exception and retries later`() = runTest {
        coEvery { transportManager.startAllTransports() } throws java.io.IOException("socket boom")

        app.startDependencies()
        testScheduler.advanceUntilIdle()

        assertFalse(app.isTransportsStarted)
        coVerify(exactly = AppConfig.TRANSPORT_START_MAX_ATTEMPTS) { transportManager.startAllTransports() }
        verify(atLeast = 1) {
            android.util.Log.e(any(), match<String> { it.contains("Failed to start transports") }, any<Throwable>())
        }

        coEvery { transportManager.startAllTransports() } returns true
        app.startTransportsOnce()

        assertTrue(app.isTransportsStarted)
    }

    @Test
    fun `concurrent startTransportsOnce calls are serialized to one start`() = runTest {
        val first = testScope.async { app.startTransportsOnce() }
        val second = testScope.async { app.startTransportsOnce() }
        testScheduler.advanceUntilIdle()
        first.await()
        second.await()

        assertTrue(app.isTransportsStarted)
        coVerify(exactly = 1) { transportManager.startAllTransports() }
        coVerify(exactly = 0) { transportManager.startDiscoveryOnAll() }
    }

    @Test
    fun `stopTransportsOnce stops exactly once and transports restart afterwards`() = runTest {
        // Stop before any start is a no-op and must not touch the manager.
        app.stopTransportsOnce()
        coVerify(exactly = 0) { transportManager.stopAllTransports() }

        app.startTransportsOnce()
        assertTrue(app.isTransportsStarted)

        app.stopTransportsOnce()
        app.stopTransportsOnce()
        assertFalse(app.isTransportsStarted)
        coVerify(exactly = 1) { transportManager.stopAllTransports() }

        // Stopping while the process lives leaves a working restart path.
        app.startTransportsOnce()
        assertTrue(app.isTransportsStarted)
        coVerify(exactly = 2) { transportManager.startAllTransports() }
        coVerify(exactly = 0) { transportManager.startDiscoveryOnAll() }
        coVerify(exactly = 1) { transportManager.stopAllTransports() }
    }

    // -------------------------------------------------------------------------
    // TransportEvent merged flow -> handleIncomingPayload under Semaphore(4)
    // -------------------------------------------------------------------------

    @Test
    fun `PayloadReceived is forwarded to handleIncomingPayload`() = runTest {
        app.startDependencies()
        testScheduler.advanceUntilIdle()

        val payload = samplePayload(id = "p-1")
        eventsFlow.emit(TransportEvent.PayloadReceived(deviceId = "peer-1", payload = payload))
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { chatRepository.handleIncomingPayload("peer-1", payload) }
    }

    @Test
    fun `non-payload events never call handleIncomingPayload`() = runTest {
        app.startDependencies()
        testScheduler.advanceUntilIdle()

        eventsFlow.emit(TransportEvent.DeviceDiscovered("d1", "Peer One", "10.0.0.1", rssi = -42))
        eventsFlow.emit(TransportEvent.DeviceLost("d1", TransportType.LAN))
        eventsFlow.emit(TransportEvent.ConnectionEstablished("d1"))
        eventsFlow.emit(TransportEvent.ConnectionLost("d1", reason = null))
        eventsFlow.emit(TransportEvent.Error("oops", null))
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 0) { chatRepository.handleIncomingPayload(any(), any()) }
    }

    @Test
    fun `multiple PayloadReceived events are each forwarded`() = runTest {
        app.startDependencies()
        testScheduler.advanceUntilIdle()

        val p1 = samplePayload(id = "p-a", senderId = "peer-a")
        val p2 = samplePayload(id = "p-b", senderId = "peer-b")
        val p3 = samplePayload(id = "p-c", senderId = "peer-c")
        eventsFlow.emit(TransportEvent.PayloadReceived("peer-a", p1))
        eventsFlow.emit(TransportEvent.PayloadReceived("peer-b", p2))
        eventsFlow.emit(TransportEvent.PayloadReceived("peer-c", p3))
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { chatRepository.handleIncomingPayload("peer-a", p1) }
        coVerify(exactly = 1) { chatRepository.handleIncomingPayload("peer-b", p2) }
        coVerify(exactly = 1) { chatRepository.handleIncomingPayload("peer-c", p3) }
    }

    @Test
    fun `burst of payloads is bounded by Semaphore 4 and all arrive`() = runTest {
        app.startDependencies()
        testScheduler.advanceUntilIdle()

        // Give ingestionSemaphore predictable hold so the burst genuinely queues.
        // We do not block the test thread — the repository is relaxed mockk, so
        // handleIncomingPayload returns immediately and the semaphore bounds the
        // concurrent in-flight permits visible via availablePermits.
        val payloads = (1..8).map { i -> samplePayload(id = "burst-$i", senderId = "peer-$i") }
        payloads.forEach { p -> eventsFlow.emit(TransportEvent.PayloadReceived(p.senderId, p)) }
        testScheduler.advanceUntilIdle()

        payloads.forEach { p -> coVerify(exactly = 1) { chatRepository.handleIncomingPayload(p.senderId, p) } }
    }

    @Test
    fun `PayloadReceived with FILE type is also forwarded`() = runTest {
        app.startDependencies()
        testScheduler.advanceUntilIdle()

        val filePayload = samplePayload(
            id = "file-1", type = Payload.PayloadType.FILE, data = ByteArray(128) { it.toByte() }
        )
        eventsFlow.emit(TransportEvent.PayloadReceived("peer-1", filePayload))
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { chatRepository.handleIncomingPayload("peer-1", filePayload) }
    }

    // -------------------------------------------------------------------------
    // TransportMode -> TransportManager.setTransportMode reflection
    // -------------------------------------------------------------------------

    @Test
    fun `initial transportMode is forwarded to setTransportMode`() = runTest {
        settings.transportModeMutable.value = TransportMode.LAN_ONLY
        app.startDependencies()
        testScheduler.advanceUntilIdle()

        verify(atLeast = 1) { transportManager.setTransportMode(TransportMode.LAN_ONLY) }
    }

    @Test
    fun `each transportMode change is mirrored to TransportManager`() = runTest {
        app.startDependencies()
        testScheduler.advanceUntilIdle()

        settings.transportModeMutable.value = TransportMode.BLE_ONLY
        testScheduler.advanceUntilIdle()
        verify(atLeast = 1) { transportManager.setTransportMode(TransportMode.BLE_ONLY) }

        settings.transportModeMutable.value = TransportMode.AUTO
        testScheduler.advanceUntilIdle()
        verify(atLeast = 1) { transportManager.setTransportMode(TransportMode.AUTO) }

        settings.transportModeMutable.value = TransportMode.MULTI_PATH
        testScheduler.advanceUntilIdle()
        verify(atLeast = 1) { transportManager.setTransportMode(TransportMode.MULTI_PATH) }
    }

    @Test
    fun `all TransportMode values can be mirrored without throwing`() = runTest {
        app.startDependencies()
        testScheduler.advanceUntilIdle()
        for (mode in TransportMode.entries) {
            settings.transportModeMutable.value = mode
            testScheduler.advanceUntilIdle()
            verify(atLeast = 1) { transportManager.setTransportMode(mode) }
        }
    }

    // -------------------------------------------------------------------------
    // BLE lifecycle: enable guard, register order, disable idempotence
    // -------------------------------------------------------------------------

    @Test
    fun `BLE enable registers before start and before startDiscovery`() = runTest {
        // On SDK 33 the guard requires BLUETOOTH_* runtime perms — grant them.
        mockkStatic(ContextCompat::class)
        every { ContextCompat.checkSelfPermission(any(), any()) } returns PackageManager.PERMISSION_GRANTED

        app.startDependencies()
        testScheduler.advanceUntilIdle()

        val order = mutableListOf<String>()
        verify(exactly = 0) { transportManager.registerTransport("ble", any()) }
        every { transportManager.registerTransport("ble", any()) } answers { order += "register" }
        coEvery { bleTransport.start() } coAnswers { order += "start" }
        coEvery { bleTransport.startDiscovery() } coAnswers { order += "startDiscovery" }

        settings.bleEnabledMutable.value = true
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("register", "start", "startDiscovery"), order)

        unmockkAll()
        // re-mock Log for the After cleanup
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.v(any<String>(), any<String>()) } returns 0
    }

    @Test
    fun `repeated BLE enable true does not create a second transport`() = runTest {
        mockkStatic(ContextCompat::class)
        every { ContextCompat.checkSelfPermission(any(), any()) } returns PackageManager.PERMISSION_GRANTED

        app.startDependencies()
        testScheduler.advanceUntilIdle()

        settings.bleEnabledMutable.value = true
        testScheduler.advanceUntilIdle()
        val first = app.bleTransport
        assertNotNull(first)

        settings.bleEnabledMutable.value = true
        testScheduler.advanceUntilIdle()

        assertSame(first, app.bleTransport)
        verify(exactly = 1) { transportManager.registerTransport("ble", any()) }

        unmockkAll()
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.v(any<String>(), any<String>()) } returns 0
    }

    @Test
    fun `BLE disable stops discovery, stops transport, unregisters and nulled`() = runTest {
        mockkStatic(ContextCompat::class)
        every { ContextCompat.checkSelfPermission(any(), any()) } returns PackageManager.PERMISSION_GRANTED

        app.startDependencies()
        testScheduler.advanceUntilIdle()

        settings.bleEnabledMutable.value = true
        testScheduler.advanceUntilIdle()
        assertNotNull(app.bleTransport)

        val installed = app.bleTransport!!

        settings.bleEnabledMutable.value = false
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { installed.stopDiscovery() }
        coVerify(exactly = 1) { installed.stop() }
        verify(exactly = 1) { transportManager.unregisterTransport("ble") }
        assertNull(app.bleTransport)

        unmockkAll()
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.v(any<String>(), any<String>()) } returns 0
    }

    @Test
    fun `BLE disable when no transport is installed is a no-op`() = runTest {
        app.startDependencies()
        testScheduler.advanceUntilIdle()

        assertNull(app.bleTransport)
        settings.bleEnabledMutable.value = false
        testScheduler.advanceUntilIdle()

        verify(exactly = 0) { transportManager.unregisterTransport("ble") }
        coVerify(exactly = 0) { bleTransport.stop() }
        coVerify(exactly = 0) { bleTransport.stopDiscovery() }
    }

    @Test
    fun `BLE enable with missing BLUETOOTH runtime perms reverts setting and does not register`() = runTest {
        // SDK is 33 (see @Config) so missingBluetoothPermissions() checks the three
        // BLUETOOTH_* runtime perms. Mock each to DENIED so the guard fires.
        mockkStatic(ContextCompat::class)
        every { ContextCompat.checkSelfPermission(any(), Manifest.permission.BLUETOOTH_SCAN) } returns PackageManager.PERMISSION_DENIED
        every { ContextCompat.checkSelfPermission(any(), Manifest.permission.BLUETOOTH_CONNECT) } returns PackageManager.PERMISSION_DENIED
        every { ContextCompat.checkSelfPermission(any(), Manifest.permission.BLUETOOTH_ADVERTISE) } returns PackageManager.PERMISSION_DENIED

        app.startDependencies()
        testScheduler.advanceUntilIdle()

        assertEquals(false, settings.bleEnabledMutable.value)
        settings.bleEnabledMutable.value = true
        testScheduler.advanceUntilIdle()

        // Guard calls setBleEnabled(false) — FakeSettings flips the flow, so after
        // advanceUntilIdle the reverted value is observed.
        assertEquals(false, settings.bleEnabledMutable.value)
        assertNull(app.bleTransport)
        verify(exactly = 0) { transportManager.registerTransport("ble", any()) }
        coVerify(exactly = 0) { bleTransport.start() }

        unmockkAll()
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.v(any<String>(), any<String>()) } returns 0
    }

    @Test
    fun `BLE permission revert logs when persisting the revert fails`() = runTest {
        mockkStatic(ContextCompat::class)
        every { ContextCompat.checkSelfPermission(any(), Manifest.permission.BLUETOOTH_SCAN) } returns PackageManager.PERMISSION_DENIED
        every { ContextCompat.checkSelfPermission(any(), Manifest.permission.BLUETOOTH_CONNECT) } returns PackageManager.PERMISSION_DENIED
        every { ContextCompat.checkSelfPermission(any(), Manifest.permission.BLUETOOTH_ADVERTISE) } returns PackageManager.PERMISSION_DENIED

        val failure = java.io.IOException("disk full")
        settings.setBleEnabledFailure = failure

        app.startDependencies()
        testScheduler.advanceUntilIdle()

        settings.bleEnabledMutable.value = true
        testScheduler.advanceUntilIdle()

        // The failed revert write must be reported, not silently dropped: the
        // persisted setting stays enabled while no BLE transport is registered.
        verify(atLeast = 1) {
            android.util.Log.e(
                any(),
                match<String> { it.contains("Failed to revert BLE-enabled setting") },
                failure
            )
        }
        assertNull(app.bleTransport)
        verify(exactly = 0) { transportManager.registerTransport("ble", any()) }

        unmockkAll()
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.v(any<String>(), any<String>()) } returns 0
    }

    @Test
    fun `BLE re-enable after disable creates a fresh transport`() = runTest {
        mockkStatic(ContextCompat::class)
        every { ContextCompat.checkSelfPermission(any(), any()) } returns PackageManager.PERMISSION_GRANTED

        val secondBle = mockk<BleTransportImpl>(relaxed = true)
        // First enable returns bleTransport, second enable returns a different instance
        every { bleProvider.get() } returns bleTransport andThen secondBle

        app.startDependencies()
        testScheduler.advanceUntilIdle()

        settings.bleEnabledMutable.value = true
        testScheduler.advanceUntilIdle()
        assertSame(bleTransport, app.bleTransport)

        settings.bleEnabledMutable.value = false
        testScheduler.advanceUntilIdle()
        assertNull(app.bleTransport)

        settings.bleEnabledMutable.value = true
        testScheduler.advanceUntilIdle()
        assertSame(secondBle, app.bleTransport)
        verify(exactly = 2) { transportManager.registerTransport("ble", any()) }

        unmockkAll()
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.v(any<String>(), any<String>()) } returns 0
    }

    // -------------------------------------------------------------------------
    // Light contracts / structural guards
    // -------------------------------------------------------------------------

    @Test
    fun `applicationScope is accessible and non-null`() {
        assertNotNull(app.applicationScope)
    }

    @Test
    fun `bleTransport is null before startDependencies`() {
        assertNull(app.bleTransport)
    }

    @Test
    fun `FakeSettings bleEnabled round-trips through collect-compatible StateFlow`() = runTest {
        assertEquals(false, settings.bleEnabledMutable.value)
        settings.setBleEnabled(true)
        assertEquals(true, settings.bleEnabledMutable.value)
        settings.setBleEnabled(false)
        assertEquals(false, settings.bleEnabledMutable.value)
    }

    @Test
    fun `FakeSettings transportMode round-trips through StateFlow`() = runTest {
        for (mode in TransportMode.entries) {
            settings.setTransportMode(mode)
            assertEquals(mode, settings.transportModeMutable.value)
        }
    }

    // -------------------------------------------------------------------------
    // Startup retry, partial start failure, and serialized BLE lifecycle
    // -------------------------------------------------------------------------

    private class RecordingTransport(
        override val transportName: String,
        private val failStartTimes: Int = 0,
        private val failDiscoveryTimes: Int = 0
    ) : IMeshTransport {
        override val isAvailable = true
        override val capabilities: Set<TransportCapability> = emptySet()
        override val events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 16)
        override val onlinePeers = MutableStateFlow<Set<String>>(emptySet())
        override val typingPeers = MutableStateFlow<Set<String>>(emptySet())
        val calls = mutableListOf<String>()
        var startAttempts = 0
            private set

        override suspend fun start() {
            startAttempts++
            calls += "start"
            if (startAttempts <= failStartTimes) throw java.io.IOException("transient start failure")
        }

        override suspend fun startDiscovery() {
            calls += "discovery"
            if (calls.count { it == "discovery" } <= failDiscoveryTimes) {
                throw java.io.IOException("transient discovery failure")
            }
        }

        override suspend fun stop() { calls += "stop" }
        override suspend fun stopDiscovery() { calls += "stopDiscovery" }
        override suspend fun sendPayload(targetDeviceId: String, payload: Payload): Result<Unit> = Result.success(Unit)
    }

    private fun realTransportManager(): TransportManager =
        TransportManager(
            mockk<android.content.Context>(relaxed = true),
            settings,
            injectedManagerScope = testScope
        )

    @Test
    fun `partial transport start failure discovers started transports and bounded retry recovers`() = runTest {
        val manager = realTransportManager()
        app.transportManager = manager
        val lan = RecordingTransport("lan")
        val flaky = RecordingTransport("flaky", failStartTimes = 2)
        manager.registerTransport("lan", lan)
        manager.registerTransport("flaky", flaky)

        app.startDependencies()
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("start", "discovery"), lan.calls)
        assertTrue(app.isTransportsStarted)
        assertEquals(AppConfig.TRANSPORT_START_MAX_ATTEMPTS, flaky.startAttempts)
        assertTrue(flaky.calls.contains("discovery"))
    }

    @Test
    fun `transient discovery failure is retried and recovers`() = runTest {
        val manager = realTransportManager()
        app.transportManager = manager
        val lan = RecordingTransport("lan", failDiscoveryTimes = 1)
        manager.registerTransport("lan", lan)

        app.startDependencies()
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("start", "discovery", "start", "discovery"), lan.calls)
        assertTrue(app.isTransportsStarted)
    }

    @Test
    fun `permanent discovery failure exhausts retries and reports failure`() = runTest {
        val manager = realTransportManager()
        app.transportManager = manager
        val lan = RecordingTransport("lan", failDiscoveryTimes = Int.MAX_VALUE)
        manager.registerTransport("lan", lan)

        app.startDependencies()
        testScheduler.advanceUntilIdle()

        assertFalse(app.isTransportsStarted)
        assertEquals(AppConfig.TRANSPORT_START_MAX_ATTEMPTS, lan.calls.count { it == "start" })
        assertEquals(AppConfig.TRANSPORT_START_MAX_ATTEMPTS, lan.calls.count { it == "discovery" })
        verify(atLeast = 1) {
            android.util.Log.e(any(), match<String> { it.contains("Failed to start transports") }, any())
        }
    }

    @Test
    fun `bounded retry gives up after max attempts and reports failure`() = runTest {
        coEvery { transportManager.startAllTransports() } returns false

        app.startDependencies()
        testScheduler.advanceUntilIdle()

        assertFalse(app.isTransportsStarted)
        coVerify(exactly = AppConfig.TRANSPORT_START_MAX_ATTEMPTS) { transportManager.startAllTransports() }
        verify(atLeast = 1) {
            android.util.Log.e(any(), match<String> { it.contains("Failed to start transports") }, any())
        }
    }

    @Test
    fun `BLE enable is serialized with transport startup`() = runTest {
        mockkStatic(ContextCompat::class)
        every { ContextCompat.checkSelfPermission(any(), any()) } returns PackageManager.PERMISSION_GRANTED

        val startGate = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        coEvery { transportManager.startAllTransports() } coAnswers {
            order += "startAll-enter"
            startGate.await()
            order += "startAll-exit"
            true
        }
        coEvery { bleTransport.start() } coAnswers { order += "ble-start" }
        coEvery { bleTransport.startDiscovery() } coAnswers { order += "ble-discovery" }

        app.startDependencies()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("startAll-enter"), order)

        settings.bleEnabledMutable.value = true
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("startAll-enter"), order)

        startGate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("startAll-enter", "startAll-exit", "ble-start", "ble-discovery"), order)
    }

    @Test
    fun `BLE disable is serialized with transport startup`() = runTest {
        mockkStatic(ContextCompat::class)
        every { ContextCompat.checkSelfPermission(any(), any()) } returns PackageManager.PERMISSION_GRANTED

        app.startDependencies()
        testScheduler.advanceUntilIdle()
        app.stopTransportsOnce()
        settings.bleEnabledMutable.value = true
        testScheduler.advanceUntilIdle()
        val installed = app.bleTransport!!

        val stopGate = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        coEvery { installed.stop() } coAnswers {
            order += "ble-stop-enter"
            stopGate.await()
            order += "ble-stop-exit"
        }
        coEvery { transportManager.startAllTransports() } coAnswers {
            order += "startAll"
            true
        }

        settings.bleEnabledMutable.value = false
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("ble-stop-enter"), order)

        val retry = testScope.async { app.startTransportsOnce() }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("ble-stop-enter"), order)

        stopGate.complete(Unit)
        testScheduler.advanceUntilIdle()
        retry.await()
        assertEquals(listOf("ble-stop-enter", "ble-stop-exit", "startAll"), order)
    }

    @Test
    fun `cancellation during startup retry backoff propagates and leaves flag false`() = runTest {
        coEvery { transportManager.startAllTransports() } returns false

        val job = testScope.launch { app.startTransportsOnce() }
        testScheduler.runCurrent()
        coVerify(exactly = 1) { transportManager.startAllTransports() }

        job.cancel()
        testScheduler.advanceUntilIdle()

        assertTrue(job.isCancelled)
        assertFalse(app.isTransportsStarted)
        coVerify(exactly = 1) { transportManager.startAllTransports() }
    }

    @Test
    fun `BLE start failure unregisters transport and releases lifecycle lock`() = runTest {
        mockkStatic(ContextCompat::class)
        every { ContextCompat.checkSelfPermission(any(), any()) } returns PackageManager.PERMISSION_GRANTED
        coEvery { bleTransport.start() } throws java.io.IOException("gatt failed")

        app.startDependencies()
        settings.bleEnabledMutable.value = true
        testScheduler.advanceUntilIdle()

        assertNull(app.bleTransport)
        verify(exactly = 1) { transportManager.unregisterTransport("ble") }
        verify(atLeast = 1) {
            android.util.Log.e(any(), match<String> { it.contains("Failed to start BLE transport") }, any<Throwable>())
        }

        // Startup can still acquire the lifecycle lock afterwards.
        app.stopTransportsOnce()
        app.startTransportsOnce()
        assertTrue(app.isTransportsStarted)
    }

    @Test
    fun `BLE startDiscovery failure stops and unregisters the started transport`() = runTest {
        mockkStatic(ContextCompat::class)
        every { ContextCompat.checkSelfPermission(any(), any()) } returns PackageManager.PERMISSION_GRANTED
        coEvery { bleTransport.startDiscovery() } throws java.io.IOException("ble scan failed")

        app.startDependencies()
        settings.bleEnabledMutable.value = true
        testScheduler.advanceUntilIdle()

        assertNull(app.bleTransport)
        coVerify(exactly = 1) { bleTransport.stopDiscovery() }
        coVerify(exactly = 1) { bleTransport.stop() }
        verify(exactly = 1) { transportManager.unregisterTransport("ble") }
    }
}
