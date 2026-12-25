package com.p2p.meshify

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.p2p.meshify.core.crypto.TinkRegistration
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.repository.ChatRepositoryImpl
import com.p2p.meshify.core.domain.interfaces.WifiStateChecker
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.util.ForegroundChatState
import com.p2p.meshify.core.network.ble.BleTransportImpl
import com.p2p.meshify.core.util.Logger
import javax.inject.Provider
import com.p2p.meshify.receivers.ReplyReceiver
import com.p2p.meshify.domain.repository.ISettingsRepository
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import javax.inject.Inject

/**
 * Main Application class.
 * Initializes Dependencies and Global Configurations.
 */
@HiltAndroidApp
open class MeshifyApp : Application(), SingletonImageLoader.Factory {

    companion object {
        @Volatile
        lateinit var instance: MeshifyApp
    }

    @Inject lateinit var chatRepository: ChatRepositoryImpl

    @Inject lateinit var foregroundChatState: ForegroundChatState
    @Inject lateinit var transportManager: TransportManager
    @Inject lateinit var settingsRepository: ISettingsRepository
    @Inject lateinit var wifiStateChecker: WifiStateChecker
    @Inject lateinit var database: MeshifyDatabase
    @Inject lateinit var bleTransportProvider: Provider<BleTransportImpl>

    @androidx.annotation.VisibleForTesting
    internal var applicationScopeOverride: CoroutineScope? = null
    private val realApplicationScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @androidx.annotation.VisibleForTesting
    internal val applicationScope: CoroutineScope get() = applicationScopeOverride ?: realApplicationScope

    // Bounded parallel ingestion: heavy FILE disk-writes must not delay TEXT saves.
    // Room transactions serialize the writes; ordering within a peer is preserved by
    // the sender's timestamps.
    @androidx.annotation.VisibleForTesting
    internal val ingestionSemaphore = Semaphore(4)

    // BLE Transport instance (created but not started until enabled in settings)
    @androidx.annotation.VisibleForTesting
    internal var bleTransport: BleTransportImpl? = null

    // The Application is the sole owner of transport start/stop. The
    // foreground service is only a keep-alive/notification surface, so it
    // never starts or stops transports. The mutex serializes lifecycle
    // calls and the flag makes start/stop idempotent: a stopped transport
    // set can be started again instead of staying stopped while the
    // process lives.
    private val transportLifecycleMutex = Mutex()

    @Volatile
    private var transportsStarted = false

    @androidx.annotation.VisibleForTesting
    internal val isTransportsStarted: Boolean get() = transportsStarted

    @androidx.annotation.VisibleForTesting
    internal fun resetTransportLifecycleForTest() {
        transportsStarted = false
    }

    internal suspend fun startTransportsOnce() {
        transportLifecycleMutex.withLock {
            if (transportsStarted) return
            try {
                if (!transportManager.startAllTransports()) {
                    // Leave the flag false: a failed transport must not be
                    // recorded as started, so a later call can retry it.
                    Logger.e("MeshifyApp -> One or more transports failed to start")
                    return
                }
                if (!transportManager.startDiscoveryOnAll()) {
                    Logger.e("MeshifyApp -> One or more transports failed to start discovery")
                    return
                }
                transportsStarted = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Logger.e("MeshifyApp -> Failed to start transports", e)
            }
        }
    }

