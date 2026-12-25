package com.p2p.meshify.core.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.common.util.PeerNameParser
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.crypto.CryptoDecryptionException
import com.p2p.meshify.core.crypto.CryptoVerificationException
import com.p2p.meshify.core.crypto.DeviceIdentity
import com.p2p.meshify.core.crypto.EncryptResult
import com.p2p.meshify.core.crypto.KeystoreUnavailableException
import com.p2p.meshify.core.crypto.MessageCipher
import com.p2p.meshify.core.crypto.PeerKeyEvent
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.entity.ChatEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageFailureState
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.util.FileUtils
import com.p2p.meshify.core.util.ForegroundChatState
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.model.AppConstants
import com.p2p.meshify.domain.model.DeleteRequest
import com.p2p.meshify.domain.model.DeleteType
import com.p2p.meshify.domain.model.Handshake
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.OutgoingAttachment
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.model.ReactionUpdate
import com.p2p.meshify.domain.repository.IChatRepository
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.domain.repository.PeerAvatarHash
import com.p2p.meshify.domain.security.model.MessageEnvelope
import com.p2p.meshify.domain.security.model.SecurityEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Stable, non-user-facing reason attached to a rejected-key security event. */
private const val PEER_KEY_CONFLICT_REASON = "peer key conflict"

/** Reason attached when an incoming message fails sender authentication. */
private const val SIGNATURE_VERIFICATION_FAILED_REASON = "signature verification failed"

/** Reason attached when an incoming message cannot be decrypted. */
private const val DECRYPTION_FAILED_REASON = "decryption failed"

/** Reason attached when this device's identity cannot be loaded. */
private const val KEYSTORE_UNAVAILABLE_REASON = "device identity unavailable"

/** Peer avatar hashes are SHA-256 hex digests; anything else is rejected at ingestion. */
private val AVATAR_HASH_REGEX = Regex("^[0-9a-fA-F]{64}$")

private fun isValidAvatarHash(hash: String?): Boolean = hash != null && AVATAR_HASH_REGEX.matches(hash)

/**
 * Reaction values the protocol carries (thumbs up, heart, laugh, surprised,
 * wave). Written as code points so the stored strings stay byte-identical to
 * the chat UI's reaction options without embedding glyphs in this file. Null
 * is not in this set: it means the reaction was removed and is always valid.
 */
private val SUPPORTED_REACTIONS: Set<String> =
    setOf(
        "\uD83D\uDC4D",
        "\u2764\uFE0F",
        "\uD83D\uDE02",
        "\uD83D\uDE2E",
        "\uD83D\uDC4B",
    )

/**
 * ChatRepositoryImpl - Facade pattern for chat operations.
 *
 * This facade delegates to specialized repositories for different operations,
 * and forwards rejected peer keys as security events.
 */
