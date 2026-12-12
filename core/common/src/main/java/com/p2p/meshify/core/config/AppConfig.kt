package com.p2p.meshify.core.config

/**
 * Centralized configuration for the Meshify protocol and application.
 * Hardcoding is strictly forbidden; all magic numbers live here.
 */
object AppConfig {
    // LAN Transport (mDNS / NSD)
    const val SERVICE_TYPE = "_meshify._tcp"
    const val DEFAULT_PORT = 8888

    // BLE Transport
    const val BLE_SERVICE_UUID: String = "00001234-0000-1000-8000-00805f9b34fb"
    const val BLE_RX_CHAR_UUID: String = "00001235-0000-1000-8000-00805f9b34fb"
    const val BLE_TX_CHAR_UUID: String = "00001236-0000-1000-8000-00805f9b34fb"
    const val BLE_CCCD_UUID: String = "00002902-0000-1000-8000-00805f9b34fb"
    // Requested MTU for GATT negotiation only — the actual negotiated MTU may be lower
    // and must always be read from BleGattClient.getNegotiatedMtu() before sizing chunks.
    const val BLE_MTU_SIZE: Int = 512
    const val BLE_DEFAULT_MTU: Int = 23 // Minimum BLE MTU per spec, used until negotiation completes
    const val BLE_ATT_OVERHEAD_BYTES: Int = 3 // ATT header: usable payload per packet = MTU - 3
    const val BLE_MAX_CONNECTIONS: Int = 7
    const val BLE_READY_TIMEOUT_MS: Long = 5_000L
    // Sliding-window gap between consecutive chunks: a transfer is dropped only if this long
    // elapses with no new chunk arriving. Generous enough to survive BLE congestion/retransmits
    // without stranding a transfer on a single delayed chunk.
    const val BLE_REASSEMBLY_TIMEOUT_MS: Long = 30_000L
    const val BLE_SEND_TIMEOUT_MS: Long = 15_000L
    // Per-peer GATT write rate limit (audit item H5): bounds server-side reassembly-buffer
    // ingestion so a flooding client cannot grow reassembly state without bound. Sliding window
    // over onCharacteristicWriteRequest: at most BLE_SERVER_WRITE_RATE_LIMIT_MAX writes from a
    // single peer MAC within BLE_SERVER_WRITE_RATE_LIMIT_WINDOW_MS. Set well above normal BLE
    // payload throughput so legitimate transfers are not throttled, while a hostile flood is capped.
    const val BLE_SERVER_WRITE_RATE_LIMIT_MAX: Int = 200
    const val BLE_SERVER_WRITE_RATE_LIMIT_WINDOW_MS: Long = 10_000L

    // UI Motion — continuous avatar rotation for online peers in the chat list.
    // A full turn is intentionally slow; it is a calm presence signal, not a spinner.
    const val AVATAR_ONLINE_ROTATION_DURATION_MS: Int = 8_000
    const val AVATAR_FULL_TURN_DEGREES: Float = 360f
    const val AVATAR_SHAPE_SCALE: Float = 0.8f
    const val AVATAR_INITIALS_MAX_LENGTH: Int = 2
    const val AVATAR_STATUS_DOT_DIVISOR: Float = 4.5f
    const val AVATAR_STATUS_DOT_BORDER_DP: Float = 2f

    // Connection Management
    const val SOCKET_TIMEOUT_MS = 15_000
    const val DISCOVERY_SCAN_INTERVAL_MS = 60_000L // Increased from 30s to 60s to reduce frequent restarts

    // Crypto
    // How long a send waits for a peer's public key to arrive (in-flight handshake)
    // before giving up and surfacing the "key pending" state. Bounded so a missing
    // key never blocks the send path indefinitely.
    const val PEER_KEY_WAIT_TIMEOUT_MS: Long = 4_000L

    // Buffer & Payload Limits
    const val MAX_PAYLOAD_SIZE_BYTES = 10 * 1024 * 1024 // 10MB limit for safety
    const val DEFAULT_BUFFER_SIZE = 32768 // Increased from 8KB to 32KB for better throughput

    // Pending message retry loop (exponential backoff with jitter)
    const val PENDING_RETRY_MAX_ATTEMPTS = 5
    const val PENDING_RETRY_BASE_DELAY_MS = 1000L // 1 second
    const val PENDING_RETRY_MAX_DELAY_MS = 30000L // 30 seconds

    // Dead-peer detection (FailureTracker): a peer is considered dead when it
    // accumulates FAILURE_MAX_FAILURES send failures within FAILURE_WINDOW_MS.
    const val FAILURE_WINDOW_MS = 60_000L
    const val FAILURE_MAX_FAILURES = 5
}