    internal suspend fun stopTransportsOnce() {
        transportLifecycleMutex.withLock {
            if (!transportsStarted) return
            try {
                transportManager.stopAllTransports()
            } catch (e: CancellationException) {
                transportsStarted = false
                throw e
            } catch (e: Throwable) {
                Logger.e("MeshifyApp -> Failed to stop transports", e)
            } finally {
                transportsStarted = false
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun startDependencies() {
        applicationScope.launch { startTransportsOnce() }
        applicationScope.launch {
            try {
                chatRepository.recoverStrandedSendingMessages()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Recovery is best-effort startup repair: a database or native
                // library failure must not take down the process.
                Logger.e("MeshifyApp -> Failed to recover stranded SENDING messages", e)
            }
        }
        applicationScope.launch {
            transportManager.getAllEventsFlow().collect { event ->
                when (event) {
                    is TransportEvent.PayloadReceived -> {
                        Logger.d("MeshifyApp -> Received payload from ${event.deviceId}, type=${event.payload.type}")
                        applicationScope.launch {
                            ingestionSemaphore.withPermit {
                                chatRepository.handleIncomingPayload(event.deviceId, event.payload)
                            }
                        }
                    }
                    is TransportEvent.DeviceDiscovered ->
                        Logger.i("MeshifyApp -> Device discovered: ${event.deviceId} at ${event.address} via ${event.rssi} dBm")
                    is TransportEvent.DeviceLost ->
                        Logger.w("MeshifyApp -> Device lost: ${event.deviceId}")
                    is TransportEvent.ConnectionEstablished ->
                        Logger.i("MeshifyApp -> Connection established: ${event.deviceId}")
                    is TransportEvent.ConnectionLost ->
                        Logger.w("MeshifyApp -> Connection lost: ${event.deviceId}, reason: ${event.reason ?: "unknown"}")
                    is TransportEvent.Error ->
                        Logger.e("MeshifyApp -> Transport error: ${event.message}", event.exception)
                }
            }
        }
        applicationScope.launch {
            settingsRepository.bleEnabled.collect { enabled ->
                if (enabled) {
                    if (bleTransport == null) {
                        val missing = missingBluetoothPermissions()
                        if (missing.isNotEmpty()) {
                            Logger.e("MeshifyApp -> BLE enable blocked: missing permissions ${missing.joinToString()}; reverting setting")
                            // A failed revert leaves the persisted setting enabled
                            // with no BLE transport registered, so report it instead
                            // of dropping the Result silently.
                            val revertResult = try {
                                settingsRepository.setBleEnabled(false)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Logger.e("MeshifyApp -> Failed to revert BLE-enabled setting after missing permissions", e)
                                return@collect
                            }
                            if (revertResult.isFailure) {
                                Logger.e(
                                    "MeshifyApp -> Failed to revert BLE-enabled setting after missing permissions",
                                    revertResult.exceptionOrNull()
                                )
                            }
                            return@collect
                        }
                        val newBleTransport = bleTransportProvider.get()
                        bleTransport = newBleTransport
                        transportManager.registerTransport("ble", newBleTransport)
                        newBleTransport.start()
                        newBleTransport.startDiscovery()
                        Logger.i("MeshifyApp -> BLE transport enabled and started")
                    }
                } else {
                    bleTransport?.let { transport ->
                        transport.stopDiscovery()
                        transport.stop()
                        transportManager.unregisterTransport("ble")
                        Logger.i("MeshifyApp -> BLE transport disabled, stopped, and unregistered")
                    }
                    bleTransport = null
                }
            }
        }
        applicationScope.launch {
            settingsRepository.transportMode.collect { mode ->
                transportManager.setTransportMode(mode)
                Logger.i("MeshifyApp -> Transport mode set to $mode")
            }
        }
    }

    override fun onCreate() {
        // Tink primitives must be registered before any keyset operation; keeping
        // the call here keeps class loading side-effect free.
        TinkRegistration.register()
        instance = this
        super.onCreate()
        Logger.init(this)
        Logger.i("MeshifyApp -> Application onCreate START")
        Logger.d("MeshifyApp -> Process Name: ${packageName}")

        // Global crash handler: log crash state for test recovery
        val existingCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Logger.e("MeshifyApp -> UNCAUGHT CRASH on thread '${thread.name}'", throwable)
            Logger.e("MeshifyApp -> Crash details: ${throwable.message}")
            // Delegate to prior handler for proper crash reporting and process termination
            existingCrashHandler?.uncaughtException(thread, throwable)
        }

        startDependencies()
        Logger.i("MeshifyApp -> Application onCreate COMPLETE")
    }

    /**
     * Called when the application is terminating.
     * Clean up global resources to prevent memory leaks.
     */
    override fun onTerminate() {
        super.onTerminate()
        Logger.d("MeshifyApp -> Application onTerminate, cleaning up resources")
        // Clean up ReplyReceiver resources (RateLimiter coroutine scope)
        ReplyReceiver.cleanup()

        // Clean up AppContainer resources using applicationScope
        // Use launch + join to ensure cleanup completes before process death
        val cleanupJob = applicationScope.launch {
            kotlin.runCatching {
                // Stop BLE transport first
                bleTransport?.let { transport ->
                    kotlin.runCatching { transport.stop() }
                        .onFailure { Logger.e("MeshifyApp -> Failed to stop BLE transport", it) }
                }

                // Stop all transports
                stopTransportsOnce()

                // Close chat repository
                chatRepository.close()
            }.onFailure { Logger.e("MeshifyApp -> Failed to cleanup resources", it) }
        }

        // Cancel scope after cleanup
        applicationScope.launch {
            cleanupJob.join()
            cancel()
        }

        Logger.d("MeshifyApp -> Cleanup completed")
    }

    /**
     * Configures Coil 3 with a robust caching strategy to prevent UI stutter.
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        Logger.d("MeshifyApp -> Creating Coil 3 ImageLoader")
        return ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory())
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.25) // 25% of available RAM
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("image_cache"))
                    .maxSizePercent(0.02) // 2% of storage
                    .build()
            }
            .crossfade(true)
            .build()
    }

    /**
     * Returns the BLE runtime permissions that still need to be granted for the user
     * to enable BLE in settings, or empty if all are granted. On API ≤30 the legacy
     * BLUETOOTH / BLUETOOTH_ADMIN perms are install-time and granted automatically, so
     * the required-runtime list is empty.
     */
    private fun missingBluetoothPermissions(): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return emptyList()
        val required = listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE
        )
        return required.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
    }
}
