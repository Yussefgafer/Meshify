package com.p2p.meshify.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.ui.components.FullImageViewer
import com.p2p.meshify.core.ui.components.FullVideoViewer
import com.p2p.meshify.core.ui.designsystem.components.DxPolygonShape
import com.p2p.meshify.core.ui.designsystem.foundation.DxExpressiveShapes
import com.p2p.meshify.core.ui.hooks.HapticPattern
import com.p2p.meshify.core.ui.hooks.LocalPremiumHaptics
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem
import com.p2p.meshify.core.util.ForegroundChatState
import com.p2p.meshify.domain.model.DeleteType
import com.p2p.meshify.feature.chat.components.BackConfirmationDialog
import com.p2p.meshify.feature.chat.components.ChatContextMenu
import com.p2p.meshify.feature.chat.components.ChatInputBar
import com.p2p.meshify.feature.chat.components.ChatTopBar
import com.p2p.meshify.feature.chat.components.DeleteAction
import com.p2p.meshify.feature.chat.components.DeleteConfirmationDialog
import com.p2p.meshify.feature.chat.components.KeyChangeConfirmationDialog
import com.p2p.meshify.feature.chat.components.MessageList
import com.p2p.meshify.feature.chat.components.ReplyIndicator
import com.p2p.meshify.feature.chat.components.ScrollToFAB
import com.p2p.meshify.feature.chat.components.SelectionModeTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Scroll to the last *layout* item (day headers add rows). The message window
 * can shrink between reading the count and the scroll — a deleted message or a
 * page change must never turn into an out-of-bounds crash on screen open.
 */
private suspend fun androidx.compose.foundation.lazy.LazyListState.animateScrollToLastItem() {
    val count = layoutInfo.totalItemsCount
    if (count <= 0) return
    try {
        animateScrollToItem(count - 1)
    } catch (e: IllegalArgumentException) {
        com.p2p.meshify.core.util.Logger
            .w("ChatScreen -> scroll target vanished: ${e.message}")
    }
}

/**
 * Opens a stored attachment file with an external viewer through the app's
 * FileProvider. Returns false when the file is missing or no installed app
 * can handle its type, so the caller can surface a localized message
 * instead of failing silently.
 */
internal fun openAttachmentFile(context: android.content.Context, filePath: String): Boolean {
    val file = File(filePath)
    if (!file.exists()) return false
    return try {
        val uri =
            androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file,
            )
        val extension = file.extension.lowercase()
        val mimeType =
            android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                ?: "*/*"
        val intent =
            android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        context.startActivity(android.content.Intent.createChooser(intent, null))
        true
    } catch (e: android.content.ActivityNotFoundException) {
        com.p2p.meshify.core.util.Logger.w("ChatScreen -> No viewer for attachment: $filePath")
        false
    } catch (e: Exception) {
        com.p2p.meshify.core.util.Logger.w("ChatScreen -> Could not open attachment $filePath: ${e.message}")
        false
    }
}

/** Returns the text left after removing the sent prefix, or null if it is not a prefix. */
internal fun stripSentPrefix(
    current: String,
    sentSnapshot: String?,
): String? {
    if (sentSnapshot == null || !current.startsWith(sentSnapshot)) return null
    return current.removePrefix(sentSnapshot)
}

