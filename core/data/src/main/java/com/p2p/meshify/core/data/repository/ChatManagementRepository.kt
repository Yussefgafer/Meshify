package com.p2p.meshify.core.data.repository

import android.content.Context
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.entity.ChatEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.domain.model.DeleteType
import kotlinx.coroutines.flow.Flow

/**
 * ChatManagementRepository - Responsible for chat CRUD operations.
 *
 * Handles:
 * - Get all chats
 * - Get messages for a chat
 * - Delete chat
 * - Delete message (for me / for everyone)
 *
 * Single Responsibility: Chat and message management only
 */
class ChatManagementRepository(
    private val context: Context,
    private val chatDao: ChatDao,
    private val messageDao: MessageDao
) {

    /**
     * Get all chats as a Flow.
     */
    fun getAllChats(): Flow<List<ChatEntity>> = chatDao.getAllChats()

    /**
     * Search chats by peer name or last message content.
     */
    fun searchChats(query: String): Flow<List<ChatEntity>> = chatDao.searchChats(query)

    /**
     * Get messages for a specific chat.
     */
    fun getMessages(chatId: String): Flow<List<MessageEntity>> =
        messageDao.getAllMessagesForChat(chatId)

    /**
     * Get paginated messages for a chat.
     */
    fun getMessagesPaged(
        chatId: String,
        limit: Int,
        offset: Int
    ): Flow<List<MessageEntity>> =
        messageDao.getMessagesPaged(chatId, limit, offset)

    /**
     * Observe the most recent [limit] messages of a chat, newest first.
     */
    fun observeLatestMessages(chatId: String, limit: Int): Flow<List<MessageEntity>> =
        messageDao.observeLatestMessages(chatId, limit)

    /**
     * Fetch up to [limit] messages at or before the (beforeTimestamp, beforeId)
     * cursor, newest first.
     */
    suspend fun getMessagesBefore(
        chatId: String,
        beforeTimestamp: Long,
        limit: Int,
        beforeId: String = ""
    ): List<MessageEntity> =
        messageDao.getMessagesBefore(chatId, beforeTimestamp, limit, beforeId)

    /**
     * Batched attachment fetch for album messages (groupId == attachments' messageId).
     */
    suspend fun getAttachmentsForGroups(groupIds: List<String>): List<MessageAttachmentEntity> =
        messageDao.getAttachmentsForGroups(groupIds)

    /**
     * Delete a chat and all its messages.
     */
    suspend fun deleteChat(peerId: String) {
        try {
            chatDao.deleteChatById(peerId)
            messageDao.deleteAllMessagesForChat(peerId)
            Logger.d("ChatManagementRepository -> Chat deleted: $peerId")
        } catch (e: Exception) {
            Logger.e("ChatManagementRepository -> Failed to delete chat: $peerId", e)
            throw e
        }
    }

    /**
     * Mark all messages in a chat as read by resetting the unread count.
     */
    suspend fun markChatAsRead(peerId: String) {
        try {
            chatDao.resetUnreadCount(peerId)
        } catch (e: Exception) {
            Logger.e("ChatManagementRepository -> Failed to mark chat as read: $peerId", e)
            throw e
        }
    }

    /**
     * Delete a message (for me or for everyone).
     */
    suspend fun deleteMessage(messageId: String, deleteType: DeleteType): Result<Unit> {
        return try {
            val message = messageDao.getMessageById(messageId)
                ?: return Result.failure(Exception("Message not found"))

            when (deleteType) {
                DeleteType.DELETE_FOR_ME -> {
                    messageDao.markAsDeletedForMe(messageId)
                    Logger.d("ChatManagementRepository -> Message marked as deleted for me: $messageId")
                }
                DeleteType.DELETE_FOR_EVERYONE -> {
                    messageDao.markAsDeletedForEveryone(
                        messageId,
                        System.currentTimeMillis(),
                        message.senderId
                    )
                    Logger.d("ChatManagementRepository -> Message marked as deleted for everyone: $messageId")
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Logger.e("ChatManagementRepository -> Failed to delete message: $messageId", e)
            Result.failure(e)
        }
    }

}
