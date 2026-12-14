package com.p2p.meshify.domain.repository

import com.p2p.meshify.domain.model.DeleteType
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.security.model.SecurityEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * A peer's avatar hash plus a monotonically increasing revision. The revision
 * makes a re-published hash observable to StateFlow collectors when the avatar
 * file arrives after the hash was first advertised.
 */
data class PeerAvatarHash(
    val hash: String,
    val revision: Long,
)

/**
 * Domain-level repository interface for chat operations.
 *
 * Note: This interface is now a facade that delegates to specialized repositories:
 * - MessageRepository: Sending/receiving messages
 * - ChatManagementRepository: Chat CRUD operations
 * - PendingMessageRepository: Pending message queue
 * - MessageAttachmentRepository: Attachments (albums)
 * - ReactionRepository: Message reactions
 */
interface IChatRepository {
    val onlinePeers: Flow<Set<String>>

    /** Peers currently composing a message. A StateFlow so the UI sees the initial empty set. */
    val typingPeers: StateFlow<Set<String>>

    /** Advertise whether the local user is typing to [peerId]. */
    suspend fun sendTypingStatus(
        peerId: String,
        isTyping: Boolean,
    ): Result<Unit>

    /**
     * Peer avatar hashes learned from handshakes and discovery events, keyed by
     * the transport peer id. A peer with no avatar has no entry; the file itself
     * stays content-addressed on disk and is resolved by the avatar components.
     */
    val peerAvatarHashes: StateFlow<Map<String, PeerAvatarHash>>

    /**
     * Flow of security events that should be shown to the user.
     * Currently only emits MessageSendFailed events.
     *
     * TODO: Remove if unused after 2026-07
     *       Consumed by ChatMessagesViewModel and ChatViewModel.
     *       If both consumers migrate to direct error handling, this can be removed.
     */
    val securityEvents: SharedFlow<SecurityEvent>

    // Message sending
    suspend fun sendMessage(
        peerId: String,
        peerName: String,
        text: String,
        replyToId: String? = null,
    ): Result<Unit>

    /**
     * Replays the just-failed send WITHOUT encryption. Used after the user
     * explicitly confirms "Send unencrypted" in response to a
     * [com.p2p.meshify.core.crypto.PeerUnsupportedEncryptionException].
     * Only valid for plain TEXT; album/file sends must not bypass encryption
     * via this path because we have no way to surface the same confirmation
     * mid-upload.
     */
    suspend fun sendMessageUnencrypted(
        peerId: String,
        peerName: String,
        text: String,
        replyToId: String? = null,
    ): Result<Unit>

    suspend fun sendGroupedMessage(
        peerId: String,
        peerName: String,
        caption: String,
        attachments: List<Pair<ByteArray, MessageType>>,
        replyToId: String? = null,
    ): Result<Unit>

    // File upload with progress tracking
    suspend fun sendFileWithProgress(
        messageId: String,
        peerId: String,
        peerName: String,
        file: File,
        fileType: MessageType,
        caption: String = "",
        replyToId: String? = null,
        progressCallback: ((Int) -> Unit)? = null,
    ): Result<Unit>

    // Chat management
    suspend fun deleteMessage(
        messageId: String,
        deleteType: DeleteType,
    ): Result<Unit>

    /** Reverses soft deletes for the given ids. Returns the number restored. */
    suspend fun restoreMessages(messageIds: Set<String>): Result<Int>

    suspend fun deleteChat(peerId: String)

    suspend fun markChatAsRead(peerId: String)

    // Reactions
    suspend fun addReaction(
        messageId: String,
        reaction: String?,
    ): Result<Unit>

    // System
    suspend fun sendSystemCommand(
        peerId: String,
        command: String,
    ): Result<Unit>

    suspend fun handleIncomingPayload(
        peerId: String,
        payload: Payload,
    )

    suspend fun retryPendingMessages(peerId: String): Result<Unit>
}
