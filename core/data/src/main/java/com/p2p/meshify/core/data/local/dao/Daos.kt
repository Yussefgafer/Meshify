package com.p2p.meshify.core.data.local.dao

import androidx.room.*
import com.p2p.meshify.core.data.local.entity.*
import kotlinx.coroutines.flow.Flow

@Dao
interface ChatDao {
    @Query("SELECT * FROM chats ORDER BY lastTimestamp DESC")
    fun getAllChats(): Flow<List<ChatEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChat(chat: ChatEntity)

    @Query("SELECT * FROM chats WHERE peerId = :peerId")
    suspend fun getChatById(peerId: String): ChatEntity?

    @Query("DELETE FROM chats WHERE peerId = :peerId")
    suspend fun deleteChatById(peerId: String)

    @Query(
        """
        SELECT * FROM chats
        WHERE peerName LIKE '%' || :query || '%' OR lastMessage LIKE '%' || :query || '%'
        ORDER BY lastTimestamp DESC
    """,
    )
    fun searchChats(query: String): Flow<List<ChatEntity>>

    @Query("UPDATE chats SET unreadCount = 0 WHERE peerId = :peerId")
    suspend fun resetUnreadCount(peerId: String)

    @Query("UPDATE chats SET unreadCount = unreadCount + 1 WHERE peerId = :peerId")
    suspend fun incrementUnreadCount(peerId: String)
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE chatId = :chatId ORDER BY timestamp ASC LIMIT :limit OFFSET :offset")
    fun getMessagesPaged(
        chatId: String,
        limit: Int,
        offset: Int,
    ): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE chatId = :chatId ORDER BY timestamp ASC")
    fun getAllMessagesForChat(chatId: String): Flow<List<MessageEntity>>

    /**
     * Observe the most recent [limit] messages of a chat, newest first.
     * Ties on timestamp break by id descending so the window and older pages
     * share one total order. Caller reverses to display ascending.
     */
    @Query("SELECT * FROM messages WHERE chatId = :chatId ORDER BY timestamp DESC, id DESC LIMIT :limit")
    fun observeLatestMessages(
        chatId: String,
        limit: Int,
    ): Flow<List<MessageEntity>>

