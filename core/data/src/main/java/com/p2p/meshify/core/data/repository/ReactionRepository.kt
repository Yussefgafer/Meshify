package com.p2p.meshify.core.data.repository

import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.model.ReactionUpdate
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.core.network.TransportManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * ReactionRepository - Responsible for managing message reactions.
 *
 * Handles:
 * - Add/update reaction to a message
 * - Remove reaction from a message
 * - Sync reactions across peers
 *
 * Single Responsibility: Reaction management only
 */
class ReactionRepository(
    private val messageDao: MessageDao,
    private val transportManager: TransportManager,
    private val settingsRepository: ISettingsRepository
) {

    /**
     * Add or update a reaction to a message. The local row is updated only
     * after the peer send succeeds, so the UI never shows a reaction the peer
     * never received.
     */
    suspend fun addReaction(messageId: String, reaction: String?): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val message = messageDao.getMessageById(messageId)
                ?: return@withContext Result.failure(Exception("Message not found"))

            val myId = settingsRepository.getDeviceId()

            // Send the reaction update to the peer first; the local row follows
            // only on success.
            val update = ReactionUpdate(messageId, reaction, myId)
            val payload = Payload(
                senderId = myId,
                type = Payload.PayloadType.REACTION,
                data = Json.encodeToString(update).toByteArray()
            )

            val transport = transportManager.selectBestTransport(message.chatId).firstOrNull()
                ?: return@withContext Result.failure(Exception("No available transport"))

            val sendResult = transport.sendPayload(message.chatId, payload)
            if (sendResult.isFailure) {
                return@withContext sendResult
            }

            messageDao.updateReaction(messageId, reaction)

            Logger.d("ReactionRepository -> Reaction ${reaction ?: "removed"} for message: $messageId")
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e("ReactionRepository -> Failed to add reaction to message: $messageId", e)
            Result.failure(e)
        }
    }

}
