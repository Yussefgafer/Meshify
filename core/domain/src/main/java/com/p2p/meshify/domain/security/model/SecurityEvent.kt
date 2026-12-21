package com.p2p.meshify.domain.security.model

/**
 * Security events that should be surfaced to the user.
 *
 * MESSAGE_SEND_FAILED reports a message that could not be delivered.
 * PEER_KEY_CHANGED reports a handshake that advertised a different key than
 * the one already pinned for that peer; the advertised key was rejected.
 * SIGNATURE_VERIFICATION_FAILED reports an incoming message whose sender
 * signature did not verify against the pinned verification key.
 * DECRYPTION_FAILED reports an incoming message that could not be decrypted;
 * a visible placeholder row is stored instead of the plaintext.
 * KEYSTORE_UNAVAILABLE reports that this device's identity could not be
 * loaded from Android Keystore, so sending and handshakes fail closed.
 *
 * Transient events are stamped with a process-monotonic timestamp
 * ([timestampNanos]) so consumers can reject stale events replayed by the
 * shared flow when a new screen subscribes.
 */
data class SecurityEvent(
    val type: EventType,
    val messageId: String = "",
    val peerId: String = "",
    val reason: String = "",
    val timestampNanos: Long = System.nanoTime(),
) {
    enum class EventType {
        MESSAGE_SEND_FAILED,
        PEER_KEY_CHANGED,
        SIGNATURE_VERIFICATION_FAILED,
        DECRYPTION_FAILED,
        KEYSTORE_UNAVAILABLE,
    }

    companion object {
        fun messageSendFailed(
            messageId: String,
            peerId: String,
            reason: String,
        ): SecurityEvent =
            SecurityEvent(
                type = EventType.MESSAGE_SEND_FAILED,
                messageId = messageId,
                peerId = peerId,
                reason = reason,
            )

        fun peerKeyChanged(
            peerId: String,
            reason: String,
        ): SecurityEvent =
            SecurityEvent(
                type = EventType.PEER_KEY_CHANGED,
                peerId = peerId,
                reason = reason,
            )

        fun signatureVerificationFailed(
            messageId: String,
            peerId: String,
            reason: String,
        ): SecurityEvent =
            SecurityEvent(
                type = EventType.SIGNATURE_VERIFICATION_FAILED,
                messageId = messageId,
                peerId = peerId,
                reason = reason,
            )

        fun decryptionFailed(
            messageId: String,
            peerId: String,
            reason: String,
        ): SecurityEvent =
            SecurityEvent(
                type = EventType.DECRYPTION_FAILED,
                messageId = messageId,
                peerId = peerId,
                reason = reason,
            )

        fun keystoreUnavailable(reason: String): SecurityEvent =
            SecurityEvent(
                type = EventType.KEYSTORE_UNAVAILABLE,
                reason = reason,
            )
    }
}
