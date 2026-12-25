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

    // Bound for one attachment payload send before it is queued for retry.
    const val FILE_SEND_TIMEOUT_MS: Long = 30_000L

    // Maximum attachments in one grouped send; receivers reject album
    // metadata claiming more than this.
    const val MAX_ALBUM_ATTACHMENTS: Int = 10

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
    const val AVATAR_DEFAULT_SIZE_DP: Int = 56

    // Chat UI — scroll, input and media sizing. Kept here so the chat screen
    // never grows bare numbers (project rule: all magic numbers live in AppConfig).
    object ChatUi {
        /** How close to the last item counts as "at the bottom". */
        const val SCROLL_BOTTOM_THRESHOLD_ITEMS = 5

        /** First-visible index that triggers the next older-history page. */
        const val PAGINATION_TRIGGER_INDEX = 10

        /** How long a message jumped to from search stays highlighted. */
        const val JUMP_HIGHLIGHT_MS = 2_000L

        /** How long the list waits for a jumped-to message to enter the window. */
        const val JUMP_SCROLL_TIMEOUT_MS = 1_500L

        /** Idle gap after which a typing peer is considered no longer typing. */
        const val TYPING_IDLE_TIMEOUT_MS = 4_000L

        /** Receiving-side expiry for TYPING_ON whose OFF packet never arrives. */
        const val TYPING_EXPIRY_MS = 5_000L

        /** Heartbeat that keeps a long continuous typing burst visible. Must be < expiry. */
        const val TYPING_HEARTBEAT_MS = 2_000L

        /**
         * How long a DELETE_FOR_ME media file is kept before it is removed. Must
         * exceed SnackbarDuration.Long so Undo is never dead while its bar shows.
         */
        const val DELETE_UNDO_WINDOW_MS = 15_000L
        const val IMAGE_MAX_WIDTH_DP = 260
        const val IMAGE_MAX_HEIGHT_DP = 320
        const val VIDEO_WIDTH_DP = 260
        const val VIDEO_HEIGHT_DP = 180
        const val MISSING_MEDIA_MAX_HEIGHT_DP = 120
        const val QUOTE_MAX_LINES = 2
        const val ATTACH_BUTTON_SIZE_DP = 48
        const val INPUT_MAX_HEIGHT_DP = 120
        const val INPUT_MAX_LINES = 5
        const val SEND_ICON_SIZE_DP = 24
        const val INPUT_PLACEHOLDER_ALPHA = 0.5f
        const val LOADING_CONTAINER_SIZE_DP = 56
        const val LOADING_INDICATOR_SIZE_DP = 40
        const val ERROR_PADDING_DP = 32
        const val ERROR_BADGE_SIZE_DP = 112
        const val ERROR_ICON_SIZE_DP = 56
        const val MIN_BUTTON_HEIGHT_DP = 48
        const val TOP_BAR_AVATAR_SIZE_DP = 40
        const val OFFLINE_STATUS_ALPHA = 0.6f
        const val STATUS_ICON_SIZE_DP = 14
        const val STATUS_ICON_SMALL_SIZE_DP = 12
        const val STATUS_ALPHA_QUEUED = 0.5f
        const val STATUS_ALPHA_DEFAULT = 0.7f
        const val SELECTED_BUBBLE_ALPHA = 0.7f
        const val DELETED_TEXT_ALPHA = 0.6f
        const val TIMESTAMP_ALPHA = 0.6f
        const val QUOTE_SURFACE_ALPHA = 0.08f
        const val MISSING_MEDIA_ALPHA = 0.3f
        const val TRANSPORT_ICON_ALPHA = 0.7f
        const val QUOTE_PADDING_H_DP = 10
        const val QUOTE_PADDING_V_DP = 6
        const val REACTION_PADDING_H_DP = 10
        const val REACTION_PADDING_V_DP = 4
        const val ACTION_MENU_MARGIN_DP = 12
        const val ACTION_MENU_GAP_DP = 8
        const val ACTION_MENU_WIDTH_DP = 216
        const val ACTION_MENU_BUTTON_HEIGHT_DP = 48
        const val ACTION_MENU_GROUP_SEAM_DP = 2
        const val ACTION_MENU_TAIL_DP = 8
        const val MISSING_MEDIA_ICON_DP = 24
        const val MISSING_MEDIA_GAP_DP = 8
        const val MISSING_MEDIA_PADDING_DP = 16
        const val STATUS_GAP_DP = 4
        const val PROGRESS_PERCENT_MAX = 100
        const val EMPTY_BADGE_SIZE_DP = 104
        const val EMPTY_BADGE_ICON_SIZE_DP = 48
    }

    // Settings UI — connected group geometry and row metrics.
    object SettingsUi {
        const val CONNECTED_OUTER_RADIUS_DP = 28
        const val CONNECTED_INNER_RADIUS_DP = 8
        const val ROW_SEAM_DP = 2
        const val ROW_ICON_BOX_DP = 48
        const val ROW_ICON_SIZE_DP = 26
        const val ROW_PADDING_H_DP = 16
        const val ROW_PADDING_V_DP = 14
        const val ROW_ICON_TINT_ALPHA = 0.12f
        const val DISABLED_CONTENT_ALPHA = 0.6f
        const val ROW_PRESSED_SCALE = 0.97f
        const val SECTION_TITLE_LETTER_SPACING_SP = 1.2f
        const val DEVICE_ID_PREVIEW_LENGTH = 8
        const val FONT_SIZE_PERCENT = 100
        const val DEVELOPER_TAP_RESET_MS = 2_000L
        const val DEVELOPER_TAPS_REQUIRED = 7
        const val AVATAR_EDIT_BADGE_SIZE_DP = 32
        const val AVATAR_EDIT_ICON_DP = 18
        const val AVATAR_SIZE_DP = 120
        const val DIALOG_CLOSE_SIZE_DP = 40
        const val DIALOG_ICON_BADGE_SIZE_DP = 48
        const val DIALOG_ICON_SIZE_DP = 24
        const val DIALOG_ICON_ALPHA = 0.12f
        const val INLINE_EDIT_DEBOUNCE_MS = 300L
        const val MIN_TAP_TARGET_DP = 48
        const val INLINE_ICON_MIN_DP = 24
        const val FONT_SCALE_MIN = 0.8f
        const val FONT_SCALE_MAX = 1.5f

        // Slider steps are intervals minus one: 0.8 + k * 0.1 must reach 1.0.
        const val FONT_SCALE_STEPS = 6
        const val SHEET_HANDLE_WIDTH_DP = 40
        const val SHEET_HANDLE_HEIGHT_DP = 4
        const val SHEET_HANDLE_ALPHA = 0.3f
        const val SWATCH_SIZE_DP = 48
        const val SWATCH_SELECTED_BORDER_DP = 3
        const val SWATCH_BORDER_DP = 1
        const val SWATCH_BORDER_ALPHA = 0.3f
    }

    // Bounded SQLCipher chat lookup before an inline reply is treated as
    // retryable instead of reporting "chat not found".
    const val REPLY_CHAT_LOOKUP_TIMEOUT_MS: Long = 2_000L

    // Connection Management
    const val SOCKET_TIMEOUT_MS = 15_000
    const val DISCOVERY_SCAN_INTERVAL_MS = 60_000L // Increased from 30s to 60s to reduce frequent restarts

    // Bounded startup retry with exponential backoff so a transient transport
    // start or discovery failure does not leave the mesh dead until restart.
    const val TRANSPORT_START_MAX_ATTEMPTS = 3
    const val TRANSPORT_START_RETRY_BASE_DELAY_MS = 500L

    // Crypto
    // How long a send waits for a peer's public key to arrive. The wait only
    // covers an in-flight handshake; a slower handshake surfaces the existing
    // key-pending retry state instead of holding the send.
    const val PEER_KEY_WAIT_TIMEOUT_MS: Long = 1_500L

    // Handshake replies are written on a background coroutine: SocketManager may
    // spend ~5s opening a fresh TCP connection, and the LAN ingress collector is
    // serial for every peer. One bounded retry recovers a transient failure.
    const val HANDSHAKE_REPLY_TIMEOUT_MS: Long = 8_000L
    const val HANDSHAKE_REPLY_RETRY_DELAY_MS: Long = 400L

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
