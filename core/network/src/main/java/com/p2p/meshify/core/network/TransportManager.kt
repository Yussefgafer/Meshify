package com.p2p.meshify.core.network

import android.content.Context
import com.p2p.meshify.core.crypto.DeviceIdentity
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.network.lan.LanTransportImpl
import com.p2p.meshify.core.network.lan.SocketManager
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.core.common.security.SimplePeerIdProvider
import com.p2p.meshify.domain.model.PeerDevice
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.model.TransportType
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.launchIn

/**
 * Central manager for all transport protocols.
 * Enables easy addition of new transports (Bluetooth, WiFi-Direct, DHT, etc.)
 * by registering them in a single place.
 *
 * Usage:
 * ```
 * val manager = TransportManager.createDefault(context, settingsRepository)
 *
 * // Future: Add Bluetooth transport (1 line)
 * // manager.registerTransport("bluetooth", BluetoothTransportImpl(context, settingsRepository))
 *
 * // Future: Add WiFi-Direct transport (1 line)
 * // manager.registerTransport("wifi_direct", WifiDirectTransportImpl(context, settingsRepository))
 *
 * // Future: Add DHT transport (1 line)
 * // manager.registerTransport("dht", DhtTransportImpl(context, settingsRepository))
 * ```
 */
class TransportManager(
    private val context: Context,
    private val settingsRepository: ISettingsRepository,
    private val injectedManagerScope: CoroutineScope? = null
) {
    internal val socketManager = SocketManager() // Changed from private to internal
    private val transports = ConcurrentHashMap<String, IMeshTransport>()
    private val transportJobs = ConcurrentHashMap<String, Job>()
    private val runtimeActiveJobs = ConcurrentHashMap<String, Job>()

    // Transports that completed start() and startDiscovery() in the current
    // startup cycle. Bounded startup retries skip them so a healthy transport
    // is not started and discovered again while another transport recovers.
    private val startedTransportNames = ConcurrentHashMap.newKeySet<String>()

    internal val managerScope: CoroutineScope = injectedManagerScope
        ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Stable merged event flow — fed by a per-transport subscription created on
    // registerTransport and cancelled on unregisterTransport, so swapping a transport
    // (e.g. BLE enable/disable) never tears down the collector's flow (no event gap).
    private val _allEvents = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 64)

    // Current set of discovered peers, retained as state so a newly-subscribed collector
    // (e.g. a recreated DiscoveryViewModel) sees already-known peers instead of a blank
    // list. The merged event flow is replay=0, so past discovery events are not replayed.
    private val _discoveredPeers = MutableStateFlow<Map<String, PeerDevice>>(emptyMap())
    val discoveredPeers: StateFlow<Map<String, PeerDevice>> = _discoveredPeers.asStateFlow()

    // How each transport last reported each discovered peer. LAN and BLE
    // share the peer id space, so a peer is dropped from [_discoveredPeers]
    // only when its last reporting transport reports it lost. Guarded by
    // [discoveredPeersLock] because forwarder coroutines run concurrently.
    private data class DiscoveredTransportDetails(
        val address: String,
        val rssi: Int?
    )

    private val discoveredTransportsByPeer =
        mutableMapOf<String, MutableMap<TransportType, DiscoveredTransportDetails>>()
    private val discoveredPeersLock = Any()

    // Real BLE runtime-active state, mirrored from the BLE transport so the settings UI can
    // show actual BLE status instead of the bleEnabled preference (which stays true even when
    // BLE failed to start).
    private val _bleRuntimeActive = MutableStateFlow(false)
    val bleRuntimeActive: StateFlow<Boolean> = _bleRuntimeActive.asStateFlow()

    // Current transport mode (updated reactively by MeshifyApp)
    @Volatile
    private var transportMode: TransportMode = TransportMode.MULTI_PATH

    /**
     * Register a new transport protocol.
     * @param name Unique identifier (e.g., "lan", "bluetooth", "wifi_direct", "dht")
     * @param transport Transport implementation
     */
    fun registerTransport(name: String, transport: IMeshTransport) {
        // Cancel any existing forwarder for this name to prevent orphaned emission
        // if re-registered (e.g., BLE toggle). The prior transport is also removed
        // from the registry so it will never be returned by getTransport/... calls.
        transportJobs.remove(name)?.cancel()
        runtimeActiveJobs.remove(name)?.cancel()
        startedTransportNames.remove(name)
        transports[name] = transport
        if (name == "ble") {
            runtimeActiveJobs[name] = transport.runtimeActive
                .onEach { _bleRuntimeActive.value = it }
                .launchIn(managerScope)
        }
        transportJobs[name] = transport.events
            .onEach {
                updateDiscoveredPeers(it)
                _allEvents.emit(it)
            }
            .launchIn(managerScope)
    }

    /**
     * Update the transport mode reactively.
     * Called by MeshifyApp when settings change.
     */
    fun setTransportMode(mode: TransportMode) {
        transportMode = mode
    }

    /**
     * Get a specific transport by name.
     * @param name Transport name
     * @return Transport implementation or null if not found
     */
    fun getTransport(name: String): IMeshTransport? = transports[name]

    /**
     * Unregister a transport protocol by name.
     * @param name Transport name to remove
     */
    fun unregisterTransport(name: String) {
        if (transports.remove(name) != null) {
            transportJobs.remove(name)?.cancel()
            runtimeActiveJobs.remove(name)?.cancel()
            startedTransportNames.remove(name)
            if (name == "ble") _bleRuntimeActive.value = false
            purgeDiscoveredTransport(name)
        }
    }

    /**
     * Get all registered transports.
     * @return List of all transport implementations
     */
    fun getAllTransports(): List<IMeshTransport> = transports.values.toList()

    /**
     * Get all available transports (hardware-supported).
     * @return List of transports that are available on current device
     */
    fun getAvailableTransports(): List<IMeshTransport> {
        return transports.values.filter { it.isAvailable }
    }

    /**
     * Get a transport that has a specific peer online.
     * @param peerId The peer ID to look for
     * @return Transport that has the peer online, or null if none found
     */
    fun getTransportWithPeer(peerId: String): IMeshTransport? {
        return transports.values.firstOrNull { transport ->
            transport.onlinePeers.value.contains(peerId)
        }
    }

    /**
     * Select the best transport(s) for a given peer based on mode, capabilities, and availability.
     *
     * @param peerId The peer ID to send data to
     * @param requiredCapabilities Optional capabilities required for the operation
     * @return List of transports to use (single element for most modes, multiple for MULTI_PATH)
     */
    fun selectBestTransport(
        peerId: String,
        requiredCapabilities: Set<TransportCapability> = emptySet()
    ): List<IMeshTransport> {
        val availableTransports = getAvailableTransports()
        val capableTransports = availableTransports.filter { transport ->
            requiredCapabilities.isEmpty() || transport.capabilities.intersect(requiredCapabilities).isNotEmpty()
        }

        return when (transportMode) {
            TransportMode.MULTI_PATH -> {
                // Return transports where the peer is actually online
                val transportsWithPeerOnline = capableTransports.filter { transport ->
                    transport.onlinePeers.value.contains(peerId)
                }
                if (transportsWithPeerOnline.isNotEmpty()) {
                    transportsWithPeerOnline
                } else if (capableTransports.isNotEmpty()) {
                    capableTransports
                } else {
                    availableTransports
                }
            }
            TransportMode.LAN_ONLY -> {
                listOfNotNull(getTransport("lan"))
            }
            TransportMode.BLE_ONLY -> {
                listOfNotNull(getTransport("ble"))
            }
            TransportMode.AUTO -> {
                // Original behavior — pick the best single transport
                val transportWithPeer = getTransportWithPeer(peerId)
                if (transportWithPeer != null) {
                    listOf(transportWithPeer)
                } else {
                    listOfNotNull(
                        capableTransports.firstOrNull()
                            ?: availableTransports.firstOrNull { it.transportName == "lan" }
                            ?: availableTransports.firstOrNull()
                    )
                }
            }
        }
    }

    /**
     * Get the merged events flow from all registered transports.
     *
     * The returned flow is stable for the manager's lifetime: each transport's own
     * events flow is funneled into a single internal SharedFlow on registration and
     * its subscription is cancelled on unregistration. The collector therefore never
     * sees the flow torn down during a transport swap (e.g. BLE enable/disable),
     * so no events are dropped in the gap.
     */
    fun getAllEventsFlow(): Flow<TransportEvent> = _allEvents.asSharedFlow()

    /**
     * Maintains [_discoveredPeers] from the event stream. Only discovery lifecycle events
     * mutate the set; connection and payload events leave it untouched so a peer that is
     * still advertised but temporarily without a GATT link stays visible.
     */
    private fun updateDiscoveredPeers(event: TransportEvent) {
        when (event) {
            is TransportEvent.DeviceDiscovered -> {
                synchronized(discoveredPeersLock) {
                    val transports = discoveredTransportsByPeer.getOrPut(event.deviceId) { mutableMapOf() }
                    val details = DiscoveredTransportDetails(
                        address = event.address,
                        rssi = event.rssi
                    )
                    transportsOf(event.transportType).forEach { transport ->
                        transports[transport] = details
                    }
                    val existingName = _discoveredPeers.value[event.deviceId]?.name
                    val mergedPeer = PeerDevice(
                        id = event.deviceId,
                        name = mergePeerName(existingName, event.deviceName),
                        address = mergedAddress(transports),
                        rssi = mergedRssi(transports),
                        transportType = mergedTransportType(transports.keys)
                    )
                    _discoveredPeers.update { it + (event.deviceId to mergedPeer) }
                }
            }
            is TransportEvent.DeviceLost -> {
                synchronized(discoveredPeersLock) {
                    val transports = discoveredTransportsByPeer[event.deviceId]
                    if (transports == null) {
                        _discoveredPeers.update { it - event.deviceId }
                    } else {
                        transportsOf(event.transportType).forEach { transports.remove(it) }
                        applyRemainingTransports(event.deviceId, transports)
                    }
                }
            }
            else -> { /* ConnectionEstablished/Lost, PayloadReceived, Error don't change discovery */ }
        }
    }

    /**
     * Removes a transport that is no longer registered. Peers that were only
     * reported on it are dropped; peers still reported by another transport
     * stay with that transport's address and signal.
     */
    private fun purgeDiscoveredTransport(name: String) {
        val transportType = when (name) {
            "lan" -> TransportType.LAN
            "ble" -> TransportType.BLE
            else -> return
        }
        synchronized(discoveredPeersLock) {
            val peerIds = discoveredTransportsByPeer.keys.toList()
            peerIds.forEach { peerId ->
                val transports = discoveredTransportsByPeer[peerId] ?: return@forEach
                transports.remove(transportType)
                applyRemainingTransports(peerId, transports)
            }
        }
    }

    /**
     * Recomputes a peer from the transports that still report it, or drops it
     * when no transport remains. Must be called while holding [discoveredPeersLock].
     */
    private fun applyRemainingTransports(
        peerId: String,
        transports: MutableMap<TransportType, DiscoveredTransportDetails>
    ) {
        if (transports.isEmpty()) {
            discoveredTransportsByPeer.remove(peerId)
            _discoveredPeers.update { it - peerId }
        } else {
            val transportType = mergedTransportType(transports.keys)
            val address = mergedAddress(transports)
            val rssi = mergedRssi(transports)
            _discoveredPeers.update { current ->
                val existing = current[peerId] ?: return@update current
                current + (peerId to existing.copy(
                    address = address,
                    rssi = rssi,
                    transportType = transportType
                ))
            }
        }
    }

    private fun transportsOf(transportType: TransportType): List<TransportType> = when (transportType) {
        TransportType.BOTH -> listOf(TransportType.LAN, TransportType.BLE)
        TransportType.LAN, TransportType.BLE -> listOf(transportType)
    }

    /** Prefer a real peer name over a generic "Peer_XXXX" label. */
    private fun mergePeerName(existing: String?, incoming: String): String = when {
        existing?.startsWith("Peer_") == true && !incoming.startsWith("Peer_") -> incoming
        !incoming.startsWith("Peer_") -> incoming
        else -> existing ?: incoming
    }

    /** LAN wins for the displayed address; a blank entry never hides another transport's address. */
    private fun mergedAddress(transports: Map<TransportType, DiscoveredTransportDetails>): String =
        transports[TransportType.LAN]?.address?.takeIf { it.isNotBlank() }
            ?: transports[TransportType.BLE]?.address?.takeIf { it.isNotBlank() }
            ?: transports.values.first().address

    /** Strongest signal among the transports that currently report the peer. */
    private fun mergedRssi(transports: Map<TransportType, DiscoveredTransportDetails>): Int? =
        transports.values.mapNotNull { it.rssi }.maxOrNull()

    /** Collapses the transports that currently report a peer into one badge type. */
    private fun mergedTransportType(transports: Set<TransportType>): TransportType = when {
        transports.contains(TransportType.BOTH) ||
            (transports.contains(TransportType.LAN) && transports.contains(TransportType.BLE)) ->
            TransportType.BOTH
        transports.contains(TransportType.LAN) -> TransportType.LAN
        transports.contains(TransportType.BLE) -> TransportType.BLE
        else -> transports.first()
    }

    /**
     * Start all registered transports and discovery on each transport that
     * started. Each transport is handled independently so one failure neither
     * stops the others nor leaves a started transport without discovery, and
     * returns whether every transport started and began discovery. Callers that
     * track lifecycle state use the result to avoid marking a partial start
     * complete while a bounded retry can still recover it.
     */
    suspend fun startAllTransports(): Boolean {
        var allStarted = true
        transports.forEach { (name, transport) ->
            if (startedTransportNames.contains(name)) return@forEach
            try {
                transport.start()
                transport.startDiscovery()
                startedTransportNames.add(name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                allStarted = false
                Logger.e("TransportManager -> Failed to start transport '$name': ${e.message}", e)
            }
        }
        return allStarted
    }

    /**
     * Stop all registered transports.
     * Each transport is stopped independently. Failures are logged but don't stop other transports.
     */
    suspend fun stopAllTransports() {
        try {
            transports.forEach { (name, transport) ->
                try {
                    transport.stop()
                } catch (e: Exception) {
                    Logger.e("TransportManager -> Failed to stop transport '$name': ${e.message}", e)
                }
            }
        } finally {
            startedTransportNames.clear()
        }
    }

    /**
     * Start discovery on all registered transports.
     * Returns whether discovery started on every transport; one failure does
     * not stop the others.
     */
    suspend fun startDiscoveryOnAll(): Boolean {
        var allStarted = true
        transports.forEach { (name, transport) ->
            try {
                transport.startDiscovery()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                allStarted = false
                Logger.e("TransportManager -> Failed to start discovery on transport '$name': ${e.message}", e)
            }
        }
        return allStarted
    }

    /**
     * Stop discovery on all registered transports.
     */
    suspend fun stopDiscoveryOnAll() {
        transports.forEach { (name, transport) ->
            try {
                transport.stopDiscovery()
            } catch (e: Exception) {
                Logger.e("TransportManager -> Failed to stop discovery on transport '$name': ${e.message}", e)
            }
        }
    }

    /**
     * Factory method to create default transport manager with all protocols.
     * @param context Android context
     * @param settingsRepository Settings repository for configuration
     * @param peerIdProvider Simple peer ID provider (UUID)
     * @return TransportManager with default transports registered
     */
    companion object {
        fun createDefault(
            context: Context,
            settingsRepository: ISettingsRepository,
            peerIdProvider: SimplePeerIdProvider,
            deviceIdentity: DeviceIdentity? = null,
            peerPublicKeyStore: PeerPublicKeyStore? = null
        ): TransportManager {
            val manager = TransportManager(context, settingsRepository)

            // Register LAN transport (always available)
            manager.registerTransport(
                "lan",
                LanTransportImpl(
                    context,
                    manager.socketManager,
                    settingsRepository,
                    peerIdProvider,
                    deviceIdentity,
                    peerPublicKeyStore
                )
            )

            // NOTE: BLE transport is NOT registered here — it is managed by MeshifyApp
            // based on user settings (bleEnabled). MeshifyApp creates, registers, and
            // controls BLE lifecycle dynamically.

            // ============================================
            // Future Transports - Add with 1 line each:
            // ============================================

            // Bluetooth transport
            // manager.registerTransport("bluetooth", BluetoothTransportImpl(context, settingsRepository))

            // WiFi-Direct transport
            // manager.registerTransport("wifi_direct", WifiDirectTransportImpl(context, settingsRepository))

            // DHT transport (for internet-based P2P like BitTorrent)
            // manager.registerTransport("dht", DhtTransportImpl(context, settingsRepository))

            // UWB (Ultra-Wideband) transport
            // manager.registerTransport("uwb", UwbTransportImpl(context, settingsRepository))

            return manager
        }
    }
}
