package com.p2p.meshify.core.network.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.crypto.MessageCipher
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.network.HandshakeProtocol
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.domain.model.Handshake
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.repository.ISettingsRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "BleTransport"

private const val SCAN_EXPIRY_MS = 30_000L // Drop peers not seen advertising for this long

/**
 * BLE Transport Implementation.
 *
 * Implements IMeshTransport for BLE communication.
 * Uses BleAdvertiser for discovery, BleScanner for peer discovery,
 * and BleGattServer/Client for data transfer.
 *
 * Supports multi-path transmission (LAN + BLE simultaneously).
 */
class BleTransportImpl(
    private val context: Context,
    private val settingsRepository: ISettingsRepository,
    private val peerId: String,
    // Injected from Hilt; the same singleton the cipher reads. Used to absorb
    // public keys from inbound handshakes and to fall back to the explicit
    // "Send Unencrypted" consent path for peers that predate encryption.
    private val peerPublicKeyStore: PeerPublicKeyStore? = null,
    // Injected from Hilt. Supplies our public key for outbound handshakes.
    private val messageCipher: MessageCipher? = null,
) : IMeshTransport {
    // Transport metadata
    override val transportName: String = "ble"
    override val isAvailable: Boolean
        get() {
            val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            return bluetoothManager?.adapter?.isEnabled == true
        }

    override val capabilities: Set<TransportCapability> =
        setOf(
            TransportCapability.LOW_POWER,
            TransportCapability.OFFLINE,
        )

    // Event flows
    private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 64)
    override val events = _events.asSharedFlow()

    // Peer tracking
    private val _onlinePeers = MutableStateFlow<Set<String>>(emptySet())
    override val onlinePeers: StateFlow<Set<String>> = _onlinePeers

    private val _typingPeers = MutableStateFlow<Set<String>>(emptySet())
    override val typingPeers: StateFlow<Set<String>> = _typingPeers

    // Real BLE runtime state — true only after the GATT server came up and advertising
    // started. Distinct from the bleEnabled user preference, which can be true while BLE
    // actually failed to start (permissions, adapter off, service-add failure).
    private val _bleRuntimeActive = MutableStateFlow(false)
    override val runtimeActive: StateFlow<Boolean> = _bleRuntimeActive.asStateFlow()

    // BLE components
    private var bleAdvertiser: BleAdvertiser? = null
    private var bleScanner: BleScanner? = null
    private var bleGattServer: BleGattServer? = null
    private var bleGattClient: BleGattClient? = null
    private var connectionPool: BleConnectionPool? = null

    // State
    private var isStarted = false
    private var isDiscovering = false
    private var scope: CoroutineScope? = null
    private var discoveryJob: Job? = null // Track discovery coroutine for cancellation

    // System BT state observer. Registered after a successful start() so a Quick-Settings
    // BT toggle (which bypasses the in-app switch) tears the GATT stack down before the
    // system kills it underneath us, and restarts when the adapter comes back. Without
    // this, a user disabling BT in the system shade leaves the transport in a half-live
    // state: server registered, advertiser started, but every operation fails silently.
    private var bluetoothStateReceiver: BroadcastReceiver? = null

    // Owned scope for the system-BT monitor. Deliberately SEPARATE from the transport
    // `scope`: a failed start() cancels the transport scope (tearDownPartialStart), and
    // if the monitor were a child of it the receiver would leak un-unregistered. Keeping
    // the monitor on its own scope lets start() fail without stranding the receiver.
    private var bluetoothStateScope: CoroutineScope? = null
    private var bluetoothStateJob: Job? = null

    // Set to false only by an explicit stop() so the ACTION_STATE_CHANGED handler can
    // distinguish a user-driven teardown from a system-driven one and skip the auto-restart
    // for the former.
    private var bleWantedOn: Boolean = false

    // One mutex per resolved connection key: serializes chunks to a single peer without
    // head-of-line blocking sends to other peers
    private val sendLocks = ConcurrentHashMap<String, Mutex>()

    private fun sendLockFor(connectionKey: String): Mutex = sendLocks.computeIfAbsent(connectionKey) { Mutex() }

    // Canonical identity registry: mesh UUID -> MAC (device.address). The MAC is the one
    // internal connection key shared by the scan path, the GATT client registry and the
    // GATT server registry; the mesh UUID stays the public API surface (sendPayload targets,
    // onlinePeers, emitted events). Reverse lookup is a linear scan bounded by the
    // distinct peers seen this session; alias convergence in handleIncomingPayload
    // keeps it near one alias per peer.
    private val macByMeshId = ConcurrentHashMap<String, String>()

    private fun registerAlias(
        meshId: String,
        mac: String,
    ) {
        if (meshId.isBlank() || mac.isBlank()) return
        macByMeshId[meshId] = mac
    }

    private fun meshIdForMac(mac: String): String? = macByMeshId.entries.firstOrNull { it.value == mac }?.key

    /**
     * A scan-time `ble_*` id is a duplicate of a peer whose real mesh UUID is
     * already known and present. Suppress it only while that peer is present —
     * after a disconnect the next scan must re-register and auto-connect.
     */
    internal fun shouldSuppressSyntheticDiscovery(
        peerId: String,
        resolvedMeshId: String?,
        presentPeerIds: Set<String>,
    ): Boolean = peerId.startsWith("ble_") && resolvedMeshId != null && presentPeerIds.contains(resolvedMeshId)

    // MACs linked to OUR GATT server whose alias is still unknown; drained when the
    // alias resolves (connect with known alias, first inbound payload, disconnect)
    private val pendingLinkMacs: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // MACs for which a ConnectionEstablished was actually emitted on the public event
    // stream. A ConnectionLost for the same MAC is emitted only when the address is in
    // this set, so a server-side link-up that races ahead of the alias resolution
    // (and therefore emitted no ConnectionEstablished) does not produce a phantom lost.
    private val establishedMacs: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // MACs already sent a fresh (non-reply) handshake on the current link. Both the
    // GATT client and server roles fire connection callbacks for the same peer, and the
    // server-side send bridges a client connection that fires another callback — without
    // this set each link would emit two identical handshakes.
    private val handshakeSentMacs: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // Open GATT links per MAC (client + server roles combined). Presence for a MAC
    // survives disconnect callbacks until its last link drops.
    private val activeLinkCounts = ConcurrentHashMap<String, AtomicInteger>()

    private fun incLink(mac: String) {
        activeLinkCounts.getOrPut(mac) { AtomicInteger(0) }.incrementAndGet()
    }

    /** Returns true when at least one link to [mac] remains open after this decrement */
    private fun decLink(mac: String): Boolean {
        val counter = activeLinkCounts[mac] ?: return false
        val remaining = counter.decrementAndGet()
        if (remaining <= 0) activeLinkCounts.remove(mac, counter)
        return remaining > 0
    }

    /**
     * Start the BLE transport (server + advertising).
     */
    override suspend fun start() {
        if (isStarted) {
            Logger.d("BLE Transport already started, skipping", tag = TAG)
            return
        }

        Logger.d("Starting BLE Transport...", tag = TAG)

        try {
            // Create a fresh scope for this transport instance
            // Reinitialize if null or cancelled from a previous stop() cycle
            if (scope == null || !scope!!.isActive) {
                scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            }

            // Initialize connection pool
            connectionPool = BleConnectionPool()

            // Initialize GATT Server — release any stale instance from a prior cycle first
            // (its rate-limiter scope would otherwise leak since start() reassigns the field).
            bleGattServer?.cleanup()
            bleGattServer =
                BleGattServer(
                    context = context,
                    onPayloadReceived = { peerId, data ->
                        scope?.launch { handleIncomingPayload(peerId, data) }
                    },
                    onClientConnected = { address ->
                        scope?.launch { handleClientConnected(address) }
                    },
                    onClientDisconnected = { address ->
                        scope?.launch { handleClientDisconnected(address) }
                    },
                )
            bleGattServer?.startServer()
            // Honest started-state: only mark transport started once the system confirms
            // service addition (or fail loudly if it does not).
            val serverReady =
                try {
                    withTimeout(AppConfig.BLE_READY_TIMEOUT_MS) {
                        bleGattServer?.awaitForServiceAdded() ?: false
                    }
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    Logger.e("BLE Server service-add await timed out after ${AppConfig.BLE_READY_TIMEOUT_MS}ms", tag = TAG)
                    false
                } catch (e: CancellationException) {
                    throw e
                }
            if (!serverReady) {
                Logger.e("BLE GATT server service-add failed; tearing down transport", tag = TAG)
                _events.emit(TransportEvent.Error("BLE GATT service-add failed", null))
                tearDownPartialStart()
                return
            }

            // Initialize GATT Client
            bleGattClient =
                BleGattClient(
                    context = context,
                    onPayloadReceived = { peerId, data ->
                        scope?.launch { handleIncomingPayload(peerId, data) }
                    },
                    onConnectionStateChanged = { peerId, connected ->
                        scope?.launch { handleConnectionStateChanged(peerId, connected) }
                    },
                )

            // Read the display name lazily here (start() is suspending) instead of blocking
            // the DI graph in NetworkModule; keeps the value live without runBlocking.
            val deviceName = settingsRepository.displayName.first()

            // Start advertising
            bleAdvertiser =
                BleAdvertiser(
                    peerId = peerId,
                    deviceName = deviceName,
                )
            bleAdvertiser?.startAdvertising()

            isStarted = true
            _bleRuntimeActive.value = true
            bleWantedOn = true
            registerBluetoothStateReceiver()
            Logger.d("BLE Transport started successfully", tag = TAG)

            // Start periodic cleanup of stale buffers and idle connections
            startPeriodicCleanup()
        } catch (e: CancellationException) {
            // Cancellation propagates, but the scope + pool allocated mid-start must still
            // be released — stop()'s `!isStarted` guard would otherwise skip cleanup.
            tearDownPartialStart()
            throw e
        } catch (e: Exception) {
            Logger.e("BLE Failed to start: ${e.message}", e, tag = TAG)
            _events.emit(TransportEvent.Error("BLE start failed: ${e.message}", e))
            tearDownPartialStart()
        }
    }

    /**
     * Releases resources allocated mid-start() when a later step fails and the transport
     * never reaches the [isStarted] = true state. Without this, stop()'s `!isStarted`
     * guard short-circuits and the fresh scope + connectionPool allocated in start()
     * leak until process death.
     */
    private fun tearDownPartialStart() {
        // stopServer / stopAdvertising are no-ops if the component never started
        bleAdvertiser?.stopAdvertising()
        bleGattServer?.cleanup()
        connectionPool?.clearAll()
        connectionPool = null
        scope?.cancel()
        scope = null
    }

    /**
     * Stop the BLE transport.
     *
     * Guard uses `bleWantedOn || isStarted` (not `isStarted` alone): a system-shade
     * BT-off triggers an inline teardown that sets isStarted=false but leaves bleWantedOn
     * true and the receiver registered. A later explicit in-app BLE-off must still run so
     * it can clear bleWantedOn and unregister the receiver — otherwise the live receiver
     * would self-heal the transport back ON against the user's intent when BT returns.
     */
    override suspend fun stop() {
        if (!bleWantedOn && !isStarted) return

        Logger.d("Stopping BLE Transport...", tag = TAG)

        try {
            tearDownGattStack()
            bleWantedOn = false
            unregisterBluetoothStateReceiver()

            Logger.d("BLE Transport stopped", tag = TAG)
        } catch (e: Exception) {
            Logger.e("BLE Failed to stop: ${e.message}", e, tag = TAG)
        }
    }

    /**
     * Releases every GATT/transport resource and invalidates the transport scope.
     * Cancels the discovery coroutine and the transport `scope` so a later start() takes
     * the `if (scope == null || !scope.isActive)` branch and allocates a fresh scope
     * (otherwise stale periodic-cleanup coroutines from startPeriodicCleanup would
     * accumulate across restart cycles). Does NOT unregister the system-BT receiver —
     * the caller decides that (stop() does; teardownOnSystemBtOff must not, so the
     * receiver stays alive for the STATE_ON self-heal).
     */
    private fun tearDownGattStack() {
        bleAdvertiser?.stopAdvertising()
        bleScanner?.stopScanning()
        bleGattServer?.cleanup()
        bleGattClient?.cleanup()
        connectionPool?.clearAll()

        isStarted = false
        isDiscovering = false
        _bleRuntimeActive.value = false
        _onlinePeers.value = emptySet()
        _typingPeers.value = emptySet()
        macByMeshId.clear()
        pendingLinkMacs.clear()
        activeLinkCounts.clear()
        establishedMacs.clear()
        handshakeSentMacs.clear()
        sendLocks.clear()

        discoveryJob?.cancel()
        discoveryJob = null
        // Cancel and nullify the transport scope (NOT bluetoothStateScope) so any
        // periodic-cleanup coroutine started on it is released.
        scope?.cancel()
        scope = null
    }

    /**
     * Start BLE peer discovery (scanning).
     */
    override suspend fun startDiscovery() {
        if (isDiscovering) {
            Logger.d("BLE Discovery already running, skipping", tag = TAG)
            return
        }

        Logger.d("Starting BLE Discovery...", tag = TAG)

        try {
            bleScanner = BleScanner(context)

            // Surface scan failures (e.g. missing BLUETOOTH_SCAN permission) as transport
            // errors instead of failing silently — the discovery UI would otherwise show
            // nothing and the user would never know BLE scanning never started.
            bleScanner?.onScanError = { _events.tryEmit(TransportEvent.Error(it, null)) }

            // Collect discovered devices — track job for cancellation
            val currentScope = scope ?: return
            discoveryJob =
                currentScope.launch {
                    bleScanner?.discoveryFlow?.collect { device ->
                        handleDeviceDiscovered(device)
                    }
                }

            bleScanner?.startScanning()
            isDiscovering = true
            Logger.d("BLE Discovery started", tag = TAG)
        } catch (e: Exception) {
            Logger.e("BLE Failed to start discovery: ${e.message}", e, tag = TAG)
            _events.emit(TransportEvent.Error("BLE discovery failed: ${e.message}", e))
        }
    }

    /**
     * Stop BLE peer discovery.
     */
    override suspend fun stopDiscovery() {
        if (!isDiscovering) return

        Logger.d("Stopping BLE Discovery...", tag = TAG)

        try {
            // Cancel discovery coroutine
            discoveryJob?.cancel()
            discoveryJob = null

            bleScanner?.stopScanning()
            bleScanner?.cleanup()
            bleScanner = null
            isDiscovering = false
            Logger.d("BLE Discovery stopped", tag = TAG)
        } catch (e: Exception) {
            Logger.e("BLE Failed to stop discovery: ${e.message}", e, tag = TAG)
        }
    }

    /**
     * Send payload to a peer via BLE.
     * Chunks the payload if needed to fit BLE MTU.
     * Thread-safe: per-peer lock prevents chunk interleaving to the same peer.
     * Bounded by BLE_SEND_TIMEOUT_MS so one hung GATT operation cannot wedge the sender.
     * Resolves the mesh UUID to its MAC alias; when only a server-side link exists,
     * bridges it into a client connection before sending.
     */
    override suspend fun sendPayload(
        targetDeviceId: String,
        payload: Payload,
    ): Result<Unit> {
        val client =
            bleGattClient
                ?: return Result.failure(IllegalStateException("BLE Client not initialized"))
        val mac =
            macByMeshId[targetDeviceId]
                ?: return Result.failure(IllegalStateException("Unknown peer $targetDeviceId"))
        return try {
            withTimeout(AppConfig.BLE_SEND_TIMEOUT_MS) {
                sendLockFor(mac).withLock {
                    var ready = client.awaitReady(mac)
                    if (!ready) {
                        // Peer links to OUR GATT server while we hold no client link to them:
                        // bridge by connecting out under the same address, then recheck readiness
                        val serverSideDevice = bleGattServer?.getConnectedDevice(mac)
                        if (serverSideDevice != null) {
                            client.connect(serverSideDevice, mac)
                            ready = client.awaitReady(mac)
                            if (ready) connectionPool?.markActive(mac)
                        }
                    }
                    if (!ready) {
                        return@withLock Result.failure(IllegalStateException("Not connected to $targetDeviceId"))
                    }
                    val negotiatedMtu =
                        client.getNegotiatedMtu(mac)
                            ?: return@withLock Result.failure(IllegalStateException("Not connected to $targetDeviceId"))

                    // Size chunks from the live negotiated MTU, not the requested one
                    val chunks =
                        BlePayloadSerializer.serializeToChunks(
                            payload,
                            negotiatedMtu - AppConfig.BLE_ATT_OVERHEAD_BYTES,
                        )
                    if (chunks.isEmpty()) {
                        return@withLock Result.failure(IllegalStateException("Serialization produced no chunks for payload ${payload.id}"))
                    }

                    // Send all chunks sequentially, fail fast on any error
                    for ((index, chunk) in chunks.withIndex()) {
                        val result = client.sendData(mac, chunk)
                        if (result.isFailure) {
                            Logger.e("BLE Payload send failed at chunk $index/${chunks.size} to $targetDeviceId", tag = TAG)
                            return@withLock Result.failure(result.exceptionOrNull() ?: java.io.IOException("Chunk $index failed"))
                        }
                    }

                    Logger
                        .d(
                            "BLE Sent payload ${payload.id} to $targetDeviceId (${payload.data.size} bytes in ${chunks.size} chunks)",
                            tag = TAG,
                        )
                    connectionPool?.markActive(mac)
                    Result.success(Unit)
                }
            }
        } catch (e: TimeoutCancellationException) {
            Logger.e("BLE Send timed out after ${AppConfig.BLE_SEND_TIMEOUT_MS}ms to $targetDeviceId", tag = TAG)
            Result.failure(java.io.IOException("BLE send timeout after ${AppConfig.BLE_SEND_TIMEOUT_MS}ms"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e("BLE Failed to send payload to $targetDeviceId: ${e.message}", e, tag = TAG)
            Result.failure(e)
        }
    }

    /**
     * Handle a discovered BLE device.
     */
    private suspend fun handleDeviceDiscovered(device: BleDiscoveredDevice) {
        Logger.d("BLE Device discovered: ${device.peerId} (${device.deviceName}) RSSI: ${device.rssi}", tag = TAG)

        val mac = device.device.address.uppercase()

        // Convergence replaces the scan-time ble_* alias with the real mesh
        // UUID, but the scanner re-emits the synthetic id every debounce window.
        // Suppress it only while that real peer is still present: after a
        // disconnect the alias is removed, so the next scan must re-register
        // the peer and auto-connect again.
        val resolvedMeshId =
            macByMeshId.entries
                .firstOrNull {
                    it.value == mac && !it.key.startsWith("ble_")
                }?.key
        if (shouldSuppressSyntheticDiscovery(device.peerId, resolvedMeshId, _onlinePeers.value)) {
            Logger.d("BLE Ignoring re-emitted synthetic id ${device.peerId} for present peer $resolvedMeshId", tag = TAG)
            return
        }

        // Advertised mesh id -> canonical MAC, registered before any connection exists
        registerAlias(device.peerId, mac)

        // Emit discovery event
        _events.emit(
            TransportEvent.DeviceDiscovered(
                deviceId = device.peerId,
                deviceName = device.deviceName,
                address = device.device.address,
                rssi = device.rssi,
                transportType = com.p2p.meshify.domain.model.TransportType.BLE,
            ),
        )

        // Update online peers atomically
        _onlinePeers.update { it + device.peerId }

        // Auto-connect to discovered peer — check pool room BEFORE connecting
        if (connectionPool?.addConnection(mac, BleConnectionType.CLIENT) == true) {
            // connect() re-throws SecurityException on missing BLUETOOTH_CONNECT (or
            // denial at runtime); without this guard an uncaught throw inside the
            // discovery collector kills BLE scanning for the rest of the session.
            try {
                bleGattClient?.connect(device.device, mac)
            } catch (e: SecurityException) {
                connectionPool?.removeConnection(mac)
                Logger.e("BLE connect denied (missing BLUETOOTH_CONNECT?): ${e.message}", tag = TAG)
                _events.emit(TransportEvent.Error("BLE connect denied: missing BLUETOOTH_CONNECT", e))
            } catch (e: Exception) {
                connectionPool?.removeConnection(mac)
                Logger.e("BLE auto-connect failed for ${device.peerId}: ${e.message}", e, tag = TAG)
            }
        } else {
            Logger.w("BLE Connection pool full, cannot auto-connect to ${device.peerId}", tag = TAG)
        }
    }

    /**
     * Handle incoming payload from a peer.
     * Reassembles chunks and emits to the event stream.
     */
    private suspend fun handleIncomingPayload(
        linkKey: String,
        data: ByteArray,
    ) {
        try {
            val payload = BlePayloadSerializer.processChunkForKey(linkKey, data)
            if (payload != null) {
                // linkKey is the MAC of whichever GATT side (client or server) delivered the data
                val senderIdentity = payload.senderId.ifBlank { meshIdForMac(linkKey) }
                if (senderIdentity.isNullOrBlank()) {
                    Logger.e("BLE Dropping payload ${payload.id} with no resolvable sender identity", tag = TAG)
                    return
                }
                // Identity convergence: this MAC now belongs to senderIdentity alone.
                // Evict competing aliases (e.g. a scan-time synthetic ble_* id) pointing
                // at the same MAC, then re-key presence to the real mesh UUID in one
                // atomic transform.
                val staleIds =
                    macByMeshId.entries
                        .asSequence()
                        .filter { it.key != senderIdentity && it.value == linkKey }
                        .map { it.key }
                        .toList()
                // Re-key boundary: a scan-time synthetic ble_* id is replaced by the real
                // mesh UUID carried in the first payload. Surface the swap to the discovery
                // layer (driven solely by DeviceDiscovered/DeviceLost) so the orphan row is
                // removed and the real peer appears with its advertised name and signal.
                val advertisedName = bleScanner?.getLastNameFor(linkKey)
                val advertisedRssi = bleScanner?.getLastRssiFor(linkKey)
                staleIds.forEach { _events.emit(TransportEvent.DeviceLost(it, com.p2p.meshify.domain.model.TransportType.BLE)) }
                staleIds.forEach { macByMeshId.remove(it, linkKey) }
                registerAlias(senderIdentity, linkKey)
                pendingLinkMacs.remove(linkKey)
                _onlinePeers.update { peers -> (peers - staleIds.toSet()) + senderIdentity }
                if (staleIds.isNotEmpty()) {
                    _events.emit(
                        TransportEvent.DeviceDiscovered(
                            deviceId = senderIdentity,
                            deviceName = advertisedName ?: "",
                            address = linkKey,
                            rssi = advertisedRssi,
                            transportType = com.p2p.meshify.domain.model.TransportType.BLE,
                        ),
                    )
                    // The link was already established under the old alias, so subscribers
                    // would otherwise see the peer as "discovered" but never "established"
                    // for the new meshId until the next reconnect.
                    if (establishedMacs.contains(linkKey)) {
                        _events.emit(TransportEvent.ConnectionEstablished(senderIdentity))
                    }
                }
                Logger.d("BLE Reassembled payload ${payload.id} from $senderIdentity", tag = TAG)
                connectionPool?.markActive(linkKey)

                if (payload.type == Payload.PayloadType.HANDSHAKE) {
                    val parsed = HandshakeProtocol.parse(String(payload.data))
                    if (parsed is HandshakeProtocol.ParsedHandshake.Valid) {
                        val handshake = parsed.handshake
                        HandshakeProtocol.absorb(peerPublicKeyStore, senderIdentity, handshake)
                        if (HandshakeProtocol.requiresReply(handshake)) {
                            // The alias was registered above, so the reply is
                            // addressable even for a link whose peer was never
                            // seen advertising. Launched so a slow GATT write
                            // cannot stall ingestion of the handshake itself.
                            scope?.launch { sendHandshakeOnce(senderIdentity, linkKey, isReply = true) }
                        }
                        // Keep the repository contract: a handshake becomes a chat
                        // row ("Connected") and triggers the pending-message retry.
                        _events.emit(
                            TransportEvent.PayloadReceived(
                                senderIdentity,
                                HandshakeProtocol.toDisplayPayload(payload, handshake),
                            ),
                        )
                    } else {
                        // Corrupt handshake: leave the stored key untouched.
                        Logger.w("BLE Malformed handshake from $senderIdentity; leaving key state untouched", tag = TAG)
                        _events.emit(
                            TransportEvent.PayloadReceived(
                                senderIdentity,
                                HandshakeProtocol.toDisplayPayload(payload, Handshake(name = HandshakeProtocol.UNKNOWN_NAME)),
                            ),
                        )
                    }
                } else {
                    // Every non-handshake payload proves the link works and
                    // carries the sender identity. If the proactive handshake
                    // could not be addressed when the link came up (unknown
                    // alias) or its first send failed, this is the retry point.
                    // Deduped per link inside sendHandshakeOnce.
                    scope?.launch { sendHandshakeOnce(senderIdentity, linkKey, isReply = false) }
                    _events.emit(TransportEvent.PayloadReceived(senderIdentity, payload))
                }
            }
        } catch (e: Exception) {
            Logger.e("BLE Error processing payload from $linkKey: ${e.message}", e, tag = TAG)
        }
    }

    /**
     * Handle client connected to GATT Server.
     */
    private suspend fun handleClientConnected(
        address: String,
        connectionType: BleConnectionType = BleConnectionType.SERVER,
    ) {
        Logger.d("BLE Client connected: $address (${connectionType.name})", tag = TAG)

        connectionPool?.addConnection(address, connectionType)
        // Client-role link-ups reach this handler too via handleConnectionStateChanged,
        // so one increment here counts every live GATT link regardless of its side
        incLink(address)

        // Unknown alias means no mesh UUID to key the event with yet —
        // ConnectionEstablished is deferred to the first inbound payload.
        // The legacy-encryption fallback still starts: if no payload ever
        // resolves the alias there is nothing to encrypt for anyway.
        val meshId = meshIdForMac(address)
        if (meshId == null) {
            pendingLinkMacs.add(address)
            scheduleEncryptionFallback(address)
            return
        }
        pendingLinkMacs.remove(address)
        _onlinePeers.update { it + meshId }

        // Exchange public keys while the link is hot. BLE used to mark every
        // connected peer as encryption-unsupported here, which forced all BLE
        // traffic onto the plaintext consent path.
        scope?.launch { sendHandshakeOnce(meshId, address, isReply = false) }
        scheduleEncryptionFallback(address)

        establishedMacs.add(address)
        _events.emit(TransportEvent.ConnectionEstablished(meshId))
    }

    /**
     * Sends our handshake (carrying our public key) over the link identified by
     * [mac]. A fresh handshake is deduped per link because both GATT roles fire
     * connection callbacks for the same peer; replies always go out because a
     * reply is the direct answer to a packet we just received.
     *
     * A failed fresh send clears the dedupe entry so the next inbound payload
     * retries it — that is how a link which came up before the peer was
     * identifiable still ends up with keys on both sides.
     */
    internal suspend fun sendHandshakeOnce(
        meshId: String,
        mac: String,
        isReply: Boolean,
        attempt: Int = 0,
    ) {
        if (!isReply && !handshakeSentMacs.add(mac)) return
        val payload =
            HandshakeProtocol.buildPayload(
                senderId = settingsRepository.getDeviceId(),
                name = settingsRepository.displayName.firstOrNull() ?: "Unknown",
                avatarHash = settingsRepository.avatarHash.firstOrNull(),
                cipher = messageCipher,
                isReply = isReply,
            ) ?: run {
                // No handshake was sent, so the link must remain eligible for
                // the next inbound payload's retry.
                if (!isReply) handshakeSentMacs.remove(mac)
                return
            }
        val result = sendPayload(meshId, payload)
        if (result.isFailure) {
            if (!isReply) {
                // Clear the dedupe entry so the next inbound payload retries.
                handshakeSentMacs.remove(mac)
            } else if (attempt == 0) {
                // A lost reply is terminal otherwise: the peer stays keyless
                // and neither side sends anything more. One bounded retry.
                scope?.launch {
                    delay(AppConfig.HANDSHAKE_REPLY_RETRY_DELAY_MS)
                    sendHandshakeOnce(meshId, mac, isReply = true, attempt = 1)
                }
            }
            Logger.w(
                "BLE handshake (reply=$isReply) to $meshId ($mac) failed: ${result.exceptionOrNull()?.message}",
                tag = TAG,
            )
        }
    }

    /**
     * Legacy fallback: a peer that never completes a handshake within the grace
     * window cannot decrypt our messages, so record it as unsupported and let
     * the cipher route the user through the explicit plaintext consent dialog
     * instead of failing forever with a key that never arrives.
     * A handshake arriving later overwrites this (PeerPublicKeyStore.store
     * clears the unsupported flag).
     */
    private fun scheduleEncryptionFallback(mac: String) {
        val store = peerPublicKeyStore ?: return
        scope?.launch {
            delay(AppConfig.PEER_UNSUPPORTED_GRACE_MS)
            if (!activeLinkCounts.containsKey(mac)) return@launch
            val currentMeshId = meshIdForMac(mac) ?: return@launch
            // Atomic check-and-mark: a handshake landing between a plain
            // hasKnownKey() and markPeerAsUnsupported() would otherwise have
            // its freshly stored key wiped, permanently downgrading the peer.
            if (store.markUnsupportedIfNoKey(currentMeshId)) {
                Logger.d("BLE peer $currentMeshId never handshaked; treating as legacy (no encryption)", tag = TAG)
            }
        }
    }

    /**
     * Handle client disconnected from GATT Server.
     */
    private suspend fun handleClientDisconnected(address: String) {
        val mac = address.uppercase()
        Logger.d("BLE Client disconnected: $mac", tag = TAG)

        connectionPool?.removeConnection(mac)
        pendingLinkMacs.remove(mac)

        // The opposite-direction link (client or server side) may still hold this MAC
        // open; presence is dropped only when the last link goes away
        if (decLink(mac)) return
        handshakeSentMacs.remove(mac)

        val meshId = meshIdForMac(mac) ?: return
        _onlinePeers.update { it - meshId }
        // DeviceLost is the only event DiscoveryViewModel/TransportManager use
        // to drop a peer row. Without it the old real-UUID row survives while
        // the next scan re-registers the peer under its synthetic ble_* id —
        // the same device then appears twice, and the stale row cannot send.
        _events.emit(TransportEvent.DeviceLost(meshId, com.p2p.meshify.domain.model.TransportType.BLE))

        // The real UUID is no longer present. Drop every alias for this MAC so
        // the next scan can re-register the peer and auto-connect; otherwise
        // the duplicate-id guard would suppress it for the rest of the session.
        macByMeshId.entries
            .asSequence()
            .filter { it.value == mac }
            .map { it.key }
            .toList()
            .forEach { macByMeshId.remove(it, mac) }

        // A link-up that was deferred (unknown alias at connect time) never produced a
        // matching ConnectionEstablished, so emitting a ConnectionLost for it would be a
        // phantom event the subscriber can't reconcile.
        if (establishedMacs.remove(mac)) {
            _events.emit(TransportEvent.ConnectionLost(meshId, "disconnected"))
        }
    }

    /**
     * Handle BLE client connection state changes.
     */
    private suspend fun handleConnectionStateChanged(
        address: String,
        connected: Boolean,
    ) {
        if (connected) {
            handleClientConnected(address, BleConnectionType.CLIENT)
        } else {
            handleClientDisconnected(address)
        }
    }

    /**
     * Clean up periodic tasks.
     */
    private fun startPeriodicCleanup() {
        val currentScope = scope ?: return
        currentScope.launch {
            while (isActive) {
                delay(30_000L) // Every 30 seconds
                connectionPool?.cleanupIdleConnections()
                BlePayloadSerializer.cleanupStaleBuffers()
                emitScanExpiry()
            }
        }
    }

    /**
     * Emits DeviceLost for any peer in _onlinePeers whose MAC hasn't been seen in the
     * scanner's seenDevices map for longer than [SCAN_EXPIRY_MS]. Drops them from
     * _onlinePeers. Bridges the gap that BLE scan callbacks never fire `onLost`.
     *
     * Only acts when scanning is active; offline transports never expiry peers.
     */
    private suspend fun emitScanExpiry() {
        if (!isDiscovering) return
        val scanner = bleScanner ?: return
        val now = System.currentTimeMillis()
        // A peer with a live GATT link (link-up on either side) stays online regardless of
        // advertising visibility — Android routinely drops advertisements under 2.4GHz
        // interference or Doze mode while the GATT link stays alive. Only expiry peers
        // that have been scan-quiet AND have no link surviving.
        val stalePeerIds =
            _onlinePeers.value
                .filter { meshId ->
                    val mac = macByMeshId[meshId] ?: return@filter true
                    if ((activeLinkCounts[mac]?.get() ?: 0) > 0) return@filter false
                    val lastSeen = scanner.getLastSeenFor(mac)
                    lastSeen == null || now - lastSeen > SCAN_EXPIRY_MS
                }.toList()
        if (stalePeerIds.isEmpty()) return
        _onlinePeers.update { it - stalePeerIds.toSet() }
        stalePeerIds.forEach { meshId ->
            // Drop the alias from the registry so a re-discovery with a fresh synthetic
            // ble_* id starts clean and does not collide with a dead meshId.
            macByMeshId.remove(meshId)
            Logger.w("BLE Scan expiry for $meshId (no advertisement seen for ${SCAN_EXPIRY_MS}ms)", tag = TAG)
            _events.emit(TransportEvent.DeviceLost(meshId, com.p2p.meshify.domain.model.TransportType.BLE))
        }
    }

    /**
     * Get BluetoothAdapter for external use.
     */
    fun getBluetoothAdapter(): BluetoothAdapter? {
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return bluetoothManager?.adapter
    }

    /**
     * Check if BLE is enabled.
     */
    fun isBleEnabled(): Boolean = getBluetoothAdapter()?.isEnabled == true

    /**
     * Observes BluetoothAdapter ACTION_STATE_CHANGED so a system-shade BT toggle (which
     * bypasses the in-app switch) tears our GATT stack down before the adapter is fully
     * off, and re-issues start() when it comes back. Without this the server/advertiser
     * stay registered but every operation fails silently until the user toggles the
     * in-app BLE switch.
     *
     * Receiver registration uses RECEIVER_EXPORTED on API 33+ because BluetoothAdapter
     * is a system-level broadcast; on older APIs the implicit flag is sufficient.
     */
    private fun registerBluetoothStateReceiver() {
        if (bluetoothStateReceiver != null) return

        val channel = Channel<Int>(capacity = Channel.CONFLATED)
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    ctx: Context,
                    intent: Intent,
                ) {
                    if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    channel.trySend(state)
                }
            }
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        bluetoothStateReceiver = receiver

        // Own scope (not the transport `scope`): a failed re-start() cancels the transport
        // scope via tearDownPartialStart, which must NOT strand this monitor/receiver.
        val monitorScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        bluetoothStateScope = monitorScope
        bluetoothStateJob =
            monitorScope.launch {
                for (state in channel) {
                    handleBluetoothStateChange(state)
                }
            }
    }

    /**
     * Reacts to a BluetoothAdapter state change broadcast.
     *
     * - STATE_TURNING_OFF: inline teardown (NOT stop()) so the receiver stays registered
     *   for the subsequent STATE_ON. stop() would unregister the receiver, cancel this
     *   scope and null bleWantedOn, defeating the auto-restart path.
     * - STATE_ON: if BLE was wanted (bleWantedOn) and we are currently torn down, re-issue
     *   start() so a Quick-Settings toggle self-heals.
     *
     * Internal (not private) so the system-shade recovery path is unit-testable in isolation
     * without standing up the full GATT server.
     */
    internal suspend fun handleBluetoothStateChange(state: Int) {
        when (state) {
            BluetoothAdapter.STATE_TURNING_OFF -> teardownOnSystemBtOff()
            BluetoothAdapter.STATE_ON -> restartOnSystemBtOn()
        }
    }

    /** Inline teardown on system-shade BT-off; keeps the receiver alive for STATE_ON. */
    private fun teardownOnSystemBtOff() {
        Logger.w("BLE System BT turning off; tearing down transport", tag = TAG)
        try {
            tearDownGattStack()
        } catch (e: Exception) {
            Logger.e("BLE Teardown on system OFF failed: ${e.message}", e, tag = TAG)
        }
    }

    /** Re-issue start() when BT returns and the user still wants BLE on. */
    private suspend fun restartOnSystemBtOn() {
        if (!bleWantedOn || isStarted) return
        Logger.d("BLE System BT back on; restarting transport", tag = TAG)
        try {
            start()
        } catch (e: Exception) {
            Logger.e("BLE Restart on system ON failed: ${e.message}", e, tag = TAG)
            _events.emit(TransportEvent.Error("BLE auto-restart failed: ${e.message}", e))
        }
    }

    private fun unregisterBluetoothStateReceiver() {
        bluetoothStateJob?.cancel()
        bluetoothStateJob = null
        bluetoothStateScope?.cancel()
        bluetoothStateScope = null
        bluetoothStateReceiver?.let {
            try {
                context.unregisterReceiver(it)
            } catch (_: IllegalArgumentException) {
                // already unregistered (e.g. context-restarted receiver)
            }
        }
        bluetoothStateReceiver = null
    }
}
