package com.p2p.meshify.core.data.repository

import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.OutgoingAttachment
import com.p2p.meshify.domain.repository.IFileManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * MessageAttachmentRepository - Responsible for managing message attachments (albums).
 *
 * Handles:
 * - Save attachment entities for grouped messages
 * - Get attachments for a specific message
 * - Get all attachments
 *
 * Single Responsibility: Message attachment management only
 */
class MessageAttachmentRepository(
    private val messageDao: MessageDao,
    private val fileManager: IFileManager,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    /**
     * Save attachments for a grouped message (album).
     */
    suspend fun saveAttachments(
        messageId: String,
        attachments: List<OutgoingAttachment>
    ): Result<List<MessageAttachmentEntity>> = withContext(ioDispatcher) {
        val attachmentEntities = ArrayList<MessageAttachmentEntity>(attachments.size)
        try {
            if (attachments.isEmpty()) {
                return@withContext Result.failure(Exception("No attachments provided"))
            }

            attachments.forEachIndexed { index, attachment ->
                val displayName = resolvedFileName(attachment, index)
                val ext = extensionOf(displayName) ?: defaultExtension(attachment.type)
                val storedName = "sent_album_${messageId}_$index.$ext"
                val savedPath = fileManager.saveMedia(storedName, attachment.bytes)

                if (savedPath == null) {
                    Logger.e("MessageAttachmentRepository -> Failed to save attachment $index")
                    // Files written for earlier indexes have no owning row
                    // yet; remove them so a failed send leaves no orphans.
                    attachmentEntities.forEach { written ->
                        if (!java.io.File(written.filePath).delete()) {
                            Logger.w("MessageAttachmentRepository -> Could not remove orphaned attachment file: ${written.filePath}")
                        }
                    }
                    return@withContext Result.failure(Exception("Failed to save attachment $index"))
                }

                attachmentEntities.add(
                    MessageAttachmentEntity(
                        id = UUID.randomUUID().toString(),
                        type = attachment.type,
                        messageId = messageId,
                        filePath = savedPath,
                        fileName = displayName,
                        fileSizeBytes = attachment.bytes.size.toLong(),
                        sortOrder = index,
                    )
                )
            }

            // Insert attachments into database
            messageDao.insertMessageAttachments(attachmentEntities)

            Logger.d("MessageAttachmentRepository -> Saved ${attachmentEntities.size} attachments for message $messageId")
            Result.success(attachmentEntities)
        } catch (e: Exception) {
            Logger.e("MessageAttachmentRepository -> Failed to save attachments", e)
            attachmentEntities.forEach { written ->
                if (!java.io.File(written.filePath).delete()) {
                    Logger.w("MessageAttachmentRepository -> Could not remove orphaned attachment file: ${written.filePath}")
                }
            }
            Result.failure(e)
        }
    }

    /**
     * Get all attachments for a specific message.
     */
    suspend fun getAttachmentsForMessage(messageId: String): List<MessageAttachmentEntity> =
        withContext(ioDispatcher) {
            messageDao.getAttachmentsForMessage(messageId)
        }

    /**
     * The name shown to users and sent on the wire: the picker's display name
     * when present, otherwise a type-based fallback that keeps a usable
     * extension. A nested path separator in the display name is stripped so a
     * provider cannot leak a directory into the chat UI.
     */
    private fun resolvedFileName(
        attachment: OutgoingAttachment,
        index: Int,
    ): String {
        val supplied =
            attachment.fileName
                ?.substringAfterLast('/')
                ?.substringAfterLast('\\')
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        if (supplied != null) return supplied
        val stem =
            when (attachment.type) {
                MessageType.IMAGE -> "image"
                MessageType.VIDEO -> "video"
                else -> "file"
            }
        return "$stem-$index.${defaultExtension(attachment.type)}"
    }

    private fun extensionOf(fileName: String): String? =
        fileName
            .substringAfterLast('.', "")
            .lowercase()
            .takeIf { it.isNotBlank() && it.length <= 8 && it.all { c -> c.isLetterOrDigit() } }

    private fun defaultExtension(type: MessageType): String =
        when (type) {
            MessageType.IMAGE -> "jpg"
            MessageType.VIDEO -> "mp4"
            else -> "bin"
        }

    /**
     * Get all attachments in the database (for debugging).
     */
    suspend fun getAllAttachments(): List<MessageAttachmentEntity> =
        withContext(ioDispatcher) {
            // FIX: Now uses the new DAO query
            messageDao.getAllAttachments()
        }

}