/**
 * Main chat screen composable — orchestrates all chat sub-components.
 *
 * This file is intentionally thin (~150 lines of orchestration logic).
 * All UI concerns are delegated to focused components in the `components` package:
 * - [ChatTopBar] — peer avatar, name, online status
 * - [SelectionModeTopBar] — multi-select mode top bar
 * - [ReplyIndicator] — reply-to-message indicator
 * - [ChatInputBar] — text input + media staging
 * - [MessageList] — LazyColumn with messages and theme-driven enter animations
 * - [ScrollToFAB] — scroll-to-bottom floating action button
 * - [ChatContextMenu] — single-tap message action card
 * - [BackConfirmationDialog] — unsaved draft back navigation confirmation
 * - [DeleteConfirmationDialog] — message deletion confirmation
 * - [KeyChangeConfirmationDialog] — peer key change confirmation
 * - [DeleteAction] — sealed interface for delete action types
 *
 * @param viewModel ChatViewModel providing state and business logic
 * @param peerId ID of the chat peer
 * @param peerName Display name of the chat peer
 * @param foregroundChatState Visible-chat state shared with the repository;
 *   production passes the DI-bound instance, previews/tests default to the
 *   shared one
 * @param onBackClick Callback invoked when the user navigates back
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    peerId: String,
    peerName: String,
    foregroundChatState: ForegroundChatState = ForegroundChatState.shared,
    onBackClick: () -> Unit,
) {
    val context = LocalContext.current
    val haptics = LocalPremiumHaptics.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val selectedMessages by viewModel.selectedMessages.collectAsStateWithLifecycle()
    val isSearching by viewModel.isSearching.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val searchResults by viewModel.searchResults.collectAsStateWithLifecycle()
    // Suppress heads-up notifications for this conversation while it is on
    // screen: the back-stack entry lifecycle pauses with the app, so the mark
    // clears on backgrounding and on navigating away.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, peerId, foregroundChatState) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> foregroundChatState.onChatVisible(peerId)
                Lifecycle.Event.ON_PAUSE -> foregroundChatState.onChatHidden(peerId)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            foregroundChatState.onChatHidden(peerId)
        }
    }
    val listState = rememberLazyListState()
    val searchFocusRequester = remember { FocusRequester() }
    val clipboard = LocalClipboardManager.current
    var menuMessage by remember { mutableStateOf<MessageEntity?>(null) }
    var menuAnchor by remember { mutableStateOf<Rect?>(null) }
    var selectedFullImage by remember { mutableStateOf<String?>(null) }
    var selectedVideoPath by remember { mutableStateOf<String?>(null) }

    // Stored reaction values are the existing emoji protocol strings; the
    // visible labels come from resources so TalkBack reads a localized name.
    val reactionOptions =
        listOf(
            stringResource(R.string.chat_reaction_thumbs_up),
            stringResource(R.string.chat_reaction_heart),
            stringResource(R.string.chat_reaction_laugh),
            stringResource(R.string.chat_reaction_surprise),
            stringResource(R.string.chat_reaction_wave),
        )
    val reactionLabels =
        mapOf(
            reactionOptions[0] to stringResource(R.string.chat_reaction_thumbs_up_label),
            reactionOptions[1] to stringResource(R.string.chat_reaction_heart_label),
            reactionOptions[2] to stringResource(R.string.chat_reaction_laugh_label),
            reactionOptions[3] to stringResource(R.string.chat_reaction_surprise_label),
            reactionOptions[4] to stringResource(R.string.chat_reaction_wave_label),
        )
    // Keep the menu's entity current so reactions and deletion state shown in
    // the card reflect the message, and drop the anchor if it becomes a tombstone.
    LaunchedEffect(uiState.messages) {
        val id = menuMessage?.id
        if (id != null) {
            val current = uiState.messages.firstOrNull { it.id == id && !it.isDeletedForMe }
            if (current == null) {
                menuMessage = null
                menuAnchor = null
            } else if (current != menuMessage) {
                menuMessage = current
            }
        }
    }
    // Any list movement invalidates the tap-time anchor, including programmatic
    // auto-scroll when a new message arrives.
    LaunchedEffect(menuMessage?.id) {
        if (menuMessage != null) {
            snapshotFlow { listState.isScrollInProgress }
                .filter { it }
                .collect {
                    menuMessage = null
                    menuAnchor = null
                }
        }
    }
    // Search and selection mode replace the list: never leave a stale menu.
    LaunchedEffect(isSearching, selectedMessages.isNotEmpty()) {
        if (isSearching || selectedMessages.isNotEmpty()) {
            menuMessage = null
            menuAnchor = null
        }
    }
    var searchTextField by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }

    // P2-11: Initialize textState from ViewModel draftText, survive config changes via rememberSaveable
    var textState by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(uiState.draftText))
    }

    // Only clear the field after OUR successful send. A snapshot of the text
    // that was actually sent prevents wiping characters typed while the send
    // was in flight — the previous non-empty→empty signal did exactly that.
    var sentTextSnapshot by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(uiState.inputText, uiState.isSending) {
        val snapshot = sentTextSnapshot
        if (uiState.inputText.isEmpty() && !uiState.isSending && snapshot != null) {
            // Strip only the text that was actually sent; anything typed while
            // the send was in flight is the user's next draft and must survive.
            stripSentPrefix(textState.text, snapshot)?.let { textState = TextFieldValue(it) }
            sentTextSnapshot = null
        }
    }

    // Delete confirmation state
    var pendingDeleteAction by remember { mutableStateOf<DeleteAction?>(null) }

    // BackHandler confirmation for unsaved drafts
    var showBackConfirmationDialog by rememberSaveable { mutableStateOf(false) }

    // File existence is resolved once per message window off the main thread;
    // doing File.exists() inside a bubble recomposes it on every scroll frame.
    var mediaAvailability by remember { mutableStateOf(emptyMap<String, Boolean>()) }
    LaunchedEffect(uiState.messages, uiState.attachmentsByGroupId) {
        val paths =
            (
                uiState.messages.mapNotNull { it.mediaPath } +
                    uiState.attachmentsByGroupId.values.flatMap { attachments -> attachments.map { it.filePath } }
            ).distinct()
        mediaAvailability =
            if (paths.isEmpty()) {
                emptyMap()
            } else {
                withContext(Dispatchers.IO) { paths.associateWith { File(it).exists() } }
            }
    }

    // Collect upload progress
    val uploadProgressMap by viewModel.uploadProgress.collectAsStateWithLifecycle(emptyMap())

    // Derived state for bottom detection
    val isAtBottom by remember {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val totalItemsNumber = layoutInfo.totalItemsCount
            val lastVisibleItemIndex = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            totalItemsNumber == 0 ||
                lastVisibleItemIndex >= totalItemsNumber - AppConfig.ChatUi.SCROLL_BOTTOM_THRESHOLD_ITEMS
        }
    }

    // Entering search should raise the keyboard; the chat input itself must
    // never steal focus when simply opening a conversation.
    LaunchedEffect(isSearching) {
        if (isSearching) searchFocusRequester.requestFocus()
    }

    // Error snackbars
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val retryLabel = stringResource(R.string.notification_action_retry)
    // Shared by the full video viewer and inline video playback failures.
    val fileOpenFailedLabel = stringResource(R.string.chat_file_open_failed)
    // Hoisted: LaunchedEffect's block is suspend, not @Composable.
    val undoCount = uiState.pendingUndoDelete?.count ?: 1
    val undoSingleText = stringResource(R.string.chat_delete_undo_single)
    val undoMultipleText = pluralStringResource(R.plurals.chat_delete_undo_multiple, undoCount, undoCount)
    val undoLabel = stringResource(R.string.chat_action_undo)

    LaunchedEffect(uiState.sendError) {
        uiState.sendError?.let { error ->
            val canRetry = uiState.failedMessageId != null || uiState.pendingKeyRetry != null
            val result =
                snackbarHostState.showSnackbar(
                    message = error,
                    actionLabel = if (canRetry) retryLabel else null,
                    withDismissAction = !canRetry,
                    duration = SnackbarDuration.Indefinite,
                )
            if (result == SnackbarResult.ActionPerformed) {
                val failedId = uiState.failedMessageId
                if (failedId != null) {
                    // P0-08: Replay the ORIGINAL failed payload by id — never the live input box
                    viewModel.retryFailedMessage(failedId)
                } else {
                    // Key-pending had its placeholder rolled back; replay the
                    // preserved text instead of showing a dead Retry button.
                    viewModel.retryKeyPendingSend()
                }
            }
            viewModel.clearError()
        }
    }

    // Incoming decryption failures use their own channel so the message never
    // claims a send failed or offers a retry for the user's outgoing message.
    // The token restarts this effect when a second failure reuses the same text.
    LaunchedEffect(uiState.decryptionError, uiState.decryptionErrorToken) {
        uiState.decryptionError?.let { error ->
            snackbarHostState.showSnackbar(
                message = error,
                withDismissAction = true,
                duration = SnackbarDuration.Long,
            )
            viewModel.clearDecryptionError()
        }
    }

    LaunchedEffect(uiState.uploadError) {
        uiState.uploadError?.let { error ->
            snackbarHostState.showSnackbar(error)
            viewModel.clearUploadError()
        }
    }

    // Success snackbars (no retry action)
    LaunchedEffect(uiState.successMessage) {
        uiState.successMessage?.let { message ->
            snackbarHostState.showSnackbar(message)
            viewModel.clearSuccessMessage()
        }
    }

    // Delete failures use their own channel so the text does not claim a send failed.
    LaunchedEffect(uiState.deleteError) {
        uiState.deleteError?.let { error ->
            snackbarHostState.showSnackbar(error)
            viewModel.clearDeleteError()
        }
    }

    LaunchedEffect(uiState.jumpError) {
        uiState.jumpError?.let { error ->
            snackbarHostState.showSnackbar(error)
            viewModel.clearJumpError()
        }
    }

    // One undo bar per DELETE_FOR_ME batch. The repository owns the media timer,
    // so a replaced or cancelled bar cannot leak a file or finalize a delete.
    // Other snackbars temporarily own the host; once they clear, undo is shown again.
    LaunchedEffect(
        uiState.pendingUndoDelete?.token,
        uiState.sendError,
        uiState.decryptionError,
        uiState.uploadError,
        uiState.successMessage,
        uiState.deleteError,
    ) {
        val pending = uiState.pendingUndoDelete ?: return@LaunchedEffect
        val undoMessage = if (pending.count == 1) undoSingleText else undoMultipleText
        if (
            uiState.sendError != null ||
            uiState.decryptionError != null ||
            uiState.uploadError != null ||
            uiState.successMessage != null ||
            uiState.deleteError != null
        ) {
            return@LaunchedEffect
        }
        val result =
            snackbarHostState.showSnackbar(
                message = undoMessage,
                actionLabel = undoLabel,
                duration = SnackbarDuration.Long,
            )
        if (result == SnackbarResult.ActionPerformed) {
            haptics.perform(HapticPattern.Success)
            viewModel.restoreDeletedMessages(pending.token)
        } else {
            // Timeout or swipe consumes the one-shot batch. A later, unrelated
            // snackbar must not revive Undo after the repository timer removed
            // the media file. Cancellation by a competing snackbar does NOT
            // reach here, so the batch survives until it can be shown again.
            viewModel.clearUndoDelete(pending.token)
        }
    }

    // Follow only when the reader is already at the bottom, or when it is our
    // own send. Incoming messages never yank someone reading older history.
    // Scroll to the LAST LAYOUT ITEM, not messages.lastIndex: day headers add rows.
    LaunchedEffect(uiState.messages.lastOrNull()?.id) {
        val newest = uiState.messages.lastOrNull() ?: return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
        if (isAtBottom || newest.isFromMe) {
            listState.animateScrollToLastItem()
        }
    }

    // Scroll preservation on history prepend. Use the actual row-count delta,
    // not the message count in the event: a prepended day adds a sticky-header
    // row too, and using only the message count drifted the anchor by a header.
    LaunchedEffect(Unit) {
        viewModel.historyPrepends.collect { _ ->
            val index = listState.firstVisibleItemIndex
            val offset = listState.firstVisibleItemScrollOffset
            val previousTotal = listState.layoutInfo.totalItemsCount
            snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > previousTotal }
            val addedRows = listState.layoutInfo.totalItemsCount - previousTotal
            val target =
                (index + addedRows)
                    .coerceAtMost(listState.layoutInfo.totalItemsCount - 1)
                    .coerceAtLeast(0)
            listState.scrollToItem(target, offset)
        }
    }

    // Pagination trigger: near the top of the loaded window, fetch the next older page.
    // The loading and history flags are read inside snapshotFlow so the collector
    // sees their current values instead of the ones captured at first composition.
    LaunchedEffect(listState) {
        snapshotFlow {
            Triple(
                listState.firstVisibleItemIndex,
                uiState.isLoading,
                uiState.hasNoMoreHistory,
            )
        }.distinctUntilChanged()
            .collect { (index, isLoading, hasNoMoreHistory) ->
                if (
                    !isLoading &&
                    !hasNoMoreHistory &&
                    index <= AppConfig.ChatUi.PAGINATION_TRIGGER_INDEX
                ) {
                    viewModel.loadOlderMessages()
                }
            }
    }

    // One back path for system back and the top-bar arrow alike: selection
    // and search consume back first, then unsaved work (draft text, staged
    // or still-staging attachments, a reply target) asks for confirmation,
    // and only a clean chat exits. No arbitrary draft-length heuristic.
    val requestBack: () -> Unit = {
        when {
            selectedMessages.isNotEmpty() -> {
                viewModel.clearSelection()
            }

            isSearching -> {
                viewModel.stopSearch()
                searchTextField = TextFieldValue("")
            }

            textState.text.isNotBlank() ||
                uiState.stagedAttachments.isNotEmpty() ||
                uiState.isStagingAttachment ||
                uiState.replyTo != null -> {
                showBackConfirmationDialog = true
            }

            else -> {
                onBackClick()
            }
        }
    }

    // Exactly one back handler. Overlays consume back themselves, so it is
    // disabled while one is open; otherwise requestBack decides the exit.
    val hasOverlay =
        pendingDeleteAction != null ||
            menuMessage != null ||
            selectedFullImage != null ||
            selectedVideoPath != null ||
            showBackConfirmationDialog ||
            uiState.pendingKeyChange
    BackHandler(enabled = !hasOverlay) { requestBack() }

    // The full-image and full-video viewers are full-screen Boxes, not
    // Dialogs: they do not consume system back on their own. Give each its
    // own handler so back closes the viewer instead of being swallowed by
    // the disabled screen handler.
    BackHandler(enabled = selectedFullImage != null) {
        selectedFullImage = null
    }
    BackHandler(enabled = selectedVideoPath != null) {
        selectedVideoPath = null
    }

    Scaffold(
        modifier =
            Modifier
                .fillMaxSize()
                // One IME owner for the whole screen. The previous combination of
                // a root inset, an input inset and three nav-bar paddings squeezed
                // the top bar off-screen whenever the keyboard opened.
                .imePadding(),
        contentWindowInsets = WindowInsets.systemBars,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            Column {
                if (selectedMessages.isNotEmpty()) {
                    SelectionModeTopBar(
                        selectedCount = selectedMessages.size,
                        onBackClick = { viewModel.clearSelection() },
                        onDeleteClick = {
                            val selected = selectedMessages
                            if (selected.isNotEmpty()) {
                                pendingDeleteAction = DeleteAction.Multiple(selected)
                            }
                        },
                        onCopyClick = {
                            viewModel.copySelectedMessagesToClipboard(clipboard)
                        },
                    )
                } else if (isSearching) {
                    // Search mode top bar
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = searchTextField,
                                onValueChange = {
                                    searchTextField = it
                                    viewModel.updateSearchQuery(it.text)
                                },
                                modifier =
                                    Modifier
                                        .weight(1f)
                                        .focusRequester(searchFocusRequester)
                                        .padding(horizontal = MeshifyDesignSystem.Spacing.Sm, vertical = MeshifyDesignSystem.Spacing.Xs),
                                placeholder = { Text(stringResource(R.string.search_in_chat_hint)) },
                                singleLine = true,
                                shape = MaterialTheme.shapes.large,
                                colors =
                                    androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                                        unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                                    ),
                            )
                            IconButton(
                                onClick = {
                                    viewModel.stopSearch()
                                    searchTextField = TextFieldValue("")
                                },
                                shapes = IconButtonDefaults.shapes(),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(R.string.content_desc_close_search),
                                )
                            }
                        }
                        // Results count indicator
                        if (searchQuery.isNotBlank() && searchResults.isNotEmpty()) {
                            Text(
                                text =
                                    pluralStringResource(
                                        R.plurals.search_results_count,
                                        searchResults.size,
                                        searchResults.size,
                                    ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = MeshifyDesignSystem.Spacing.Md),
                            )
                        }
                    }
                } else {
                    key(uiState.avatarRevision) {
                        ChatTopBar(
                            peerName = peerName,
                            avatarHash = uiState.avatarHash,
                            isOnline = uiState.isOnline,
                            isPeerTyping = uiState.isPeerTyping,
                            onBackClick = requestBack,
                            onSearchClick = {
                                viewModel.startSearch()
                            },
                        )
                    }
                }
                AnimatedVisibility(
                    visible = uiState.keystoreUnavailable,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Surface(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = MeshifyDesignSystem.Spacing.Md, vertical = MeshifyDesignSystem.Spacing.Xs)
                                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.errorContainer,
                    ) {
                        Column(
                            modifier =
                                Modifier.padding(
                                    horizontal = MeshifyDesignSystem.Spacing.Md,
                                    vertical = MeshifyDesignSystem.Spacing.Xs,
                                ),
                        ) {
                            Text(
                                text = stringResource(R.string.error_device_identity_unavailable),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            Text(
                                text = stringResource(R.string.error_device_identity_unavailable_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }
            }
        },
        bottomBar = {
            // Search owns the keyboard; showing the composer too gives two
            // competing text fields and fights the IME.
            if (!isSearching) {
                Column(Modifier.navigationBarsPadding()) {
                    ReplyIndicator(
                        replyTo = uiState.replyTo,
                        onDismissClick = { viewModel.setReplyTo(null) },
                    )

                    ChatInputBar(
                        textState = textState,
                        onTextChange = {
                            textState = it
                            viewModel.onInputChanged(it.text)
                        },
                        onSendClick = {
                            sentTextSnapshot = textState.text
                            viewModel.onInputChanged(textState.text)
                            viewModel.sendMessage()
                        },
                        stagedAttachments = uiState.stagedAttachments,
                        onRemoveAttachment = viewModel::removeStagedAttachment,
                        onStageAttachment = viewModel::stageAttachment,
                        onStageAttachments = viewModel::stageAttachments,
                        onAttachmentLimitReached = viewModel::onAttachmentLimitReached,
                        onMissingPickerConfig = viewModel::onMissingPickerConfig,
                        isStaging = uiState.isStagingAttachment,
                        isSending = uiState.isSending,
                        sendEnabled = !uiState.keystoreUnavailable,
                    )
                }
            }
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            val loadError = uiState.messagesError

            // MD3E indeterminate loading: the indicator is the focus of the screen.
            if (uiState.messages.isEmpty() && uiState.isLoading && loadError == null && !isSearching) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    val loadingDesc = stringResource(R.string.chat_loading_desc)
                    Surface(
                        modifier =
                            Modifier
                                .size(AppConfig.ChatUi.LOADING_CONTAINER_SIZE_DP.dp)
                                .semantics { contentDescription = loadingDesc },
                        shape = MeshifyDesignSystem.Shapes.IconContainer,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            ContainedLoadingIndicator(modifier = Modifier.size(AppConfig.ChatUi.LOADING_INDICATOR_SIZE_DP.dp))
                        }
                    }
                }
            }

            // MD3E error state: an MD3E shape holding the icon, one line of
            // explanation and a retry action — not a transient snackbar.
            if (loadError != null && uiState.messages.isEmpty() && !isSearching) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(AppConfig.ChatUi.ERROR_PADDING_DP.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(MeshifyDesignSystem.Spacing.Md, Alignment.CenterVertically),
                ) {
                    Surface(
                        modifier = Modifier.size(AppConfig.ChatUi.ERROR_BADGE_SIZE_DP.dp),
                        shape = remember { DxPolygonShape(DxExpressiveShapes.Cookie9Sided) },
                        color = MaterialTheme.colorScheme.errorContainer,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Error,
                                contentDescription = null,
                                modifier = Modifier.size(AppConfig.ChatUi.ERROR_ICON_SIZE_DP.dp),
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.chat_messages_load_error_title),
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = loadError,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Button(
                        onClick = { viewModel.retryMessageObservation() },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.heightIn(min = AppConfig.ChatUi.MIN_BUTTON_HEIGHT_DP.dp),
                    ) {
                        Text(stringResource(R.string.notification_action_retry))
                    }
                }
            }

            if (isSearching) {
                // Show search results instead of message list
                SearchResultsList(
                    results = searchResults,
                    query = searchQuery,
                    onResultClick = { message ->
                        haptics.perform(HapticPattern.Tick)
                        searchTextField = TextFieldValue("")
                        viewModel.jumpToMessage(message)
                    },
                    onClearClick = {
                        searchTextField = TextFieldValue("")
                        viewModel.updateSearchQuery("")
                    },
                )
            } else if (loadError == null || uiState.messages.isNotEmpty()) {
                // The dedicated error empty-state owns the screen when the
                // window is empty and failed — never stack MessageList's own
                // "No messages yet" empty state on top of it.
                // Keep loaded history visible on a transient refresh failure;
                // offer retry inline instead of hiding the conversation.
                Column(modifier = Modifier.fillMaxSize()) {
                    if (loadError != null && uiState.messages.isNotEmpty()) {
                        Surface(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MeshifyDesignSystem.Spacing.Md, vertical = MeshifyDesignSystem.Spacing.Xs),
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.errorContainer,
                        ) {
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = MeshifyDesignSystem.Spacing.Md, vertical = MeshifyDesignSystem.Spacing.Xs),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = loadError,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                                TextButton(onClick = { viewModel.retryMessageObservation() }) {
                                    Text(stringResource(R.string.notification_action_retry))
                                }
                            }
                        }
                    }
                    MessageList(
                        messages = uiState.messages,
                        isLoading = uiState.isLoading,
                        selectedMessages = selectedMessages,
                        uploadProgressMap = uploadProgressMap,
                        transportUsed = uiState.transportUsed,
                        mediaAvailability = mediaAvailability,
                        peerName = peerName,
                        listState = listState,
                        attachmentsByGroupId = uiState.attachmentsByGroupId,
                        replyById = uiState.replyById,
                        onLongClick = { message, anchor ->
                            if (selectedMessages.isNotEmpty()) {
                                viewModel.toggleMessageSelection(message.id)
                            } else {
                                haptics.perform(HapticPattern.Pop)
                                menuMessage = message
                                menuAnchor = anchor
                            }
                        },
                        onClick = { message, anchor ->
                            if (selectedMessages.isNotEmpty()) {
                                viewModel.toggleMessageSelection(message.id)
                            } else {
                                haptics.perform(HapticPattern.Tick)
                                menuMessage = message
                                menuAnchor = anchor
                            }
                        },
                        onImageClick = { imagePath ->
                            haptics.perform(HapticPattern.Pop)
                            selectedFullImage = imagePath
                        },
                        onVideoClick = { videoPath ->
                            haptics.perform(HapticPattern.Pop)
                            selectedVideoPath = videoPath
                        },
                        onVideoError = {
                            scope.launch { snackbarHostState.showSnackbar(fileOpenFailedLabel) }
                        },
                        onFileClick = { filePath ->
                            haptics.perform(HapticPattern.Pop)
                            if (!openAttachmentFile(context, filePath)) {
                                scope.launch { snackbarHostState.showSnackbar(fileOpenFailedLabel) }
                            }
                        },
                        onReaction = { messageId, reaction ->
                            haptics.perform(HapticPattern.Tick)
                            viewModel.addReaction(messageId, reaction)
                        },
                        jumpTargetId = uiState.jumpTargetId,
                        jumpToken = uiState.jumpToken,
                        onJumpFailed = viewModel::reportJumpFailed,
                        onJumpArrived = { id -> viewModel.markJumpArrived(id) },
                        onCancelUpload = viewModel::cancelUpload,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // One derived source of truth for FAB visibility: no mirrored
            // saveable boolean that lags a frame behind the scroll.
            if (!isSearching) {
                ScrollToFAB(
                    isVisible = !isAtBottom && uiState.messages.isNotEmpty(),
                    onScrollToBottom = {
                        haptics.perform(HapticPattern.Tick)
                        scope.launch {
                            listState.animateScrollToLastItem()
                        }
                    },
                    modifier = Modifier.align(Alignment.BottomEnd),
                )
            }
        }
    }

    // Context menu for the tapped message
    ChatContextMenu(
        message = menuMessage,
        anchorBounds = menuAnchor,
        reactionOptions = reactionOptions,
        reactionLabels = reactionLabels,
        onReactionSelected = { message, reaction ->
            haptics.perform(HapticPattern.Tick)
            viewModel.addReaction(message.id, reaction)
            menuMessage = null
            menuAnchor = null
        },
        onCopy = { messageId -> viewModel.copyMessageToClipboard(clipboard, messageId) },
        onDismiss = {
            menuMessage = null
            menuAnchor = null
        },
        onReply = { msg -> viewModel.setReplyTo(msg) },
        onDeleteForEveryone = { msgId ->
            pendingDeleteAction = DeleteAction.Single(msgId, DeleteType.DELETE_FOR_EVERYONE)
        },
    )

    // Full Image Viewer
    selectedFullImage?.let { imagePath ->
        FullImageViewer(imagePath) { selectedFullImage = null }
    }

    // Full Video Viewer: album videos open here, never the image viewer.
    // A missing file or playback error dismisses with the same localized
    // failure message as a failed file open, instead of a black screen.
    selectedVideoPath?.let { videoPath ->
        FullVideoViewer(
            videoPath = videoPath,
            onDismiss = { selectedVideoPath = null },
            onError = {
                selectedVideoPath = null
                scope.launch { snackbarHostState.showSnackbar(fileOpenFailedLabel) }
            },
        )
    }

    // Back Confirmation Dialog
    if (showBackConfirmationDialog) {
        BackConfirmationDialog(
            onDismiss = { showBackConfirmationDialog = false },
            onDiscard = {
                showBackConfirmationDialog = false
                onBackClick()
            },
        )
    }

    // Peer key change Confirmation Dialog
    if (uiState.pendingKeyChange) {
        KeyChangeConfirmationDialog(
            onDismiss = viewModel::dismissKeyChange,
            onConfirm = viewModel::acceptKeyChange,
        )
    }

    // Delete Confirmation Dialog
    pendingDeleteAction?.let { action ->
        DeleteConfirmationDialog(
            action = action,
            onDismiss = { pendingDeleteAction = null },
            onConfirm = {
                when (action) {
                    is DeleteAction.Single -> {
                        viewModel.deleteMessage(action.messageId, action.deleteType)
                    }

                    is DeleteAction.Multiple -> {
                        viewModel.deleteSelectedMessages(DeleteType.DELETE_FOR_ME)
                    }
                }
                pendingDeleteAction = null
            },
            hapticTick = { haptics.perform(HapticPattern.Tick) },
        )
    }
}

/**
 * Search results list shown when the user is searching within a chat.
 * Displays messages with highlighted matching text.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SearchResultsList(
    results: List<MessageEntity>,
    query: String,
    onResultClick: (MessageEntity) -> Unit,
    onClearClick: () -> Unit,
) {
    val highlightColor = MaterialTheme.colorScheme.primaryContainer
    // Highlighting is a pure transform of (results, query, color). Building it
    // in composition made every visible row re-scan text on every scroll frame.
    val highlighted =
        remember(results, query, highlightColor) {
            results.map { it.id to buildHighlightedText(it.text ?: "", query, highlightColor) }
        }
    val highlightedById = remember(highlighted) { highlighted.toMap() }

    if (results.isEmpty() && query.isNotBlank()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(MeshifyDesignSystem.Spacing.Lg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement =
                Arrangement.spacedBy(
                    MeshifyDesignSystem.Spacing.Md,
                    Alignment.CenterVertically,
                ),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(AppConfig.ChatUi.EMPTY_BADGE_SIZE_DP.dp)
                        .clip(DxPolygonShape(DxExpressiveShapes.SoftBurst))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = null,
                    modifier = Modifier.size(AppConfig.ChatUi.EMPTY_BADGE_ICON_SIZE_DP.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Text(
                text = stringResource(R.string.search_no_results),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onClearClick,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.chat_search_clear))
            }
        }
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = MeshifyDesignSystem.Spacing.Sm),
        ) {
            items(results, key = { it.id }) { message ->
                SearchResultItem(
                    message = message,
                    highlightedText = highlightedById[message.id] ?: AnnotatedString(message.text ?: ""),
                    onClick = { onResultClick(message) },
                )
            }
        }
    }
}

/** Builds the highlighted text outside composition-time loops. */
internal fun buildHighlightedText(
    text: String,
    query: String,
    highlightColor: Color,
): AnnotatedString {
    if (query.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        // Scan the original text with equal-length case-insensitive matches.
        // Lowercasing copies first would misalign indices when case folding
        // changes length, as the dotted capital I does, and crash on substring.
        var startIndex = 0
        while (startIndex < text.length) {
            var matchIndex = -1
            var candidate = startIndex
            val lastCandidate = text.length - query.length
            while (candidate <= lastCandidate) {
                if (text.regionMatches(candidate, query, 0, query.length, true)) {
                    matchIndex = candidate
                    break
                }
                candidate++
            }
            if (matchIndex == -1) {
                append(text.substring(startIndex))
                break
            }
            if (matchIndex > startIndex) append(text.substring(startIndex, matchIndex))
            withStyle(SpanStyle(background = highlightColor)) {
                append(text.substring(matchIndex, matchIndex + query.length))
            }
            startIndex = matchIndex + query.length
        }
    }
}

