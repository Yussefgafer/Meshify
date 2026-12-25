package com.p2p.meshify.feature.chat

import android.content.Context
import android.net.Uri
import androidx.compose.ui.platform.ClipboardManager
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.crypto.KeystoreUnavailableException
import com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.data.repository.ChatRepositoryImpl
import com.p2p.meshify.core.data.repository.MessageSendInProgressException
import com.p2p.meshify.core.data.repository.PeerPublicKeyUnavailableException
import com.p2p.meshify.core.data.repository.PeerUnsupportedEncryptionException
import com.p2p.meshify.core.ui.model.StagedAttachment
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.domain.model.AppConstants
import com.p2p.meshify.domain.model.DeleteType
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.OutgoingAttachment
import com.p2p.meshify.domain.model.TransportType
import com.p2p.meshify.domain.repository.IChatRepository
import com.p2p.meshify.domain.security.model.SecurityEvent
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

/** Debounce interval for search input to avoid excessive DB queries */
private const val SEARCH_DEBOUNCE_MS = 300L

/** Messages loaded per page: initial window and every "load older" page */
private const val MESSAGE_PAGE_SIZE = 100

/** Maximum number of attachments that can be staged before sending */
internal const val MAX_STAGED_ATTACHMENTS = 10

/**
 * One-shot event emitted after older history is prepended, carrying the number
 * of inserted items so the screen can restore scroll position without a jump.
 */
data class HistoryPrepended(
    val count: Int,
)

/** Maximum number of transport type entries to keep in state map */
private const val TRANSPORT_HISTORY_MAX_SIZE = 100

/** Backoff for re-subscribing to the live message window after a failure */
private const val OBSERVATION_RETRY_BASE_MS = 1_000L
private const val OBSERVATION_RETRY_MAX_MS = 16_000L
private const val OBSERVATION_MAX_BACKOFF_SHIFT = 4

data class ChatUiState(
    val isLoading: Boolean = true,
    val messages: List<MessageEntity> = emptyList(),
    val attachmentsByGroupId: Map<String, List<MessageAttachmentEntity>> = emptyMap(),
    val replyById: Map<String, MessageEntity> = emptyMap(),
    val hasNoMoreHistory: Boolean = false,
    val isOnline: Boolean = false,
    /** Whether the peer is composing; shown in the top bar instead of presence text. */
    val isPeerTyping: Boolean = false,
    /** Peer avatar hash learned from handshake/discovery; null renders the initials polygon. */
    val avatarHash: String? = null,
    /** Bumped when the avatar file arrives, forcing the avatar to re-resolve. */
    val avatarRevision: Long = 0L,
    val inputText: String = "",
    val draftText: String = "",
    val replyTo: MessageEntity? = null,
    val stagedAttachments: List<StagedAttachment> = emptyList(),
    val isStagingAttachment: Boolean = false,
    val isSending: Boolean = false,
    val sendError: String? = null,
    val failedMessageId: String? = null,
    /** An incoming message could not be decrypted. Kept separate from sendError
     *  so it never clears the user's outgoing retry state. */
    val decryptionError: String? = null,
    /** Bumped per decryption failure so a repeated snackbar message restarts its effect. */
    val decryptionErrorToken: Long = 0L,
    val uploadError: String? = null,
    val transportUsed: Map<String, TransportType> = emptyMap(),
    val successMessage: String? = null,
    /** Live message-window observation failed; shown with a retry action.
     *  Kept separate from sendError whose retry replays a failed message. */
    val messagesError: String? = null,
    /** A send rolled back because the peer key had not arrived. Its text and
     *  reply target are kept so the Snackbar's Retry actually re-sends it. */
    val pendingKeyRetry: PendingKeyRetry? = null,
    /** A pinned peer advertised a different key; the confirmation dialog waits
     *  for the user's decision before anything is replaced. */
    val pendingKeyChange: Boolean = false,
    /** This device's security key could not be loaded; drives a persistent warning banner. */
    val keystoreUnavailable: Boolean = false,
    /** One-shot undo for the latest successful DELETE_FOR_ME batch. */
    val pendingUndoDelete: PendingUndoDelete? = null,
    /** Delete/undo failures, kept separate from sendError so the Snackbar is accurate. */
    val deleteError: String? = null,
    /** Message jumped to from search; highlighted until the one-shot token is consumed. */
    val jumpTargetId: String? = null,
    /** Incremented per jump so the list re-runs its scroll effect after rotation. */
    val jumpToken: Long = 0L,
    /** The jumped-to message was deleted before the list could scroll to it. */
    val jumpError: String? = null,
)

/** A batch of reversible deletes. [token] identifies the Snackbar so stale actions no-op. */
data class PendingUndoDelete(
    val token: Long,
    val messageIds: Set<String>,
    val count: Int,
)

/** Holds a send whose encryption was rolled back while waiting for a peer key. */
data class PendingKeyRetry(
    val text: String,
    val replyTo: MessageEntity?,
)

