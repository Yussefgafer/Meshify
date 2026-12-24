package com.p2p.meshify.core.data.repository

/**
 * Thrown when a peer's handshake explicitly signaled it does not support
 * encryption. The caller must refuse the send; no plaintext fallback exists.
 */
class PeerUnsupportedEncryptionException(
    val peerId: String,
    message: String = "Peer $peerId does not support encryption",
) : Exception(message)

/**
 * Thrown when the peer's public key is not yet available (handshake hasn't
 * arrived or is in flight) and the cipher can't encrypt. The message must not
 * be sent or queued as plaintext; the UI surfaces a visible "Encryption key
 * pending - Retry" affordance instead so the user knows the message did not
 * leave the device.
 */
class PeerPublicKeyUnavailableException(
    val peerId: String,
    message: String = "Encryption key for peer $peerId is not yet available",
) : Exception(message)

/**
 * Thrown when a send or retry already owns the same message or payload id in
 * this process. Callers must keep the message retryable instead of treating
 * the request as delivered or overwriting the owning send's status.
 */
class MessageSendInProgressException(
    val messageId: String,
    message: String = "Message $messageId is already being sent",
) : Exception(message)