/**
 * Individual search result with highlighted matching text.
 */
@Composable
private fun SearchResultItem(
    message: MessageEntity,
    highlightedText: AnnotatedString,
    onClick: () -> Unit,
) {
    val isFromMe = message.isFromMe

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(
                    onClick = onClick,
                    onClickLabel = stringResource(R.string.chat_search_result_jump_label),
                ).padding(horizontal = MeshifyDesignSystem.Spacing.Md, vertical = MeshifyDesignSystem.Spacing.Xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = if (isFromMe) Arrangement.End else Arrangement.Start,
        ) {
            Text(
                text = if (isFromMe) stringResource(R.string.chat_message_you) else "",
                style = MaterialTheme.typography.labelSmallEmphasized,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        if (message.failureState != null) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.chat_message_decryption_failed),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(MeshifyDesignSystem.Spacing.Sm),
                )
            }
        } else if (message.text?.isNotBlank() == true) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color =
                    if (isFromMe) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    },
            ) {
                Text(
                    text = highlightedText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(MeshifyDesignSystem.Spacing.Sm),
                )
            }
        }

        Text(
            text = formatChatTime(message.timestamp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = MeshifyDesignSystem.Spacing.Xxs),
        )

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Xxs))
    }
}

private fun formatChatTime(timestamp: Long): String =
    com.p2p.meshify.core.common.util
        .formatMessageTime(timestamp)
