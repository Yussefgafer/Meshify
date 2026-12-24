package com.p2p.meshify.feature.discovery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.p2p.meshify.domain.model.PeerDevice
import com.p2p.meshify.domain.model.SignalStrength
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.model.TransportType
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.domain.interfaces.WifiStateChecker
import com.p2p.meshify.core.util.Logger
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Discovery cleanup pause before restarting scan (ms) */
private const val DISCOVERY_CLEANUP_DELAY_MS = 200L

/** Fallback window before turning off the search spinner if no peer ever appears. */
private const val DISCOVERY_SCAN_DELAY_MS = 2000L

/**
 * UI State for the Discovery Screen.
 */
data class DiscoveryUiState(
    val discoveredPeers: List<PeerDevice> = emptyList(),
    val isSearching: Boolean = true,
    val isRefreshing: Boolean = false,
    val errorMessage: String? = null,
    val nonFatalError: String? = null,
    val isWifiEnabled: Boolean = true,
    val canDiscover: Boolean = true,
    /** True only when LAN is the sole usable transport and has no connection. */
    val showWifiRequired: Boolean = false,
    val transportMode: TransportMode = TransportMode.MULTI_PATH,
    val bleEnabled: Boolean = false
)

/**
 * ViewModel for the Peer Discovery Screen.
 * Observes [TransportManager] events and maps them to [DiscoveryUiState].
 */