class ChatRepositoryImpl(
    private val context: android.content.Context,
    private val database: MeshifyDatabase,
    private val chatDao: ChatDao,
    private val messageDao: MessageDao,
    private val pendingMessageDao: com.p2p.meshify.core.data.local.dao.PendingMessageDao,
    private val transportManager: TransportManager,
    private val fileManager: IFileManager,
    private val notificationHelper: NotificationHelper,
    private val settingsRepository: ISettingsRepository,
    private val messageCipher: MessageCipher? = null,
    private val transactionRunner: TransactionRunner =
        object : TransactionRunner {
            override suspend fun <T> run(block: suspend () -> T): T = database.withTransaction(block)
        },
    private val deleteUndoWindowMs: Long = AppConfig.ChatUi.DELETE_UNDO_WINDOW_MS,
    private val typingExpiryMs: Long = AppConfig.ChatUi.TYPING_EXPIRY_MS,
    private val peerPublicKeyStore: PeerPublicKeyStore = PeerPublicKeyStore(),
    private val deviceIdentity: DeviceIdentity? = null,
    private val foregroundChatState: ForegroundChatState = ForegroundChatState.shared,
) : IChatRepository,
    Closeable {
    private val _typingPeers = MutableStateFlow<Set<String>>(emptySet())
    private val typingExpiryJobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    /**
     * Message or payload ids currently owned by an in-flight send or retry in
     * this process. Shared with PendingMessageRepository so a handshake-driven
     * retry skips an active send instead of sending the same payload
     * concurrently, and startup recovery does not flip a row while an initial
     * send or retry owns it.
     */
    private val inFlightSendIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    init {
        require(context.applicationContext != null) {
            "Context must be Application Context to prevent memory leaks"
        }
    }

    private val messageRepository: MessageRepository =
        MessageRepository(
            database = database,
            messageDao = messageDao,
            chatDao = chatDao,
            pendingMessageDao = pendingMessageDao,
            transportManager = transportManager,
            fileManager = fileManager,
            settingsRepository = settingsRepository,
        )

    private val chatManagementRepository: ChatManagementRepository =
        ChatManagementRepository(
            context = context,
            chatDao = chatDao,
            messageDao = messageDao,
        )

    private val pendingMessageRepository: PendingMessageRepository =
        PendingMessageRepository(
            pendingMessageDao = pendingMessageDao,
            messageDao = messageDao,
            transportManager = transportManager,
            fileManager = fileManager,
            inFlightIds = inFlightSendIds,
            // With the re-encryptor wired (as it is in production) a stored
            // ciphertext is never replayed on retry: the peer's key may have
            // changed since the message was queued, so the plaintext envelope is
            // re-encrypted with the current key. Null means the key is
            // unavailable and the retry must fail (never silently downgrade to
            // plaintext); an unsupported peer raises its typed exception so the
            // UI can refuse with the localized message.
            textReencryptor = { senderId, recipientId, messageId, envelope ->
                when (
                    val result =
                        messageCipher
                            ?.encryptFor(
                                recipientId = recipientId,
                                senderId = senderId,
                                messageId = messageId,
                                plaintext = envelope,
                            )
                ) {
                    is EncryptResult.Success -> result.ciphertext
                    EncryptResult.PeerDoesNotSupportEncryption -> throw PeerUnsupportedEncryptionException(recipientId)
                    else -> null
                }
            },
        )

    private val messageAttachmentRepository: MessageAttachmentRepository =
        MessageAttachmentRepository(
            messageDao = messageDao,
            fileManager = fileManager,
        )

    private val reactionRepository: ReactionRepository =
        ReactionRepository(
            messageDao = messageDao,
            transportManager = transportManager,
            settingsRepository = settingsRepository,
        )

    private val repositoryJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + repositoryJob)

    // Replay one event so a conflict detected while no chat screen is open is
    // still delivered when a screen subscribes. Consumers scope by peer id.
    // Stateful events (peer key change, Keystore unavailability) rely on this
    // replay plus retained repository state; transient events carry a
    // timestamp and consumers filter out stale replays from earlier screens.
    private val _securityEvents =
        MutableSharedFlow<SecurityEvent>(
            replay = 1,
            extraBufferCapacity = 16,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    override val securityEvents: SharedFlow<SecurityEvent> = _securityEvents.asSharedFlow()

    private val keystoreUnavailableReported = AtomicBoolean(false)

    /** Emits the Keystore unavailability event exactly once per repository instance. */
    private suspend fun reportKeystoreUnavailable() {
        if (keystoreUnavailableReported.compareAndSet(false, true)) {
            _securityEvents.emit(
                SecurityEvent.keystoreUnavailable(
                    reason = KEYSTORE_UNAVAILABLE_REASON,
                ),
            )
        }
    }

    /**
     * Media files whose owning message is soft-deleted but still undoable. The
     * delete-for-everyone path must not remove a shared album file while a peer's
     * undo window is open, so [removeMediaIfUnreferenced] skips these paths.
     */
    private val pendingUndoMediaPaths = ConcurrentHashMap.newKeySet<String>()

    /** One deferred media cleanup per reversible delete, cancelled by an undo. */
    private val pendingMediaCleanups = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    private val _peerAvatarHashes = MutableStateFlow<Map<String, PeerAvatarHash>>(emptyMap())
    override val peerAvatarHashes: StateFlow<Map<String, PeerAvatarHash>> = _peerAvatarHashes.asStateFlow()

    init {
        transportManager
            .getAllEventsFlow()
            .onEach { event ->
                // A lost connection must clear typing so "typing" is never
                // shown for a peer that can no longer send TYPING_OFF.
                when (event) {
                    is TransportEvent.DeviceLost -> {
                        typingExpiryJobs.remove(event.deviceId)?.cancel()
                        _typingPeers.update { it - event.deviceId }
                    }

                    is TransportEvent.ConnectionLost -> {
                        typingExpiryJobs.remove(event.deviceId)?.cancel()
                        _typingPeers.update { it - event.deviceId }
                    }

                    else -> {
                        Unit
                    }
                }
                val discovered = event as? TransportEvent.DeviceDiscovered
                val hash = discovered?.avatarHash?.takeIf { isValidAvatarHash(it) }
                if (hash != null) {
                    _peerAvatarHashes.update { current ->
                        if (discovered.deviceId in current) {
                            current
                        } else {
                            current + (discovered.deviceId to PeerAvatarHash(hash, 1L))
                        }
                    }
                }
            }.launchIn(scope)

        peerPublicKeyStore.keyEvents
            .onEach { event ->
                if (event is PeerKeyEvent.ConflictRejected) {
                    _securityEvents.emit(
                        SecurityEvent.peerKeyChanged(
                            peerId = event.peerId,
                            reason = PEER_KEY_CONFLICT_REASON,
                        ),
                    )
                }
            }.launchIn(scope)

        deviceIdentity
            ?.keystoreUnavailable
            ?.onEach { unavailable ->
                if (unavailable) {
                    reportKeystoreUnavailable()
                }
            }?.launchIn(scope)
    }

    /**
     * A null hash clears the peer's entry: the next handshake from an avatar-less
     * peer is a removal, not an absent value. A non-null hash bumps the revision so
     * StateFlow emits even when the hash itself is unchanged — the avatar file can
     * land after the hash was advertised, and collectors must re-resolve it.
     */
    private fun updatePeerAvatarHash(
        peerId: String,
        hash: String?,
    ) {
        // A malformed peer-supplied hash is never stored or resolved as a file
        // name; it follows the null path and clears any earlier entry.
        val safeHash = hash?.takeIf { isValidAvatarHash(it) }
        if (hash != null && safeHash == null) {
            Logger.w("ChatRepository -> Rejected malformed peer avatar hash from $peerId")
        }
        _peerAvatarHashes.update { current ->
            if (safeHash == null) {
                current - peerId
            } else {
                val revision = (current[peerId]?.revision ?: 0L) + 1L
                current + (peerId to PeerAvatarHash(safeHash, revision))
            }
        }
    }

    // MULTI_PATH delivers a single logical message over both LAN and BLE, so the same
    // payload.id arrives twice; dedupe by id so the unread-count bump and notification
    // side-effects don't fire twice (the DB insert is already idempotent via REPLACE).
    private val processedPayloadIds = ConcurrentHashMap.newKeySet<String>()

    // A rejected frame is not ACKed, so the sender may redeliver it. Report the
    // security event once per payload instead of repeating the same alert.
    private val rejectedSignaturePayloadIds = ConcurrentHashMap.newKeySet<String>()

    // A decryption failure stores its placeholder before reporting, so only a
    // successfully saved placeholder is reported, and only once per payload.
    private val reportedDecryptionPayloadIds = ConcurrentHashMap.newKeySet<String>()

    fun getAllChats(): Flow<List<ChatEntity>> = chatManagementRepository.getAllChats()

    fun searchChats(query: String): Flow<List<ChatEntity>> = chatManagementRepository.searchChats(query)

    fun getMessages(chatId: String): Flow<List<MessageEntity>> = messageRepository.getMessages(chatId)

    fun searchMessagesInChat(
        chatId: String,
        query: String,
    ): Flow<List<MessageEntity>> = messageRepository.searchMessagesInChat(chatId, query)

    fun getMessagesPaged(
        chatId: String,
        limit: Int,
        offset: Int,
    ): Flow<List<MessageEntity>> = messageRepository.getMessagesPaged(chatId, limit, offset)

    suspend fun getMessageAttachments(groupId: String): List<com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity> =
        messageAttachmentRepository.getAttachmentsForMessage(groupId)

    fun observeLatestMessages(
        chatId: String,
        limit: Int,
    ): Flow<List<MessageEntity>> = messageRepository.observeLatestMessages(chatId, limit)

    suspend fun getMessagesBefore(
        chatId: String,
        beforeTimestamp: Long,
        limit: Int,
        beforeId: String = "",
    ): List<MessageEntity> = messageRepository.getMessagesBefore(chatId, beforeTimestamp, limit, beforeId)

    suspend fun getAttachmentsForGroups(groupIds: List<String>): List<com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity> =
        messageRepository.getAttachmentsForGroups(groupIds)

    suspend fun getMessagesByIds(ids: List<String>): List<MessageEntity> = messageRepository.getMessagesByIds(ids)

    override val onlinePeers: Flow<Set<String>> =
        transportManager
            .getAllEventsFlow()
            .map { event ->
                transportManager.getAllTransports().flatMap { it.onlinePeers.value }.toSet()
            }
    override val typingPeers: StateFlow<Set<String>> = _typingPeers.asStateFlow()

    override suspend fun sendTypingStatus(
        peerId: String,
        isTyping: Boolean,
    ): Result<Unit> =
        try {
            val transport =
                transportManager.selectBestTransport(peerId).firstOrNull()
                    ?: return Result.failure(Exception("No available transport"))
            val command = if (isTyping) "TYPING_ON" else "TYPING_OFF"
            // The receiver attributes the payload to payload.senderId, so this
            // must be OUR id — never the peer we are typing to.
            val senderId = settingsRepository.getDeviceId()
            transport.sendPayload(
                peerId,
                Payload(
                    senderId = senderId,
                    type = Payload.PayloadType.SYSTEM_CONTROL,
                    data = command.toByteArray(),
                ),
            )
        } catch (e: Exception) {
            Logger.e("ChatRepository -> Failed to send typing status to $peerId: ${e.message}")
            Result.failure(e)
        }

    // ==================== Message Sending ====================

    override suspend fun sendMessage(
        peerId: String,
        peerName: String,
        text: String,
        replyToId: String?,
    ): Result<Unit> {
        val envelopeBytes = buildTextEnvelope(peerId, text)
        return sendTextPayload(text, peerId, peerName, envelopeBytes, replyToId)
    }

    private suspend fun buildTextEnvelope(
        peerId: String,
        text: String,
    ): ByteArray {
        val myId = settingsRepository.getDeviceId()
        val timestamp = System.currentTimeMillis()
        val envelope =
            MessageEnvelope(
                senderId = myId,
                recipientId = peerId,
                text = text,
                timestamp = timestamp,
                messageType = "text",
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
        progressCallback: ((Int) -> Unit)?,
    ): Result<Unit> =
        messageRepository.sendFileWithProgress(
            messageId = messageId,
            peerId = peerId,
            peerName = peerName,
            file = file,
            fileType = fileType,
            caption = caption,
            replyToId = replyToId,
            progressCallback = progressCallback,
        )

    override suspend fun sendGroupedMessage(
        peerId: String,
        peerName: String,
        caption: String,
        attachments: List<OutgoingAttachment>,
        replyToId: String?,
    ): Result<Unit> {
        if (attachments.isEmpty()) return Result.failure(Exception("No attachments"))

        val messageId: String = UUID.randomUUID().toString()
        val myId = settingsRepository.getDeviceId()
        val timestamp = System.currentTimeMillis()

        // One visible row per send. A single attachment keeps its own type so
        // a lone file renders as a file tile and a lone video as a video; a
        // mixed album keeps the previous IMAGE/VIDEO parent rule.
        val parentType =
            when {
                attachments.size == 1 -> attachments.single().type
                attachments.all { it.type == MessageType.VIDEO } -> MessageType.VIDEO
                attachments.all { it.type == MessageType.FILE } -> MessageType.FILE
                else -> MessageType.IMAGE
            }
        val message =
            MessageEntity(
                id = messageId,
                chatId = peerId,
                senderId = myId,
                text = caption.ifBlank { null },
                mediaPath = null,
                type = parentType,
                timestamp = timestamp,
                isFromMe = true,
                status = MessageStatus.QUEUED,
                replyToId = replyToId,
                groupId = messageId,
                fileName = if (attachments.size == 1) attachments.single().fileName else null,
                fileSizeBytes = if (attachments.size == 1) attachments.single().bytes.size.toLong() else 0L,
                expectedAttachmentCount = attachments.size,
            )

        val cleanName = parseName(peerName)
        // Captured so a failed attachment save can restore the chat row
        // exactly instead of leaving a preview pointing at a phantom send.
        val priorChat = chatDao.getChatById(peerId)
        chatDao.insertChat(ChatEntity(peerId, cleanName, caption.ifBlank { "[Album]" }, timestamp))
        messageDao.insertMessage(message)

        val saveResult = messageAttachmentRepository.saveAttachments(messageId, attachments)
        if (saveResult.isFailure) {
            // No zombie bubble: the parent row and the chat preview written
            // above are rolled back. Attachment files written before the
            // failure are deleted by MessageAttachmentRepository itself.
            messageDao.deleteMessages(listOf(messageId))
            if (priorChat == null) {
                chatDao.deleteChatById(peerId)
            } else {
                chatDao.insertChat(priorChat)
            }
            return Result.failure(saveResult.exceptionOrNull() ?: Exception("Failed to save attachments"))
        }
        val savedAttachments = saveResult.getOrThrow()
        // The parent row mirrors the single attachment's resolved name so a
        // lone file sent without a picker name still shows a real name.
        if (savedAttachments.size == 1 && message.fileName == null) {
            messageDao.insertMessage(message.copy(fileName = savedAttachments.single().fileName))
        }

        // Each attachment rides as its own payload with a distinct payload id
        // (transport dedup is by payload id) sharing groupId = messageId. No
        // per-attachment message rows are created, so the sender sees exactly
        // the one album row created above. An attachment that cannot go out
        // now is queued on its pending row with the full wire metadata; the
        // parent stays QUEUED until the queue drains.
        val isOnline = transportManager.getAllTransports().any { it.onlinePeers.value.contains(peerId) }
        var allSent = true
        savedAttachments.forEachIndexed { index, saved ->
            val outgoing = attachments[index]
            val payloadId = UUID.randomUUID().toString()
            val payload =
                Payload(
                    id = payloadId,
                    senderId = myId,
                    timestamp = timestamp,
                    type = if (outgoing.type == MessageType.VIDEO) Payload.PayloadType.VIDEO else Payload.PayloadType.FILE,
                    data = outgoing.bytes,
                    mediaType = outgoing.type.name,
                    fileName = saved.fileName,
                    groupId = messageId,
                    caption = caption.ifBlank { null },
                    attachmentIndex = index,
                    attachmentCount = attachments.size,
                    replyToId = replyToId,
                )
            val transport = if (isOnline) transportManager.selectBestTransport(peerId).firstOrNull() else null
            val sent =
                transport != null &&
                    try {
                        withTimeout(AppConfig.FILE_SEND_TIMEOUT_MS) { transport.sendPayload(peerId, payload) }.isSuccess
                    } catch (e: Exception) {
                        Logger.w("ChatRepository -> Album attachment $index send timed out or failed: ${e.message}")
                        false
                    }
            if (!sent) {
                allSent = false
                pendingMessageDao.insert(
                    com.p2p.meshify.core.data.local.entity.PendingMessageEntity(
                        id = payloadId,
                        recipientId = peerId,
                        recipientName = cleanName,
                        content = caption.ifBlank { saved.fileName ?: "[Album]" },
                        type = outgoing.type,
                        timestamp = timestamp + index,
                        groupId = messageId,
                        fileName = saved.fileName,
                        caption = caption.ifBlank { null },
                        attachmentIndex = index,
                        mediaPath = saved.filePath,
                        expectedAttachmentCount = attachments.size,
                    ),
                )
                Logger.w("ChatRepository -> Album attachment $index queued for ${saved.fileName}")
            }
        }
        return if (allSent) {
            messageDao.updateMessageStatus(messageId, MessageStatus.SENT)
            Result.success(Unit)
        } else {
            // Rows are durably queued; the parent reads QUEUED until the
            // pending retry delivers the last attachment.
            Result.success(Unit)
        }
    }

    // ==================== Chat Management ====================

    override suspend fun deleteMessage(
        messageId: String,
        deleteType: DeleteType,
    ): Result<Unit> {
        val message =
            messageDao.getMessageById(messageId)
                ?: return Result.failure(Exception("Message not found"))

        return try {
            if (deleteType == DeleteType.DELETE_FOR_ME) {
                // Reversible: hide the row now and keep its media file until the
                // undo window closes. The repository owns the timer so the cleanup
                // is not tied to a Snackbar that can be replaced or cancelled.
                messageDao.markAsDeletedForMe(messageId)
                val undoPaths =
                    (listOfNotNull(message.mediaPath) + attachmentPathsFor(message)).distinct()
                if (undoPaths.isNotEmpty()) {
                    pendingUndoMediaPaths.addAll(undoPaths)
                    pendingMediaCleanups[messageId]?.cancel()
                    pendingMediaCleanups[messageId] =
                        scope.launch {
                            delay(deleteUndoWindowMs)
                            pendingUndoMediaPaths.removeAll(undoPaths.toSet())
                            val current = messageDao.getMessageById(messageId)
                            if (current?.isDeletedForMe == true) removeMediaIfUnreferenced(current)
                            pendingMediaCleanups.remove(messageId)
                        }
                }
                Result.success(Unit)
            } else {
                // Send the delete request first, mark locally only after success.
                // This prevents the UI from showing the message as deleted while
                // the peer still has it (e.g. transport failure or no network).
                val request = DeleteRequest(messageId, deleteType, message.senderId)
                val payload =
                    Payload(
                        senderId = message.senderId,
                        type = Payload.PayloadType.DELETE_REQUEST,
                        data = Json.encodeToString(request).toByteArray(),
                    )
                val transport =
                    transportManager.selectBestTransport(message.chatId).firstOrNull()
                        ?: return Result.failure(Exception("No available transport"))
                val sendResult = transport.sendPayload(message.chatId, payload)
                if (sendResult.isFailure) {
                    // The peer still has the message: keep the local row and its
                    // media intact and surface the failure so the user can retry.
                    Logger.w(
                        "ChatRepository -> DELETE_FOR_EVERYONE send failed for $messageId; keeping the local message: " +
                            sendResult.exceptionOrNull()?.message,
                        tag = "ChatRepository",
                    )
                    sendResult
                } else {
                    // Mark locally only after the send succeeded
                    messageDao.markAsDeletedForEveryone(messageId, System.currentTimeMillis(), message.senderId)
                    removeMediaIfUnreferenced(message)
                    Result.success(Unit)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e("ChatRepository -> Failed to delete message: $messageId", e)
            Result.failure(e)
        }
    }

    override suspend fun restoreMessages(messageIds: Set<String>): Result<Int> =
        try {
            // Cancelling the cleanup also releases the media-path protection, so
            // a restored row always keeps its file.
            messageIds.forEach { id ->
                pendingMediaCleanups.remove(id)?.cancel()
            }
            val restored = messageDao.restoreForMe(messageIds)
            val restoredPaths =
                messageDao
                    .getMessagesByIds(messageIds.toList())
                    .filter { !it.isDeletedForMe }
                    .flatMap { restoredMessage ->
                        listOfNotNull(restoredMessage.mediaPath) + attachmentPathsFor(restoredMessage)
                    }.toSet()
            pendingUndoMediaPaths.removeAll(restoredPaths)
            Result.success(restored)
        } catch (e: Exception) {
            Logger.e("ChatRepository -> Failed to restore messages: ${e.message}")
            Result.failure(e)
        }

    /**
     * Deleting a message must also remove its media file from disk — but only
     * while no still-visible row references it, because forwarded and album
     * copies share one stored file. Never throws: media cleanup failure must
     * not fail the user-visible delete.
     */
    /** Stored file paths of a message's album attachments (empty for singles). */
    private suspend fun attachmentPathsFor(message: MessageEntity): List<String> =
        messageDao.getAttachmentsForMessage(message.groupId ?: message.id).map { it.filePath }

    private suspend fun removeMediaIfUnreferenced(message: MessageEntity) {
        try {
            val paths =
                (listOfNotNull(message.mediaPath) + attachmentPathsFor(message)).distinct()
            paths.forEach { path ->
                // A still-undoable delete owns this path even though its row is
                // invisible to the counts; a shared album file must survive.
                if (path in pendingUndoMediaPaths) return@forEach
                if (messageDao.countByMediaPath(path) > 0) return@forEach
                if (messageDao.countVisibleAttachmentsByFilePath(path) > 0) return@forEach
                if (File(path).delete()) {
                    Logger.d("ChatRepository -> Removed media file for deleted message ${message.id}", tag = "ChatRepository")
                } else {
                    Logger.w("ChatRepository -> Media file already absent: $path", tag = "ChatRepository")
                }
            }
            // The parent is permanently deleted (delete-for-everyone, or the
            // undo window expired): its attachment rows go with it so no
            // orphan rows survive the files.
            messageDao.deleteAttachmentsForMessages(listOf(message.groupId ?: message.id))
        } catch (e: Exception) {
            Logger.w("ChatRepository -> Could not remove media file for ${message.id}: ${e.message}", tag = "ChatRepository")
        }
    }

    override suspend fun deleteChat(peerId: String) {
        try {
            val messages = messageDao.getMessagesByChatId(peerId)
            val paths =
                messages
                    .flatMap { listOfNotNull(it.mediaPath) + attachmentPathsFor(it) }
                    .distinct()
            val groupIds = messages.map { it.groupId ?: it.id }.distinct()
            if (groupIds.isNotEmpty()) {
                messageDao.deleteAttachmentsForMessages(groupIds)
            }
            chatManagementRepository.deleteChat(peerId)
            paths.forEach { path ->
                if (path in pendingUndoMediaPaths) return@forEach
                if (messageDao.countByMediaPath(path) == 0 &&
                    messageDao.countVisibleAttachmentsByFilePath(path) == 0
                ) {
                    File(path).delete()
                }
            }
        } catch (e: Exception) {
            Logger.e("ChatRepository -> Failed to delete chat $peerId", e)
            throw e
        }
    }

    override suspend fun markChatAsRead(peerId: String) {
        chatManagementRepository.markChatAsRead(peerId)
    }

    /** Mark a cancelled upload's row FAILED so it is not stuck in SENDING. */
    suspend fun markMessageFailed(messageId: String): Result<Unit> =
        try {
            messageDao.updateMessageStatus(messageId, MessageStatus.FAILED)
            Result.success(Unit)
        } catch (e: Exception) {
            Logger.e("ChatRepository -> Failed to mark upload $messageId as failed: ${e.message}")
            Result.failure(e)
        }

    // ==================== Reactions ====================

    override suspend fun addReaction(
        messageId: String,
        reaction: String?,
    ): Result<Unit> = reactionRepository.addReaction(messageId, reaction)

    // ==================== Incoming Payload Handling ====================

    override suspend fun handleIncomingPayload(
        peerId: String,
        payload: Payload,
    ) {
        if (payload.id in processedPayloadIds) {
            Logger.d("ChatRepository -> Dropping duplicate payload ${payload.id}", tag = "ChatRepository")
            return
        }
        // The dedupe id is only recorded AFTER successful processing. A handler
        // that fails (e.g. a FILE that could not be saved) must leave the id
        // unrecorded so the sender's redelivery is actually retried — burning
        // the id up-front would drop the message permanently whenever the
        // first attempt failed.
        val handled =
            try {
                when (payload.type) {
                    Payload.PayloadType.SYSTEM_CONTROL -> {
                        handleSystemCommand(peerId, payload)
                    }

                    Payload.PayloadType.DELETE_REQUEST -> {
                        handleDeleteRequest(peerId, payload)
                    }

                    Payload.PayloadType.REACTION -> {
                        handleReaction(peerId, payload)
                    }

                    Payload.PayloadType.TEXT -> {
                        handleTextMessage(peerId, payload)
                    }

                    Payload.PayloadType.HANDSHAKE -> {
                        handleHandshake(peerId, payload)
                    }

                    Payload.PayloadType.AVATAR_REQUEST -> {
                        handleAvatarRequest(peerId, payload)
                    }

                    Payload.PayloadType.AVATAR_RESPONSE -> {
                        handleAvatarResponse(peerId, payload)
                    }

                    Payload.PayloadType.FILE, Payload.PayloadType.VIDEO -> {
                        handleFilePayload(peerId, payload)
                    }

                    else -> {
                        Logger.w("ChatRepository -> Unhandled payload type: ${payload.type} from $peerId")
                        true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e("ChatRepository -> Failed to handle payload ${payload.id} from $peerId", e, "ChatRepository")
                false
            }
        if (handled) {
            processedPayloadIds.add(payload.id)
        }
    }

    private suspend fun handleSystemCommand(
        peerId: String,
        payload: Payload,
    ): Boolean {
        val command = String(payload.data)
        if (command.startsWith("ACK_")) {
            val messageId = command.removePrefix("ACK_")
            messageDao.updateMessageStatus(messageId, MessageStatus.DELIVERED)
        } else if (command == "TYPING_ON") {
            _typingPeers.update { it + peerId }
            // The sender may die before TYPING_OFF arrives; expire the hint so
            // "typing" cannot stick for the rest of the session.
            typingExpiryJobs[peerId]?.cancel()
            typingExpiryJobs[peerId] =
                scope.launch {
                    val ownJob = coroutineContext[kotlinx.coroutines.Job]
                    delay(typingExpiryMs)
                    // Only the newest ON may clear the peer; an older timer that
                    // finished just as a new one was added must not clobber it.
                    if (ownJob != null && typingExpiryJobs[peerId] == ownJob) {
                        _typingPeers.update { it - peerId }
                        typingExpiryJobs.remove(peerId, ownJob)
                    }
                }
        } else if (command == "TYPING_OFF") {
            typingExpiryJobs.remove(peerId)?.cancel()
            _typingPeers.update { it - peerId }
        }
        return true
    }

    private suspend fun handleDeleteRequest(
        peerId: String,
        payload: Payload,
    ): Boolean {
        // A remote delete-for-everyone is authorized only when the target message
        // belongs to the requesting peer's chat AND the request's deletedBy
        // matches the message's original sender. Without both checks any peer
        // that learns a message id could delete it for everyone.
        val req = Json.decodeFromString<DeleteRequest>(String(payload.data))
        val message = messageDao.getMessageById(req.messageId)
        if (message == null) {
            Logger.w(
                "ChatRepository -> Delete request for unknown message ${req.messageId} from $peerId; ignoring",
                tag = "ChatRepository",
            )
            return true
        }
        if (message.chatId != peerId || message.senderId != req.deletedBy) {
            Logger.w(
                "ChatRepository -> Rejecting unauthorized delete-for-everyone for ${req.messageId} from $peerId " +
                    "(message chat=${message.chatId}, sender=${message.senderId}, deletedBy=${req.deletedBy})",
                tag = "ChatRepository",
            )
            return true
        }
        messageDao.markAsDeletedForEveryone(req.messageId, req.deletedAt, req.deletedBy)
        // Same media cleanup as the local delete-for-everyone path: a deleted
        // album's files and attachment rows must not stay on disk invisibly.
        removeMediaIfUnreferenced(message)
        return true
    }

    private suspend fun handleReaction(
        peerId: String,
        payload: Payload,
    ): Boolean {
        // A reaction is applied only when it is provably about this chat: the
        // claimed sender must match the wire sender, the target message must
        // exist and belong to the requesting peer's chat, and the value must
        // be one the protocol carries. Anything else is ignored (handled, so
        // the payload id is not retried) exactly like an unauthorized delete.
        val update = Json.decodeFromString<ReactionUpdate>(String(payload.data))
        if (update.reaction != null && update.reaction !in SUPPORTED_REACTIONS) {
            Logger.w(
                "ChatRepository -> Rejecting reaction with unsupported value for ${update.messageId} from $peerId",
                tag = "ChatRepository",
            )
            return true
        }
        if (update.senderId != payload.senderId) {
            Logger.w(
                "ChatRepository -> Rejecting reaction for ${update.messageId} from $peerId: " +
                    "claimed sender ${update.senderId} does not match wire sender ${payload.senderId}",
                tag = "ChatRepository",
            )
            return true
        }
        val message = messageDao.getMessageById(update.messageId)
        if (message == null) {
            Logger.w(
                "ChatRepository -> Reaction for unknown message ${update.messageId} from $peerId; ignoring",
                tag = "ChatRepository",
            )
            return true
        }
        if (message.chatId != peerId) {
            Logger.w(
                "ChatRepository -> Rejecting reaction for ${update.messageId} from $peerId: " +
                    "message belongs to chat ${message.chatId}",
                tag = "ChatRepository",
            )
            return true
        }
        messageDao.updateReaction(update.messageId, update.reaction)
        return true
    }

    private suspend fun handleTextMessage(
        peerId: String,
        payload: Payload,
    ): Boolean {
        val cipher = messageCipher
        if (cipher == null) {
            // TEXT is never plaintext on the wire. Without a cipher the frame
            // cannot be authenticated or decrypted, so it is dropped instead of
            // being stored as a message.
            Logger.e("ChatRepository -> Dropping TEXT payload ${payload.id} from $peerId: no cipher is wired")
            return false
        }
        try {
            val envelopeData: ByteArray =
                try {
                    val recipientId = settingsRepository.getDeviceId()
                    cipher.decrypt(
                        ciphertext = payload.data,
                        senderId = payload.senderId,
                        recipientId = recipientId,
                        messageId = payload.id,
                    )
                } catch (e: CryptoVerificationException) {
                    Logger.e(
                        "Signature verification failed for incoming payload ${payload.id} from ${payload.senderId}; dropping message without ACK",
                        e,
                        tag = "ChatRepository",
                    )
                    if (rejectedSignaturePayloadIds.add(payload.id)) {
                        _securityEvents.emit(
                            SecurityEvent.signatureVerificationFailed(
                                messageId = payload.id,
                                peerId = peerId,
                                reason = SIGNATURE_VERIFICATION_FAILED_REASON,
                            ),
                        )
                    }
                    return false
                } catch (e: CryptoDecryptionException) {
                    Logger.e(
                        "Decryption failed for incoming payload ${payload.id} from $peerId; " +
                            "storing a visible placeholder instead of re-parsing ciphertext as an envelope. " +
                            "This usually means the sender's keyset is out of sync with ours.",
                        e,
                        tag = "ChatRepository",
                    )
                    val saveResult = saveDecryptionPlaceholder(peerId, payload)
                    if (saveResult.isSuccess) {
                        if (reportedDecryptionPayloadIds.add(payload.id)) {
                            _securityEvents.emit(
                                SecurityEvent.decryptionFailed(
                                    messageId = payload.id,
                                    peerId = peerId,
                                    reason = DECRYPTION_FAILED_REASON,
                                ),
                            )
                        }
                        Logger.w("Stored decryption-failed placeholder for ${payload.id}; skipping ACK")
                    }
                    return saveResult.isSuccess
                } catch (e: KeystoreUnavailableException) {
                    Logger.e(
                        "Device identity unavailable while decrypting incoming payload ${payload.id} from $peerId; " +
                            "storing a visible placeholder instead of an unmarked processing failure.",
                        e,
                        tag = "ChatRepository",
                    )
                    reportKeystoreUnavailable()
                    val saveResult = saveDecryptionPlaceholder(peerId, payload)
                    if (saveResult.isSuccess) {
                        Logger.w("Stored decryption-failed placeholder for ${payload.id}; skipping ACK")
                    }
                    return saveResult.isSuccess
                }

            // Decryption succeeded but the plaintext is not a well-formed
            // envelope: drop the payload without a chat row, an unread bump,
            // or a placeholder, and leave the payload id unrecorded so a
            // redelivery is retried instead of being deduped away.
            val envelope =
                try {
                    deserializeMessageEnvelope(envelopeData)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.e(
                        "Malformed TEXT envelope in payload ${payload.id} from $peerId; dropping message without ACK",
                        e,
                        tag = "ChatRepository",
                    )
                    return false
                }
            val text = envelope.text

            val saveResult =
                saveIncomingMessage(
                    peerId = peerId,
                    senderId = payload.senderId,
                    text = text,
                    mediaPath = null,
                    type = MessageType.TEXT,
                    timestamp = payload.timestamp,
                    messageId = payload.id,
                    replyToId = payload.replyToId,
                )

            if (saveResult.isSuccess) {
                sendSystemCommand(payload.senderId, "ACK_${payload.id}")
                    .onFailure { Logger.w("ChatRepository -> Failed to send ACK for ${payload.id}: ${it.message}") }
            } else {
                Logger.e("Failed to save incoming message from $peerId", tag = "ChatRepository")
            }
            return saveResult.isSuccess
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e("Failed to process TEXT message from $peerId", e, "ChatRepository")
            val placeholderResult =
                saveIncomingMessage(
                    peerId = peerId,
                    senderId = payload.senderId,
                    text = context.getString(R.string.error_message_processing_failed),
                    mediaPath = null,
                    type = MessageType.TEXT,
                    timestamp = payload.timestamp,
                    messageId = "processing_failed_${UUID.randomUUID()}",
                    replyToId = payload.replyToId,
                )
            return placeholderResult.isSuccess
        }
    }

    private suspend fun handleHandshake(
        peerId: String,
        payload: Payload,
    ): Boolean {
        // The chat row must be keyed on the TRANSPORT peer id — the same key the
        // text/file save paths, the pending queue and the UI use. Keying on
        // the wire sender id instead would split one conversation into two
        // rows (and strand the handshake-triggered pending retry, which looks
        // entries up by the peer id they were queued under).
        return try {
            val rawData = String(payload.data)
            val handshake = Json.decodeFromString<Handshake>(rawData)
            updatePeerAvatarHash(peerId, handshake.avatarHash)
            val cleanName = parseName(handshake.name)
            val preservedUnread = chatDao.getChatById(peerId)?.unreadCount ?: 0
            chatDao.insertChat(
                ChatEntity(peerId, cleanName, "Connected", payload.timestamp)
                    .copy(unreadCount = preservedUnread),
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

    private suspend fun handleAvatarRequest(
        peerId: String,
        payload: Payload,
    ): Boolean {
        Logger.d("ChatRepository -> Avatar request received from $peerId (handled by LanTransport)")
        return true
    }

    private suspend fun handleAvatarResponse(
        peerId: String,
        payload: Payload,
    ): Boolean {
        // Both LAN and BLE forward AVATAR_RESPONSE here. Save the bytes under the
        // advertised hash (content-addressed), then bump the revision so StateFlow
        // emits even when the hash is unchanged: the avatar components re-resolve
        // the file and swap initials -> photo without a reconnect.
        val hash = FileUtils.calculateHash(payload.data)
        val path = FileUtils.saveBytesToInternalStorage(context, hash, payload.data, "avatars")
        if (path == null) {
            Logger.e("ChatRepository -> Failed to save avatar from $peerId (hash: $hash)")
            return false
        }
        updatePeerAvatarHash(peerId, hash)
        Logger.d("ChatRepository -> Saved avatar from $peerId (hash: $hash)")
        return true
    }

    private suspend fun handleFilePayload(
        peerId: String,
        payload: Payload,
    ): Boolean {
        try {
            val fileBytes = payload.data
            // The V6 metadata block carries the real media type; the wire type is only
            // a coarse FILE/VIDEO hint, so metadata wins. An unknown value (or
            // TEXT, which a FILE payload must never map back to) falls back to
            // the wire-type chain.
            val metadataType =
                payload.mediaType
                    ?.let { name -> runCatching { MessageType.valueOf(name) }.getOrNull() }
                    ?.takeIf { it != MessageType.TEXT }
            val messageType =
                metadataType ?: when (payload.type) {
                    Payload.PayloadType.VIDEO -> MessageType.VIDEO
                    else -> MessageType.FILE
                }

            // Extension: the sender's original file name first, then per-type defaults.
            val originalExt =
                payload.fileName
                    ?.substringAfterLast('.', "")
                    ?.lowercase()
                    ?.takeIf { it.isNotBlank() && it.length <= 8 && it.all { c -> c.isLetterOrDigit() } }
            val extension =
                originalExt ?: when (messageType) {
                    MessageType.VIDEO -> "mp4" // Default to mp4 for videos
                    MessageType.IMAGE -> "jpg" // Default to jpg for images
                    else -> "bin" // Default to bin for generic files
                }

            // Only a well-formed UUID group id may name a local parent row; a
            // malformed one degrades to a single message instead of minting a
            // row under an attacker-chosen id. The album position and total
            // are range-checked the same way: an index outside the staged
            // limit, an index at or past the declared total, or a total
            // outside the limit degrades the payload to a single message
            // instead of corrupting a group.
            val maxAttachments = AppConfig.MAX_ALBUM_ATTACHMENTS
            val expectedCount =
                payload.attachmentCount?.takeIf { it in 1..maxAttachments }
            val attachmentIndex = payload.attachmentIndex ?: 0
            val groupId =
                payload.groupId
                    ?.takeIf { candidate ->
                        runCatching { UUID.fromString(candidate) }.isSuccess
                    }?.takeIf {
                        attachmentIndex in 0 until maxAttachments &&
                            (expectedCount == null || attachmentIndex < expectedCount)
                    }

            // A deleted parent must stay deleted: a redelivered or retried
            // attachment for its group is dropped here, before saveMedia.
            // Grouped storage names are deterministic per group/index/name
            // and saveMedia overwrites in place, so writing first could
            // clobber (and a later delete could remove) a file still
            // referenced by a visible copy or protected for undo-restore.
            val rawExistingParent = groupId?.let { messageDao.getMessageById(it) }
            if (rawExistingParent != null &&
                (rawExistingParent.isDeletedForMe || rawExistingParent.isDeletedForEveryone)
            ) {
                Logger.w(
                    "ChatRepository -> Dropping grouped payload ${payload.id} for deleted parent $groupId",
                    tag = "ChatRepository",
                )
                return true
            }

            // Store under a unique name that still embeds the sender's original
            // name so exports show it; unsafe characters are stripped here and
            // again by FileManagerImpl.sanitizeFileName on write. Grouped
            // attachments are keyed by album and position, singles by payload.
            val safeOriginalName =
                payload.fileName
                    ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    ?.trim('.', '_')
                    ?.takeIf { it.isNotBlank() }
            val storageStem =
                if (groupId != null) {
                    "received_album_${groupId}_$attachmentIndex"
                } else {
                    "received_${payload.id}"
                }
            val fileName =
                when {
                    safeOriginalName != null && safeOriginalName.contains('.') -> {
                        "${storageStem}_$safeOriginalName"
                    }

                    safeOriginalName != null -> {
                        "${storageStem}_$safeOriginalName.$extension"
                    }

                    else -> {
                        "$storageStem.$extension"
                    }
                }
            val savedPath = fileManager.saveMedia(fileName, fileBytes)

            if (savedPath == null) {
                Logger.e("ChatRepository -> Failed to save received file from $peerId")
                return false
            }

            Logger.d("ChatRepository -> File saved successfully: $savedPath (${fileBytes.size} bytes)")

            // The display name is the sender's original name (path components
            // stripped); the internal storage name above never reaches the UI.
            val displayName =
                payload.fileName
                    ?.substringAfterLast('/')
                    ?.substringAfterLast('\\')
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }

            // Grouped attachments rebuild ONE parent row (id = group id) with
            // one attachment row per payload. The first arrival creates the
            // parent and bumps unread/notification; later arrivals only add
            // their attachment (and refine the parent type/caption).
            // A group id may only extend a parent this same sender created in
            // this same chat. Anything else degrades to a single message
            // instead of rewriting an unrelated row.
            val existingParent =
                rawExistingParent?.takeIf { parent ->
                    parent.chatId == peerId && parent.senderId == payload.senderId && !parent.isFromMe &&
                        !parent.isDeletedForMe && !parent.isDeletedForEveryone &&
                        parent.groupId == groupId && parent.type != MessageType.TEXT && parent.failureState == null
                }
            val effectiveGroupId = if (rawExistingParent != null && existingParent == null) null else groupId
            val fetchedAttachments =
                if (effectiveGroupId != null) {
                    messageDao.getAttachmentsForMessage(effectiveGroupId)
                } else {
                    emptyList()
                }
            // Cap attachments per group: a new position beyond the limit
            // degrades to a single message instead of growing the album.
            val finalGroupId =
                if (effectiveGroupId != null &&
                    fetchedAttachments.none { it.sortOrder == attachmentIndex } &&
                    fetchedAttachments.size >= maxAttachments
                ) {
                    null
                } else {
                    effectiveGroupId
                }
            val existingAttachments = if (finalGroupId != null) fetchedAttachments else emptyList()
            val replacedFilePath =
                existingAttachments.firstOrNull { it.sortOrder == attachmentIndex }?.filePath
            val effectiveExpectedCount = existingParent?.expectedAttachmentCount ?: expectedCount
            val deliveredCount =
                existingAttachments.count { it.sortOrder != attachmentIndex } + 1
            val parentStatus =
                if (finalGroupId == null || effectiveExpectedCount == null ||
                    deliveredCount >= effectiveExpectedCount
                ) {
                    MessageStatus.SENT
                } else {
                    MessageStatus.QUEUED
                }
            val allTypes = existingAttachments.map { it.type } + messageType
            val parentType =
                when {
                    allTypes.all { it == MessageType.VIDEO } -> MessageType.VIDEO
                    allTypes.all { it == MessageType.FILE } -> MessageType.FILE
                    else -> MessageType.IMAGE
                }
            val message =
                if (finalGroupId != null) {
                    MessageEntity(
                        id = finalGroupId,
                        chatId = peerId,
                        senderId = payload.senderId,
                        text = existingParent?.text ?: payload.caption?.ifBlank { null },
                        mediaPath = null,
                        type = parentType,
                        timestamp = existingParent?.timestamp ?: payload.timestamp,
                        isFromMe = false,
                        status = parentStatus,
                        groupId = finalGroupId,
                        replyToId = existingParent?.replyToId ?: payload.replyToId,
                        fileName = displayName,
                        fileSizeBytes = fileBytes.size.toLong(),
                        expectedAttachmentCount = effectiveExpectedCount,
                    )
                } else {
                    MessageEntity(
                        id = payload.id,
                        chatId = peerId,
                        senderId = payload.senderId,
                        text = payload.caption?.ifBlank { null },
                        mediaPath = savedPath,
                        type = messageType,
                        timestamp = payload.timestamp,
                        isFromMe = false,
                        status = MessageStatus.SENT,
                        replyToId = payload.replyToId,
                        fileName = displayName,
                        fileSizeBytes = fileBytes.size.toLong(),
                    )
                }

            // Save message to database — same unread-badge treatment as text:
            // carry the existing count over INSERT OR REPLACE, then bump it.
            // Only the arrival that creates the parent bumps unread.
            val existingChat = chatDao.getChatById(peerId)
            val finalName =
                if (existingChat !=
                    null
                ) {
                    parseName(existingChat.peerName)
                } else {
                    "${AppConstants.DEFAULT_PEER_NAME_PREFIX}${peerId.take(4)}"
                }
            val isNewParent = finalGroupId == null || existingParent == null
            transactionRunner.run {
                val preservedUnread = chatDao.getChatById(peerId)?.unreadCount ?: 0
                chatDao.insertChat(
                    ChatEntity(
                        peerId,
                        finalName,
                        message.text ?: "[${messageType.name}]",
                        payload.timestamp,
                    ).copy(unreadCount = preservedUnread),
                )
                messageDao.insertMessage(message)
                if (finalGroupId != null) {
                    // One row per album position: a redelivery or a second
                    // payload claiming this index replaces the old row
                    // instead of leaving two rows pointing at one file.
                    messageDao.deleteAttachmentByGroupAndSortOrder(finalGroupId, attachmentIndex)
                    messageDao.insertMessageAttachment(
                        com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity(
                            id = payload.id,
                            type = messageType,
                            messageId = finalGroupId,
                            filePath = savedPath,
                            fileName = displayName,
                            fileSizeBytes = fileBytes.size.toLong(),
                            sortOrder = attachmentIndex,
                        ),
                    )
                }
                if (isNewParent) {
                    chatDao.incrementUnreadCount(peerId)
                }
            }

            // A replaced position's old file is removed once nothing else
            // references it.
            if (replacedFilePath != null && replacedFilePath != savedPath &&
                messageDao.countByMediaPath(replacedFilePath) == 0 &&
                messageDao.countVisibleAttachmentsByFilePath(replacedFilePath) == 0
            ) {
                File(replacedFilePath).delete()
            }

            // Send notification once per message, not once per album attachment,
            // and never for the chat the user is currently looking at.
            if (isNewParent && settingsRepository.notificationsEnabled.first() &&
                !foregroundChatState.isChatVisible(peerId)
            ) {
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

    override suspend fun sendSystemCommand(
        peerId: String,
        command: String,
    ): Result<Unit> {
        val myId = settingsRepository.getDeviceId()
        val payload =
            Payload(
                senderId = myId,
                type = Payload.PayloadType.SYSTEM_CONTROL,
                data = command.toByteArray(),
            )
        val transport =
            transportManager.selectBestTransport(peerId).firstOrNull()
                ?: return Result.failure(Exception("No available transport for peer: $peerId"))
        return transport.sendPayload(peerId, payload)
    }

    override suspend fun retryPendingMessages(peerId: String): Result<Unit> = pendingMessageRepository.retryPendingMessages(peerId)

    /**
     * Startup recovery for outgoing TEXT rows left in SENDING by a killed
     * process. The encrypted pending-queue row is persisted before a TEXT
     * message enters SENDING, so flipping the leftover row to FAILED makes the
     * message retryable (on the next handshake or by manual Retry) instead of
     * stranding it in SENDING forever. Sends and retries still active in this
     * process claim their id in [inFlightSendIds] and are skipped.
     */
    suspend fun recoverStrandedSendingMessages() {
        val strandedIds =
            messageDao.getOutgoingMessageIdsByStatusAndType(
                status = MessageStatus.SENDING,
                type = MessageType.TEXT,
            )
        strandedIds.forEach { id ->
            if (inFlightSendIds.add(id)) {
                try {
                    messageDao.updateMessageStatusIfCurrent(
                        messageId = id,
                        expectedStatus = MessageStatus.SENDING,
                        newStatus = MessageStatus.FAILED,
                    )
                } finally {
                    inFlightSendIds.remove(id)
                }
            }
        }
    }

    /**
     * P0-08: Re-sends the original content of a failed message identified by
     * [messageId]. Reads the persisted message row (never live UI input),
     * ensures a pending-queue entry exists (some failure paths don't create
     * one) and delegates to the single-attempt manual retry.
     */
    suspend fun retryFailedMessage(
        messageId: String,
        peerName: String,
    ): Result<Unit> {
        val message =
            messageDao.getMessageById(messageId)
                ?: return Result.failure(Exception("Message not found"))
        if (!message.isFromMe ||
            (message.status != MessageStatus.FAILED && message.status != MessageStatus.SENDING)
        ) {
            return Result.failure(Exception("Message is not in a failed state"))
        }
        // A grouped parent has no single pending row: its attachments queue
        // under their payload ids. Retry every queued attachment of the
        // group, recreating entries from the attachment rows when none are
        // queued (for example after the bounded auto-retry gave up).
        if (message.groupId != null) {
            val queued =
                pendingMessageDao.getByRecipient(message.chatId)
                    .filter { it.groupId == message.groupId }
            if (queued.isEmpty()) {
                val savedAttachments = messageDao.getAttachmentsForMessage(message.groupId)
                if (savedAttachments.isEmpty()) {
                    return Result.failure(Exception("Message has no attachments to retry"))
                }
                savedAttachments.forEach { saved ->
                    pendingMessageDao.insert(
                        com.p2p.meshify.core.data.local.entity.PendingMessageEntity(
                            id = UUID.randomUUID().toString(),
                            recipientId = message.chatId,
                            recipientName = parseName(peerName),
                            content = message.text ?: saved.fileName ?: "[Album]",
                            type = saved.type,
                            timestamp = message.timestamp + saved.sortOrder,
                            groupId = message.groupId,
                            fileName = saved.fileName,
                            caption = message.text,
                            attachmentIndex = saved.sortOrder,
                            mediaPath = saved.filePath,
                            expectedAttachmentCount = message.expectedAttachmentCount ?: savedAttachments.size,
                        ),
                    )
                }
            }
            val retryIds =
                pendingMessageDao.getByRecipient(message.chatId)
                    .filter { it.groupId == message.groupId }
                    .map { it.id }
            var failure: Throwable? = null
            var inProgress: MessageSendInProgressException? = null
            for (retryId in retryIds) {
                val attempt = pendingMessageRepository.retrySingleMessage(retryId)
                if (attempt.isFailure) {
                    val error = attempt.exceptionOrNull()
                    if (error is MessageSendInProgressException) {
                        if (inProgress == null) inProgress = error
                    } else if (failure == null) {
                        failure = error
                    }
                }
            }
            val failed = failure
            val owned = inProgress
            val result =
                when {
                    failed != null -> {
                        messageDao.updateMessageStatus(messageId, MessageStatus.FAILED)
                        Result.failure(failed)
                    }

                    owned != null -> {
                        // Another send owns at least one attachment and decides
                        // the parent's final status; do not overwrite it here.
                        Result.failure(owned)
                    }

                    else -> {
                        // retrySingleMessage's grouped finalize already marks the
                        // parent SENT when the queue drains; keep FAILED honest
                        // when any attachment still failed.
                        val remaining =
                            pendingMessageDao.getByRecipient(message.chatId)
                                .any { it.groupId == message.groupId }
                        if (remaining) {
                            messageDao.updateMessageStatus(messageId, MessageStatus.FAILED)
                            Result.failure(Exception("Album retry incomplete"))
                        } else {
                            messageDao.updateMessageStatus(messageId, MessageStatus.SENT)
                            Result.success(Unit)
                        }
                    }
                }
            return result
        }
        if (pendingMessageDao.getById(messageId) == null) {
            pendingMessageDao.insert(
                com.p2p.meshify.core.data.local.entity.PendingMessageEntity(
                    id = message.id,
                    recipientId = message.chatId,
                    recipientName = parseName(peerName),
                    content = message.text ?: "[Media]",
                    type = message.type,
                    timestamp = message.timestamp,
                    fileName = message.fileName,
                    mediaPath = message.mediaPath,
                ),
            )
        }
        val result = pendingMessageRepository.retrySingleMessage(messageId)
        if (result.isFailure && result.exceptionOrNull() !is MessageSendInProgressException) {
            // Failed replay must leave an honest FAILED state so Retry stays available
            messageDao.updateMessageStatus(messageId, MessageStatus.FAILED)
        }
        return result
    }

    /**
     * Replaces a pinned peer key with the differing key retained from the last
     * conflict, but only after the user explicitly confirmed the change in the
     * chat. Returns false when no change is pending for [peerId]; the pinned
     * key is never replaced without that confirmation.
     */
    fun acceptPeerKeyChange(peerId: String): Boolean = peerPublicKeyStore.acceptChangedKey(peerId)

    /**
     * True while a rejected key change is retained for [peerId], waiting for
     * the user's decision. Used to tell a fresh conflict from a replayed
     * event on the re-subscribed security flow.
     */
    fun hasPendingKeyChange(peerId: String): Boolean = peerPublicKeyStore.hasPendingKeyChange(peerId)

    /** True once this device's identity has failed to load; the chat shows a persistent warning. */
    fun isKeystoreUnavailable(): Boolean = deviceIdentity?.keystoreUnavailable?.value == true

    /**
     * Drops the retained key change for [peerId] after the user explicitly
     * dismissed the confirmation. The pinned key is kept; clearing the
     * retained change stops a replayed conflict event from reopening the
     * dialog on the next chat entry.
     */
    fun rejectPeerKeyChange(peerId: String) = peerPublicKeyStore.rejectChangedKey(peerId)

    /** Saves the visible placeholder row for an incoming TEXT message that could not be decrypted. */
    private suspend fun saveDecryptionPlaceholder(
        peerId: String,
        payload: Payload,
    ): Result<Unit> =
        saveIncomingMessage(
            peerId = peerId,
            senderId = payload.senderId,
            text = context.getString(R.string.error_decryption_failed),
            mediaPath = null,
            type = MessageType.TEXT,
            timestamp = payload.timestamp,
            messageId = payload.id,
            replyToId = payload.replyToId,
            failureState = MessageFailureState.DECRYPTION_FAILED,
        )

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
        messageId: String,
        replyToId: String? = null,
        failureState: MessageFailureState? = null,
    ): Result<Unit> =
        try {
            val existingChat = chatDao.getChatById(peerId)
            val finalName =
                if (existingChat !=
                    null
                ) {
                    parseName(existingChat.peerName)
                } else {
                    "${AppConstants.DEFAULT_PEER_NAME_PREFIX}${peerId.take(4)}"
                }
            val message =
                MessageEntity(
                    id = messageId,
                    chatId = peerId,
                    senderId = senderId,
                    text = text,
                    mediaPath = mediaPath,
                    type = type,
                    timestamp = timestamp,
                    isFromMe = false,
                    status = MessageStatus.SENT,
                    replyToId = replyToId,
                    failureState = failureState,
                )
            // Chat preview + message row must land together or not at all.
            // insertChat is INSERT OR REPLACE and would zero unreadCount (the
            // entity default), so carry the existing count over the replace,
            // then bump it — an incoming message means one more unread.
            transactionRunner.run {
                val preservedUnread = chatDao.getChatById(peerId)?.unreadCount ?: 0
                chatDao.insertChat(
                    ChatEntity(peerId, finalName, text ?: "[Media]", timestamp)
                        // Every other ChatEntity writer builds a fresh entity, so
                        // this flag resets to false as soon as a normal message
                        // or handshake replaces the preview.
                        .copy(unreadCount = preservedUnread, lastMessageFailed = failureState != null),
                )
                messageDao.insertMessage(message)
                chatDao.incrementUnreadCount(peerId)
            }
            // No notification for the chat currently on screen; other chats and
            // backgrounded delivery still notify.
            if (settingsRepository.notificationsEnabled.first() && !foregroundChatState.isChatVisible(peerId)) {
                val playSound = settingsRepository.notificationSound.first()
                val vibrate = settingsRepository.notificationVibrate.first()
                notificationHelper.showMessageNotification(finalName, message, playSound, vibrate)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Logger.e("ChatRepository -> Failed to save incoming message", e)
            Result.failure(e)
        }

    private suspend fun sendTextPayload(
        displayText: String,
        peerId: String,
        peerName: String,
        envelopeData: ByteArray,
        replyToId: String?,
    ): Result<Unit> {
        val messageId = UUID.randomUUID().toString()
        val myId = settingsRepository.getDeviceId()
        val timestamp = System.currentTimeMillis()
        val cleanName = parseName(peerName)

        val message =
            MessageEntity(
                id = messageId,
                chatId = peerId,
                senderId = myId,
                text = displayText,
                mediaPath = null,
                type = MessageType.TEXT,
                timestamp = timestamp,
                isFromMe = true,
                status = MessageStatus.QUEUED,
                replyToId = replyToId,
            )

        // encryptOrRollback inserts a placeholder chat+message row, attempts
        // encryption outside any transaction (the peer-key wait is bounded by
        // AppConfig.PEER_KEY_WAIT_TIMEOUT_MS),
        // then on failure deletes the message row and either deletes the chat row
        // (new peer) or restores the prior chat row (existing peer). A crash between
        // the insert and the rollback leaves both rows orphaned.
        val txResult =
            encryptOrRollback(
                peerId = peerId,
                senderId = myId,
                cleanName = cleanName,
                message = message,
                envelopeData = envelopeData,
            )
        val payloadData: ByteArray = txResult.getOrElse { return Result.failure(it) }
        val pendingMessage =
            com.p2p.meshify.core.data.local.entity.PendingMessageEntity(
                id = messageId,
                recipientId = peerId,
                recipientName = cleanName,
                content = message.text ?: "[Message]",
                type = MessageType.TEXT,
                encryptedPayload = payloadData,
            )

        val isOnline = transportManager.getAllTransports().any { it.onlinePeers.value.contains(peerId) }

        if (!isOnline) {
            pendingMessageDao.insert(pendingMessage)
            return Result.success(Unit)
        }

        val payload =
            Payload(
                id = messageId,
                senderId = myId,
                timestamp = timestamp,
                type = Payload.PayloadType.TEXT,
                data = payloadData,
                // Reply metadata rides outside the ciphertext, in the V6 metadata
                // block; the envelope and its AAD binding are unchanged.
                replyToId = replyToId,
            )

        if (!inFlightSendIds.add(messageId)) {
            return Result.failure(MessageSendInProgressException(messageId))
        }
        return try {
            // Persist the encrypted pending entry in the same transaction
            // as SENDING, before the transport call. A process kill during
            // sendPayload then leaves a SENDING row that startup recovery
            // can mark FAILED while its retryable pending row survives.
            transactionRunner.run {
                messageDao.updateMessageStatus(messageId, MessageStatus.SENDING)
                pendingMessageDao.insert(pendingMessage)
            }
            val transports = transportManager.selectBestTransport(peerId)
            if (transports.isEmpty()) {
                messageDao.updateMessageStatus(messageId, MessageStatus.FAILED)
                Result.failure(Exception("No available transport"))
            } else {
                var sent = false
                for (transport in transports) {
                    // A cancelled caller sends nothing more: stop before
                    // trying the next transport instead of letting the loop
                    // run to completion and marking the row FAILED below.
                    if (!currentCoroutineContext().isActive) {
                        throw CancellationException("Send cancelled")
                    }
                    try {
                        val result =
                            withTimeout(30000L) {
                                transport.sendPayload(peerId, payload)
                            }
                        if (result.isSuccess) sent = true
                    } catch (e: TimeoutCancellationException) {
                        // The per-transport timeout expired while the caller
                        // is still active: this transport failed, try the next.
                        Logger.w("ChatRepository -> Transport ${transport.transportName} timed out sending TEXT message to $peerId")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logger.w("ChatRepository -> Transport ${transport.transportName} failed sending TEXT message to $peerId: ${e.message}")
                    }
                }

                if (sent) {
                    transactionRunner.run {
                        messageDao.updateMessageStatus(messageId, MessageStatus.SENT)
                        pendingMessageDao.deleteById(messageId)
                    }
                    Result.success(Unit)
                } else {
                    messageDao.updateMessageStatus(messageId, MessageStatus.FAILED)
                    Result.failure(Exception("All transports failed"))
                }
            }
        } catch (e: CancellationException) {
            // The SENDING-plus-pending transaction rolls back on cancellation
            // and leaves the row QUEUED with no pending entry, a state no
            // recovery path scans: startup recovery reads only SENDING and
            // retrySingleMessage needs a pending row. The row is still QUEUED
            // only when that transaction never committed, so mark it FAILED
            // under NonCancellable to keep manual Retry available (it
            // recreates the pending entry). A row already past the
            // transaction stays SENDING with its pending entry, which Retry
            // and startup recovery already handle.
            try {
                withContext(NonCancellable) {
                    messageDao.updateMessageStatusIfCurrent(
                        messageId = messageId,
                        expectedStatus = MessageStatus.QUEUED,
                        newStatus = MessageStatus.FAILED,
                    )
                }
            } catch (repairError: Exception) {
                // A repair failure must not mask the cancellation the caller observes.
                Logger.w("ChatRepository -> Failed to mark cancelled send FAILED for $messageId: ${repairError.message}")
            }
            throw e
        } catch (e: Exception) {
            messageDao.updateMessageStatus(messageId, MessageStatus.FAILED)
            Logger.e("ChatRepository -> Exception sending TEXT message", e)
            Result.failure(e)
        } finally {
            inFlightSendIds.remove(messageId)
        }
    }

    private fun parseName(raw: String): String = PeerNameParser.parseName(raw)

    /**
     * Insert placeholder message + chat row, attempt encryption, then either:
     * - return `Result.success(ciphertext)` so the caller sends, or
     * - roll back the placeholder rows and return `Result.failure(typedException)` so
     *   the caller surfaces the error to the UI.
     *
     * The insert runs in its own transaction; encryption runs OUTSIDE it (the
     * peer-key wait is bounded by AppConfig.PEER_KEY_WAIT_TIMEOUT_MS) so the DB
     * writer lock is never held during the network
     * wait; rollback — if encryption fails — runs in a second transaction and restores
     * the chat row exactly (deleted if new peer, restored from the prior snapshot if
     * already existed). A crash or cancellation between the insert and the rollback can
     * leave the placeholder rows orphaned (no durable protection without holding a
     * single DB connection across the encrypt window).
     */
    private suspend fun encryptOrRollback(
        peerId: String,
        senderId: String,
        cleanName: String,
        message: MessageEntity,
        envelopeData: ByteArray,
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

        // Encrypt outside the transaction; the peer-key wait is bounded by
        // AppConfig.PEER_KEY_WAIT_TIMEOUT_MS.
        // TEXT is never put on the wire as a plaintext envelope; no cipher means
        // the send fails closed and the placeholder rows are rolled back.
        return try {
            val cipher =
                messageCipher
                    ?: throw PeerPublicKeyUnavailableException("local", "No message cipher is available; TEXT cannot be sent as plaintext")
            val payloadBytes =
                when (
                    val encryptResult =
                        cipher.encryptFor(
                            recipientId = peerId,
                            senderId = senderId,
                            messageId = message.id,
                            plaintext = envelopeData,
                        )
                ) {
                    is EncryptResult.Success -> encryptResult.ciphertext
                    EncryptResult.PeerDoesNotSupportEncryption -> throw PeerUnsupportedEncryptionException(peerId)
                    EncryptResult.PublicKeyUnavailable -> throw PeerPublicKeyUnavailableException(peerId)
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
