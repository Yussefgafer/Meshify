package com.p2p.meshify.domain.model

import kotlinx.serialization.Serializable
import java.util.UUID

/**
 * Data disk sent across the mesh network.
 */
@Serializable
data class Payload(
    val id: String = UUID.randomUUID().toString(),
    val senderId: String,
    val timestamp: Long = System.currentTimeMillis(),
    val type: PayloadType,
    val data: ByteArray,
    /**
     * Real media type ("IMAGE", "VIDEO", …) so the receiver can restore it —
     * the wire [type] only distinguishes TEXT/FILE/VIDEO and every non-video
     * file used to arrive as a generic FILE. Null on peers predating this field.
     */
    val mediaType: String? = null,
    /** Original file name on the sender. Null on peers predating this field. */
    val fileName: String? = null,
    /**
     * Album parent id when this payload is one attachment of a grouped send.
     * Every attachment carries a distinct payload [id] (transport dedup is by
     * payload id) and shares this group id, so the receiver can rebuild one
     * parent message with one attachment row per payload. Null for singles.
     */
    val groupId: String? = null,
    /** Album caption carried on every attachment payload of a grouped send. */
    val caption: String? = null,
    /** Position of this attachment inside its album, for stable ordering. */
    val attachmentIndex: Int? = null,
    /**
     * Total number of attachments in the album this payload belongs to, so
     * the receiver can tell a complete album from a partial delivery.
     * Null on peers predating this field (treated as a complete single).
     */
    val attachmentCount: Int? = null,
    /**
     * Id of the message this payload replies to, carried in the metadata block
     * so the recipient can render the quote. Null for non-replies and on peers
     * predating this field.
     */
    val replyToId: String? = null,
) {
    // ByteArray forces manual equals/hashCode — data class would use reference equality
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Payload) return false
        return id == other.id
    }

    override fun hashCode(): Int = id.hashCode()

    enum class PayloadType {
        TEXT,
        FILE,
        HANDSHAKE,
        SYSTEM_CONTROL,
        DELETE_REQUEST,
        REACTION,
        AVATAR_REQUEST,
        AVATAR_RESPONSE,
        VIDEO,
    }
}

@Serializable
data class Handshake(
    /**
     * Wire version. 4 (and older) is a fresh handshake, 5 is the direct answer
     * to one. The marker lives in the existing Int field so builds that only
     * know version 4 can still parse the JSON (an extra `isReply` field would
     * make strict `Json` throw and delete a stored peer key).
     */
    val version: Int = 4,
    val name: String,
    val avatarHash: String? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val publicKeyBase64: String? = null,
    /** ED25519 verification key, pinned with [publicKeyBase64] on first sight. */
    val signingPublicKeyBase64: String? = null,
)

/**
 * One attachment handed to a grouped send: the raw bytes, the media type, and
 * the picker's display name when the platform provided one. The display name
 * is the only source of the original file name, so it is carried explicitly
 * instead of being reconstructed from a caption or a storage path.
 */
data class OutgoingAttachment(
    val bytes: ByteArray,
    val type: MessageType,
    val fileName: String? = null,
) {
    // ByteArray forces manual equals/hashCode, mirroring Payload.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OutgoingAttachment) return false
        return type == other.type && fileName == other.fileName && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + type.hashCode()
        result = 31 * result + (fileName?.hashCode() ?: 0)
        return result
    }
}

@Serializable
enum class DeleteType {
    DELETE_FOR_ME,
    DELETE_FOR_EVERYONE,
}

@Serializable
data class DeleteRequest(
    val messageId: String,
    val deleteType: DeleteType,
    val deletedBy: String,
    val deletedAt: Long = System.currentTimeMillis(),
)

@Serializable
data class ReactionUpdate(
    val messageId: String,
    val reaction: String?,
    val senderId: String,
)