@OptIn(FlowPreview::class)
@HiltViewModel
class ChatViewModel
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val savedStateHandle: SavedStateHandle,
        private val repository: IChatRepository,
    ) : ViewModel() {
        // Peer ID and name from navigation arguments via SavedStateHandle
        val peerId: String = savedStateHandle.get<String>("peerId") ?: ""
        val peerName: String = savedStateHandle.get<String>("peerName") ?: context.getString(R.string.default_peer_name)

        // Draft seeded by a failed-reply notification retry (one-shot, via MainActivity)
        private val initialDraft: String? = savedStateHandle.get<String>("draftText")

        // Resolves current transport type from app-level state for outgoing messages
        private var transportTypeProvider: (() -> TransportType)? = null

        fun setTransportTypeProvider(provider: () -> TransportType) {
            transportTypeProvider = provider
        }

        // Helper to access repository methods that are only available on ChatRepositoryImpl
        // (query methods are not part of IChatRepository interface to avoid data-type coupling in domain layer)
        private val chatRepo: ChatRepositoryImpl get() = repository as ChatRepositoryImpl

        private val _uiState = MutableStateFlow(ChatUiState())
        val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

        // Identifies the current undo Snackbar; a stale action never restores a newer batch.
        private var undoToken = 0L

        private val stageMutex = Mutex()

        // Number of staging operations in flight; isStagingAttachment stays true
        // until the last one finishes so overlapping batches cannot clear it early.
        private val activeStagingOperations = AtomicInteger(0)

        // Multi-select mode
        private val _selectedMessages = MutableStateFlow<Set<String>>(emptySet())
        val selectedMessages: StateFlow<Set<String>> = _selectedMessages.asStateFlow()

        val isInSelectionMode: Boolean
            get() = _selectedMessages.value.isNotEmpty()

        // Upload progress tracking - maps messageId to progress percentage (0-100)
        // Throttled to 10 updates/second to avoid unnecessary recompositions
        private val _uploadProgress = MutableStateFlow<Map<String, Int>>(emptyMap())
        val uploadProgress: StateFlow<Map<String, Int>> =
            _uploadProgress
                .sample(100.milliseconds)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

        // ==================== Search State ====================
        private val _searchQuery = MutableStateFlow("")
        val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

        private val _searchResults = MutableStateFlow<List<MessageEntity>>(emptyList())
        val searchResults: StateFlow<List<MessageEntity>> = _searchResults.asStateFlow()

        private val _isSearching = MutableStateFlow(false)
        val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

        private var searchCollectionJob: kotlinx.coroutines.Job? = null

        // Tracks active upload jobs so cancelUpload() can cancel them
        // ConcurrentHashMap for thread safety — invokeOnCompletion may run on a different dispatcher
        private val uploadJobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

        // Ids cancelled by the user: their repository failure must not surface
        // as an error snackbar after the intentional cancellation.
        private val cancelledUploads = ConcurrentHashMap.newKeySet<String>()

        private var messageObservationJob: Job? = null
        private var jumpHighlightJob: Job? = null
        private var typingIdleJob: Job? = null
        private var typingHeartbeatJob: Job? = null
        private var isSendingTyping = false

        // Older-than-window pages, prepended on demand by [loadOlderMessages].
        // Declared BEFORE init {}: the window collector below starts eagerly on
        // Dispatchers.Main.immediate and reads olderPages during construction.
        // Declaring it after init leaves its backing field null at that point and
        // combine() crashes with NPE on null Flow.collect.
        private val olderPages = MutableStateFlow<List<MessageEntity>>(emptyList())
        private var isLoadingOlder = false
        private var hasNoMoreHistory = false

        // One-shot events for the screen to restore scroll position after a history prepend
        private val _historyPrepends = MutableSharedFlow<HistoryPrepended>(extraBufferCapacity = 8)
        val historyPrepends: SharedFlow<HistoryPrepended> = _historyPrepends.asSharedFlow()

        // The shared security flow replays its last event to a new subscriber.
        // Transient events stamped before this ViewModel existed belong to an
        // earlier screen and must not alert again on chat entry.
        private val createdAtNanos = System.nanoTime()

        init {
            initialDraft?.takeIf { it.isNotBlank() }?.let { draft ->
                _uiState.update { it.copy(inputText = draft, draftText = draft) }
            }
            if (peerId.isBlank()) {
                _uiState.update { it.copy(isLoading = false, sendError = context.getString(R.string.error_unknown)) }
            } else {
                // A change retained from an earlier visit still needs a decision
                // even when no fresh conflict event arrives for this ViewModel.
                if (chatRepo.hasPendingKeyChange(peerId)) {
                    showPendingKeyChangeDialog()
                }
                if (chatRepo.isKeystoreUnavailable()) {
                    _uiState.update { it.copy(keystoreUnavailable = true) }
                }

                // Windowed paging: observe only the latest MESSAGE_PAGE_SIZE messages;
                // older pages are prepended on demand via loadOlderMessages().
                observeMessageWindow()

                // Batched album attachments: one IN query per change of the visible groupIds
                // instead of one query per album bubble. Entries for groups still visible persist.
                viewModelScope.launch {
                    _uiState
                        .map { state ->
                            state.messages
                                .mapNotNull { it.groupId }
                                .filter { it.isNotBlank() }
                                .distinct()
                        }.distinctUntilChanged()
                        .collectLatest { groupIds ->
                            if (groupIds.isEmpty()) return@collectLatest
                            val fetched =
                                withContext(Dispatchers.IO) {
                                    chatRepo.getAttachmentsForGroups(groupIds)
                                }.groupBy { it.messageId.orEmpty() }
                            _uiState.update { state ->
                                val visible = groupIds.toSet()
                                val merged = (state.attachmentsByGroupId + fetched).filterKeys { it in visible }
                                state.copy(attachmentsByGroupId = merged)
                            }
                        }
                }

                // Reply previews that fall outside the loaded window: resolve
                // by id on every message change and replace the cache, so a
                // soft-delete (or removal) of a cached quoted row propagates
                // instead of leaving its stale text on screen. Targets that
                // truly do not exist stay absent — the bubble handles null.
                viewModelScope.launch {
                    _uiState
                        .map { state ->
                            val inWindow = state.messages.mapTo(mutableSetOf()) { it.id }
                            state.messages
                                .mapNotNull { it.replyToId }
                                .filter { it !in inWindow }
                                .distinct()
                        }.collectLatest { missingIds ->
                            val resolved =
                                if (missingIds.isEmpty()) {
                                    emptyMap()
                                } else {
                                    withContext(Dispatchers.IO) {
                                        chatRepo.getMessagesByIds(missingIds)
                                    }.associateBy { it.id }
                                }
                            _uiState.update { it.copy(replyById = resolved) }
                        }
                }

                // Collect online status
                viewModelScope.launch {
                    repository.onlinePeers.collect { online ->
                        _uiState.update { it.copy(isOnline = online.contains(peerId)) }
                    }
                }

                viewModelScope.launch {
                    repository.typingPeers.collect { peers ->
                        _uiState.update { it.copy(isPeerTyping = peers.contains(peerId)) }
                    }
                }

                viewModelScope.launch {
                    repository.peerAvatarHashes.collect { hashes ->
                        val entry = hashes[peerId]
                        _uiState.update {
                            it.copy(
                                avatarHash = entry?.hash,
                                avatarRevision = entry?.revision ?: 0L,
                            )
                        }
                    }
                }

                // Collect security events from repository.
                // SharedFlow is hot and never terminates; errors are handled in repository before emit.
                viewModelScope.launch {
                    repository.securityEvents.collect { event ->
                        // Key conflicts arrive from every transport, not just this chat.
                        if (event.peerId.isNotBlank() && event.peerId != peerId) return@collect
                        // Defensive else: a new EventType added in core:domain
                        // must still be logged instead of silently ignored.
                        @Suppress("REDUNDANT_ELSE_IN_WHEN")
                        when (event.type) {
                            SecurityEvent.EventType.MESSAGE_SEND_FAILED -> {
                                if (event.timestampNanos < createdAtNanos) {
                                    Logger.w("ChatViewModel -> Ignoring a replayed message send failure: ${event.messageId}")
                                    return@collect
                                }
                                _uiState.update {
                                    it.copy(
                                        sendError =
                                            context.getString(
                                                R.string.error_message_send_failed,
                                                context.getString(R.string.error_unknown),
                                            ),
                                        failedMessageId = event.messageId.ifBlank { null },
                                    )
                                }
                                Logger.e("ChatViewModel -> Message send failed: ${event.messageId}")
                            }

                            SecurityEvent.EventType.PEER_KEY_CHANGED -> {
                                // The security flow replays its last event to a
                                // new subscriber, so a conflict that was already
                                // accepted or dismissed must not reopen the
                                // dialog or the error: only a retained change
                                // the user has not decided on is surfaced.
                                if (!chatRepo.hasPendingKeyChange(peerId)) {
                                    Logger.w("ChatViewModel -> Ignoring a replayed peer key change for $peerId; no pending change")
                                    return@collect
                                }
                                showPendingKeyChangeDialog()
                                Logger.w("ChatViewModel -> Rejected a differing peer key; the pinned key was kept")
                            }

                            SecurityEvent.EventType.SIGNATURE_VERIFICATION_FAILED -> {
                                if (event.timestampNanos < createdAtNanos) {
                                    Logger.w("ChatViewModel -> Ignoring a replayed signature verification failure: ${event.messageId}")
                                    return@collect
                                }
                                _uiState.update {
                                    it.copy(
                                        sendError = context.getString(R.string.error_signature_verification_failed),
                                        failedMessageId = null,
                                        pendingKeyRetry = null,
                                    )
                                }
                                Logger.e("ChatViewModel -> Rejected an unverified message: ${event.messageId}")
                            }

                            SecurityEvent.EventType.DECRYPTION_FAILED -> {
                                if (event.timestampNanos < createdAtNanos) {
                                    Logger.w("ChatViewModel -> Ignoring a replayed decryption failure: ${event.messageId}")
                                    return@collect
                                }
                                _uiState.update {
                                    it.copy(
                                        decryptionError = context.getString(R.string.chat_message_decryption_failed),
                                        decryptionErrorToken = it.decryptionErrorToken + 1,
                                    )
                                }
                                Logger.e("ChatViewModel -> Could not decrypt a message: ${event.messageId}")
                            }

                            SecurityEvent.EventType.KEYSTORE_UNAVAILABLE -> {
                                _uiState.update { it.copy(keystoreUnavailable = true) }
                                Logger.e("ChatViewModel -> Device security key is unavailable")
                            }

                            else -> {
                                Logger.w("ChatViewModel -> Unhandled security event type: ${event.type}")
                            }
                        }
                    }
                }
            }
        }

        /**
         * Observes the live message window and re-subscribes on failure.
         *
         * A collect that throws (or completes) used to end the only subscriber,
         * leaving the chat empty for the rest of this ViewModel's lifetime. The
         * loop below keeps it alive with capped exponential backoff, exposes a
         * retryable error, and treats badge clearing as best-effort so a DB write
         * failure there cannot kill the window observer.
         */
        private fun observeMessageWindow() {
            messageObservationJob?.cancel()
            messageObservationJob =
                viewModelScope.launch {
                    var backoffStep = 0
                    while (isActive) {
                        try {
                            combine(
                                olderPages,
                                chatRepo.observeLatestMessages(peerId, MESSAGE_PAGE_SIZE),
                            ) { older, latest ->
                                (older + latest).distinctBy { it.id }.sortedBy { it.timestamp }
                            }.collect { messages ->
                                backoffStep = 0
                                Logger.d("ChatViewModel -> Window updated: ${messages.size} messages for peer $peerId")
                                _uiState.update {
                                    it.copy(isLoading = false, messages = messages, messagesError = null)
                                }
                                // This screen is actively observing the table, so keep the
                                // badge cleared live. Failure here is non-fatal: never let
                                // it tear down the message observer.
                                try {
                                    chatRepo.markChatAsRead(peerId)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Logger.w("ChatViewModel -> Could not mark chat as read for $peerId: ${e.message}")
                                }
                            }
                            // Room flows never complete normally; resubscribe anyway rather
                            // than leaving a permanently empty window.
                            Logger.w("ChatViewModel -> Message window observer completed for $peerId; resubscribing")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Logger.e("ChatViewModel -> Failed to observe messages for peer $peerId (attempt ${backoffStep + 1})", e)
                        }

                        _uiState.update {
                            it.copy(isLoading = false, messagesError = context.getString(R.string.chat_messages_load_error_desc))
                        }
                        val backoff =
                            minOf(
                                OBSERVATION_RETRY_BASE_MS shl minOf(backoffStep, OBSERVATION_MAX_BACKOFF_SHIFT),
                                OBSERVATION_RETRY_MAX_MS,
                            )
                        backoffStep = minOf(backoffStep + 1, OBSERVATION_MAX_BACKOFF_SHIFT)
                        delay(backoff)
                        _uiState.update { it.copy(isLoading = true) }
                    }
                }
        }

        /** Explicit retry from the error state — clears the error and shows the
         *  loading indicator before cancelling any pending backoff. */
        fun retryMessageObservation() {
            _uiState.update { it.copy(messagesError = null, isLoading = true) }
            observeMessageWindow()
        }

        fun onInputChanged(text: String) {
            _uiState.update { it.copy(inputText = text, draftText = text) }
            typingIdleJob?.cancel()
            if (text.isBlank()) {
                notifyTyping(false)
            } else {
                notifyTyping(true)
                typingIdleJob =
                    viewModelScope.launch {
                        delay(AppConfig.ChatUi.TYPING_IDLE_TIMEOUT_MS)
                        notifyTyping(false)
                    }
            }
        }

        /**
         * Sends TYPING_ON once per burst and refreshes it with a heartbeat so a
         * long continuous message keeps the peer's indicator alive. Repeats only
         * reset the idle timer; OFF cancels both timers at once.
         */
        private fun notifyTyping(isTyping: Boolean) {
            if (isTyping == isSendingTyping) return
            isSendingTyping = isTyping
            viewModelScope.launch { repository.sendTypingStatus(peerId, isTyping) }
            if (!isTyping) {
                typingHeartbeatJob?.cancel()
                typingHeartbeatJob = null
            } else {
                typingHeartbeatJob?.cancel()
                typingHeartbeatJob =
                    viewModelScope.launch {
                        while (isActive) {
                            delay(AppConfig.ChatUi.TYPING_HEARTBEAT_MS)
                            repository.sendTypingStatus(peerId, true)
                        }
                    }
            }
        }

        override fun onCleared() {
            typingIdleJob?.cancel()
            typingHeartbeatJob?.cancel()
            if (isSendingTyping) {
                // Best-effort OFF on teardown; the peer also clears on link loss.
                viewModelScope.launch(NonCancellable) { repository.sendTypingStatus(peerId, false) }
                isSendingTyping = false
            }
            super.onCleared()
        }

        /**
         * P2-11: Restore draft text from ViewModel state.
         * Called when the Composable is first created to sync with saved state.
         */
        fun restoreDraftText(text: String) {
            _uiState.update { it.copy(draftText = text) }
        }

        fun setReplyTo(message: MessageEntity?) {
            _uiState.update { it.copy(replyTo = message) }
        }

        fun sendMessage() {
            val state = _uiState.value
            // This device cannot load its own security key, so no send is
            // attempted. The persistent banner names the cause.
            if (state.keystoreUnavailable) return
            val hasText = state.inputText.isNotBlank()
            val hasAttachments = state.stagedAttachments.isNotEmpty()

            if (!hasText && !hasAttachments) return
            // Concurrent-send guard only. No wall-clock debounce: a deliberate Retry tap is never swallowed.
            if (state.isSending) return
            typingIdleJob?.cancel()
            notifyTyping(false)
            _uiState.update {
                it.copy(
                    isSending = true, // Set synchronously BEFORE launch so two rapid taps cannot both pass the guard
                    sendError = null,
                    pendingKeyRetry = null,
                )
            }

            viewModelScope.launch {
                try {
                    // Capture transport type before sending — race-free, no delay needed
                    val transportType = transportTypeProvider?.invoke() ?: TransportType.LAN

                    if (hasAttachments) {
                        // Send grouped message with attachments
                        val attachments =
                            state.stagedAttachments.map {
                                OutgoingAttachment(bytes = it.bytes, type = it.type, fileName = it.fileName)
                            }
                        val result = repository.sendGroupedMessage(peerId, peerName, state.inputText, attachments, state.replyTo?.id)
                        if (result.isFailure) {
                            val errorMessage = sendFailureMessage(result.exceptionOrNull())
                            // Albums have no single replayable payload — no Retry id offered
                            _uiState.update {
                                it.copy(isSending = false, sendError = errorMessage, inputText = state.inputText, failedMessageId = null)
                            }
                            return@launch
                        }
                        // Remove only the snapshot that was sent, under the staging
                        // mutex, so a batch staged while this send was in flight
                        // survives. Identity matching keeps a newly staged item
                        // that reuses a sent URI. The caption clears as it did
                        // for the sent message; the reply target clears only
                        // when it is still the one that was sent, so a target
                        // set during the send survives for the next message.
                        val sentAttachments = state.stagedAttachments
                        stageMutex.withLock {
                            _uiState.update { current ->
                                val remaining =
                                    current.stagedAttachments.filterNot { staged ->
                                        sentAttachments.any { it === staged }
                                    }
                                current.copy(
                                    inputText = "",
                                    draftText = "",
                                    replyTo =
                                        if (current.replyTo?.id == state.replyTo?.id) null else current.replyTo,
                                    stagedAttachments = remaining,
                                )
                            }
                        }
                    } else {
                        // Send text message
                        val result = repository.sendMessage(peerId, peerName, state.inputText, state.replyTo?.id)
                        if (result.isFailure) {
                            if (result.exceptionOrNull() is KeystoreUnavailableException) {
                                // This device cannot load its own identity. The peer is not
                                // at fault and there is no meaningful retry without repair.
                                _uiState.update {
                                    it.copy(
                                        isSending = false,
                                        sendError = context.getString(R.string.error_device_identity_unavailable),
                                        failedMessageId = null,
                                        pendingKeyRetry = null,
                                        inputText = state.inputText,
                                        draftText = state.inputText,
                                        replyTo = state.replyTo,
                                        keystoreUnavailable = true,
                                    )
                                }
                                return@launch
                            }
                            // A peer that advertised no key cannot receive an
                            // encrypted message. The send is refused; there is no
                            // plaintext fallback to offer.
                            if (result.exceptionOrNull() is PeerUnsupportedEncryptionException) {
                                _uiState.update {
                                    it.copy(
                                        isSending = false,
                                        sendError = context.getString(R.string.error_peer_encryption_unsupported),
                                        failedMessageId = null,
                                        inputText = state.inputText,
                                        draftText = state.inputText,
                                        replyTo = state.replyTo,
                                    )
                                }
                                return@launch
                            }
                            if (result.exceptionOrNull() is PeerPublicKeyUnavailableException) {
                                _uiState.update {
                                    it.copy(
                                        isSending = false,
                                        sendError = context.getString(R.string.error_encryption_key_pending),
                                        failedMessageId = null, // Placeholder row was rolled back — no stale failed-id to highlight
                                        inputText = state.inputText,
                                        draftText = state.inputText,
                                        replyTo = state.replyTo,
                                        pendingKeyRetry = PendingKeyRetry(state.inputText, state.replyTo),
                                    )
                                }
                                return@launch
                            }
                            val errorMessage = sendFailureMessage(result.exceptionOrNull())
                            val failedId = resolveFailedMessageId()
                            _uiState.update {
                                it
                                    .copy(
                                        isSending = false,
                                        sendError = errorMessage,
                                        inputText = state.inputText,
                                        failedMessageId = failedId,
                                    )
                            }
                            return@launch
                        }
                        _uiState.update { it.copy(inputText = "", draftText = "", replyTo = null) }
                    }

                    // Record transport type for the newly sent message.
                    // The repository insert is synchronous (suspend), so the message is already in the DB.
                    // This label is cosmetic metadata for a send that already
                    // succeeded: a failed read here must only be logged, never
                    // reach the send catch (which would restore the sent text
                    // as if the send had failed) or its failed-message lookup.
                    try {
                        val currentMessages = chatRepo.observeLatestMessages(peerId, MESSAGE_PAGE_SIZE).first()
                        val lastSentMessage = currentMessages.firstOrNull { it.isFromMe } // window is DESC — newest first
                        if (lastSentMessage != null) {
                            _uiState.update { currentState ->
                                val updated = currentState.transportUsed + (lastSentMessage.id to transportType)
                                // Cap map size to prevent unbounded growth
                                val capped =
                                    if (updated.size > TRANSPORT_HISTORY_MAX_SIZE) {
                                        // Keep only the most recent entries by dropping oldest
                                        updated.toList().takeLast(TRANSPORT_HISTORY_MAX_SIZE).toMap()
                                    } else {
                                        updated
                                    }
                                currentState.copy(transportUsed = capped)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logger.w("ChatViewModel -> Could not record transport used for peer $peerId: ${e.message}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.e("ChatViewModel -> Failed to send message", e)
                    // Surface the send error and restore the draft text on failure
                    val errorMessage =
                        when {
                            e.message?.contains("offline", ignoreCase = true) == true -> {
                                context.getString(R.string.error_peer_offline_message_saved)
                            }

                            e.message?.contains("network", ignoreCase = true) == true ||
                                e.message?.contains("connection", ignoreCase = true) == true -> {
                                context.getString(R.string.error_network_retry)
                            }

                            else -> {
                                sendFailureMessage(e)
                            }
                        }
                    val failedId = if (hasAttachments) null else resolveFailedMessageId()
                    _uiState.update {
                        it.copy(
                            isSending = false,
                            sendError = errorMessage,
                            inputText = state.inputText, // Restore text on failure
                            failedMessageId = failedId,
                            keystoreUnavailable = it.keystoreUnavailable || e is KeystoreUnavailableException,
                        )
                    }
                } finally {
                    // Re-enable button on success (text is cleared, so button will be disabled anyway)
                    _uiState.update { it.copy(isSending = false) }
                }
            }
        }

        /**
         * P0-08: Replays the ORIGINAL payload of the failed message identified by
         * [messageId], read back from the repository — never whatever currently
         * sits in the input box. Input text and staged attachments are untouched.
         */
        fun retryFailedMessage(messageId: String) {
            if (_uiState.value.keystoreUnavailable) return
            if (_uiState.value.isSending) return // Same concurrent-send guard as sendMessage()

            viewModelScope.launch {
                _uiState.update { it.copy(isSending = true, sendError = null, failedMessageId = messageId) }
                try {
                    val result = chatRepo.retryFailedMessage(messageId, peerName)
                    if (result.isFailure) {
                        val cause = result.exceptionOrNull()
                        val errorMessage = sendFailureMessage(cause)
                        _uiState.update {
                            it.copy(
                                isSending = false,
                                sendError = errorMessage,
                                failedMessageId = messageId,
                                keystoreUnavailable = it.keystoreUnavailable || cause is KeystoreUnavailableException,
                            )
                        }
                    } else {
                        _uiState.update { it.copy(isSending = false, failedMessageId = null) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.e("ChatViewModel -> Retry failed for message $messageId", e)
                    val errorMessage = sendFailureMessage(e)
                    _uiState.update {
                        it.copy(
                            isSending = false,
                            sendError = errorMessage,
                            failedMessageId = messageId,
                            keystoreUnavailable = it.keystoreUnavailable || e is KeystoreUnavailableException,
                        )
                    }
                }
            }
        }

        /**
         * Maps a send failure to a localized, user-facing message. Raw exception
         * text is never shown: crypto exceptions embed internal peer ids in
         * fixed English text, so only the typed causes get a dedicated string
         * and everything else falls back to a localized generic message.
         */
        private fun sendFailureMessage(cause: Throwable?): String =
            when (cause) {
                is MessageSendInProgressException -> {
                    context.getString(R.string.error_message_send_in_progress)
                }

                is KeystoreUnavailableException -> {
                    context.getString(R.string.error_device_identity_unavailable)
                }

                is PeerUnsupportedEncryptionException -> {
                    context.getString(R.string.error_peer_encryption_unsupported)
                }

                is PeerPublicKeyUnavailableException -> {
                    context.getString(R.string.error_encryption_key_pending)
                }

                else -> {
                    context.getString(
                        R.string.error_message_send_failed,
                        context.getString(R.string.error_unknown),
                    )
                }
            }

        /**
         * P0-08: Id of the most recent outgoing message persisted as FAILED —
         * captured whenever a send failure is surfaced so Retry can replay
         * exactly that message.
         */
        private suspend fun resolveFailedMessageId(): String? =
            try {
                chatRepo
                    .observeLatestMessages(peerId, MESSAGE_PAGE_SIZE)
                    .first()
                    .firstOrNull { it.isFromMe && it.status == MessageStatus.FAILED } // window is DESC — newest first
                    ?.id
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The send failure is already being surfaced by the caller; a
                // failed lookup here must not replace it with an uncaught error.
                Logger.w("ChatViewModel -> Could not resolve failed message for peer $peerId: ${e.message}")
                null
            }

        fun stageAttachment(
            uri: Uri,
            type: MessageType,
        ) {
            stageAttachments(listOf(uri), type)
        }

        /**
         * Stages a batch of attachments in selection order. The whole
         * operation (sequential byte reads plus the capped append) runs under
         * [stageMutex], so overlapping batches append in launch order instead
         * of completion order. Unreadable items and items dropped by the cap
         * surface a message through the uploadError Snackbar channel; a batch
         * that both fails to read and overflows the cap reports both causes.
         */
        fun stageAttachments(
            uris: List<Uri>,
            type: MessageType,
        ) {
            if (uris.isEmpty()) return
            viewModelScope.launch {
                beginStagingOperation()
                try {
                    stageMutex.withLock {
                        val read = mutableListOf<StagedAttachment>()
                        var failedCount = 0
                        for (uri in uris) {
                            val bytes = withContext(Dispatchers.IO) { readAttachmentBytes(uri) }
                            if (bytes == null) {
                                failedCount++
                                Logger.e("ChatViewModel -> Failed to read attachment: $uri")
                            } else {
                                val displayName =
                                    withContext(Dispatchers.IO) { readAttachmentDisplayName(uri) }
                                read.add(StagedAttachment(uri, bytes, type, fileName = displayName))
                            }
                        }
                        val current = _uiState.value.stagedAttachments
                        val freeSlots = (MAX_STAGED_ATTACHMENTS - current.size).coerceAtLeast(0)
                        val accepted = read.take(freeSlots)
                        val truncatedCount = read.size - accepted.size
                        if (accepted.isNotEmpty()) {
                            _uiState.update { it.copy(stagedAttachments = current + accepted) }
                        }
                        if (failedCount > 0 && truncatedCount > 0) {
                            _uiState.update {
                                it.copy(
                                    uploadError =
                                        context.getString(
                                            R.string.chat_attachment_read_failed_and_truncated,
                                            failedCount,
                                            truncatedCount,
                                            MAX_STAGED_ATTACHMENTS,
                                        ),
                                )
                            }
                        } else if (failedCount > 0) {
                            _uiState.update {
                                it.copy(uploadError = context.getString(R.string.chat_attachment_read_failed))
                            }
                        } else if (truncatedCount > 0) {
                            onAttachmentLimitReached()
                        }
                    }
                } finally {
                    endStagingOperation()
                }
            }
        }

        /** Surfaces the staging-limit message when an attach tap finds no free slot. */
        fun onAttachmentLimitReached() {
            _uiState.update {
                it.copy(uploadError = context.getString(R.string.chat_attachment_limit_reached, MAX_STAGED_ATTACHMENTS))
            }
        }

        /** Surfaces a picker result whose launch config was lost instead of dropping the pick silently. */
        fun onMissingPickerConfig() {
            _uiState.update {
                it.copy(uploadError = context.getString(R.string.chat_attachment_picker_result_lost))
            }
        }

        private fun beginStagingOperation() {
            if (activeStagingOperations.incrementAndGet() == 1) {
                _uiState.update { it.copy(isStagingAttachment = true) }
            }
        }

        private fun endStagingOperation() {
            if (activeStagingOperations.decrementAndGet() == 0) {
                _uiState.update { it.copy(isStagingAttachment = false) }
            }
        }

        /**
         * Reads the picker's display name for [uri]. The content resolver is
         * the only source of the original file name; providers that do not
         * expose it fall back to the URI's last path segment, and a failure
         * here must never lose the attachment itself, so every failure path
         * returns null and the send path supplies a type-based fallback.
         */
        private fun readAttachmentDisplayName(uri: Uri): String? {
            return try {
                var displayName: String? = null
                context.contentResolver
                    .query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val columnIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (columnIndex >= 0) displayName = cursor.getString(columnIndex)
                        }
                    }
                displayName
                    ?.substringAfterLast('/')
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: uri.lastPathSegment
                        ?.substringAfterLast('/')
                        ?.takeIf { it.isNotBlank() && '.' in it }
            } catch (e: SecurityException) {
                Logger.e("ChatViewModel -> SecurityException reading display name: $uri", e)
                null
            } catch (e: Exception) {
                Logger.e("ChatViewModel -> Failed to read display name: $uri", e)
                null
            }
        }

        /** Reads bytes from a content URI safely via streaming copy that aborts over the size limit. */
        private fun readAttachmentBytes(uri: Uri): ByteArray? {
            return try {
                val maxBytes = AppConstants.MAX_FILE_SIZE_BYTES
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val buffer = ByteArray(8 * 1024)
                    var total = 0L
                    val out = java.io.ByteArrayOutputStream()
                    var read: Int
                    while (stream.read(buffer).also { read = it } != -1) {
                        total += read
                        if (total > maxBytes) {
                            Logger.e("ChatViewModel -> File too large: > $maxBytes bytes")
                            return null
                        }
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
            } catch (e: SecurityException) {
                Logger.e("ChatViewModel -> SecurityException reading URI: $uri", e)
                null
            } catch (e: java.io.FileNotFoundException) {
                Logger.e("ChatViewModel -> File not found: $uri", e)
                null
            } catch (e: Exception) {
                Logger.e("ChatViewModel -> Failed to read URI: $uri", e)
                null
            }
        }

        /** Removes the exact staged entry with [id]; duplicate URIs staged separately keep their own entries. */
        fun removeStagedAttachment(id: String) {
            viewModelScope.launch {
                stageMutex.withLock {
                    val current = _uiState.value.stagedAttachments
                    val index = current.indexOfFirst { it.id == id }
                    if (index >= 0) {
                        val updated = current.toMutableList().also { it.removeAt(index) }
                        _uiState.update { it.copy(stagedAttachments = updated) }
                    }
                }
            }
        }

        /**
         * Sends a file with progress tracking.
         * Used for large files where upload progress should be shown to the user.
         *
         * @param messageId Unique ID for this message (generated before calling)
         * @param file The file to upload
         * @param fileType The type of file (IMAGE, VIDEO, FILE, etc.)
         * @param caption Optional caption for the file
         */
        fun sendFileWithProgress(
            messageId: String,
            file: File,
            fileType: MessageType,
            caption: String = "",
        ) {
            // Same device-identity guard as sendMessage and retryFailedMessage:
            // while this device's own key cannot load, no send path may start.
            if (_uiState.value.keystoreUnavailable) return
            val job =
                viewModelScope.launch {
                    try {
                        // Initialize progress to 0
                        _uploadProgress.update { current ->
                            current + (messageId to 0)
                        }

                        // Send file via repository with progress callback
                        val result =
                            repository.sendFileWithProgress(
                                messageId = messageId,
                                peerId = peerId,
                                peerName = peerName,
                                file = file,
                                fileType = fileType,
                                caption = caption,
                                replyToId = _uiState.value.replyTo?.id,
                                progressCallback = { progress ->
                                    // A cancelled reader can still deliver a final tick;
                                    // never resurrect its progress indicator.
                                    if (messageId !in cancelledUploads) {
                                        _uploadProgress.update { current ->
                                            current + (messageId to progress)
                                        }
                                    }
                                },
                            )

                        result
                            .onSuccess {
                                cancelledUploads.remove(messageId)
                                // Remove from progress map on success
                                _uploadProgress.update { current ->
                                    current - messageId
                                }
                            }.onFailure {
                                // Remove from progress map on failure
                                _uploadProgress.update { current ->
                                    current - messageId
                                }
                                // A user cancellation is not a send failure; the
                                // repository may convert cancellation into a
                                // Result.failure before this branch runs.
                                if (cancelledUploads.remove(messageId)) {
                                    Logger.d("ChatViewModel -> Suppressed error for cancelled upload $messageId")
                                } else {
                                    _uiState.update {
                                        it.copy(
                                            uploadError =
                                                context.getString(
                                                    R.string.error_file_send_failed,
                                                    context.getString(R.string.error_unknown),
                                                ),
                                        )
                                    }
                                }
                            }
                    } catch (e: CancellationException) {
                        // Intentional cancellation via cancelUpload() — no error shown
                        Logger.d("ChatViewModel -> File upload cancelled for messageId: $messageId")
                        cancelledUploads.remove(messageId)
                        _uploadProgress.update { current ->
                            current - messageId
                        }
                    } catch (e: Exception) {
                        Logger.e("ChatViewModel -> File upload exception", e)
                        _uploadProgress.update { current ->
                            current - messageId
                        }
                        // Show error to user
                        _uiState.update {
                            it
                                .copy(
                                    uploadError =
                                        context
                                            .getString(
                                                R.string.error_message_send_failed,
                                                context.getString(R.string.error_unknown),
                                            ),
                                )
                        }
                    }
                }
            uploadJobs[messageId] = job
            job.invokeOnCompletion { uploadJobs.remove(messageId) }
        }

        /**
         * Cancels an ongoing file upload.
         * Removes the progress indicator from the UI.
         */
        fun cancelUpload(messageId: String) {
            val job = uploadJobs[messageId] ?: return
            if (!job.isActive) return
            cancelledUploads.add(messageId)
            job.cancel()
            _uploadProgress.update { current ->
                current - messageId
            }
            // The row was already inserted with SENDING/QUEUED status. Mark it
            // FAILED from a non-cancellable scope so it is not stuck. The
            // suppression id is consumed only by the upload's own result
            // handlers, so a false error cannot win a scheduling race.
            viewModelScope.launch(NonCancellable) {
                if (chatRepo.markMessageFailed(messageId).isFailure) {
                    _uiState.update {
                        it.copy(uploadError = context.getString(R.string.chat_cancel_upload_failed))
                    }
                }
            }
            Logger.d("ChatViewModel -> Upload cancelled for messageId: $messageId")
        }

        fun deleteMessage(
            messageId: String,
            deleteType: DeleteType,
        ) {
            viewModelScope.launch {
                val result = repository.deleteMessage(messageId, deleteType)
                if (result.isFailure) {
                    _uiState.update {
                        it.copy(
                            deleteError = context.resources.getQuantityString(R.plurals.chat_delete_failed, 1, 1),
                            sendError = null,
                        )
                    }
                    return@launch
                }
                _uiState.update { state ->
                    state.copy(
                        deleteError = null,
                        transportUsed = state.transportUsed - messageId,
                        pendingUndoDelete =
                            if (deleteType == DeleteType.DELETE_FOR_ME) {
                                PendingUndoDelete(++undoToken, setOf(messageId), 1)
                            } else {
                                state.pendingUndoDelete
                            },
                    )
                }
            }
        }

        /**
         * Undo the current delete batch. The state is cleared before launching so a
         * second tap cannot restore the same ids twice. If the restore fails, the
         * repository's timer still finalizes the delete — the message stays gone.
         */
        fun restoreDeletedMessages(token: Long) {
            val pending = _uiState.value.pendingUndoDelete ?: return
            if (pending.token != token) return
            _uiState.update { it.copy(pendingUndoDelete = null, deleteError = null) }
            viewModelScope.launch {
                val result = repository.restoreMessages(pending.messageIds)
                if (result.isFailure) {
                    _uiState.update {
                        it.copy(deleteError = context.getString(R.string.chat_delete_restore_failed))
                    }
                }
            }
        }

        /**
         * The undo bar closed without a restore (timeout, swipe, or a newer batch).
         * The repository's timer still owns media cleanup; this only clears the
         * one-shot batch so a later, unrelated snackbar cannot revive Undo after
         * the media file has already been removed.
         */
        fun clearUndoDelete(token: Long) {
            if (_uiState.value.pendingUndoDelete?.token == token) {
                _uiState.update { it.copy(pendingUndoDelete = null) }
            }
        }

        fun addReaction(
            messageId: String,
            reaction: String?,
        ) {
            viewModelScope.launch {
                val result = repository.addReaction(messageId, reaction)
                if (result.isFailure) {
                    _uiState.update {
                        it
                            .copy(
                                sendError = context.getString(R.string.error_reaction_failed),
                                failedMessageId = null,
                                pendingKeyRetry = null,
                            )
                    }
                }
            }
        }

        /**
         * Loads one page of messages older than the oldest currently loaded message.
         * Guards concurrent loads; emits [HistoryPrepended] so the UI can hold scroll position.
         */
        fun loadOlderMessages() {
            if (isLoadingOlder || hasNoMoreHistory) return
            val oldestTimestamp =
                _uiState.value.messages
                    .firstOrNull()
                    ?.timestamp ?: return
            if (oldestTimestamp == Long.MAX_VALUE) {
                hasNoMoreHistory = true
                _uiState.update { it.copy(hasNoMoreHistory = true) }
                return
            }
            isLoadingOlder = true
            viewModelScope.launch {
                try {
                    // The DAO cursor is exclusive (timestamp < cursor), so pass
                    // oldest + 1 to include messages sharing the boundary
                    // timestamp; ties already loaded are filtered out below.
                    val loadedIds =
                        (olderPages.value + _uiState.value.messages)
                            .mapTo(mutableSetOf()) { it.id }
                    fun unseenMessages(page: List<MessageEntity>): List<MessageEntity> =
                        page.filter { it.id !in loadedIds }.distinctBy { it.id }

                    val page =
                        withContext(Dispatchers.IO) {
                            chatRepo.getMessagesBefore(peerId, oldestTimestamp + 1, MESSAGE_PAGE_SIZE)
                        }.reversed() // DAO returns DESC — display order is ascending
                    var newMessages = unseenMessages(page)
                    if (newMessages.isEmpty() && page.size == MESSAGE_PAGE_SIZE) {
                        // A full page can consist only of already-loaded rows
                        // sharing the boundary timestamp. Probe strictly older
                        // than that timestamp so older history stays reachable
                        // instead of the cursor saturating on the same ties.
                        val olderProbe =
                            withContext(Dispatchers.IO) {
                                chatRepo.getMessagesBefore(peerId, oldestTimestamp, MESSAGE_PAGE_SIZE)
                            }.reversed()
                        newMessages = unseenMessages(olderProbe)
                    }
                    if (newMessages.isEmpty()) {
                        hasNoMoreHistory = true
                        _uiState.update { it.copy(hasNoMoreHistory = true) }
                        if (page.isNotEmpty()) {
                            Logger.w(
                                "ChatViewModel -> Older page for peer $peerId contained only loaded boundary messages",
                            )
                        }
                    } else {
                        olderPages.value = (newMessages + olderPages.value).distinctBy { it.id }
                        _historyPrepends.emit(HistoryPrepended(newMessages.size))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.e("ChatViewModel -> Failed to load older messages", e)
                } finally {
                    isLoadingOlder = false
                }
            }
        }

        // ==================== Multi-Select Mode Functions ====================

        /**
         * Toggle message selection for multi-select mode.
         */
        fun toggleMessageSelection(messageId: String) {
            viewModelScope.launch {
                val current = _selectedMessages.value
                _selectedMessages.value =
                    if (messageId in current) {
                        current - messageId
                    } else {
                        current + messageId
                    }
            }
        }

        /**
         * Clear all selected messages.
         */
        fun clearSelection() {
            _selectedMessages.value = emptySet()
        }

        /**
         * Delete all selected messages.
         */
        fun deleteSelectedMessages(deleteType: DeleteType) {
            viewModelScope.launch {
                val selectedIds = _selectedMessages.value.toList()
                val deletedIds = mutableSetOf<String>()
                var failedCount = 0
                selectedIds.forEach { messageId ->
                    val result = repository.deleteMessage(messageId, deleteType)
                    if (result.isFailure) {
                        failedCount++
                    } else {
                        deletedIds += messageId
                    }
                }
                _uiState.update { state ->
                    state.copy(
                        deleteError =
                            if (failedCount > 0) {
                                context.resources.getQuantityString(
                                    R.plurals.chat_delete_failed,
                                    failedCount,
                                    failedCount,
                                )
                            } else {
                                null
                            },
                        sendError = null,
                        transportUsed = state.transportUsed.filterKeys { it !in deletedIds },
                        pendingUndoDelete =
                            if (deletedIds.isNotEmpty() && deleteType == DeleteType.DELETE_FOR_ME) {
                                PendingUndoDelete(++undoToken, deletedIds.toSet(), deletedIds.size)
                            } else {
                                state.pendingUndoDelete
                            },
                    )
                }
                clearSelection()
            }
        }

        /**
         * Copy all selected messages to clipboard with ClipboardManager.
         */
        fun copySelectedMessagesToClipboard(clipboard: ClipboardManager) {
            viewModelScope.launch {
                val selectedIds = _selectedMessages.value
                if (selectedIds.isEmpty()) return@launch

                val messages = uiState.value.messages.filter { it.id in selectedIds && it.text != null }
                val textToCopy = messages.joinToString("\n\n") { it.text ?: "" }

                if (textToCopy.isNotBlank()) {
                    clipboard.setText(
                        androidx.compose.ui.text
                            .AnnotatedString(textToCopy),
                    )
                    Logger.d("ChatViewModel -> Copied ${messages.size} messages to clipboard")
                    _uiState.update {
                        it.copy(successMessage = context.getString(R.string.chat_messages_copied, messages.size))
                    }
                }

                clearSelection()
            }
        }

        /**
         * Copy a single message to the clipboard and show a success snackbar.
         */
        fun copyMessageToClipboard(
            clipboard: ClipboardManager,
            messageId: String,
        ) {
            viewModelScope.launch {
                val message = uiState.value.messages.find { it.id == messageId } ?: return@launch
                val text = message.text ?: return@launch
                clipboard.setText(
                    androidx.compose.ui.text
                        .AnnotatedString(text),
                )
                _uiState.update { it.copy(successMessage = context.getString(R.string.chat_messages_copied, 1)) }
            }
        }

        /**
         * Replays a send that was rolled back while the peer key was pending.
         * The placeholder message row was deleted, so there is no id to retry —
         * restore the original text/reply target and run the normal send path.
         */
        fun retryKeyPendingSend() {
            val pending = _uiState.value.pendingKeyRetry ?: return
            _uiState.update {
                it.copy(
                    pendingKeyRetry = null,
                    sendError = null,
                    inputText = pending.text,
                    draftText = pending.text,
                    replyTo = pending.replyTo,
                )
            }
            sendMessage()
        }

        /**
         * Shows the key-change confirmation and clears any unrelated send error
         * so the dialog is the only thing asking for a decision. Calling this
         * while the dialog is already open is a no-op: a newer error that
         * arrived after the dialog opened must survive a repeated conflict
         * event for the same pending change.
         */
        private fun showPendingKeyChangeDialog() {
            _uiState.update { state ->
                if (state.pendingKeyChange) return@update state
                state.copy(
                    pendingKeyChange = true,
                    sendError = null,
                    failedMessageId = null,
                    pendingKeyRetry = null,
                )
            }
        }

        /**
         * Replaces this peer's pinned key with the rejected one retained from
         * the last conflict. Only runs while the confirmation dialog is open,
         * so the pinned key can never be replaced without an explicit choice.
         * The dialog closes before the accept runs so a second tap cannot start
         * a parallel accept; when the repository applies nothing an honest
         * "not applied" error tells the user it failed.
         */
        fun acceptKeyChange() {
            if (!_uiState.value.pendingKeyChange) return
            _uiState.update { it.copy(pendingKeyChange = false) }
            viewModelScope.launch {
                val replaced = chatRepo.acceptPeerKeyChange(peerId)
                if (replaced) {
                    Logger.i("ChatViewModel -> Peer key replaced for $peerId after explicit accept")
                } else {
                    _uiState.update {
                        it.copy(
                            sendError = context.getString(R.string.error_key_change_not_applied),
                        )
                    }
                    Logger.e("ChatViewModel -> Pending peer key change for $peerId was not applied")
                }
            }
        }

        /**
         * Closes the key-change confirmation without replacing anything: the
         * pinned key stays and any error that arrived after the dialog opened
         * remains visible. The retained change is dropped so a replayed
         * conflict event cannot reopen the dialog on the next chat entry.
         */
        fun dismissKeyChange() {
            chatRepo.rejectPeerKeyChange(peerId)
            _uiState.update { it.copy(pendingKeyChange = false) }
        }

        /**
         * Clears the send error message.
         */
        fun clearError() {
            _uiState.update { it.copy(sendError = null, pendingKeyRetry = null) }
        }

        /** Clears the decryption failure message after it has been shown. */
        fun clearDecryptionError() {
            _uiState.update { it.copy(decryptionError = null) }
        }

        /**
         * Clear the upload error message after it has been shown.
         */
        fun clearUploadError() {
            _uiState.update { it.copy(uploadError = null) }
        }

        /**
         * Clear a delete/undo error after it has been shown. Deliberately leaves
         * pendingUndoDelete intact — the delete itself may still be undoable.
         */
        fun clearDeleteError() {
            _uiState.update { it.copy(deleteError = null) }
        }

        /**
         * Clear the success message after it has been shown.
         */
        fun clearSuccessMessage() {
            _uiState.update { it.copy(successMessage = null) }
        }

        // ==================== Search Functions ====================

        /**
         * Start search mode in the chat. Collects search results from the database.
         */
        fun startSearch() {
            _isSearching.value = true
            _searchQuery.value = ""
            _searchResults.value = emptyList()

            // Cancel any previous search job
            searchCollectionJob?.cancel()

            searchCollectionJob =
                viewModelScope.launch {
                    _searchQuery
                        .debounce(SEARCH_DEBOUNCE_MS.milliseconds)
                        .flatMapLatest { query ->
                            if (query.isBlank()) {
                                kotlinx.coroutines.flow.flowOf<List<com.p2p.meshify.core.data.local.entity.MessageEntity>>(emptyList())
                            } else {
                                chatRepo
                                    .searchMessagesInChat(peerId, query.trim())
                                    .catch { e ->
                                        Logger.e("ChatViewModel -> Search failed", e)
                                        kotlinx.coroutines.flow
                                            .flowOf<List<com.p2p.meshify.core.data.local.entity.MessageEntity>>(emptyList())
                                    }
                            }
                        }.collect { results ->
                            _searchResults.value = results
                        }
                }
        }

        /**
         * Stop search mode and clear all search state.
         */
        fun stopSearch() {
            typingIdleJob?.cancel()
            notifyTyping(false)
            searchCollectionJob?.cancel()
            searchCollectionJob = null
            _searchQuery.value = ""
            _searchResults.value = emptyList()
            _isSearching.value = false
        }

        /**
         * Update the search query. Triggers debounced search.
         */
        fun updateSearchQuery(query: String) {
            _searchQuery.value = query
        }

        /**
         * Close search and jump to a result in the conversation. Results can be
         * older than the loaded window, so prepend one page of preceding history
         * in a single read; the message itself anchors the scroll.
         */
        fun jumpToMessage(message: MessageEntity) {
            stopSearch()
            jumpHighlightJob?.cancel()
            viewModelScope.launch {
                if (_uiState.value.messages.none { it.id == message.id }) {
                    // Room's suspend DAO runs off-main itself; wrapping it in
                    // withContext(IO) would make the jump harder to test and
                    // add no scheduling value here. Include the target in the
                    // page so it need not be spliced in from a stale search row.
                    val page =
                        chatRepo
                            .getMessagesBefore(peerId, message.timestamp + 1, MESSAGE_PAGE_SIZE)
                            .reversed()
                    olderPages.value = (page + olderPages.value).distinctBy { it.id }.sortedBy { it.timestamp }
                    if (page.size < MESSAGE_PAGE_SIZE) hasNoMoreHistory = true
                    _uiState.update { state ->
                        val added = olderPages.value.filter { it.id !in state.messages.map { row -> row.id } }
                        state.copy(messages = (state.messages + added).distinctBy { it.id }.sortedBy { it.timestamp })
                    }
                }
                _uiState.update {
                    it.copy(
                        jumpTargetId = message.id,
                        jumpToken = it.jumpToken + 1,
                        jumpError = null,
                    )
                }
                // Safety net: if the list never reports arrival, do not leave
                // a stale highlight behind. The normal clock starts on arrival.
                jumpHighlightJob =
                    launch {
                        clearHighlightAfter(
                            message.id,
                            AppConfig.ChatUi.JUMP_SCROLL_TIMEOUT_MS + AppConfig.ChatUi.JUMP_HIGHLIGHT_MS,
                        )
                    }
            }
        }

        /** Start the visible-highlight clock only once the list has landed on the row. */
        fun markJumpArrived(messageId: String) {
            if (_uiState.value.jumpTargetId != messageId) return
            jumpHighlightJob?.cancel()
            jumpHighlightJob =
                viewModelScope.launch {
                    clearHighlightAfter(messageId, AppConfig.ChatUi.JUMP_HIGHLIGHT_MS)
                }
        }

        private suspend fun clearHighlightAfter(
            messageId: String,
            delayMs: Long,
        ) {
            try {
                delay(delayMs)
            } catch (e: CancellationException) {
                // A cancelled highlight timer is expected (new jump or VM teardown).
                return
            }
            if (_uiState.value.jumpTargetId == messageId) {
                _uiState.update { it.copy(jumpTargetId = null) }
            }
        }

        /** The jump target vanished before the list could scroll to it. */
        fun reportJumpFailed() {
            _uiState.update { it.copy(jumpError = context.getString(R.string.chat_jump_unavailable), jumpTargetId = null) }
        }

        fun clearJumpError() {
            _uiState.update { it.copy(jumpError = null) }
        }

        // ==================== Transport Type Utilities ====================

        /**
         * Get the transport type label resource for a given transport type.
         */
        fun getTransportTypeLabel(transportType: TransportType): String =
            when (transportType) {
                TransportType.BLE -> context.getString(R.string.chat_transport_ble_desc)
                TransportType.BOTH -> context.getString(R.string.chat_transport_multipath_desc)
                TransportType.LAN -> "" // LAN is default — no badge needed
            }
    }