    /**
     * Fetch up to [limit] messages at or before the (beforeTimestamp, beforeId)
     * cursor in descending order, newest first. The id tie-breaker makes pages
     * of rows sharing one millisecond reachable; an empty [beforeId] restricts
     * to timestamps strictly less than [beforeTimestamp].
     * Caller reverses to display ascending.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE chatId = :chatId
          AND (timestamp < :beforeTimestamp
               OR (timestamp = :beforeTimestamp AND id <= :beforeId))
        ORDER BY timestamp DESC, id DESC LIMIT :limit
    """,
    )
    suspend fun getMessagesBefore(
        chatId: String,
        beforeTimestamp: Long,
        limit: Int,
        beforeId: String = "",
    ): List<MessageEntity>

    /**
     * Batched attachment fetch for album messages: attachments rows carry
     * messageId == album groupId, so one IN query serves every visible album.
     */
    @Query("SELECT * FROM message_attachments WHERE messageId IN (:groupIds) ORDER BY sortOrder ASC, id ASC")
    suspend fun getAttachmentsForGroups(groupIds: List<String>): List<MessageAttachmentEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: MessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessages(messages: List<MessageEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessageAttachment(attachment: MessageAttachmentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessageAttachments(attachments: List<MessageAttachmentEntity>)

    @Query("SELECT * FROM message_attachments WHERE messageId = :messageId ORDER BY sortOrder ASC, id ASC")
    suspend fun getAttachmentsForMessage(messageId: String): List<MessageAttachmentEntity>

    @Query("UPDATE messages SET status = :status WHERE id = :messageId")
    suspend fun updateMessageStatus(
        messageId: String,
        status: MessageStatus,
    )

    /**
     * Transitions only while the row still has [expectedStatus], so a stale
     * startup-recovery pass cannot overwrite a concurrent send or retry result.
     */
    @Query("UPDATE messages SET status = :newStatus WHERE id = :messageId AND status = :expectedStatus")
    suspend fun updateMessageStatusIfCurrent(
        messageId: String,
        expectedStatus: MessageStatus,
        newStatus: MessageStatus,
    ): Int

    @Query("DELETE FROM messages WHERE id IN (:messageIds)")
    suspend fun deleteMessages(messageIds: List<String>)

    /** Wipes every message regardless of chat (used by the developer "clear all data" action). */
    @Query("DELETE FROM messages")
    suspend fun deleteAllMessages()

    /** Wipes every attachment row, including orphans with no parent message. */
    @Query("DELETE FROM message_attachments")
    suspend fun deleteAllAttachments()

    @Query("DELETE FROM message_attachments WHERE messageId IN (:messageIds)")
    suspend fun deleteAttachmentsForMessages(messageIds: List<String>)

    /** Removes the attachment occupying one album position (wire redelivery). */
    @Query("DELETE FROM message_attachments WHERE messageId = :messageId AND sortOrder = :sortOrder")
    suspend fun deleteAttachmentByGroupAndSortOrder(
        messageId: String,
        sortOrder: Int,
    )

    /** All messages of a chat as a one-shot list (chat deletion cleanup). */
    @Query("SELECT * FROM messages WHERE chatId = :chatId")
    suspend fun getMessagesByChatId(chatId: String): List<MessageEntity>

    /**
     * Counts attachment rows still referenced by a visible parent message.
     * Rows of deleted parents do not protect their files.
     */
    @Query(
        """
        SELECT COUNT(*) FROM message_attachments a
        JOIN messages m ON a.messageId = m.id
        WHERE a.filePath = :filePath AND m.isDeletedForMe = 0 AND m.isDeletedForEveryone = 0
        """,
    )
    suspend fun countVisibleAttachmentsByFilePath(filePath: String): Int

    @Query("UPDATE messages SET isDeletedForMe = 1 WHERE id = :messageId")
    suspend fun markAsDeletedForMe(messageId: String)

    /** Reverses a soft delete; already-visible rows are left untouched. */
    @Query("UPDATE messages SET isDeletedForMe = 0 WHERE id IN (:ids) AND isDeletedForMe = 1")
    suspend fun restoreForMe(ids: Set<String>): Int

    /**
     * Counts still-visible messages referencing [mediaPath]. Used to decide
     * whether a deleted message's media file may leave the disk: forwarded
     * and album copies share one stored file, so the file survives while any
     * live row still points at it.
     */
    @Query("SELECT COUNT(*) FROM messages WHERE mediaPath = :mediaPath AND isDeletedForMe = 0 AND isDeletedForEveryone = 0")
    suspend fun countByMediaPath(mediaPath: String): Int

    @Query("UPDATE messages SET isDeletedForEveryone = 1, deletedAt = :deletedAt, deletedBy = :deletedBy WHERE id = :messageId")
    suspend fun markAsDeletedForEveryone(
        messageId: String,
        deletedAt: Long,
        deletedBy: String,
    )

    @Query("UPDATE messages SET reaction = :reaction WHERE id = :messageId")
    suspend fun updateReaction(
        messageId: String,
        reaction: String?,
    )

    @Query("SELECT * FROM messages WHERE id = :messageId")
    suspend fun getMessageById(messageId: String): MessageEntity?

    /**
     * Outgoing message ids in [status] with [type] (startup recovery of rows
     * stranded in SENDING by a killed process).
     */
    @Query("SELECT id FROM messages WHERE isFromMe = 1 AND status = :status AND type = :type")
    suspend fun getOutgoingMessageIdsByStatusAndType(
        status: MessageStatus,
        type: com.p2p.meshify.domain.model.MessageType,
    ): List<String>

    @Query("SELECT * FROM messages WHERE id IN (:ids)")
    suspend fun getMessagesByIds(ids: List<String>): List<MessageEntity>

    @Query("DELETE FROM messages WHERE chatId = :chatId")
    suspend fun deleteAllMessagesForChat(chatId: String)

    // FIX: Get all attachments in database (for debugging/utility)
    @Query("SELECT * FROM message_attachments ORDER BY id")
    suspend fun getAllAttachments(): List<MessageAttachmentEntity>

    @Query(
        """
        SELECT * FROM messages
        WHERE chatId = :chatId
          AND text LIKE '%' || :query || '%'
          AND isDeletedForMe = 0
        ORDER BY timestamp DESC
    """,
    )
    fun searchMessagesInChat(
        chatId: String,
        query: String,
    ): Flow<List<MessageEntity>>
}

@Dao
interface PendingMessageDao {
    @Query("SELECT * FROM pending_messages WHERE recipientId = :recipientId")
    suspend fun getByRecipient(recipientId: String): List<PendingMessageEntity>

    @Query("SELECT * FROM pending_messages WHERE id = :id")
    suspend fun getById(id: String): PendingMessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: PendingMessageEntity)

    @Update
    suspend fun update(message: PendingMessageEntity)

    @Delete
    suspend fun delete(message: PendingMessageEntity)

    @Query("DELETE FROM pending_messages WHERE status = :status")
    suspend fun deleteByStatus(status: MessageStatus)

    @Query("DELETE FROM pending_messages WHERE id = :id")
    suspend fun deleteById(id: String)

    /** Wipes the whole pending queue (used by the developer "clear all data" action). */
    @Query("DELETE FROM pending_messages")
    suspend fun deleteAll()

    // FIX: Get all pending messages (for debugging/utility)
    @Query("SELECT * FROM pending_messages ORDER BY timestamp ASC")
    suspend fun getAll(): List<PendingMessageEntity>
}
