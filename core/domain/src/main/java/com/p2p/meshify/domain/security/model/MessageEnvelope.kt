package com.p2p.meshify.domain.security.model

/**
 * Cleartext message envelope.
 *
 * This is the cleartext message body. It is serialized and then encrypted
 * and signed by `MessageCipher` before it goes on the wire; it is never
 * transmitted as-is. This envelope carries the message metadata and content.
 *
 * Structure:
 * - senderId: who sent this message
 * - recipientId: who this message is for
 * - text: the message content
 * - timestamp: when message was created
 * - messageType: type of message (text, image, video, etc.)
 */
data class MessageEnvelope(
    val senderId: String,
    val recipientId: String,
    val text: String,
    val timestamp: Long,
    val messageType: String = "text"
)