@HiltViewModel
class DiscoveryViewModel @Inject constructor(
    private val transportManager: TransportManager,
    private val wifiStateChecker: WifiStateChecker,
    private val settings: ISettingsRepository
) : ViewModel() {

    internal fun checkWifiState() {
        updateCapability(wifiAvailable = wifiStateChecker.isWifiEnabled)
    }

    /** LAN may be off while BLE is active — only block discovery when the
     *  selected mode actually requires LAN. */
    private fun updateCapability(
        wifiAvailable: Boolean = _uiState.value.isWifiEnabled,
        mode: TransportMode = _uiState.value.transportMode,
        bleEnabled: Boolean = _uiState.value.bleEnabled
    ) {
        val canDiscover = when (mode) {
            TransportMode.LAN_ONLY -> wifiAvailable
            TransportMode.BLE_ONLY -> bleEnabled
            TransportMode.MULTI_PATH, TransportMode.AUTO -> wifiAvailable || bleEnabled
        }
        _uiState.update {
            it.copy(
                isWifiEnabled = wifiAvailable,
                transportMode = mode,
                bleEnabled = bleEnabled,
                canDiscover = canDiscover,
                showWifiRequired = mode == TransportMode.LAN_ONLY && !wifiAvailable
            )
        }
    }

    private val _uiState = MutableStateFlow(DiscoveryUiState())
    val uiState: StateFlow<DiscoveryUiState> = _uiState.asStateFlow()

    /** Latest address and signal reported on one transport for a peer. */
    private data class PeerTransportDetail(
        val address: String,
        val rssi: Int?
    )

    // Look peers up by id in O(1) instead of scanning the list.
    private val peerMap = mutableMapOf<String, PeerDevice>()
    // Address and RSSI are tracked per transport (LAN/BLE keys only, BOTH expands
    // to both) so losing one transport recomputes the merged peer from the rest.
    private val peerTransports = mutableMapOf<String, MutableMap<TransportType, PeerTransportDetail>>()

    init {
        observeTransportEvents()
        // Seed already-known peers so returning to Discovery doesn't blank the list.
        // The merged event flow has replay=0, so a recreated ViewModel would otherwise
        // only refill on the next scan result (or stay empty until the next discovery).
        val seededPeers = transportManager.discoveredPeers.value
        peerMap.putAll(seededPeers)
        // Seed per-transport tracking from each peer's merged transport type so a
        // single DeviceLost after returning to this screen does not drop a peer
        // that is still visible on another transport.
        seededPeers.values.forEach { peer ->
            val detail = PeerTransportDetail(address = peer.address, rssi = peer.rssi)
            peerTransports[peer.id] = transportsOf(peer.transportType).associateWith { detail }.toMutableMap()
        }
        _uiState.update { it.copy(discoveredPeers = peerMap.values.toList()) }
        checkWifiState()
        viewModelScope.launch {
            settings.transportMode.collect { mode -> updateCapability(mode = mode) }
        }
        viewModelScope.launch {
            settings.bleEnabled.collect { enabled -> updateCapability(bleEnabled = enabled) }
        }
        // Fallback so the spinner does not spin forever if no DeviceDiscovered ever
        // arrives; handleDeviceDiscovered clears it earlier the moment a peer shows up,
        // and refresh() manages its own scan-bound isSearching lifecycle.
        viewModelScope.launch {
            kotlinx.coroutines.delay(DISCOVERY_SCAN_DELAY_MS)
            _uiState.update { it.copy(isSearching = false) }
        }
    }

    private fun observeTransportEvents() {
        viewModelScope.launch {
            transportManager.getAllEventsFlow().collect { event ->
                when (event) {
                    is TransportEvent.DeviceDiscovered -> handleDeviceDiscovered(event)
                    is TransportEvent.DeviceLost -> handleDeviceLost(event)
                    is TransportEvent.Error -> handleError(event)
                    is TransportEvent.ConnectionEstablished -> {
                        Logger.i("DiscoveryViewModel -> Connection established: ${event.deviceId}")
                    }
                    is TransportEvent.ConnectionLost -> {
                        Logger.w("DiscoveryViewModel -> Connection lost: ${event.deviceId}, reason: ${event.reason ?: "unknown"}")
                    }
                    is TransportEvent.PayloadReceived -> {
                        // Payloads are handled by ChatRepository, just log here
                        Logger.d("DiscoveryViewModel -> Payload received from ${event.deviceId}")
                    }
                }
            }
        }
    }

    private fun handleDeviceDiscovered(event: TransportEvent.DeviceDiscovered) {
        val existingPeer = peerMap[event.deviceId]
        val transports = peerTransports.getOrPut(event.deviceId) { mutableMapOf() }
        val detail = PeerTransportDetail(address = event.address, rssi = event.rssi)
        transportsOf(event.transportType).forEach { transport -> transports[transport] = detail }

        val updatedPeer = PeerDevice(
            id = event.deviceId,
            name = mergeName(existingPeer?.name, event.deviceName),
            address = mergedAddress(transports),
            rssi = mergedRssi(transports),
            isConnected = existingPeer?.isConnected ?: false,
            transportType = mergedTransportType(transports)
        )
        peerMap[event.deviceId] = updatedPeer

        _uiState.update {
            it.copy(
                discoveredPeers = peerMap.values.toList(),
                isSearching = false,
                errorMessage = null
            )
        }
    }

    /** Expands a reported transport type to the concrete transports it covers. */
    private fun transportsOf(transportType: TransportType): List<TransportType> = when (transportType) {
        TransportType.BOTH -> listOf(TransportType.LAN, TransportType.BLE)
        TransportType.LAN, TransportType.BLE -> listOf(transportType)
    }

    /** Merged transport type for the transports that currently report a peer. */
    private fun mergedTransportType(transports: Map<TransportType, PeerTransportDetail>): TransportType = when {
        transports.containsKey(TransportType.LAN) && transports.containsKey(TransportType.BLE) ->
            TransportType.BOTH
        transports.containsKey(TransportType.LAN) -> TransportType.LAN
        else -> TransportType.BLE
    }

    /** Strongest signal among the transports that currently report the peer. */
    private fun mergedRssi(transports: Map<TransportType, PeerTransportDetail>): Int? =
        transports.values.mapNotNull { it.rssi }.maxOrNull()

    /**
     * Address shown for the merged peer. LAN wins when present because its
     * address is the stable network address; otherwise the BLE address is used.
     * A blank preferred address never hides a usable address from the other transport.
     */
    private fun mergedAddress(transports: Map<TransportType, PeerTransportDetail>): String =
        transports[TransportType.LAN]
            ?.takeIf { it.address.isNotBlank() }
            ?.address
            ?: transports[TransportType.BLE]
                ?.takeIf { it.address.isNotBlank() }
                ?.address
                ?: ""

    /** Prefer real peer name over generic "Peer_XXXX" */
    private fun mergeName(existing: String?, incoming: String): String = when {
        existing?.startsWith("Peer_") == true && !incoming.startsWith("Peer_") -> incoming
        !incoming.startsWith("Peer_") -> incoming
        else -> existing ?: incoming
    }

    private fun handleDeviceLost(event: TransportEvent.DeviceLost) {
        val transports = peerTransports[event.deviceId]
        if (transports == null) {
            // No tracked transports remain for this peer, so it cannot still be
            // visible on another transport.
            peerMap.remove(event.deviceId)
            _uiState.update { it.copy(discoveredPeers = peerMap.values.toList()) }
            return
        }

        transportsOf(event.transportType).forEach { transport -> transports.remove(transport) }
        if (transports.isEmpty()) {
            peerTransports.remove(event.deviceId)
            peerMap.remove(event.deviceId)
        } else {
            // Still visible on another transport: recompute the merged peer from
            // the surviving transport entries only.
            val existingPeer = peerMap[event.deviceId]
            if (existingPeer != null) {
                peerMap[event.deviceId] = existingPeer.copy(
                    address = mergedAddress(transports),
                    rssi = mergedRssi(transports),
                    transportType = mergedTransportType(transports)
                )
            }
        }
        _uiState.update { it.copy(discoveredPeers = peerMap.values.toList()) }
    }

    private fun handleError(event: TransportEvent.Error) {
        Logger.e("DiscoveryViewModel -> Transport error: ${event.message}", event.exception)
        // Background transport errors must not blank a populated peer list.
        // When LAN is working but BLE (or another transport) failed, surface the
        // failure as a transient non-fatal message instead of swallowing it, so the
        // user is not left with a silently broken transport.
        if (peerMap.isEmpty()) {
            _uiState.update { it.copy(errorMessage = event.message) }
        } else {
            _uiState.update { it.copy(nonFatalError = event.message) }
        }
    }

    fun clearNonFatalError() {
        _uiState.update { it.copy(nonFatalError = null) }
    }

    /**
     * Trigger a manual refresh: restart discovery so fresh devices are
     * found, and clear any error left by the previous scan.
     */
    fun refresh() {
        checkWifiState()
        if (!_uiState.value.canDiscover) return
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true, isSearching = true, errorMessage = null, nonFatalError = null) }

            var stopCompleted = false
            try {
                // Stop and restart discovery to find fresh devices
                transportManager.stopDiscoveryOnAll()
                stopCompleted = true
                kotlinx.coroutines.delay(DISCOVERY_CLEANUP_DELAY_MS) // Brief pause for cleanup
                transportManager.startDiscoveryOnAll()
                // Give discovery some time to find devices
                kotlinx.coroutines.delay(DISCOVERY_SCAN_DELAY_MS)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // Don't catch cancellation
            } catch (e: Exception) {
                Logger.e("DiscoveryViewModel -> Refresh failed: ${e.message}", e)
                _uiState.update { it.copy(errorMessage = "Refresh failed: ${e.message}") }
                if (!stopCompleted) {
                    // Stopping failed before the restart above could run. Attempt
                    // the restart now so discovery is not left stopped; a recovery
                    // failure is logged and the original error stays visible.
                    try {
                        transportManager.startDiscoveryOnAll()
                    } catch (recoveryException: kotlinx.coroutines.CancellationException) {
                        throw recoveryException
                    } catch (recoveryException: Exception) {
                        Logger.e(
                            "DiscoveryViewModel -> Failed to restart discovery after stop failure: ${recoveryException.message}",
                            recoveryException
                        )
                    }
                }
            } finally {
                _uiState.update { it.copy(isRefreshing = false, isSearching = false) }
            }
        }
    }
}
