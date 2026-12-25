package com.p2p.meshify.core.data.repository

import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.data.local.entity.PendingMessageEntity
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.security.model.MessageEnvelope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.pow

/**
 * PendingMessageRepository - Responsible for managing pending messages.
 *
 * Handles:
 * - Queue pending messages when peer is offline
 * - Retry sending pending messages with exponential backoff
 * - Clean up failed messages
 *
 * Single Responsibility: Pending message queue management only
 */
class PendingMessageRepository(
    private val pendingMessageDao: PendingMessageDao,
    private val messageDao: MessageDao,
    private val transportManager: TransportManager,
    private val fileManager: IFileManager,
    /**
     * Re-encrypts a text envelope with the CURRENT peer key. A stored
     * ciphertext can be stale — the peer's key may have changed since the
     * message was queued — and the recipient would fail to decrypt it
     * silently, losing the message. Returning null means the peer key is not
     * available right now and the retry attempt must fail instead of riding
     * stale bytes.
     */
    private val textReencryptor: (
        suspend (
            senderId: String,
            recipientId: String,
            messageId: String,
            envelope: ByteArray,
        ) -> ByteArray?
    )? = null,
    /**
     * Message or payload ids already being sent by another path in this
     * process. ChatRepositoryImpl shares this set with its initial TEXT send
     * and startup recovery so the same pending entry is never sent or marked
     * failed concurrently. Standalone instances get their own set.
     */
    private val inFlightIds: MutableSet<String> = ConcurrentHashMap.newKeySet(),
) {
    // Observable pending count — allows UI to show badge/notification
    private val _pendingCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    // Pending message cache for notification/visibility
    private val _pendingMessages = MutableStateFlow<List<PendingMessageEntity>>(emptyList())
    val pendingMessages: StateFlow<List<PendingMessageEntity>> = _pendingMessages.asStateFlow()

    /**
     * Refresh pending count and list from DB.
     */
    private suspend fun refreshPendingState() {
        val all = withContext(Dispatchers.IO) { pendingMessageDao.getAll() }
        _pendingMessages.value = all
        _pendingCount.value = all.size
        if (all.isNotEmpty()) {
            Logger.w("PendingMessageRepository -> ${all.size} pending message(s) waiting for delivery")
        }
    }

    /**
     * Retry all pending messages for a peer with exponential backoff.
     */
    suspend fun retryPendingMessages(peerId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val pending = pendingMessageDao.getByRecipient(peerId)

            if (pending.isEmpty()) {
                return@withContext Result.success(Unit)
            }

            Logger.i("PendingMessageRepository -> Retrying ${pending.size} pending messages for $peerId")

            // Batch fetch with chunking to avoid SQLite 999 parameter limit
            val messageIds = pending.map { it.id }.distinct()
            val messages =
                messageIds
                    .chunked(999)
                    .flatMap { chunk -> messageDao.getMessagesByIds(chunk) }
                    .associateBy { it.id }

            var successCount = 0
            var failureCount = 0

            pending.forEach { pm ->
                if (!inFlightIds.add(pm.id)) {
                    // An initial send, manual retry or another retry owns this
                    // id right now; that send decides SENT/FAILED and clears
                    // the pending row.
                    return@forEach
                }
                try {
                    // The in-flight sender may have completed and removed the
                    // pending row between the batch read and acquiring this id.
                    val current = pendingMessageDao.getById(pm.id) ?: return@forEach
                    // A grouped attachment's pending id is its payload id, not
                    // a message row id, so it has no entry in the batch map
                    // above. Its parent row, file path and wire metadata ride
                    // on the pending row itself.
                    if (current.groupId != null) {
                        val groupedResult = sendGroupedAttachmentWithBackoff(current)
                        if (groupedResult.isSuccess) successCount++ else failureCount++
                        return@forEach
                    }
                    val msg = messages[current.id]
                    if (msg != null) {
                        val result = sendMessageWithBackoff(current, msg)
                        if (result.isSuccess) {
                            successCount++
                        } else {
                            failureCount++
                        }
                    } else {
                        Logger.w("PendingMessageRepository -> Pending message ${current.id} not found in DB, removing")
                        pendingMessageDao.deleteById(current.id)
                        failureCount++
                    }
                } finally {
                    inFlightIds.remove(pm.id)
                }
            }

            // Refresh pending state after retry batch completes
            refreshPendingState()

            Logger.i("PendingMessageRepository -> Retry complete for $peerId: $successCount success, $failureCount failed")

            if (failureCount == 0) {
                Result.success(Unit)
            } else {
                Result.failure(Exception("$failureCount messages failed to send"))
            }
        }

    /**
     * Retries a single message by id with ONE send attempt (no backoff loop,
     * no give-up cleanup). Used for user-triggered Retry on a failed message:
     * a failed attempt must keep the FAILED row, the pending queue entry and
     * any staged media intact so the user can tap Retry again later. If
     * another send already owns the id, returns
     * [MessageSendInProgressException] so the caller keeps Retry available
     * instead of reporting a send success that did not happen.
     */
    suspend fun retrySingleMessage(messageId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            pendingMessageDao.getById(messageId)
                ?: return@withContext Result.failure(Exception("No queued entry for message $messageId"))
            if (!inFlightIds.add(messageId)) {
                return@withContext Result.failure(MessageSendInProgressException(messageId))
            }
            try {
                // The row can vanish between the pre-claim read above and
                // claiming the id (another send delivered it and cleared the
                // queue entry). This attempt sent nothing, so it must fail
                // instead of reporting a success the caller would mistake
                // for a delivery.
                val current =
                    pendingMessageDao.getById(messageId)
                        ?: return@withContext Result.failure(Exception("No queued entry for message $messageId"))
                if (current.groupId != null) {
                    val result = sendGroupedAttachmentWithBackoff(current, maxAttempts = 1, cleanupOnGiveUp = false)
                    refreshPendingState()
                    return@withContext result
                }
                val msg =
                    messageDao.getMessageById(messageId)
                        ?: return@withContext Result.failure(Exception("Message $messageId not found"))
                val result = sendMessageWithBackoff(current, msg, maxAttempts = 1, cleanupOnGiveUp = false)
                refreshPendingState()
                result
            } finally {
                inFlightIds.remove(messageId)
            }
        }

    /**
     * Retries one queued album attachment. The pending row carries everything
     * the wire payload needs (payload id, group id, caption, index, original
     * file name and the local album file); the parent message row supplies
     * only the sender id and the shared timestamp. The parent is marked SENT
     * once its last queued attachment is delivered, and FAILED when the
     * bounded auto-retry gives up.
     */
    private suspend fun sendGroupedAttachmentWithBackoff(
        pm: PendingMessageEntity,
        maxAttempts: Int = AppConfig.PENDING_RETRY_MAX_ATTEMPTS,
        cleanupOnGiveUp: Boolean = true,
    ): Result<Unit> {
        val groupId = pm.groupId ?: return Result.failure(Exception("Grouped pending message ${pm.id} has no group id"))
        val parent =
            messageDao.getMessageById(groupId)
                ?: run {
                    Logger.e("PendingMessageRepository -> Album parent $groupId not found for queued attachment ${pm.id}")
                    if (cleanupOnGiveUp) pendingMessageDao.deleteById(pm.id)
                    return Result.failure(Exception("Album parent not found: $groupId"))
                }
        var lastException: Exception? = null
        for (attempt in 1..maxAttempts) {
            try {
                val path = pm.mediaPath
                if (path == null || !File(path).exists()) {
                    Logger.e("PendingMessageRepository -> Album file not found for retry: $path")
                    if (cleanupOnGiveUp) {
                        messageDao.updateMessageStatus(groupId, MessageStatus.FAILED)
                        pendingMessageDao.deleteById(pm.id)
                    }
                    return Result.failure(Exception("Media file not found: $path"))
                }
                val data = readMediaBytes(File(path))
                if (data.isEmpty()) {
                    Logger.e("PendingMessageRepository -> Refusing to send empty album payload for ${pm.id}")
                    if (cleanupOnGiveUp) {
                        messageDao.updateMessageStatus(groupId, MessageStatus.FAILED)
                        pendingMessageDao.deleteById(pm.id)
                    }
                    return Result.failure(Exception("Empty payload for message ${pm.id}"))
                }
                val payload =
                    Payload(
                        id = pm.id,
                        senderId = parent.senderId,
                        timestamp = parent.timestamp,
                        type = if (pm.type == MessageType.VIDEO) Payload.PayloadType.VIDEO else Payload.PayloadType.FILE,
                        data = data,
                        mediaType = pm.type.name,
                        fileName = pm.fileName,
                        groupId = groupId,
                        caption = pm.caption ?: parent.text,
                        attachmentIndex = pm.attachmentIndex,
                        attachmentCount = pm.expectedAttachmentCount ?: parent.expectedAttachmentCount,
                        replyToId = parent.replyToId,
                    )
                val transport = selectBestTransport(pm.recipientId)
                val result = transport.sendPayload(pm.recipientId, payload)
                if (result.isSuccess) {
                    pendingMessageDao.deleteById(pm.id)
                    val remaining =
                        pendingMessageDao.getByRecipient(pm.recipientId)
                            .filter { it.groupId == groupId && it.id != pm.id }
                    // Drained queue means sent only when no sibling failed
                    // permanently: a missing-file sibling already marked the
                    // parent FAILED and removed its pending row, so an empty
                    // queue alone must not revive it to SENT. A user-driven
                    // grouped retry (ChatRepositoryImpl) is the only path
                    // that legitimately clears FAILED.
                    val currentParent = messageDao.getMessageById(groupId)
                    if (remaining.isEmpty() && currentParent?.status != MessageStatus.FAILED) {
                        messageDao.updateMessageStatus(groupId, MessageStatus.SENT)
                    }
                    return Result.success(Unit)
                }
                lastException = result.exceptionOrNull() as? Exception ?: Exception("Send failed")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e("PendingMessageRepository -> Album attempt $attempt failed for ${pm.id}", e)
                lastException = e
            }
            if (attempt < maxAttempts) {
                delay(calculateBackoffDelay(attempt))
            }
        }
        if (cleanupOnGiveUp) {
            messageDao.updateMessageStatus(groupId, MessageStatus.FAILED)
        }
        return Result.failure(lastException ?: Exception("Max retries exceeded"))
    }

    /** Streams a local media file into memory; callers run on an IO dispatcher. */
    private fun readMediaBytes(file: File): ByteArray {
        val outputStream =
            java.io.ByteArrayOutputStream(file.length().coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        java.io.BufferedInputStream(java.io.FileInputStream(file)).use { inputStream ->
            val buffer = ByteArray(8192)
            var bytesRead: Int
            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                outputStream.write(buffer, 0, bytesRead)
            }
        }
        return outputStream.toByteArray()
    }

    /**
     * Sends a single pending message with exponential backoff retry logic.
     */
    private suspend fun sendMessageWithBackoff(
        pm: PendingMessageEntity,
        msg: MessageEntity,
        maxAttempts: Int = AppConfig.PENDING_RETRY_MAX_ATTEMPTS,
        cleanupOnGiveUp: Boolean = true,
    ): Result<Unit> {
        var lastException: Exception? = null
        val hasEncryptedPayload = pm.encryptedPayload != null

        for (attempt in 1..maxAttempts) {
            try {
                val data: ByteArray =
                    when {
                        msg.type == MessageType.TEXT -> {
                            // A queued TEXT row must always reach the wire as a
                            // fresh ciphertext: the stored one may be stale (the
                            // peer's key could have rotated since enqueue) and a
                            // row without one (re-created by manual Retry) has no
                            // bytes at all. The message text itself never goes on
                            // the wire; without a usable key the attempt fails
                            // instead of downgrading to plaintext. Replaying the
                            // stored ciphertext happens only when no re-encryptor
                            // is wired (tests).
                            val reencryptor = textReencryptor
                            if (reencryptor != null) {
                                reencryptor.invoke(
                                    msg.senderId,
                                    pm.recipientId,
                                    pm.id,
                                    buildTextEnvelope(msg, pm.recipientId),
                                ) ?: throw PeerPublicKeyUnavailableException(pm.recipientId)
                            } else {
                                pm.encryptedPayload
                                    ?: throw PeerPublicKeyUnavailableException(pm.recipientId)
                            }
                        }

                        hasEncryptedPayload -> {
                            pm.encryptedPayload
                        }

                        else -> {
                            when (msg.type) {
                                MessageType.IMAGE, MessageType.VIDEO, MessageType.FILE,
                                MessageType.AUDIO, MessageType.DOCUMENT, MessageType.ARCHIVE,
                                MessageType.APK,
                                -> {
                                    val path = msg.mediaPath ?: pm.mediaPath
                                    if (path != null) {
                                        val file = File(path)
                                        if (!file.exists()) {
                                            Logger.e("PendingMessageRepository -> Media file not found for retry: $path")
                                            return Result.failure(Exception("Media file not found: $path"))
                                        }
                                        readMediaBytes(file)
                                    } else {
                                        // Without a recoverable file reference we must never
                                        // send an empty FILE payload (it would be marked SENT).
                                        Logger.e("PendingMessageRepository -> No media path for queued message ${msg.id}, cannot retry")
                                        if (cleanupOnGiveUp) {
                                            messageDao.updateMessageStatus(msg.id, MessageStatus.FAILED)
                                            pendingMessageDao.deleteById(pm.id)
                                        }
                                        return Result.failure(Exception("No media path for message ${msg.id}"))
                                    }
                                }
                            }
                        }
                    }

                val payloadType =
                    when (msg.type) {
                        MessageType.TEXT -> Payload.PayloadType.TEXT
                        MessageType.VIDEO -> Payload.PayloadType.VIDEO
                        else -> Payload.PayloadType.FILE
                    }

                val payload =
                    Payload(
                        id = msg.id,
                        senderId = msg.senderId,
                        timestamp = msg.timestamp,
                        type = payloadType,
                        data = data,
                        // Keep the real media type on the wire for retries too, so a queued image
                        // is restored as IMAGE instead of a generic FILE.
                        mediaType = if (payloadType == Payload.PayloadType.TEXT) null else msg.type.name,
                        fileName = if (payloadType == Payload.PayloadType.TEXT) null else (pm.fileName ?: msg.fileName),
                        // The stored row carries the reply metadata, so retries
                        // deliver the same quote as the first attempt.
                        replyToId = msg.replyToId,
                    )

                // Never mark SENT with an empty payload — an empty byte array
                // means the content was lost and the send would be a silent no-op
                if (data.isEmpty()) {
                    Logger.e("PendingMessageRepository -> Refusing to send empty payload for message ${msg.id}")
                    if (cleanupOnGiveUp) {
                        messageDao.updateMessageStatus(msg.id, MessageStatus.FAILED)
                        pendingMessageDao.deleteById(pm.id)
                        deleteStagedFile(msg.mediaPath)
                    }
                    return Result.failure(Exception("Empty payload for message ${msg.id}"))
                }

                val transport = selectBestTransport(pm.recipientId)
                val result = transport.sendPayload(pm.recipientId, payload)

                if (result.isSuccess) {
                    finalizeSent(msg, data)
                    Logger.i("PendingMessageRepository -> Message ${msg.id} sent successfully on attempt $attempt")
                    return Result.success(Unit)
                } else {
                    lastException = result.exceptionOrNull() as? Exception ?: Exception("Send failed")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e("PendingMessageRepository -> Send attempt $attempt failed for message ${msg.id}", e)
                lastException = e
            }

            // Wait before retry (exponential backoff with jitter)
            if (attempt < maxAttempts) {
                val delayTime = calculateBackoffDelay(attempt)
                Logger.d("PendingMessageRepository -> Waiting ${delayTime}ms before retry $attempt")
                delay(delayTime)
            }
        }

        if (cleanupOnGiveUp) {
            // Keep the pending row AND any staged file: the staged copy may be
            // the only local copy of the content, and the next handshake's
            // auto-retry (or manual Retry on this FAILED row) can still
            // deliver it once the peer returns.
            messageDao.updateMessageStatus(msg.id, MessageStatus.FAILED)
        }
        Logger.e("PendingMessageRepository -> Message ${msg.id} failed after $maxAttempts attempt(s)", lastException)
        return Result.failure(lastException ?: Exception("Max retries exceeded"))
    }

    /**
     * Marks the message SENT after a successful retry. If the message pointed
     * at a staging copy, promote it to permanent local media (so the sender
     * keeps a viewable file) and delete the temporary staged file.
     */
    private suspend fun finalizeSent(
        msg: MessageEntity,
        data: ByteArray,
    ) {
        val path = msg.mediaPath
        if (path != null && isStagedFile(path)) {
            val extension = path.substringAfterLast('.', "bin")
            val savedPath = fileManager.saveMedia("sent_${msg.id}.$extension", data)
            if (savedPath != null) {
                messageDao.insertMessage(msg.copy(mediaPath = savedPath, status = MessageStatus.SENT))
                deleteStagedFile(path)
            } else {
                // Keep the staged file as the message's viewable reference
                Logger.w("PendingMessageRepository -> Failed to save sent media locally for ${msg.id}, keeping staged copy")
                messageDao.updateMessageStatus(msg.id, MessageStatus.SENT)
            }
        } else {
            messageDao.updateMessageStatus(msg.id, MessageStatus.SENT)
        }
        pendingMessageDao.deleteById(msg.id)
    }

    private fun isStagedFile(path: String): Boolean = File(path).parentFile?.name == IFileManager.STAGING_DIR_NAME

    private fun deleteStagedFile(path: String?) {
        if (path == null || !isStagedFile(path)) return
        if (!File(path).delete()) {
            Logger.w("PendingMessageRepository -> Failed to delete staged file: $path")
        }
    }

    /**
     * Select best transport for sending.
     */
    private fun selectBestTransport(peerId: String): IMeshTransport =
        transportManager.selectBestTransport(peerId).firstOrNull()
            ?: throw IllegalStateException("No available transport for peer: $peerId")

    /**
     * Calculates exponential backoff delay with jitter.
     * Formula: min(baseDelay * 2^attempt, maxDelay) + random jitter
     */
    private fun buildTextEnvelope(
        msg: MessageEntity,
        recipientId: String,
    ): ByteArray {
        val text =
            msg.text
                ?: throw Exception("Null text for queued message ${msg.id}")
        return serializeMessageEnvelope(
            MessageEnvelope(
                senderId = msg.senderId,
                recipientId = recipientId,
                text = text,
                timestamp = msg.timestamp,
                messageType = "text",
            ),
        )
    }

    private fun calculateBackoffDelay(attempt: Int): Long {
        val exponentialDelay = AppConfig.PENDING_RETRY_BASE_DELAY_MS * 2.0.pow(attempt - 1).toInt()
        val cappedDelay = exponentialDelay.coerceAtMost(AppConfig.PENDING_RETRY_MAX_DELAY_MS)

        // Add jitter (±25% randomness) to prevent thundering herd
        val jitter = (cappedDelay * 0.25 * (Math.random() * 2 - 1)).toLong()

        return (cappedDelay + jitter).coerceAtLeast(AppConfig.PENDING_RETRY_BASE_DELAY_MS)
    }
}
