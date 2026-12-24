package com.p2p.meshify.core.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID
import com.p2p.meshify.domain.model.MessageType as DomainMessageType

@Entity(
    tableName = "chats",
    indices = [Index(value = ["lastTimestamp"])],
)
data class ChatEntity(
    @PrimaryKey val peerId: String,
    val peerName: String,
    val lastMessage: String?,
    val lastTimestamp: Long,
    val unreadCount: Int = 0,
    val lastMessageFailed: Boolean = false,
)

@Entity(
    tableName = "messages",
    indices = [
        Index(value = ["chatId"]),
        Index(value = ["chatId", "timestamp"]),
        Index(value = ["senderId"]),
        Index(value = ["status"]),
        // CRITICAL FIX: Add index on groupId for faster grouped message queries
        // This reduces O(n) scan to O(1) lookup when fetching attachments by groupId
        Index(value = ["groupId"]),
    ],
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val chatId: String,
    val senderId: String,
    val text: String?,
    val mediaPath: String? = null,
    val type: DomainMessageType = DomainMessageType.TEXT,
    val timestamp: Long,
    val isFromMe: Boolean,
    val status: MessageStatus = MessageStatus.SENT,
    val isDeletedForMe: Boolean = false,
    val isDeletedForEveryone: Boolean = false,
    val deletedAt: Long? = null,
    val deletedBy: String? = null,
    val reaction: String? = null,
    val replyToId: String? = null,
    val groupId: String? = null,
    val failureState: MessageFailureState? = null,
    /** Original file name for FILE rows; null for text and legacy rows. */
    val fileName: String? = null,
    /** Size of the stored media file in bytes; 0 when unknown. */
    val fileSizeBytes: Long = 0L,
    /**
     * Total attachments expected for a grouped parent. Until that many
     * attachment rows exist the album is incomplete (receiver parents stay
     * QUEUED); null for singles and rows stored before this column.
     */
    val expectedAttachmentCount: Int? = null,
)

@Entity(
    tableName = "message_attachments",
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["messageId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["messageId"])],
)
data class MessageAttachmentEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val type: DomainMessageType,
    val messageId: String? = null, // Nullable to work around KSP type inference bug
    val filePath: String,
    /** Original file name shown on the file tile; the storage path stays internal. */
    val fileName: String? = null,
    /** Attachment size in bytes; 0 when unknown. */
    val fileSizeBytes: Long = 0L,
    /** Position inside the album; attachments render in this order. */
    val sortOrder: Int = 0,
)

@Entity(tableName = "pending_messages")
data class PendingMessageEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val recipientId: String,
    val recipientName: String,
    val content: String,
    val type: DomainMessageType = DomainMessageType.TEXT,
    val timestamp: Long = System.currentTimeMillis(),
    var status: MessageStatus = MessageStatus.QUEUED,
    var retryCount: Int = 0,
    val maxRetries: Int = 3,
    val encryptedPayload: ByteArray? = null,
    /**
     * Album parent message id for a grouped attachment awaiting delivery.
     * The pending row id is the attachment payload id, so the group link,
     * the original file name, the caption and the album position must ride
     * on this row for the retry to rebuild the same payload.
     */
    val groupId: String? = null,
    /** Original file name to put back on the wire payload when retrying. */
    val fileName: String? = null,
    /** Album caption for a grouped attachment retry. */
    val caption: String? = null,
    /** Album position for a grouped attachment retry. */
    val attachmentIndex: Int? = null,
    /** Local file the retry reads its bytes from (album copy or staged copy). */
    val mediaPath: String? = null,
    /** Total attachments in the album, restored onto the retry payload. */
    val expectedAttachmentCount: Int? = null,
)

enum class MessageStatus {
    QUEUED,
    SENDING,
    SENT,
    DELIVERED,
    READ,
    FAILED,
    RECEIVED,
}

enum class MessageFailureState {
    DECRYPTION_FAILED,
}
