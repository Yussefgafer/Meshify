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
    val isEncrypted: Boolean = false,
    /**
     * Real media type ("IMAGE", "VIDEO", …) so the receiver can restore it —
     * the wire [type] only distinguishes TEXT/FILE/VIDEO and every non-video
     * file used to arrive as a generic FILE. Null on peers predating this field.
     */
    val mediaType: String? = null,
    /** Original file name on the sender. Null on peers predating this field. */
    val fileName: String? = null,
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
