package com.p2p.meshify.core.data.repository

import androidx.room.withTransaction
import com.p2p.meshify.core.common.util.PeerNameParser
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.data.local.entity.ChatEntity
import com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.data.local.entity.PendingMessageEntity
import com.p2p.meshify.core.network.ProgressFileReader
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.UUID
import kotlin.coroutines.coroutineContext

/**
 * MessageRepository - Responsible for sending and receiving messages.
 *
 * Handles:
 * - File messages
 * - Status updates (QUEUED -> SENDING -> SENT -> DELIVERED -> READ)
 * - Offline message queuing
 *
 * Single Responsibility: Message transmission only
 *
 * Merged from:
 * - Original MessageRepository (image/video compression)
 * - MessageSender (saveAndSend logic with offline queuing)
 */
class MessageRepository(
    private val database: MeshifyDatabase,
    private val messageDao: MessageDao,
    private val chatDao: ChatDao,
    private val pendingMessageDao: PendingMessageDao,
    private val transportManager: TransportManager,
    private val fileManager: IFileManager,
    private val settingsRepository: ISettingsRepository,
) {
    companion object {
        private const val SEND_TIMEOUT_MS = 30000L // 30 seconds
    }

    /**
     * Select best transport for sending to a peer.
     * Strategy:
     * 1. Use transport that already has this peer online
     * 2. Fall back to LAN as default
     */
    private fun selectBestTransport(peerId: String): IMeshTransport? = transportManager.selectBestTransport(peerId).firstOrNull()

    // ==================== Public API: Send Messages ====================

    /**
     * Sends a file message (generic file).
     */
    suspend fun sendFileMessage(
        peerId: String,
        peerName: String,
        fileBytes: ByteArray,
        fileName: String,
        fileType: MessageType,
        replyToId: String?,
    ): Result<Unit> {
        val messageId = UUID.randomUUID().toString()
        val myId = settingsRepository.getDeviceId()

        val message =
            MessageEntity(
                id = messageId,
                chatId = peerId,
                senderId = myId,
                text = fileName,
                mediaPath = null,
                type = fileType,
                timestamp = System.currentTimeMillis(),
                isFromMe = true,
                status = MessageStatus.QUEUED,
                replyToId = replyToId,
                fileName = fileName,
                fileSizeBytes = fileBytes.size.toLong(),
            )

        // Videos ride as PayloadType.VIDEO, everything else as FILE with the real
        // media type in the metadata block so the receiver can restore it.
        val payloadType = if (fileType == MessageType.VIDEO) Payload.PayloadType.VIDEO else Payload.PayloadType.FILE
        return saveAndSend(peerId, peerName, message, payloadType, fileBytes, fileName = fileName)
    }

    /**
     * Sends a file with progress tracking using ProgressFileReader.
     * This function reads the file from disk and sends it while emitting progress updates.
     *
     * @param messageId Unique ID for this message (provided by caller)
     * @param peerId Destination peer ID
     * @param peerName Destination peer name
     * @param file The file to send
     * @param fileType Type of file (IMAGE, VIDEO, FILE, etc.)
     * @param caption Optional caption
     * @param replyToId Optional reply-to message ID
     */
    suspend fun sendFileWithProgress(
        messageId: String,
        peerId: String,
        peerName: String,
        file: File,
        fileType: MessageType,
        caption: String,
        replyToId: String?,
        progressCallback: ((Int) -> Unit)? = null,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                Logger
                    .d(
                        "MessageRepository -> sendFileWithProgress START: messageId=$messageId, file=${file.name}, size=${file.length()} bytes",
                    )

                // Validate file exists
                if (!file.exists()) {
                    Logger.e("MessageRepository -> File does not exist: ${file.absolutePath}")
                    return@withContext Result.failure(Exception("File does not exist"))
                }

                // Validate file size (100MB limit to prevent OOM)
                val fileSize = file.length()
                val maxFileSize = com.p2p.meshify.domain.model.AppConstants.MAX_FILE_SIZE_BYTES
                if (fileSize > maxFileSize) {
                    val maxFileSizeMb = maxFileSize / 1024 / 1024
                    Logger.e("MessageRepository -> File size exceeds ${maxFileSizeMb}MB limit: ${fileSize / 1024 / 1024}MB")
                    return@withContext Result.failure(Exception("File too large (max ${maxFileSizeMb}MB)"))
                }

                val myId = settingsRepository.getDeviceId()
                val cleanName = parseName(peerName)

                // Create message entity
                val message =
                    MessageEntity(
                        id = messageId,
                        chatId = peerId,
                        senderId = myId,
                        text = caption.ifBlank { file.name },
                        mediaPath = null, // Will be saved after successful send
                        type = fileType,
                        timestamp = System.currentTimeMillis(),
                        isFromMe = true,
                        status = MessageStatus.QUEUED,
                        replyToId = replyToId,
                        fileName = file.name,
                        fileSizeBytes = fileSize,
                    )

                // Save chat + message atomically in a single transaction
                database.withTransaction {
                    chatDao.insertChat(
                        ChatEntity(
                            peerId = peerId,
                            peerName = cleanName,
                            lastMessage = caption.ifBlank { "[File: ${file.name}]" },
                            lastTimestamp = message.timestamp,
                        ),
                    )
                    messageDao.insertMessage(message)
                }

                // Check if peer is online
                val isOnline = transportManager.getAllTransports().any { it.onlinePeers.value.contains(peerId) }

                if (!isOnline) {
                    Logger.w("MessageRepository -> Peer $peerId offline, queuing file message")
                    queueForRetry(
                        message = message,
                        peerId = peerId,
                        recipientName = cleanName,
                        content = "[File: ${file.name}]",
                        stagePayload = {
                            fileManager.stageFile(
                                fileName = "${message.id}.${file.extension.ifBlank { "bin" }}",
                                source = file,
                            )
                        },
                    )
                    Logger.d("MessageRepository -> File message queued successfully")
                    return@withContext Result.success(Unit)
                }

                // Read file bytes with progress tracking
                val progressReader =
                    ProgressFileReader(
                        file,
                        progressCallback,
                        isActive = { coroutineContext.isActive },
                    )

                // Read file bytes (progress callback will be invoked during reading)
                val fileBytes = progressReader.readBytesWithProgress()

                Logger.d("MessageRepository -> File read: ${fileBytes.size} bytes")

                // Update status to SENDING
                messageDao.updateMessageStatus(message.id, MessageStatus.SENDING)

                // Create payload (real media type + original file name ride along)
                val payload =
                    Payload(
                        id = message.id,
                        senderId = message.senderId,
                        timestamp = message.timestamp,
                        type = if (fileType == MessageType.VIDEO) Payload.PayloadType.VIDEO else Payload.PayloadType.FILE,
                        data = fileBytes,
                        mediaType = fileType.name,
                        fileName = file.name,
                        replyToId = message.replyToId,
                    )

                // Send payload with timeout
                val transport =
                    transportManager.selectBestTransport(peerId).firstOrNull()
                        ?: return@withContext Result.failure(Exception("No available transport"))

                val result =
                    withTimeout(SEND_TIMEOUT_MS) {
                        transport.sendPayload(peerId, payload)
                    }

                // Update status based on result
                if (result.isFailure) {
                    Logger.e("MessageRepository -> sendPayload failed: ${result.exceptionOrNull()?.message}")
                    messageDao.updateMessageStatus(message.id, MessageStatus.FAILED)

                    // Queue for retry, persisting the already-read bytes so the
                    // retry path can deliver real data
                    queueForRetry(
                        message = message,
                        peerId = peerId,
                        recipientName = cleanName,
                        content = "[File: ${file.name}]",
                        stagePayload = {
                            fileManager.stageBytes(
                                fileName = "${message.id}.${file.extension.ifBlank { "bin" }}",
                                data = fileBytes,
                            )
                        },
                    )

                    return@withContext Result.failure(result.exceptionOrNull() ?: Exception("Send failed"))
                } else {
                    Logger.d("MessageRepository -> sendPayload succeeded, updating status to SENT")
                    messageDao.updateMessageStatus(message.id, MessageStatus.SENT)

                    // Save file locally so sender can view their own sent file
                    val extension = file.extension.ifBlank { "bin" }
                    val localFileName = "sent_${message.id}.$extension"
                    val savedPath = fileManager.saveMedia(localFileName, fileBytes)
                    if (savedPath != null) {
                        messageDao.insertMessage(message.copy(mediaPath = savedPath, status = MessageStatus.SENT))
                        Logger.d("MessageRepository -> Saved sent file locally: $savedPath")
                    } else {
                        Logger.w("MessageRepository -> Failed to save sent file locally: $localFileName")
                    }

                    Logger.d("MessageRepository -> sendFileWithProgress COMPLETE: messageId=$messageId")
                    return@withContext Result.success(Unit)
                }
            } catch (e: CancellationException) {
                // A user cancellation must propagate, not be disguised as a
                // send failure (which would show a false "file failed" snackbar).
                throw e
            } catch (e: Exception) {
                Logger.e("MessageRepository -> Failed to send file with progress", e)
                return@withContext Result.failure(e)
            }
        }

    // ==================== Internal: Save and Send Logic ====================

    /**
     * Saves message and sends to peer with proper error handling.
     *
     * This method:
     * 1. Saves chat record
     * 2. Saves message to database
     * 3. Checks if peer is online
     * 4. If offline: queues message for later delivery
     * 5. If online: sends payload with timeout
     * 6. Updates message status (SENDING -> SENT/FAILED)
     */
    private suspend fun saveAndSend(
        peerId: String,
        peerName: String,
        message: MessageEntity,
        payloadType: Payload.PayloadType,
        data: ByteArray,
        fileName: String? = null,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            val cleanName = parseName(peerName)
            try {
                Logger.d("MessageRepository -> saveAndSend START: messageId=${message.id}, peerId=$peerId")

                // Step 1 & 2: Atomic save of chat + message in a single transaction
                Logger.d("MessageRepository -> Inserting chat and message in transaction: peerId=$peerId, name=$cleanName")
                database.withTransaction {
                    chatDao.insertChat(
                        ChatEntity(
                            peerId = peerId,
                            peerName = cleanName,
                            lastMessage = message.text ?: "[${message.type.name}]",
                            lastTimestamp = message.timestamp,
                        ),
                    )
                    messageDao.insertMessage(message)
                }

                // Step 3: Check if peer is online
                Logger.d("MessageRepository -> Checking online status for peer: $peerId")
                val isOnline = transportManager.getAllTransports().any { it.onlinePeers.value.contains(peerId) }
                Logger.d("MessageRepository -> Peer $peerId is online: $isOnline")

                // Step 4: If offline, queue for later delivery
                if (!isOnline) {
                    Logger.w("MessageRepository -> Peer $peerId offline, queuing message")
                    queuePayloadForRetry(message, peerId, cleanName, payloadType, data)
                    Logger.d("MessageRepository -> Message queued successfully")
                    return@withContext Result.success(Unit)
                }

                // Step 5: Send payload with timeout (media type + original name in metadata)
                val payload =
                    Payload(
                        id = message.id,
                        senderId = message.senderId,
                        timestamp = message.timestamp,
                        type = payloadType,
                        data = data,
                        mediaType = if (payloadType == Payload.PayloadType.TEXT) null else message.type.name,
                        fileName = if (payloadType == Payload.PayloadType.TEXT) null else fileName,
                        replyToId = message.replyToId,
                    )

                Logger.d("MessageRepository -> Updating message status to SENDING")
                messageDao.updateMessageStatus(message.id, MessageStatus.SENDING)

                Logger.d("MessageRepository -> Sending payload via selected transport")
                val transport = selectBestTransport(peerId)
                if (transport == null) {
                    Logger.e("MessageRepository -> No available transport for peer: $peerId")
                    messageDao.updateMessageStatus(message.id, MessageStatus.FAILED)
                    queuePayloadForRetry(message, peerId, cleanName, payloadType, data)
                    return@withContext Result.failure(Exception("No available transport for peer: $peerId"))
                }
                val result =
                    withTimeout(SEND_TIMEOUT_MS) {
                        transport.sendPayload(peerId, payload)
                    }

                // Step 6: Update status based on result (atomic transaction)
                if (result.isFailure) {
                    Logger.e("MessageRepository -> sendPayload failed: ${result.exceptionOrNull()?.message}")
                    database.withTransaction {
                        messageDao.updateMessageStatus(message.id, MessageStatus.FAILED)
                        queuePayloadForRetry(message, peerId, cleanName, payloadType, data)
                    }

                    return@withContext Result.failure(result.exceptionOrNull() ?: Exception("Send failed"))
                } else {
                    Logger.d("MessageRepository -> sendPayload succeeded, updating status to SENT")
                    database.withTransaction {
                        messageDao.updateMessageStatus(message.id, MessageStatus.SENT)
                    }
                    Logger.d("MessageRepository -> saveAndSend COMPLETE: messageId=${message.id}")
                    return@withContext Result.success(Unit)
                }
            } catch (e: TimeoutCancellationException) {
                // A send that hit the timeout is a send failure, not a caller
                // cancellation: surface failure and leave a retry behind.
                Logger.e("MessageRepository -> Send timed out", e)
                try {
                    messageDao.updateMessageStatus(message.id, MessageStatus.FAILED)
                    queuePayloadForRetry(message, peerId, cleanName, payloadType, data)
                } catch (dbError: Exception) {
                    Logger.e("MessageRepository -> Failed to update message status after timeout", dbError)
                }
                return@withContext Result.failure(e)
            } catch (e: CancellationException) {
                // A cancelled caller must observe the cancellation instead of a
                // FAILED row and a queued retry masquerading as a send failure.
                throw e
            } catch (e: Exception) {
                Logger.e("MessageRepository -> Failed to save and send message", e)
                // Ensure message is not left in limbo — mark as FAILED and queue for retry
                try {
                    messageDao.updateMessageStatus(message.id, MessageStatus.FAILED)
                    queuePayloadForRetry(message, peerId, cleanName, payloadType, data)
                } catch (dbError: Exception) {
                    Logger.e("MessageRepository -> Failed to update message status after exception", dbError)
                }
                return@withContext Result.failure(e)
            }
        }

    /**
     * Queues a message for later retry. When [stagePayload] is provided, a
     * recoverable copy of the payload is persisted first and its path stored
     * on the message, so PendingMessageRepository can deliver the real bytes
     * instead of an empty payload when the peer comes back online.
     */
    private suspend fun queueForRetry(
        message: MessageEntity,
        peerId: String,
        recipientName: String,
        content: String,
        stagePayload: (suspend () -> String?)?,
    ) {
        var stagedPath: String? = null
        if (stagePayload != null) {
            stagedPath = stagePayload()
            if (stagedPath != null) {
                // Upsert so the retry path reads mediaPath from the message row
                messageDao.insertMessage(message.copy(mediaPath = stagedPath))
            } else {
                Logger
                    .e(
                        "MessageRepository -> Failed to stage payload for message ${message.id}; it will fail fast on retry instead of sending empty data",
                    )
            }
        }
        pendingMessageDao.insert(
            PendingMessageEntity(
                id = message.id,
                recipientId = peerId,
                recipientName = recipientName,
                content = content,
                type = message.type,
                fileName = message.fileName,
                mediaPath = stagedPath,
            ),
        )
    }

    /**
     * queueForRetry variant for saveAndSend's in-memory payloads: stages raw
     * bytes for non-text messages so offline file sends remain recoverable.
     */
    private suspend fun queuePayloadForRetry(
        message: MessageEntity,
        peerId: String,
        recipientName: String,
        payloadType: Payload.PayloadType,
        data: ByteArray,
    ) {
        val stagePayload: (suspend () -> String?)? =
            if (payloadType != Payload.PayloadType.TEXT && data.isNotEmpty()) {
                { fileManager.stageBytes(fileName = "${message.id}.bin", data = data) }
            } else {
                null
            }
        queueForRetry(
            message = message,
            peerId = peerId,
            recipientName = recipientName,
            content = message.text ?: "[${message.type.name}]",
            stagePayload = stagePayload,
        )
    }

    // ==================== Helper Methods ====================

    private fun parseName(peerName: String): String = PeerNameParser.parseName(peerName)

    // ==================== Query Methods ====================

    /**
     * Get messages flow for a chat.
     */
    fun getMessages(chatId: String): Flow<List<MessageEntity>> = messageDao.getAllMessagesForChat(chatId)

    /**
     * Get paginated messages for a chat.
     */
    fun getMessagesPaged(
        chatId: String,
        limit: Int,
        offset: Int,
    ): Flow<List<MessageEntity>> = messageDao.getMessagesPaged(chatId, limit, offset)

    /**
     * Observe the most recent [limit] messages of a chat, newest first.
     */
    fun observeLatestMessages(
        chatId: String,
        limit: Int,
    ): Flow<List<MessageEntity>> = messageDao.observeLatestMessages(chatId, limit)

    /**
     * Fetch up to [limit] messages at or before the (beforeTimestamp, beforeId)
     * cursor, newest first.
     */
    suspend fun getMessagesBefore(
        chatId: String,
        beforeTimestamp: Long,
        limit: Int,
        beforeId: String = "",
    ): List<MessageEntity> = messageDao.getMessagesBefore(chatId, beforeTimestamp, limit, beforeId)

    /**
     * Batched attachment fetch for album messages (groupId == attachments' messageId).
     */
    suspend fun getAttachmentsForGroups(groupIds: List<String>): List<MessageAttachmentEntity> =
        messageDao.getAttachmentsForGroups(groupIds)

    /**
     * Fetch messages by id — used to resolve reply previews outside the loaded window.
     */
    suspend fun getMessagesByIds(ids: List<String>): List<MessageEntity> = messageDao.getMessagesByIds(ids)

    /**
     * Search messages within a specific chat by text content.
     */
    fun searchMessagesInChat(
        chatId: String,
        query: String,
    ): Flow<List<MessageEntity>> = messageDao.searchMessagesInChat(chatId, query)
}
