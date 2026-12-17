package com.p2p.meshify.domain.security.model

/**
 * Security events that should be surfaced to the user.
 *
 * MESSAGE_SEND_FAILED reports a message that could not be delivered.
 * PEER_KEY_CHANGED reports a handshake that advertised a different key than
 * the one already pinned for that peer; the advertised key was rejected.
 * SIGNATURE_VERIFICATION_FAILED reports an incoming message whose sender
 * signature did not verify against the pinned verification key.
 */
data class SecurityEvent(
    val type: EventType,
    val messageId: String = "",
    val peerId: String = "",
    val reason: String = "",
) {
    enum class EventType {
        MESSAGE_SEND_FAILED,
        PEER_KEY_CHANGED,
        SIGNATURE_VERIFICATION_FAILED,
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
    }
}
