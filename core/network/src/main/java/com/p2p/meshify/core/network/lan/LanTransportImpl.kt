package com.p2p.meshify.core.network.lan

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.core.content.ContextCompat
import com.p2p.meshify.core.common.security.SimplePeerIdProvider
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.crypto.DeviceIdentity
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.network.HandshakeProtocol
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.util.FileUtils
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.domain.model.Handshake
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.repository.ISettingsRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.Collections.newSetFromMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Professional LAN Transport with Reactive Visibility and Peer Tracking.
 *
 * Improvements:
 * - Mutex locks for critical operations on peerMap
 * - Periodic cleanup of expired failure entries to prevent memory leaks
 * - Retry logic with exponential backoff for NSD operations
 * - Improved Dead Peer Detection with accurate failure tracking
 * - Timeout for all async operations
 * - Fixed RSSI to use actual WiFi signal strength instead of IP estimation
 */
class LanTransportImpl(
    private val context: Context,
    private val socketManager: SocketManager,
    private val settingsRepository: ISettingsRepository,
    private val peerIdProvider: SimplePeerIdProvider,
    private val deviceIdentity: DeviceIdentity? = null,
    private val peerPublicKeyStore: PeerPublicKeyStore? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : IMeshTransport {
    // Transport metadata
    override val transportName: String = "lan"
    override val isAvailable: Boolean = true // LAN is always available on Android devices
    override val capabilities: Set<TransportCapability> =
        setOf(
            TransportCapability.FILE_TRANSFER,
            TransportCapability.HIGH_BANDWIDTH,
            TransportCapability.OFFLINE,
            TransportCapability.LOW_LATENCY,
        )

    private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 128)
    override val events = _events.asSharedFlow()

    private val peerMap = ConcurrentHashMap<String, String>()

    // Mutex for protecting peerMap operations
    private val peerMapMutex = Mutex()

    // Dead Peer Detection: track recent send-failure timestamps per peer
    // (rolling window — see FailureTracker)
    private val failureTracker = FailureTracker()

    // PF10: Cache for settings to avoid repeated firstOrNull() calls (5-10ms delay each)
    private var cachedDisplayName: String = "Unknown"
    private var cachedAvatarHash: String? = null
    private var lastCacheUpdate = 0L
    private val CACHE_DURATION_MS = 5 * 60 * 1000L // 5 minutes

    /**
     * Get cached display name to avoid repeated firstOrNull() calls.
     */
    private suspend fun getCachedDisplayName(): String {
        val now = clock()
        if (now - lastCacheUpdate < CACHE_DURATION_MS && cachedDisplayName != "Unknown") {
            return cachedDisplayName
        }
        cachedDisplayName = settingsRepository.displayName.firstOrNull() ?: "Unknown"
        lastCacheUpdate = now
        return cachedDisplayName
    }

    /**
     * Get cached avatar hash to avoid repeated firstOrNull() calls.
     */
    private suspend fun getCachedAvatarHash(): String? {
        val now = clock()
        if (now - lastCacheUpdate < CACHE_DURATION_MS) {
            return cachedAvatarHash
        }
        cachedAvatarHash = settingsRepository.avatarHash.firstOrNull()
        return cachedAvatarHash
    }

    private val _onlinePeers = MutableStateFlow<Set<String>>(emptySet())
    override val onlinePeers: StateFlow<Set<String>> = _onlinePeers.asStateFlow()

    private val _typingPeers = MutableStateFlow<Set<String>>(emptySet())
    override val typingPeers: StateFlow<Set<String>> = _typingPeers.asStateFlow()

    // Thread-safe set using ConcurrentHashMap-backed set
    private val resolvingPeers = newSetFromMap(ConcurrentHashMap<String, Boolean>())

    // Advertised NSD service names per normalized peer id. A device can have
    // both the base name and a "(n)" duplicate during a registration overlap;
    // losing one instance must not evict a peer that still has another.
    private val discoveredServices = ConcurrentHashMap<String, MutableSet<String>>()

    private data class PendingUnregistration(
        val listener: NsdManager.RegistrationListener,
        val completion: CompletableDeferred<Unit>,
    )

    // Discovery enabled flag - controls watchdog restart behavior
    @Volatile
    private var discoveryEnabled = false

    companion object {
        private const val CLEANUP_FAILED_COUNTS_INTERVAL_MS = 5 * 60 * 1000L // 5 minutes
        private const val NSD_RETRY_DELAY_MS = 2000L // 2s initial retry
        private const val NSD_MAX_RETRIES = 3

        // Static default when WiFi RSSI is unavailable: SignalStrength.MEDIUM
        private const val DEFAULT_RSSI_DBM = -60

        private const val SERVICE_NAME_PREFIX = "Meshify_"

        // NSD renames a service to "<name> (2)", "<name> (3)", ... when the
        // requested name is still taken, e.g. while a previous registration
        // is still being unregistered. Strip that suffix so every instance
        // of one device normalizes to the same peer id.
        private val DUPLICATE_NAME_SUFFIX_REGEX = Regex("""\s*\(\d+\)\s*$""")

        internal fun peerIdFromServiceName(serviceName: String): String? {
            if (!serviceName.startsWith(SERVICE_NAME_PREFIX)) return null
            val peerId =
                serviceName
                    .removePrefix(SERVICE_NAME_PREFIX)
                    .replace(DUPLICATE_NAME_SUFFIX_REGEX, "")
            return peerId.takeIf { it.isNotBlank() }
        }

        internal fun isSelfService(
            serviceName: String,
            myId: String,
        ): Boolean = myId.isNotEmpty() && peerIdFromServiceName(serviceName) == myId

        /**
         * Whether [address] can be used as a peer route. Only IP literals
         * qualify: a hostname would trigger a DNS lookup here, and routes
         * stored in peerMap (NSD host, accepted socket source) are always
         * literals. Loopback, unspecified, multicast, and broadcast
         * addresses can never be a remote peer: behind a local proxy or
         * port forward the accepted socket source is 127.0.0.1, and routing
         * replies there would hit this device's own server socket instead
         * of the peer.
         */
        internal fun isUsablePeerAddress(address: String): Boolean {
            val literal = address.substringBefore('%').trim()
            val isIpLiteral =
                if (':' in literal) {
                    literal.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
                } else {
                    literal.count { it == '.' } == 3 && literal.all { it.isDigit() || it == '.' }
                }
            if (!isIpLiteral) return false
            val parsed =
                try {
                    InetAddress.getByName(literal)
                } catch (e: Exception) {
                    return false
                }
            if (parsed.isLoopbackAddress || parsed.isAnyLocalAddress || parsed.isMulticastAddress) {
                return false
            }
            val bytes = parsed.address
            // 255.255.255.255 (and the all-ones IPv6 form) pass every
            // InetAddress flag above but can never be a unicast peer.
            if (bytes.all { it == (-1).toByte() }) return false
            // IPv4 embedded in IPv6: the compatible form (::127.0.0.1)
            // reports isLoopbackAddress=false, and the mapped form
            // (::ffff:127.0.0.1) is only flagged when the stack converts
            // it to Inet4Address. Judge the embedded IPv4 directly.
            val embeddedIpv4 =
                when {
                    bytes.size == 16 && bytes.copyOfRange(0, 12).all { it == 0.toByte() } ->
                        bytes.copyOfRange(12, 16)
                    bytes.size == 16 &&
                        bytes.copyOfRange(0, 10).all { it == 0.toByte() } &&
                        bytes[10] == (-1).toByte() &&
                        bytes[11] == (-1).toByte() ->
                        bytes.copyOfRange(12, 16)
                    else -> null
                }
            if (embeddedIpv4 != null && isUnusableIpv4(embeddedIpv4)) return false
            return bytes.any { it != 0.toByte() }
        }

        private fun isUnusableIpv4(bytes: ByteArray): Boolean {
            val first = bytes[0].toInt() and 0xFF
            return first == 127 || // loopback 127.0.0.0/8
                bytes.all { it == 0.toByte() } || // unspecified 0.0.0.0
                bytes.all { it == (-1).toByte() } || // broadcast 255.255.255.255
                (first and 0xF0) == 0xE0 // multicast 224.0.0.0/4
        }
    }

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    // NSD callbacks are not suspending, so the own device id is cached here
    // (set in start() and registerService()) for synchronous self-rejection
    // in discovery callbacks.
    @Volatile
    private var myDeviceId: String = ""

    // Serializes register/unregister so a re-registration never overlaps an
    // in-flight unregistration (which would make NSD rename the service).
    private val registrationMutex = Mutex()

    // Name requested for the active (or still registering) service.
    @Volatile
    private var registeredServiceName: String? = null

    // Completed by its owning registration listener when an unregistration
    // finishes (successfully or not); the next registration awaits it, bounded.
    @Volatile
    private var pendingUnregistration: PendingUnregistration? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var nsdRefreshJob: Job? = null

    // Recreated on every start(): a cancelled scope silently no-ops every
    // launch{}, so a stopped transport must get a fresh one to restart
    // (START_STICKY service-restart path).
    private var scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var watchdogJob: Job? = null
    private var visibilityJob: Job? = null
    private var cleanupFailedCountsJob: Job? = null
    private var payloadCollectorJob: Job? = null

    @Volatile
    private var started = false

    override suspend fun start() {
        if (started) {
            Logger.d("LanEngine -> Already started, ignoring duplicate start")
            return
        }

        val myId = settingsRepository.getDeviceId()
        myDeviceId = myId
        // Keep-alive PINGs must carry our real device id so the remote peer
        // can route its PONG reply back to us (must precede startListening()).
        socketManager.setKeepAliveSenderId(myId)

        Logger.i("LanEngine -> Starting. MyID: $myId")

        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        // Start cleanup job for expired failure entries (prevents memory leak)
        cleanupFailedCountsJob =
            scope.launch {
                while (isActive) {
                    delay(CLEANUP_FAILED_COUNTS_INTERVAL_MS)
                    cleanupFailedCounts()
                }
            }

        // REACTIVE VISIBILITY: Register/Unregister service based on settings
        visibilityJob?.cancel()
        visibilityJob =
            scope.launch {
                combine(
                    settingsRepository.isNetworkVisible,
                    settingsRepository.displayName,
                ) { visible, name -> visible to name }
                    .collect { (visible, name) ->
                        if (visible) {
                            registerService(myId, name)
                        } else {
                            unregisterService()
                        }
                    }
            }

        payloadCollectorJob?.cancel()
        payloadCollectorJob =
            scope.launch {
                socketManager.incomingPayloads.collect { (address, payload) ->
                    val senderId = payload.senderId
                    // Control frames (keep-alive PING/PONG, typing) must never
                    // enter peerMap — otherwise the sender would show up as an
                    // online peer. SYSTEM_CONTROL replies route via the real
                    // device id carried in the frame itself.
                    // Non-control frames carrying our own id are loopbacks of
                    // our own traffic; drop them before routing or emitting.
                    if (senderId == myDeviceId && payload.type != Payload.PayloadType.SYSTEM_CONTROL) {
                        return@collect
                    }
                    // A usable NSD-resolved address is authoritative for a
                    // known peer. The accepted socket source only fills a
                    // missing route, and only when usable: behind a proxy,
                    // port forward, or NAT bridge the source is the proxy
                    // itself (often 127.0.0.1), and overwriting the resolved
                    // route with it would send every outbound payload to the
                    // proxy or back into this device's own server socket.
                    // A stored route that is itself unusable (written before
                    // this validation existed, or by a broken resolver) is
                    // never preserved: it is replaced by a usable source or
                    // dropped, otherwise every reply would loop back into
                    // this device's own listener and succeed silently.
                    var routeAddress: String? = null
                    if (payload.type != Payload.PayloadType.SYSTEM_CONTROL) {
                        routeAddress =
                            peerMapMutex.withLock {
                                val existing = peerMap[senderId]
                                when {
                                    existing != null && isUsablePeerAddress(existing) -> existing
                                    isUsablePeerAddress(address) -> {
                                        if (existing != null) {
                                            Logger.w(
                                                "LanTransport -> Discarding unusable stored route $existing for $senderId; using source address $address",
                                            )
                                        }
                                        peerMap[senderId] = address
                                        address
                                    }
                                    else -> {
                                        if (existing != null) {
                                            peerMap.remove(senderId)
                                            Logger.w(
                                                "LanTransport -> Discarding unusable stored route $existing for $senderId; source address $address is also unusable",
                                            )
                                        } else {
                                            Logger.w(
                                                "LanTransport -> Ignoring unusable source address $address from $senderId; no known peer route",
                                            )
                                        }
                                        null
                                    }
                                }
                            }
                        updateOnlinePeers()
                    }

                    try {
                        when (payload.type) {
                            Payload.PayloadType.SYSTEM_CONTROL -> handleSystemCommand(senderId, String(payload.data), payload)

                            Payload.PayloadType.HANDSHAKE -> handleHandshake(senderId, address, routeAddress, payload)

                            Payload.PayloadType.AVATAR_REQUEST -> handleAvatarRequest(senderId, String(payload.data))

                            // Avatar bytes are saved by the repository (shared with BLE),
                            // which also publishes the revision that refreshes the UI.
                            else -> _events.emit(TransportEvent.PayloadReceived(senderId, payload))
                        }
                    } catch (e: Exception) {
                        // One malformed/incoming payload must not kill the single
                        // ingress collector and stall every other peer.
                        Logger.e("LanTransport -> Failed to handle ${payload.type} from $senderId", e, tag = "LanTransport")
                    }
                }
            }

        scope.launch { socketManager.startListening() }

        // Start discovery immediately, then let watchdog handle periodic restarts
        scope.launch { startDiscovery() }

        startWatchdog()

        registerNetworkCallback(myId)

        started = true
    }

    /**
     * Cleans up expired failure entries to prevent memory leak.
     */
    private fun cleanupFailedCounts() {
        failureTracker.cleanupExpired(nowMs = clock())
    }

    /**
     * Test-visible hook for driving failure-window expiry with virtual time.
     */
    internal fun currentFailureCountForTest(peerId: String): Int = failureTracker.failureCount(peerId, nowMs = clock())

    private suspend fun handleSystemCommand(
        senderId: String,
        command: String,
        payload: Payload,
    ) {
        when (command) {
            "TYPING_ON" -> {
                if (senderId == myDeviceId) return
                // The transport's set is its own capability/status reporting;
                // the repository StateFlow is the UI authority. Both are kept
                // in sync here on purpose — the event is what drives that state.
                _typingPeers.update { it + senderId }
                _events.emit(TransportEvent.PayloadReceived(senderId, payload))
            }

            "TYPING_OFF" -> {
                if (senderId == myDeviceId) return
                _typingPeers.update { it - senderId }
                _events.emit(TransportEvent.PayloadReceived(senderId, payload))
            }

            "PING" -> {
                // Respond with PONG so the remote KeepAliveManager knows the
                // connection is still alive
                scope.launch {
                    sendPayload(
                        senderId,
                        Payload(
                            senderId = settingsRepository.getDeviceId(),
                            type = Payload.PayloadType.SYSTEM_CONTROL,
                            data = "PONG".toByteArray(),
                        ),
                    )
                }
            }
        }
    }

    private suspend fun handleHandshake(
        senderId: String,
        sourceAddress: String,
        routeAddress: String?,
        payload: Payload,
    ) {
        // A handshake carrying our own id is a loopback of our own packet;
        // absorbing it would pin our own public key as a peer key.
        if (senderId == settingsRepository.getDeviceId()) {
            Logger.w("LanTransport -> Ignoring handshake from self; refusing to pin own key")
            return
        }
        val parsed = HandshakeProtocol.parse(String(payload.data))
        if (parsed !is HandshakeProtocol.ParsedHandshake.Valid) {
            // Malformed input must not be mistaken for a keyless legacy peer:
            // that would wipe a perfectly good stored key.
            Logger.w("LanTransport -> Malformed handshake from $senderId; leaving key state untouched")
            _events.emit(
                TransportEvent.PayloadReceived(
                    senderId,
                    HandshakeProtocol.toDisplayPayload(payload, Handshake(name = HandshakeProtocol.UNKNOWN_NAME)),
                ),
            )
            return
        }
        val handshake = parsed.handshake
        val name = handshake.name
        val hash = handshake.avatarHash

        HandshakeProtocol.absorb(peerPublicKeyStore, senderId, handshake)

        // Always answer a fresh handshake at its effective route: the
        // NSD-resolved address when one is known, otherwise the socket
        // source when that source is a usable peer address (the inbound
        // collector registers that fallback in peerMap BEFORE dispatching,
        // see start()). The old `!peerMap.containsKey(senderId)` gate was
        // always false, so the reply carrying our public key was never sent,
        // the initiating peer stayed keyless, its first encrypted message
        // failed with PublicKeyUnavailable and the placeholder row was
        // rolled back.
        if (HandshakeProtocol.requiresReply(handshake)) {
            val reply =
                HandshakeProtocol.buildPayload(
                    senderId = settingsRepository.getDeviceId(),
                    name = getCachedDisplayName(),
                    avatarHash = getCachedAvatarHash(),
                    identity = deviceIdentity,
                    isReply = true,
                )
            if (reply != null) {
                if (routeAddress != null) {
                    // Never await a TCP connect inside the single ingress collector:
                    // SocketManager can block ~5s opening a socket to a dead peer and
                    // that would stall every other peer's payloads. One bounded retry
                    // covers a transient failure; the next fresh handshake re-keys us.
                    sendHandshakeReplyWithRetry(routeAddress, senderId, reply)
                } else {
                    Logger.w(
                        "LanTransport -> No usable route to $senderId (source $sourceAddress); cannot answer handshake",
                    )
                }
            }
        }

        // The handshake carries the peer's real display name and avatar hash;
        // the resolver only knows "Peer_<id>". Surface both so discovery can
        // replace the placeholder identity with the real one. The emitted
        // address is the effective route, never an unusable socket source:
        // behind a proxy that source is 127.0.0.1, and discovery would adopt
        // it as the peer address. With no usable route there is nothing
        // truthful to emit, so the payload event below still surfaces the peer.
        if (routeAddress != null) {
            val rssi = getPeerRssi(routeAddress)
            _events.emit(
                TransportEvent.DeviceDiscovered(
                    senderId,
                    name,
                    routeAddress,
                    hash,
                    rssi,
                    com.p2p.meshify.domain.model.TransportType.LAN,
                ),
            )
        } else {
            Logger.w(
                "LanTransport -> Handshake from $senderId has no usable route (source $sourceAddress); skipping DeviceDiscovered",
            )
        }

        // Auto-request avatar if we don't have it. This is a network send, so
        // it must not be awaited inside the single ingress collector.
        if (hash != null && routeAddress != null) {
            val existingPath = FileUtils.getFilePath(context, hash, "avatars")
            if (existingPath == null) {
                Logger.i("LanTransport -> Requesting missing avatar: $hash from $senderId")
                scope.launch {
                    withTimeoutOrNull(AppConfig.HANDSHAKE_REPLY_TIMEOUT_MS) {
                        sendPayload(
                            senderId,
                            Payload(
                                senderId = settingsRepository.getDeviceId(),
                                type = Payload.PayloadType.AVATAR_REQUEST,
                                data = hash.toByteArray(),
                            ),
                        )
                    }
                }
            }
        }

        // Send clean payload with just the name for UI display
        _events.emit(TransportEvent.PayloadReceived(senderId, HandshakeProtocol.toDisplayPayload(payload, handshake)))
    }

    /**
     * Answers a fresh handshake at the peer's effective route (the
     * NSD-resolved address, or the usable socket source the ingress collector
     * registered for an inbound-only peer), on a child coroutine so a dead
     * peer cannot stall the ingress collector.
     */
    private fun sendHandshakeReplyWithRetry(
        address: String,
        peerId: String,
        reply: Payload,
    ) {
        scope.launch {
            val first =
                withTimeoutOrNull(AppConfig.HANDSHAKE_REPLY_TIMEOUT_MS) {
                    socketManager.sendPayload(address, reply)
                }
            if (first?.isSuccess == true) return@launch

            delay(AppConfig.HANDSHAKE_REPLY_RETRY_DELAY_MS)
            val second =
                withTimeoutOrNull(AppConfig.HANDSHAKE_REPLY_TIMEOUT_MS) {
                    socketManager.sendPayload(address, reply)
                }
            if (second?.isFailure == true) {
                Logger.w(
                    "LanTransport -> Handshake reply to $peerId at $address failed twice: " +
                        second.exceptionOrNull()?.message,
                )
            }
        }
    }

    private suspend fun handleAvatarRequest(
        senderId: String,
        requestedHash: String,
    ) {
        val myAvatarHash = settingsRepository.avatarHash.firstOrNull()
        if (myAvatarHash == requestedHash) {
            val path = FileUtils.getFilePath(context, requestedHash, "avatars")
            if (path != null) {
                val bytes = File(path).readBytes()
                Logger.i("LanTransport -> Sending avatar to $senderId (hash: $requestedHash)")
                sendPayload(
                    senderId,
                    Payload(
                        senderId = settingsRepository.getDeviceId(),
                        type = Payload.PayloadType.AVATAR_RESPONSE,
                        data = bytes,
                    ),
                )
            } else {
                Logger.w("LanTransport -> Avatar file not found for hash: $requestedHash")
            }
        }
    }

    /**
     * Get actual RSSI from WiFi connection.
     * Requires android.permission.ACCESS_WIFI_STATE
     *
     * @return Actual RSSI value in dBm, or Int.MIN_VALUE if unavailable
     */
    @Suppress("DEPRECATION")
    private fun getActualRssi(): Int {
        return try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            if (wifiManager == null) {
                Logger.w("LanTransport -> WifiManager not available")
                return Int.MIN_VALUE
            }

            // Check permission
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    Logger.w("LanTransport -> NEARBY_WIFI_DEVICES permission not granted")
                    return Int.MIN_VALUE
                }
            } else {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_WIFI_STATE)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    Logger.w("LanTransport -> ACCESS_WIFI_STATE permission not granted")
                    return Int.MIN_VALUE
                }
            }

            val wifiInfo = wifiManager.connectionInfo
            val rssi = wifiInfo.rssi

            // Validate RSSI value (typical range: -100 to 0 dBm)
            if (rssi < -100 || rssi > 0) {
                Logger.w("LanTransport -> Invalid RSSI value: $rssi")
                return Int.MIN_VALUE
            }

            rssi
        } catch (e: Exception) {
            Logger.e("LanTransport -> Failed to get RSSI", e)
            Int.MIN_VALUE // Mark as OFFLINE
        }
    }

    /**
     * Get RSSI for a peer device.
     * Uses actual WiFi RSSI when available; otherwise falls back to a static
     * default representing SignalStrength.MEDIUM (-60 dBm). Never touches
     * socket streams.
     */
    private fun getPeerRssi(peerAddress: String): Int {
        val actualRssi = getActualRssi()
        return if (actualRssi != Int.MIN_VALUE) {
            actualRssi
        } else {
            DEFAULT_RSSI_DBM
        }
    }

    private suspend fun updateOnlinePeers() =
        withContext(Dispatchers.IO) {
            peerMapMutex.withLock {
                _onlinePeers.value = peerMap.keys.toSet()
            }
        }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob =
            scope.launch {
                while (isActive) {
                    delay(AppConfig.DISCOVERY_SCAN_INTERVAL_MS)
                    // Only restart if discovery is still enabled
                    if (discoveryEnabled) {
                        stopDiscovery()
                        startDiscovery()
                    } else {
                        break // Exit loop if discovery was disabled
                    }
                }
            }
    }

    private fun registerNetworkCallback(myId: String) {
        if (networkCallback != null) return
        val connectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val request =
            NetworkRequest
                .Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Logger.i("LanEngine -> Network available ($network), refreshing NSD registration+discovery")
                    // Single-flight: cancel any in-flight refresh so rapid
                    // onAvailable events never interleave stop/start sequences.
                    nsdRefreshJob?.cancel()
                    nsdRefreshJob =
                        scope.launch {
                            val visible = settingsRepository.isNetworkVisible.firstOrNull()
                            stopDiscovery()
                            // Brief settle after stop before re-registering; correctness
                            // is bounded by startDiscovery's retry/backoff either way.
                            delay(300L)
                            startDiscovery()
                            if (visible == true) {
                                unregisterService()
                                val name = settingsRepository.displayName.firstOrNull() ?: return@launch
                                registerService(myId, name)
                            }
                        }
                }
            }
        networkCallback = callback
        try {
            connectivityManager.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            Logger.e("LanEngine -> Failed to register network callback", e)
            networkCallback = null
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        networkCallback = null
        try {
            val connectivityManager =
                context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager.unregisterNetworkCallback(callback)
        } catch (e: Exception) {
            Logger.e("LanEngine -> Failed to unregister network callback", e)
        }
    }

    override suspend fun stop() {
        unregisterNetworkCallback()
        nsdRefreshJob?.cancel()
        nsdRefreshJob = null
        discoveryEnabled = false
        visibilityJob?.cancel()
        visibilityJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        cleanupFailedCountsJob?.cancel()
        cleanupFailedCountsJob = null
        payloadCollectorJob?.cancel()
        payloadCollectorJob = null
        unregisterService()
        stopDiscovery()
        socketManager.stopListening()
        started = false
        scope.cancel()
    }

    /**
     * Starts NSD discovery with retry logic.
     * Retries up to MAX_RETRIES times with exponential backoff on failure.
     */
    override suspend fun startDiscovery() =
        withContext(Dispatchers.IO) {
            // Check if already running
            if (discoveryListener != null) return@withContext

            // Mark discovery as enabled
            discoveryEnabled = true

            var retryCount = 0
            var started = false

            while (!started && retryCount < NSD_MAX_RETRIES) {
                try {
                    discoveryListener = createDiscoveryListener()

                    withTimeout(5000) {
                        // 5s timeout for NSD operation
                        nsdManager.discoverServices(AppConfig.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
                        Logger.d("NSD -> Discovery started (attempt ${retryCount + 1})")
                        started = true
                    }
                } catch (e: TimeoutCancellationException) {
                    Logger.e("NSD -> Discovery start timeout (attempt ${retryCount + 1})", e)
                    discoveryListener = null
                    retryCount++

                    if (retryCount < NSD_MAX_RETRIES) {
                        val delay = NSD_RETRY_DELAY_MS * (1L shl retryCount) // Exponential backoff
                        Logger.w("NSD -> Retrying in ${delay}ms...")
                        delay(delay)
                    }
                } catch (e: Exception) {
                    Logger.e("NSD -> Discovery Start Failed (attempt ${retryCount + 1})", e)
                    discoveryListener = null
                    retryCount++

                    if (retryCount < NSD_MAX_RETRIES) {
                        val delay = NSD_RETRY_DELAY_MS * (1L shl retryCount)
                        Logger.w("NSD -> Retrying in ${delay}ms...")
                        delay(delay)
                    }
                }
            }

            if (!started) {
                Logger.e("NSD -> Failed to start discovery after $NSD_MAX_RETRIES attempts")
            }
        }

    override suspend fun stopDiscovery() =
        withContext(Dispatchers.IO) {
            // Mark discovery as disabled - prevents watchdog restart
            discoveryEnabled = false

            try {
                withTimeout(3000) {
                    // 3s timeout
                    discoveryListener?.let {
                        nsdManager.stopServiceDiscovery(it)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                Logger.e("NSD -> Stop Discovery Timeout", e)
            } catch (e: Exception) {
                Logger.e("NSD -> Stop Discovery Failed", e)
            } finally {
                discoveryListener = null
                resolvingPeers.clear()
                discoveredServices.clear()
            }

            Logger.d("NSD -> Discovery stopped")
        }

    override suspend fun sendPayload(
        targetDeviceId: String,
        payload: Payload,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (targetDeviceId.isNotEmpty() && targetDeviceId == myDeviceId) {
                return@withContext Result.failure(Exception("Refusing to send to self"))
            }
            val ipAddress =
                peerMapMutex.withLock {
                    peerMap[targetDeviceId]
                } ?: return@withContext Result.failure(Exception("Peer offline"))

            val result = socketManager.sendPayload(ipAddress, payload)

            // Dead Peer Detection: count failures inside a rolling window so
            // scattered historical failures can never evict a live peer
            if (result.isFailure) {
                val exception = result.exceptionOrNull()
                // Only count network-related failures (timeout, connection refused)
                if (exception is SocketTimeoutException || exception is ConnectException) {
                    val isDead = failureTracker.recordFailure(targetDeviceId, nowMs = clock())
                    if (isDead) {
                        peerMapMutex.withLock {
                            peerMap.remove(targetDeviceId)
                        }
                        _typingPeers.update { it - targetDeviceId }
                        updateOnlinePeers()

                        scope.launch {
                            _events.emit(TransportEvent.DeviceLost(targetDeviceId, com.p2p.meshify.domain.model.TransportType.LAN))
                        }
                    }
                }
            } else {
                // Reset failure window on success
                failureTracker.reset(targetDeviceId)
            }

            return@withContext result
        }

    /**
     * Registers the local NSD service, serialized through [registrationMutex].
     *
     * NSD completes unregistration asynchronously: registering a new service
     * while the old one is still being unregistered makes NSD rename the new
     * service (`"Meshify_<id> (2)"`), which other devices (and this one) then
     * parse as a second peer. So: reuse the active registration when the
     * device id is unchanged, and otherwise await the pending
     * unregistration callback (bounded) before registering.
     */
    private suspend fun registerService(
        uuid: String,
        name: String,
    ) {
        myDeviceId = uuid
        val serviceName = "$SERVICE_NAME_PREFIX$uuid"
        registrationMutex.withLock {
            val activeName = registeredServiceName
            if (registrationListener != null && activeName == serviceName) {
                Logger.d("NSD -> Service already registered for $uuid, reusing it")
                return@withLock
            }

            // A previous unregisterService() may still be completing.
            awaitPendingUnregistrationLocked()
            // A different registration is still active: unregister it first
            // and wait for NSD to finish before registering the new one.
            if (registrationListener != null) {
                beginUnregistrationLocked()
                awaitPendingUnregistrationLocked()
            }

            val serviceInfo =
                NsdServiceInfo().apply {
                    this.serviceName = serviceName
                    serviceType = AppConfig.SERVICE_TYPE
                    port = AppConfig.DEFAULT_PORT
                }

            lateinit var listener: NsdManager.RegistrationListener
            listener =
                object : NsdManager.RegistrationListener {
                    override fun onServiceRegistered(info: NsdServiceInfo) {
                        Logger.i("NSD -> Local Service Registered: ${info.serviceName}")
                        if (registrationListener === listener) {
                            registeredServiceName = info.serviceName
                        }
                    }

                    override fun onRegistrationFailed(
                        info: NsdServiceInfo,
                        errorCode: Int,
                    ) {
                        Logger.e("NSD -> Registration Failed: $errorCode")
                        if (registrationListener === listener) {
                            registrationListener = null
                            registeredServiceName = null
                        }
                        scope.launch {
                            delay(NSD_RETRY_DELAY_MS)
                            if (discoveryEnabled && settingsRepository.isNetworkVisible.first()) {
                                registerService(uuid, name)
                            }
                        }
                    }

                    override fun onServiceUnregistered(info: NsdServiceInfo) {
                        Logger.d("NSD -> Service Unregistered: ${info.serviceName}")
                        pendingUnregistration
                            ?.takeIf { it.listener === listener }
                            ?.completion
                            ?.complete(Unit)
                    }

                    override fun onUnregistrationFailed(
                        info: NsdServiceInfo,
                        errorCode: Int,
                    ) {
                        Logger.w("NSD -> Unregistration Failed: $errorCode")
                        pendingUnregistration
                            ?.takeIf { it.listener === listener }
                            ?.completion
                            ?.complete(Unit)
                    }
                }

            registrationListener = listener
            registeredServiceName = serviceName
            try {
                nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
                Logger.d("NSD -> Registering service...")
            } catch (e: Exception) {
                Logger.e("NSD -> Register Service Failed", e)
                if (registrationListener === listener) {
                    registrationListener = null
                    registeredServiceName = null
                }
            }
        }
    }

    /**
     * Starts unregistration without waiting for NSD to finish. A later
     * [registerService] awaits the callback (see [pendingUnregistration]);
     * stop paths stay non-blocking.
     */
    private suspend fun unregisterService() {
        registrationMutex.withLock {
            beginUnregistrationLocked()
        }
    }

    /** Caller holds [registrationMutex]. Starts unregistration of the active listener, if any. */
    private fun beginUnregistrationLocked() {
        val listener = registrationListener ?: return
        val pending = PendingUnregistration(listener, CompletableDeferred())
        pendingUnregistration = pending
        registrationListener = null
        registeredServiceName = null
        try {
            nsdManager.unregisterService(listener)
        } catch (e: Exception) {
            Logger.w("LanTransport -> Failed to unregister NSD service: ${e.message}")
            pending.completion.complete(Unit)
            if (pendingUnregistration === pending) {
                pendingUnregistration = null
            }
        }
    }

    /** Caller holds [registrationMutex]. Waits, bounded, for a pending unregistration to finish. */
    private suspend fun awaitPendingUnregistrationLocked() {
        val pending = pendingUnregistration ?: return
        val finished =
            withTimeoutOrNull(NSD_RETRY_DELAY_MS) {
                pending.completion.await()
            }
        if (finished == null) {
            // Proceed anyway: peer ids are normalized, so even a renamed
            // service cannot be parsed as a second peer.
            Logger.w("NSD -> Unregistration did not complete in time; registering anyway")
        }
        if (pendingUnregistration === pending) {
            pendingUnregistration = null
        }
    }

    private fun createDiscoveryListener() =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                discoveredServices.clear()
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName
                val peerId = peerIdFromServiceName(name) ?: return
                if (isSelfService(name, myDeviceId)) {
                    Logger.d("NSD -> Ignoring self-service: $name")
                    return
                }
                discoveredServices.computeIfAbsent(peerId) { newSetFromMap(ConcurrentHashMap()) }.add(name)
                if (resolvingPeers.add(peerId)) {
                    @Suppress("DEPRECATION")
                    nsdManager.resolveService(serviceInfo, createResolveListener())
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName
                val peerId = peerIdFromServiceName(name) ?: return
                val instances = discoveredServices[peerId]
                if (instances != null) {
                    instances.remove(name)
                    if (instances.isNotEmpty()) {
                        Logger.d("NSD -> Lost one service instance of $peerId ($name); peer still advertised")
                        return
                    }
                    discoveredServices.remove(peerId)
                }
                resolvingPeers.remove(peerId)
                if (isSelfService(name, myDeviceId)) {
                    Logger.d("NSD -> Ignoring lost self-service: $name")
                    return
                }
                scope.launch {
                    peerMapMutex.withLock {
                        peerMap.remove(peerId)
                    }
                    _typingPeers.update { it - peerId }
                    updateOnlinePeers()
                    _events.emit(TransportEvent.DeviceLost(peerId, com.p2p.meshify.domain.model.TransportType.LAN))
                }
            }

            override fun onDiscoveryStopped(regType: String) {}

            override fun onStartDiscoveryFailed(
                serviceType: String,
                errorCode: Int,
            ) {
                Logger.e("NSD -> Start Discovery Failed: $errorCode")
                discoveryListener = null
            }

            override fun onStopDiscoveryFailed(
                serviceType: String,
                errorCode: Int,
            ) {
                discoveryListener = null
            }
        }

    private fun createResolveListener() =
        object : NsdManager.ResolveListener {
            override fun onResolveFailed(
                info: NsdServiceInfo,
                errorCode: Int,
            ) {
                Logger.w("NSD -> Resolve failed for ${info.serviceName}: ${resolveErrorToString(errorCode)}")
                peerIdFromServiceName(info.serviceName)?.let { resolvingPeers.remove(it) }
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                val name = info.serviceName
                val peerId = peerIdFromServiceName(name) ?: return
                resolvingPeers.remove(peerId)
                if (isSelfService(name, myDeviceId)) {
                    Logger.d("LanTransport -> Ignoring self-discovery: $peerId")
                    return
                }
                @Suppress("DEPRECATION")
                val address = info.host?.hostAddress ?: return
                // A resolver on a bridged/proxied segment can report a
                // loopback or otherwise unusable host. Storing it would pin
                // every later reply to our own listener, where writes
                // succeed silently and failure eviction never fires.
                if (!isUsablePeerAddress(address)) {
                    Logger.w("LanTransport -> Ignoring resolved address $address for $peerId: not a usable peer address")
                    return
                }

                scope.launch {
                    val myId = settingsRepository.getDeviceId()
                    myDeviceId = myId
                    if (peerId == myId) {
                        Logger.d("LanTransport -> Ignoring self-discovery: $peerId")
                        return@launch
                    }

                    val previousAddress = peerMapMutex.withLock { peerMap.put(peerId, address) }
                    if (previousAddress == address) {
                        Logger.d("LanTransport -> Peer $peerId already known at $address, skipping duplicate resolution")
                        return@launch
                    }
                    if (previousAddress != null) {
                        Logger.i("LanTransport -> Peer $peerId moved $previousAddress -> $address, updating routes")
                    }

                    updateOnlinePeers()

                    // Immediately send our Handshake to the newly resolved peer
                    Logger.i("LanTransport -> Resolved peer $peerId at $address. Sending Handshake.")

                    // Pre-warm connection before sending handshake
                    socketManager.registerKnownPeer(peerId, address)

                    val freshHandshake =
                        HandshakeProtocol.buildPayload(
                            senderId = myId,
                            name = settingsRepository.displayName.firstOrNull() ?: "Unknown",
                            avatarHash = settingsRepository.avatarHash.firstOrNull(),
                            identity = deviceIdentity,
                            isReply = false,
                        )
                    if (freshHandshake != null) {
                        sendPayload(peerId, freshHandshake)
                    }

                    val rssi = getPeerRssi(address)
                    _events
                        .emit(
                            TransportEvent
                                .DeviceDiscovered(
                                    peerId,
                                    "Peer_${peerId.take(4)}",
                                    address,
                                    null,
                                    rssi,
                                    com.p2p.meshify.domain.model.TransportType.LAN,
                                ),
                        )
                }
            }
        }

    private fun resolveErrorToString(errorCode: Int): String =
        when (errorCode) {
            NsdManager.FAILURE_ALREADY_ACTIVE -> "Already active"
            NsdManager.FAILURE_INTERNAL_ERROR -> "Internal error"
            else -> "Error code: $errorCode"
        }
}
