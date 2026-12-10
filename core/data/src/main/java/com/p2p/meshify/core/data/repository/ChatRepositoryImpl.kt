package com.p2p.meshify.core.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.crypto.CryptoDecryptionException
import com.p2p.meshify.core.crypto.EncryptResult
import com.p2p.meshify.core.crypto.MessageCipher
import com.p2p.meshify.core.crypto.PeerPublicKeyUnavailableException
import com.p2p.meshify.core.crypto.PeerUnsupportedEncryptionException
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.entity.ChatEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.model.DeleteRequest
import com.p2p.meshify.domain.model.DeleteType
import com.p2p.meshify.domain.model.AppConstants
import com.p2p.meshify.domain.model.Handshake
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.model.ReactionUpdate
import com.p2p.meshify.domain.repository.IChatRepository
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.common.util.PeerNameParser
import com.p2p.meshify.core.common.util.StringResourceProvider
import com.p2p.meshify.domain.security.model.MessageEnvelope
import com.p2p.meshify.domain.security.model.SecurityEvent
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * ChatRepositoryImpl - Facade pattern for chat operations.
 *
 * After Phase 3 security simplification, all messages are sent as plaintext.
 * This facade delegates to specialized repositories for different operations.
 */
class ChatRepositoryImpl(
    private val context: android.content.Context,
    private val stringProvider: StringResourceProvider,
    private val database: MeshifyDatabase,
    private val chatDao: ChatDao,
    private val messageDao: MessageDao,
    private val pendingMessageDao: com.p2p.meshify.core.data.local.dao.PendingMessageDao,
    private val transportManager: TransportManager,
    private val fileManager: IFileManager,
    private val notificationHelper: NotificationHelper,
    private val settingsRepository: ISettingsRepository,
    private val messageCipher: MessageCipher? = null,
    private val transactionRunner: TransactionRunner = object : TransactionRunner {
        override suspend fun <T> run(block: suspend () -> T): T = database.withTransaction(block)
    }
) : IChatRepository, Closeable {

    init {
        require(context.applicationContext != null) {
            "Context must be Application Context to prevent memory leaks"
        }
    }

    private val messageRepository: MessageRepository = MessageRepository(
        database = database,
        messageDao = messageDao,
        chatDao = chatDao,
        pendingMessageDao = pendingMessageDao,
        transportManager = transportManager,
        fileManager = fileManager,
        settingsRepository = settingsRepository
    )

    private val chatManagementRepository: ChatManagementRepository = ChatManagementRepository(
        context = context,
        chatDao = chatDao,
        messageDao = messageDao
    )

    private val pendingMessageRepository: PendingMessageRepository = PendingMessageRepository(
        pendingMessageDao = pendingMessageDao,
        messageDao = messageDao,
        transportManager = transportManager,
        fileManager = fileManager,
        // Never replay a stored ciphertext on retry — the peer's key may have
        // changed since the message was queued. Re-encrypt the plaintext
        // envelope with the current key; null means the key is unavailable and
        // the retry must fail (never silently downgrade to plaintext).
        textReencryptor = { peerId, envelope ->
            when (val result = messageCipher?.encryptFor(peerId, envelope)) {
                is com.p2p.meshify.core.crypto.EncryptResult.Success -> result.ciphertext
                else -> null
            }
        }
    )

    private val messageAttachmentRepository: MessageAttachmentRepository = MessageAttachmentRepository(
        messageDao = messageDao,
        fileManager = fileManager
    )

    private val reactionRepository: ReactionRepository = ReactionRepository(
        messageDao = messageDao,
        transportManager = transportManager,
        settingsRepository = settingsRepository
    )

    private val repositoryJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + repositoryJob)

    // MULTI_PATH delivers a single logical message over both LAN and BLE, so the same
    // payload.id arrives twice; dedupe by id so the unread-count bump and notification
    // side-effects don't fire twice (the DB insert is already idempotent via REPLACE).
    private val processedPayloadIds = ConcurrentHashMap.newKeySet<String>()

    private val _securityEvents = MutableSharedFlow<SecurityEvent>(replay = 0)
    override val securityEvents: SharedFlow<SecurityEvent> = _securityEvents.asSharedFlow()

    fun getAllChats(): Flow<List<ChatEntity>> = chatManagementRepository.getAllChats()
    fun searchChats(query: String): Flow<List<ChatEntity>> = chatManagementRepository.searchChats(query)
    fun getMessages(chatId: String): Flow<List<MessageEntity>> = messageRepository.getMessages(chatId)
    fun searchMessagesInChat(chatId: String, query: String): Flow<List<MessageEntity>> =
        messageRepository.searchMessagesInChat(chatId, query)
    fun getMessagesPaged(chatId: String, limit: Int, offset: Int): Flow<List<MessageEntity>> =
        messageRepository.getMessagesPaged(chatId, limit, offset)

    suspend fun getMessageAttachments(groupId: String): List<com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity> =
        messageAttachmentRepository.getAttachmentsForMessage(groupId)

    fun observeLatestMessages(chatId: String, limit: Int): Flow<List<MessageEntity>> =
        messageRepository.observeLatestMessages(chatId, limit)

    suspend fun getMessagesBefore(chatId: String, beforeTimestamp: Long, limit: Int): List<MessageEntity> =
        messageRepository.getMessagesBefore(chatId, beforeTimestamp, limit)

    suspend fun getAttachmentsForGroups(groupIds: List<String>): List<com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity> =
        messageRepository.getAttachmentsForGroups(groupIds)

    suspend fun getMessagesByIds(ids: List<String>): List<MessageEntity> =
        messageRepository.getMessagesByIds(ids)

    override val onlinePeers: Flow<Set<String>> = transportManager.getAllEventsFlow()
        .map { event ->
            transportManager.getAllTransports().flatMap { it.onlinePeers.value }.toSet()
        }
    override val typingPeers: Flow<Set<String>> = transportManager.getAllEventsFlow()
        .map { event ->
            transportManager.getAllTransports().flatMap { it.typingPeers.value }.toSet()
        }

    // ==================== Message Sending ====================

    override suspend fun sendMessage(
        peerId: String,
        peerName: String,
        text: String,
        replyToId: String?
    ): Result<Unit> {
        val envelopeBytes = buildTextEnvelope(peerId, text)
        return sendPlaintextPayload(text, peerId, peerName, envelopeBytes, replyToId, forceUnencrypted = false)
    }

    override suspend fun sendMessageUnencrypted(
        peerId: String,
        peerName: String,
        text: String,
        replyToId: String?
    ): Result<Unit> {
        val envelopeBytes = buildTextEnvelope(peerId, text)
        return sendPlaintextPayload(text, peerId, peerName, envelopeBytes, replyToId, forceUnencrypted = true)
    }

    private suspend fun buildTextEnvelope(peerId: String, text: String): ByteArray {
        val myId = settingsRepository.getDeviceId()
        val timestamp = System.currentTimeMillis()
        val envelope = MessageEnvelope(
            senderId = myId,
            recipientId = peerId,
            text = text,
            timestamp = timestamp,
            messageType = "text"
        )
        return serializeMessageEnvelope(envelope)
    }

    override suspend fun sendFileWithProgress(
        messageId: String,
        peerId: String,
        peerName: String,
        file: File,
        fileType: MessageType,
        caption: String,
        replyToId: String?,
        progressCallback: ((Int) -> Unit)?
    ): Result<Unit> {
        return messageRepository.sendFileWithProgress(
            messageId = messageId,
            peerId = peerId,
            peerName = peerName,
            file = file,
            fileType = fileType,
            caption = caption,
            replyToId = replyToId,
            progressCallback = progressCallback
        )
    }

    override suspend fun sendGroupedMessage(
        peerId: String,
        peerName: String,
        caption: String,
        attachments: List<Pair<ByteArray, MessageType>>,
        replyToId: String?
    ): Result<Unit> {
        if (attachments.isEmpty()) return Result.failure(Exception("No attachments"))

        val messageId: String = UUID.randomUUID().toString()
        val myId = settingsRepository.getDeviceId()
        val timestamp = System.currentTimeMillis()

        val message = MessageEntity(
            id = messageId,
            chatId = peerId,
            senderId = myId,
            text = caption.ifBlank { null },
            mediaPath = null,
            type = if (attachments.all { it.second == MessageType.VIDEO }) MessageType.VIDEO else MessageType.IMAGE,
            timestamp = timestamp,
            isFromMe = true,
            status = MessageStatus.QUEUED,
            replyToId = replyToId,
            groupId = messageId
        )

        val cleanName = parseName(peerName)
        chatDao.insertChat(ChatEntity(peerId, cleanName, caption.ifBlank { "[Album]" }, timestamp))
        messageDao.insertMessage(message)

        val saveResult = messageAttachmentRepository.saveAttachments(messageId, attachments)
        if (saveResult.isFailure) {
            return Result.failure(saveResult.exceptionOrNull() ?: Exception("Failed to save attachments"))
        }

        var hasFailure = false
        attachments.forEach { (bytes, type) ->
            // Forward the real attachment type so each file keeps its media type and
            // original name in the metadata block.
            val result = messageRepository.sendFileMessage(
                peerId = peerId,
                peerName = peerName,
                fileBytes = bytes,
                fileName = caption.ifBlank { "Media" },
                fileType = type,
                replyToId = replyToId
            )
            if (result.isFailure) {
                hasFailure = true
                Logger.e("ChatRepository -> Failed to send album attachment: ${result.exceptionOrNull()?.message}")
            }
        }
        // Mirror the loop outcome onto the parent row so it stops showing a
        // perpetual queued state. Offline-queued attachments report success
        // here (their own rows carry the true pending state until delivery).
        return if (hasFailure) {
            messageDao.updateMessageStatus(messageId, MessageStatus.FAILED)
            Result.failure(Exception("Some album attachments failed to send"))
        } else {
            messageDao.updateMessageStatus(messageId, MessageStatus.SENT)
            Result.success(Unit)
        }
    }

    // ==================== Chat Management ====================

    override suspend fun deleteMessage(messageId: String, deleteType: DeleteType): Result<Unit> {
        val message = messageDao.getMessageById(messageId)
            ?: return Result.failure(Exception("Message not found"))

        return try {
            if (deleteType == DeleteType.DELETE_FOR_ME) {
                messageDao.markAsDeletedForMe(messageId)
                removeMediaIfUnreferenced(message)
                Result.success(Unit)
            } else {
                // Send the delete request first, mark locally only after success.
                // This prevents the UI from showing the message as deleted while
                // the peer still has it (e.g. transport failure or no network).
                val request = DeleteRequest(messageId, deleteType, message.senderId)
                val payload = Payload(
                    senderId = message.senderId,
                    type = Payload.PayloadType.DELETE_REQUEST,
                    data = Json.encodeToString(request).toByteArray()
                )
                val transport = transportManager.selectBestTransport(message.chatId).firstOrNull()
                    ?: return Result.failure(Exception("No available transport"))
                transport.sendPayload(message.chatId, payload)

                // Mark locally only after the send succeeded
                messageDao.markAsDeletedForEveryone(messageId, System.currentTimeMillis(), message.senderId)
                removeMediaIfUnreferenced(message)
                Result.success(Unit)
            }
        } catch (e: Exception) {
            Logger.e("ChatRepository -> Failed to delete message: $messageId", e)
            Result.failure(e)
        }
    }

    /**
     * Deleting a message must also remove its media file from disk — but only
     * while no still-visible row references it, because forwarded and album
     * copies share one stored file. Never throws: media cleanup failure must
     * not fail the user-visible delete.
     */
    private suspend fun removeMediaIfUnreferenced(message: MessageEntity) {
        val mediaPath = message.mediaPath ?: return
        try {
            if (messageDao.countByMediaPath(mediaPath) > 0) return
            if (File(mediaPath).delete()) {
                Logger.d("ChatRepository -> Removed media file for deleted message ${message.id}", tag = "ChatRepository")
            } else {
                Logger.w("ChatRepository -> Media file already absent: $mediaPath", tag = "ChatRepository")
            }
        } catch (e: Exception) {
            Logger.w("ChatRepository -> Could not remove media file for ${message.id}: ${e.message}", tag = "ChatRepository")
        }
    }

    override suspend fun deleteChat(peerId: String) {
        chatManagementRepository.deleteChat(peerId)
    }

    override suspend fun markChatAsRead(peerId: String) {
        chatManagementRepository.markChatAsRead(peerId)
    }

    override suspend fun forwardMessage(messageId: String, targetPeerIds: List<String>): Result<Unit> {
        val message = messageDao.getMessageById(messageId)
            ?: return Result.failure(Exception("Message not found"))

        if (targetPeerIds.isEmpty()) {
            return Result.failure(Exception("No target peers specified"))
        }

        return try {
            val results = coroutineScope {
                targetPeerIds.map { peerId ->
                    async {
                        try {
                            val chat = chatDao.getChatById(peerId)
                            val forwardContext = buildForwardContext(message)
                            var success = false

                            if (message.type == MessageType.TEXT && message.text != null) {
                                success = forwardTextMessage(message, peerId, forwardContext)
                            } else {
                                success = forwardMediaContext(message, peerId, forwardContext)
                            }

                            if (success) {
                                updateChatLastMessage(peerId, chat, forwardContext)
                            }

                            Pair(peerId, if (success) Result.success(Unit) else Result.failure(Exception("Forward failed")))
                        } catch (e: Exception) {
                            Logger.e("ChatRepository -> Failed to forward message to $peerId", e)
                            Pair(peerId, Result.failure<Unit>(e))
                        }
                    }
                }.awaitAll()
            }

            val failures = results.filter { it.second.isFailure }
            if (failures.isNotEmpty()) {
                Result.failure(Exception("${failures.size} of ${results.size} forwards failed"))
            } else {
                Result.success(Unit)
            }
        } catch (e: Exception) {
            Logger.e("ChatRepository -> Failed to forward message: $messageId", e)
            Result.failure(e)
        }
    }

    private suspend fun enqueueForwardedMessage(newMessage: MessageEntity, peerId: String) {
        if (pendingMessageDao.getById(newMessage.id) != null) return
        val existingChat = chatDao.getChatById(peerId)
        val recipientName = existingChat?.let { parseName(it.peerName) }
            ?: "${AppConstants.DEFAULT_PEER_NAME_PREFIX}${peerId.take(4)}"
        pendingMessageDao.insert(
            com.p2p.meshify.core.data.local.entity.PendingMessageEntity(
                id = newMessage.id,
                recipientId = peerId,
                recipientName = recipientName,
                content = newMessage.text ?: "[Media]",
                type = newMessage.type,
                timestamp = newMessage.timestamp
            )
        )
    }

    private suspend fun forwardTextMessage(
        message: MessageEntity,
        peerId: String,
        forwardContext: String
    ): Boolean {
        val myId = settingsRepository.getDeviceId()
        val newMessage = MessageEntity(
            id = UUID.randomUUID().toString(),
            chatId = peerId,
            senderId = message.senderId,
            text = forwardContext,
            mediaPath = null,
            type = MessageType.TEXT,
            timestamp = System.currentTimeMillis(),
            isFromMe = true,
            status = MessageStatus.SENDING,
            replyToId = null,
            groupId = null
        )

        messageDao.insertMessage(newMessage)

        val transport = transportManager.selectBestTransport(peerId).firstOrNull()
        if (transport == null) {
            messageDao.updateMessageStatus(newMessage.id, MessageStatus.QUEUED)
            enqueueForwardedMessage(newMessage, peerId)
            return false
        }

        val envelope = MessageEnvelope(
            senderId = myId,
            recipientId = peerId,
            text = forwardContext,
            timestamp = newMessage.timestamp,
            messageType = "text"
        )

        val envelopeBytes = serializeMessageEnvelope(envelope)

        // Attempt encryption; fall back to plaintext if the peer doesn't support it
        // or the key isn't available yet — forwarding prioritises delivery.
        var isEncrypted = false
        var payloadData = envelopeBytes
        if (messageCipher != null) {
            when (val encryptResult = messageCipher.encryptFor(peerId, envelopeBytes)) {
                is EncryptResult.Success -> {
                    payloadData = encryptResult.ciphertext
                    isEncrypted = true
                }
                EncryptResult.PeerDoesNotSupportEncryption ->
                    Logger.w("ChatRepository → Forwarding to $peerId without encryption (peer does not support it)", tag = "ChatRepository")
                EncryptResult.PublicKeyUnavailable ->
                    Logger.w("ChatRepository → Forwarding to $peerId without encryption (key not yet available)", tag = "ChatRepository")
            }
        }

        val payload = Payload(
            id = newMessage.id,
            senderId = settingsRepository.getDeviceId(),
            timestamp = newMessage.timestamp,
            type = Payload.PayloadType.TEXT,
            data = payloadData,
            isEncrypted = isEncrypted
        )

        return try {
            val sendResult = transport.sendPayload(peerId, payload)
            if (sendResult.isSuccess) {
                messageDao.updateMessageStatus(newMessage.id, MessageStatus.SENT)
                true
            } else {
                messageDao.updateMessageStatus(newMessage.id, MessageStatus.QUEUED)
                enqueueForwardedMessage(newMessage, peerId)
                false
            }
        } catch (e: Exception) {
            Logger.e("ChatRepository -> Failed to forward text message to $peerId", e)
            messageDao.updateMessageStatus(newMessage.id, MessageStatus.QUEUED)
            enqueueForwardedMessage(newMessage, peerId)
            false
        }
    }

    private suspend fun forwardMediaContext(
        message: MessageEntity,
        peerId: String,
        forwardContext: String
    ): Boolean {
        return try {
            val mediaPath = message.mediaPath
            if (mediaPath == null) {
                // Album messages have null mediaPath but may have attachments
                val groupId = message.groupId
                if (groupId != null) {
                    val attachments = messageAttachmentRepository.getAttachmentsForMessage(groupId)
                    if (attachments.isNotEmpty()) {
                        Logger.w("ChatRepository -> Forwarding album message as text context (${attachments.size} attachments)")
                        return forwardTextMessage(message, peerId, forwardContext)
                    }
                }
                Logger.e("ChatRepository -> Cannot forward media: mediaPath is null and no attachments found")
                return false
            }

            val mediaFile = File(mediaPath)
            if (!mediaFile.exists()) {
                Logger.e("ChatRepository -> Media file does not exist: ${mediaFile.name}")
                return false
            }

            val fileSize = mediaFile.length()
            val maxFileSize = AppConstants.MAX_FILE_SIZE_BYTES
            if (fileSize > maxFileSize) {
                return false
            }

            val mediaBytes = withContext(Dispatchers.IO) {
                // Use streaming read with 8KB buffer instead of file.readBytes()
                // to avoid loading the entire file into memory at once.
                val outputStream = java.io.ByteArrayOutputStream(mediaFile.length().coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                java.io.BufferedInputStream(java.io.FileInputStream(mediaFile)).use { inputStream ->
                    val buffer = ByteArray(8192)
                    var bytesRead: Int
                    while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                        outputStream.write(buffer, 0, bytesRead)
                    }
                }
                outputStream.toByteArray()
            }

            val myId = settingsRepository.getDeviceId()
            val newMessage = MessageEntity(
                id = UUID.randomUUID().toString(),
                chatId = peerId,
                senderId = message.senderId,
                text = forwardContext,
                mediaPath = mediaPath,
                type = message.type,
                timestamp = System.currentTimeMillis(),
                isFromMe = true,
                status = MessageStatus.SENDING,
                replyToId = null,
                groupId = null
            )

            messageDao.insertMessage(newMessage)

            val transport = transportManager.selectBestTransport(peerId).firstOrNull()
            if (transport == null) {
                messageDao.updateMessageStatus(newMessage.id, MessageStatus.QUEUED)
                enqueueForwardedMessage(newMessage, peerId)
                return false
            }

            val envelope = MessageEnvelope(
                senderId = myId,
                recipientId = peerId,
                text = forwardContext,
                timestamp = newMessage.timestamp,
                messageType = message.type.name.lowercase()
            )

            val envelopeBytes = serializeMessageEnvelope(envelope)
            val payload = Payload(
                id = newMessage.id,
                senderId = settingsRepository.getDeviceId(),
                timestamp = newMessage.timestamp,
                type = Payload.PayloadType.TEXT,
                data = envelopeBytes
            )

            val sendResult = try {
                transport.sendPayload(peerId, payload)
            } catch (e: Exception) {
                Result.failure(e)
            }

            return if (sendResult.isSuccess) {
                val fileName = "forwarded_${newMessage.id}.${mediaFile.extension}"
                val savedPath = withContext(Dispatchers.IO) {
                    fileManager.saveMedia(fileName, mediaBytes)
                }

                if (savedPath != null) {
                    messageDao.insertMessage(newMessage.copy(mediaPath = savedPath))
                }

                messageDao.updateMessageStatus(newMessage.id, MessageStatus.SENT)
                true
            } else {
                messageDao.updateMessageStatus(newMessage.id, MessageStatus.QUEUED)
                enqueueForwardedMessage(newMessage, peerId)
                false
            }
        } catch (e: java.io.IOException) {
            Logger.e("ChatRepository -> IO error forwarding media", e)
            false
        } catch (e: Exception) {
            Logger.e("ChatRepository -> Failed to forward media context", e)
            false
        }
    }

    private suspend fun updateChatLastMessage(
        peerId: String,
        existingChat: ChatEntity?,
        forwardContext: String
    ) {
        if (existingChat != null) {
            chatDao.insertChat(existingChat.copy(
                lastMessage = forwardContext,
                lastTimestamp = System.currentTimeMillis()
            ))
        } else {
            chatDao.insertChat(ChatEntity(
                peerId = peerId,
                peerName = "${AppConstants.DEFAULT_PEER_NAME_PREFIX}${peerId.take(4)}",
                lastMessage = forwardContext,
                lastTimestamp = System.currentTimeMillis()
            ))
        }
    }

    private fun buildForwardContext(original: MessageEntity): String {
        val timestamp = Instant.ofEpochMilli(original.timestamp)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.getDefault()))
        val unknown = stringProvider.getString(R.string.forward_context_unknown)

        return when (original.type) {
            MessageType.TEXT -> {
                val preview = original.text?.take(100) ?: ""
                stringProvider.getString(R.string.forward_context_text, timestamp, preview)
            }
            MessageType.IMAGE -> stringProvider.getString(R.string.forward_context_image, timestamp)
            MessageType.VIDEO -> stringProvider.getString(R.string.forward_context_video, timestamp)
            MessageType.AUDIO -> stringProvider.getString(R.string.forward_context_audio, timestamp)
            MessageType.FILE -> stringProvider.getString(R.string.forward_context_file, original.text ?: unknown, timestamp)
            MessageType.DOCUMENT -> stringProvider.getString(R.string.forward_context_document, timestamp)
            MessageType.ARCHIVE -> stringProvider.getString(R.string.forward_context_archive, original.text ?: unknown, timestamp)
            MessageType.APK -> stringProvider.getString(R.string.forward_context_apk, original.text ?: unknown, timestamp)
        }
    }

    // ==================== Reactions ====================

    override suspend fun addReaction(messageId: String, reaction: String?): Result<Unit> {
        return reactionRepository.addReaction(messageId, reaction)
    }

    // ==================== Incoming Payload Handling ====================

    override suspend fun handleIncomingPayload(peerId: String, payload: Payload) {
        if (payload.id in processedPayloadIds) {
            Logger.d("ChatRepository -> Dropping duplicate payload ${payload.id}", tag = "ChatRepository")
            return
        }
        // The dedupe id is only recorded AFTER successful processing. A handler
        // that fails (e.g. a FILE that could not be saved) must leave the id
        // unrecorded so the sender's redelivery is actually retried — burning
        // the id up-front would drop the message permanently whenever the
        // first attempt failed.
        val handled = try {
            when (payload.type) {
                Payload.PayloadType.SYSTEM_CONTROL -> handleSystemCommand(peerId, payload)
                Payload.PayloadType.DELETE_REQUEST -> handleDeleteRequest(peerId, payload)
                Payload.PayloadType.REACTION -> handleReaction(peerId, payload)
                Payload.PayloadType.TEXT -> handlePlaintextMessage(peerId, payload)
                Payload.PayloadType.HANDSHAKE -> handleHandshake(peerId, payload)
                Payload.PayloadType.AVATAR_REQUEST -> handleAvatarRequest(peerId, payload)
                Payload.PayloadType.AVATAR_RESPONSE -> handleAvatarResponse(peerId, payload)
                Payload.PayloadType.FILE, Payload.PayloadType.VIDEO -> handleFilePayload(peerId, payload)
                else -> {
                    Logger.w("ChatRepository -> Unhandled payload type: ${payload.type} from $peerId")
                    true
                }
            }
        } catch (e: Exception) {
            Logger.e("ChatRepository -> Failed to handle payload ${payload.id} from $peerId", e, "ChatRepository")
            false
        }
        if (handled) {
            processedPayloadIds.add(payload.id)
        }
    }

    private suspend fun handleSystemCommand(peerId: String, payload: Payload): Boolean {
        val command = String(payload.data)
        if (command.startsWith("ACK_")) {
            val messageId = command.removePrefix("ACK_")
            messageDao.updateMessageStatus(messageId, MessageStatus.DELIVERED)
        }
        return true
    }

    private suspend fun handleDeleteRequest(peerId: String, payload: Payload): Boolean {
        // A remote delete-for-everyone is authorized only when the target message
        // belongs to the requesting peer's chat AND the request's deletedBy
        // matches the message's original sender. Without both checks any peer
        // that learns a message id could delete it for everyone.
        val req = Json.decodeFromString<DeleteRequest>(String(payload.data))
        val message = messageDao.getMessageById(req.messageId)
        if (message == null) {
            Logger.w(
                "ChatRepository -> Delete request for unknown message ${req.messageId} from $peerId; ignoring",
                tag = "ChatRepository"
            )
            return true
        }
        if (message.chatId != peerId || message.senderId != req.deletedBy) {
            Logger.w(
                "ChatRepository -> Rejecting unauthorized delete-for-everyone for ${req.messageId} from $peerId " +
                    "(message chat=${message.chatId}, sender=${message.senderId}, deletedBy=${req.deletedBy})",
                tag = "ChatRepository"
            )
            return true
        }
        messageDao.markAsDeletedForEveryone(req.messageId, req.deletedAt, req.deletedBy)
        return true
    }

    private suspend fun handleReaction(peerId: String, payload: Payload): Boolean {
        val update = Json.decodeFromString<ReactionUpdate>(String(payload.data))
        messageDao.updateReaction(update.messageId, update.reaction)
        return true
    }

    private suspend fun handlePlaintextMessage(peerId: String, payload: Payload): Boolean {
        try {
            val envelopeData: ByteArray = if (payload.isEncrypted && messageCipher != null) {
                try {
                    messageCipher.decrypt(payload.data)
                } catch (e: CryptoDecryptionException) {
                    Logger.e(
                        "Decryption failed for incoming payload ${payload.id} from $peerId; storing visible placeholder instead of silently re-parsing ciphertext as envelope. " +
                            "This usually means the sender's keyset is out of sync with ours (e.g. cold-restart keyset regen).",
                        e,
                        tag = "ChatRepository"
                    )
                    val placeholder = context.getString(R.string.error_decryption_failed)
                    val saveResult = saveIncomingMessage(
                        peerId = peerId,
                        senderId = payload.senderId,
                        text = placeholder,
                        mediaPath = null,
                        type = MessageType.TEXT,
                        timestamp = payload.timestamp,
                        messageId = payload.id
                    )
                    if (saveResult.isSuccess) {
                        Logger.w("Stored decryption-failed placeholder for ${payload.id}; skipping ACK")
                    }
                    return saveResult.isSuccess
                }
            } else {
                payload.data
            }

            val envelope = deserializeMessageEnvelope(envelopeData)
            val text = envelope.text

            val saveResult = saveIncomingMessage(
                peerId = peerId,
                senderId = payload.senderId,
                text = text,
                mediaPath = null,
                type = MessageType.TEXT,
                timestamp = payload.timestamp,
                messageId = payload.id
            )

            if (saveResult.isSuccess) {
                sendSystemCommand(payload.senderId, "ACK_${payload.id}")
                    .onFailure { Logger.w("ChatRepository -> Failed to send ACK for ${payload.id}: ${it.message}") }
            } else {
                Logger.e("Failed to save incoming message from $peerId", tag = "ChatRepository")
            }
            return saveResult.isSuccess
        } catch (e: Exception) {
            Logger.e("Failed to process plaintext message from $peerId", e, "ChatRepository")
            val placeholderResult = saveIncomingMessage(
                peerId = peerId,
                senderId = payload.senderId,
                text = context.getString(R.string.error_message_processing_failed),
                mediaPath = null,
                type = MessageType.TEXT,
                timestamp = payload.timestamp,
                messageId = "processing_failed_${UUID.randomUUID()}"
            )
            return placeholderResult.isSuccess
        }
    }

    private suspend fun handleHandshake(peerId: String, payload: Payload): Boolean {
        // The chat row must be keyed on the TRANSPORT peer id — the same key the
        // text/file save paths, the pending queue and the UI use. Keying on
        // the wire sender id instead would split one conversation into two
        // rows (and strand the handshake-triggered pending retry, which looks
        // entries up by the peer id they were queued under).
        return try {
            val rawData = String(payload.data)
            val handshake = if (rawData.startsWith("{")) {
                Json.decodeFromString<Handshake>(rawData)
            } else {
                Handshake(name = rawData.removePrefix("HELO_"))
            }
            val cleanName = parseName(handshake.name)
            val preservedUnread = chatDao.getChatById(peerId)?.unreadCount ?: 0
            chatDao.insertChat(
                ChatEntity(peerId, cleanName, "Connected", payload.timestamp)
                    .copy(unreadCount = preservedUnread)
            )

            scope.launch {
                try {
                    retryPendingMessages(peerId)
                } catch (e: Exception) {
                    Logger.e("Failed to retry pending messages for $peerId", e, "ChatRepository")
                }
            }
            true
        } catch (e: Exception) {
            Logger.e("Failed to process handshake from $peerId", e, "ChatRepository")
            false
        }
    }

    private suspend fun handleAvatarRequest(peerId: String, payload: Payload): Boolean {
        Logger.d("ChatRepository -> Avatar request received from $peerId (handled by LanTransport)")
        return true
    }

    private suspend fun handleAvatarResponse(peerId: String, payload: Payload): Boolean {
        Logger.d("ChatRepository -> Avatar response received from $peerId (handled by LanTransport)")
        return true
    }

    private suspend fun handleFilePayload(peerId: String, payload: Payload): Boolean {
        try {
            val fileBytes = payload.data
            // The V5 metadata block carries the real media type; the wire type is only
            // a coarse FILE/VIDEO hint, so metadata wins. An unknown value (or
            // TEXT, which a FILE payload must never map back to) falls back to
            // the wire-type chain.
            val metadataType = payload.mediaType
                ?.let { name -> runCatching { MessageType.valueOf(name) }.getOrNull() }
                ?.takeIf { it != MessageType.TEXT }
            val messageType = metadataType ?: when (payload.type) {
                Payload.PayloadType.VIDEO -> MessageType.VIDEO
                else -> MessageType.FILE
            }

            // Extension: the sender's original file name first, then per-type defaults.
            val originalExt = payload.fileName
                ?.substringAfterLast('.', "")
                ?.lowercase()
                ?.takeIf { it.isNotBlank() && it.length <= 8 && it.all { c -> c.isLetterOrDigit() } }
            val extension = originalExt ?: when (messageType) {
                MessageType.VIDEO -> "mp4" // Default to mp4 for videos
                MessageType.IMAGE -> "jpg" // Default to jpg for images
                else -> "bin" // Default to bin for generic files
            }

            // Store under a unique name that still embeds the sender's original
            // name so exports show it; unsafe characters are stripped here and
            // again by FileManagerImpl.sanitizeFileName on write.
            val safeOriginalName = payload.fileName
                ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
                ?.trim('.', '_')
                ?.takeIf { it.isNotBlank() }
            val fileName = when {
                safeOriginalName != null && safeOriginalName.contains('.') ->
                    "received_${payload.id}_$safeOriginalName"
                safeOriginalName != null ->
                    "received_${payload.id}_$safeOriginalName.$extension"
                else ->
                    "received_${payload.id}.$extension"
            }
            val savedPath = fileManager.saveMedia(fileName, fileBytes)

            if (savedPath == null) {
                Logger.e("ChatRepository -> Failed to save received file from $peerId")
                return false
            }

            Logger.d("ChatRepository -> File saved successfully: $savedPath (${fileBytes.size} bytes)")

            // Create message in database
            val message = MessageEntity(
                id = payload.id,
                chatId = peerId,
                senderId = payload.senderId,
                text = null,
                mediaPath = savedPath,
                type = messageType,
                timestamp = payload.timestamp,
                isFromMe = false,
                status = MessageStatus.SENT
            )

            // Save message to database — same unread-badge treatment as text:
            // carry the existing count over INSERT OR REPLACE, then bump it.
            val existingChat = chatDao.getChatById(peerId)
            val finalName = if (existingChat != null) parseName(existingChat.peerName) else "${AppConstants.DEFAULT_PEER_NAME_PREFIX}${peerId.take(4)}"
            transactionRunner.run {
                val preservedUnread = chatDao.getChatById(peerId)?.unreadCount ?: 0
                chatDao.insertChat(
                    ChatEntity(peerId, finalName, "[${messageType.name}]", payload.timestamp)
                        .copy(unreadCount = preservedUnread)
                )
                messageDao.insertMessage(message)
                chatDao.incrementUnreadCount(peerId)
            }

            // Send notification
            if (settingsRepository.notificationsEnabled.first()) {
                val playSound = settingsRepository.notificationSound.first()
                val vibrate = settingsRepository.notificationVibrate.first()
                notificationHelper.showMessageNotification(finalName, message, playSound, vibrate)
            }

            // Send ACK to sender
            sendSystemCommand(payload.senderId, "ACK_${payload.id}")
                .onFailure { Logger.w("ChatRepository -> Failed to send ACK for ${payload.id}: ${it.message}") }

            Logger.d("ChatRepository -> File payload processed successfully from $peerId")
            return true
        } catch (e: Exception) {
            Logger.e("ChatRepository -> Failed to handle file payload from $peerId", e)
            return false
        }
    }

    override suspend fun sendSystemCommand(peerId: String, command: String): Result<Unit> {
        val myId = settingsRepository.getDeviceId()
        val payload = Payload(
            senderId = myId,
            type = Payload.PayloadType.SYSTEM_CONTROL,
            data = command.toByteArray()
        )
        val transport = transportManager.selectBestTransport(peerId).firstOrNull()
            ?: return Result.failure(Exception("No available transport for peer: $peerId"))
        return transport.sendPayload(peerId, payload)
    }

    override suspend fun retryPendingMessages(peerId: String): Result<Unit> {
        return pendingMessageRepository.retryPendingMessages(peerId)
    }

    /**
     * P0-08: Re-sends the original content of a failed message identified by
     * [messageId]. Reads the persisted message row (never live UI input),
     * ensures a pending-queue entry exists (some failure paths don't create
     * one) and delegates to the single-attempt manual retry.
     */
    suspend fun retryFailedMessage(messageId: String, peerName: String): Result<Unit> {
        val message = messageDao.getMessageById(messageId)
            ?: return Result.failure(Exception("Message not found"))
        if (!message.isFromMe ||
            (message.status != MessageStatus.FAILED && message.status != MessageStatus.SENDING)
        ) {
            return Result.failure(Exception("Message is not in a failed state"))
        }
        if (pendingMessageDao.getById(messageId) == null) {
            pendingMessageDao.insert(
                com.p2p.meshify.core.data.local.entity.PendingMessageEntity(
                    id = message.id,
                    recipientId = message.chatId,
                    recipientName = parseName(peerName),
                    content = message.text ?: "[Media]",
                    type = message.type,
                    timestamp = message.timestamp
                )
            )
        }
        val result = pendingMessageRepository.retrySingleMessage(messageId)
        if (result.isFailure) {
            // Failed replay must leave an honest FAILED state so Retry stays available
            messageDao.updateMessageStatus(messageId, MessageStatus.FAILED)
        }
        return result
    }

    private suspend fun saveIncomingMessage(
        peerId: String,
        // The wire sender id (the sender's stable device UUID) — NOT the transport
        // peer id — is the message's sender. Delete/reaction authorization and
        // the "who sent this" bookkeeping compare against it.
        senderId: String,
        text: String?,
        mediaPath: String?,
        type: MessageType,
        timestamp: Long,
        messageId: String
    ): Result<Unit> {
        return try {
            val existingChat = chatDao.getChatById(peerId)
            val finalName = if (existingChat != null) parseName(existingChat.peerName) else "${AppConstants.DEFAULT_PEER_NAME_PREFIX}${peerId.take(4)}"
            val message = MessageEntity(
                id = messageId,
                chatId = peerId,
                senderId = senderId,
                text = text,
                mediaPath = mediaPath,
                type = type,
                timestamp = timestamp,
                isFromMe = false,
                status = MessageStatus.SENT
            )
            // Chat preview + message row must land together or not at all.
            // insertChat is INSERT OR REPLACE and would zero unreadCount (the
            // entity default), so carry the existing count over the replace,
            // then bump it — an incoming message means one more unread.
            transactionRunner.run {
                val preservedUnread = chatDao.getChatById(peerId)?.unreadCount ?: 0
                chatDao.insertChat(
                    ChatEntity(peerId, finalName, text ?: "[Media]", timestamp)
                        .copy(unreadCount = preservedUnread)
                )
                messageDao.insertMessage(message)
                chatDao.incrementUnreadCount(peerId)
            }
            if (settingsRepository.notificationsEnabled.first()) {
                val playSound = settingsRepository.notificationSound.first()
                val vibrate = settingsRepository.notificationVibrate.first()
                notificationHelper.showMessageNotification(finalName, message, playSound, vibrate)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Logger.e("ChatRepository -> Failed to save incoming message", e)
            Result.failure(e)
        }
    }

    private suspend fun sendPlaintextPayload(
        displayText: String,
        peerId: String,
        peerName: String,
        envelopeData: ByteArray,
        replyToId: String?,
        forceUnencrypted: Boolean = false
    ): Result<Unit> {
        val messageId = UUID.randomUUID().toString()
        val myId = settingsRepository.getDeviceId()
        val timestamp = System.currentTimeMillis()
        val cleanName = parseName(peerName)

        val message = MessageEntity(
            id = messageId,
            chatId = peerId,
            senderId = myId,
            text = displayText,
            mediaPath = null,
            type = MessageType.TEXT,
            timestamp = timestamp,
            isFromMe = true,
            status = MessageStatus.QUEUED,
            replyToId = replyToId
        )

        // encryptOrRollback inserts a placeholder chat+message row, attempts
        // encryption outside any transaction (may wait up to 4s for the peer key),
        // then on failure deletes the message row and either deletes the chat row
        // (new peer) or restores the prior chat row (existing peer). A crash between
        // the insert and the rollback leaves both rows orphaned.
        val txResult = encryptOrRollback(
            peerId = peerId,
            cleanName = cleanName,
            message = message,
            envelopeData = envelopeData,
            forceUnencrypted = forceUnencrypted
        )
        val payloadData: ByteArray = txResult.getOrElse { return Result.failure(it) }

        val isOnline = transportManager.getAllTransports().any { it.onlinePeers.value.contains(peerId) }

        if (!isOnline) {
            pendingMessageDao.insert(
                com.p2p.meshify.core.data.local.entity.PendingMessageEntity(
                    id = messageId,
                    recipientId = peerId,
                    recipientName = cleanName,
                    content = message.text ?: "[Message]",
                    type = MessageType.TEXT,
                    encryptedPayload = payloadData
                )
            )
            return Result.success(Unit)
        }

        val payload = Payload(
            id = messageId,
            senderId = myId,
            timestamp = timestamp,
            type = Payload.PayloadType.TEXT,
            data = payloadData,
            isEncrypted = messageCipher != null && !forceUnencrypted
        )

        return try {
            messageDao.updateMessageStatus(messageId, MessageStatus.SENDING)
            val transports = transportManager.selectBestTransport(peerId)
            if (transports.isEmpty()) {
                // The row was just moved to SENDING. Without an explicit FAILED transition
                // and a pending-queue entry it would sit in SENDING forever and
                // the retry path would never pick it up.
                messageDao.updateMessageStatus(messageId, MessageStatus.FAILED)
                pendingMessageDao.insert(
                    com.p2p.meshify.core.data.local.entity.PendingMessageEntity(
                        id = messageId,
                        recipientId = peerId,
                        recipientName = cleanName,
                        content = message.text ?: "[Message]",
                        type = MessageType.TEXT,
                        encryptedPayload = payloadData
                    )
                )
                Result.failure(Exception("No available transport"))
            } else {
                val results = transports.map { transport ->
                    runCatching {
                        withTimeout(30000L) {
                            transport.sendPayload(peerId, payload)
                        }
                    }
                }

                val firstSuccess = results.find { it.getOrNull()?.isSuccess ?: false }
                if (firstSuccess != null) {
                    messageDao.updateMessageStatus(messageId, MessageStatus.SENT)
                    Result.success(Unit)
                } else {
                    messageDao.updateMessageStatus(messageId, MessageStatus.FAILED)
                    pendingMessageDao.insert(
                        com.p2p.meshify.core.data.local.entity.PendingMessageEntity(
                            id = messageId,
                            recipientId = peerId,
                            recipientName = cleanName,
                            content = message.text ?: "[Message]",
                            type = MessageType.TEXT,
                            encryptedPayload = payloadData
                        )
                    )
                    Result.failure(Exception("All transports failed"))
                }
            }
        } catch (e: Exception) {
            messageDao.updateMessageStatus(messageId, MessageStatus.FAILED)
            Logger.e("ChatRepository -> Exception sending plaintext message", e)
            Result.failure(e)
        }
    }

    private fun parseName(raw: String): String = PeerNameParser.parseName(raw)

    /**
     * Insert placeholder message + chat row, attempt encryption, then either:
     * - return `Result.success(ciphertext)` so the caller sends, or
     * - roll back the placeholder rows and return `Result.failure(typedException)` so
     *   the caller surfaces the error to the UI.
     *
     * The insert runs in its own transaction; encryption runs OUTSIDE it (bounded at
     * 4s by the peer-key wait) so the DB writer lock is never held during the network
     * wait; rollback — if encryption fails — runs in a second transaction and restores
     * the chat row exactly (deleted if new peer, restored from the prior snapshot if
     * already existed). A crash or cancellation between the insert and the rollback can
     * leave the placeholder rows orphaned (no durable protection without holding a
     * single DB connection across the encrypt window).
     */
    private suspend fun encryptOrRollback(
        peerId: String,
        cleanName: String,
        message: MessageEntity,
        envelopeData: ByteArray,
        forceUnencrypted: Boolean = false
    ): Result<ByteArray> {
        // Capture the chat row before our insert so a failed encryption can
        // restore the conversation list exactly: new peers have their chat row
        // deleted; existing chats have their prior preview/timestamp restored.
        val priorChat = chatDao.getChatById(peerId)

        // Insert placeholder chat + message row (fast, no network wait).
        transactionRunner.run {
            chatDao.insertChat(ChatEntity(peerId, cleanName, message.text, message.timestamp))
            messageDao.insertMessage(message)
        }

        // Phase 2: Encrypt outside transaction (may wait for peer key up to 4s)
        return try {
            val payloadBytes = when {
                messageCipher != null && !forceUnencrypted -> {
                    when (val encryptResult = messageCipher.encryptFor(peerId, envelopeData)) {
                        is EncryptResult.Success -> encryptResult.ciphertext
                        EncryptResult.PeerDoesNotSupportEncryption -> throw PeerUnsupportedEncryptionException(peerId)
                        EncryptResult.PublicKeyUnavailable -> throw PeerPublicKeyUnavailableException(peerId)
                    }
                }
                else -> envelopeData
            }
            Result.success(payloadBytes)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Never swallow cancellation: a cancelled coroutine must not enter a
            // DB transaction to "roll back"; the caller observes the cancellation.
            throw e
        } catch (e: Exception) {
            // Rollback: delete the placeholder message, then restore the chat
            // row to exactly what it was before the insert — deleted if new,
            // restored with prior preview/timestamp if it already existed.
            // A crash or cancellation between the insert and this rollback
            // can leave both rows orphaned (no durable protection without
            // holding a single DB connection across the encrypt window).
            transactionRunner.run {
                messageDao.deleteMessages(listOf(message.id))
                if (priorChat == null) {
                    chatDao.deleteChatById(peerId)
                } else {
                    chatDao.insertChat(priorChat)
                }
            }
            Result.failure(e)
        }
    }

    // ==================== Cleanup ====================

    override fun close() {
        repositoryJob.cancel()
    }
}
