package com.p2p.meshify.feature.chat.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.ui.designsystem.components.DxPolygonShape
import com.p2p.meshify.core.ui.designsystem.foundation.DxExpressiveShapes
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem
import com.p2p.meshify.domain.model.TransportType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One day of conversation, with an already-localized label. */
private data class DayGroup(
    val key: Long,
    val label: String,
    val messages: List<MessageEntity>,
)

/** Builds day buckets from message timestamps. Pure (no composition, no clock read per row). */
private fun buildDayGroups(
    messages: List<MessageEntity>,
    todayLabel: String,
    yesterdayLabel: String,
    fullPattern: String,
): List<DayGroup> {
    if (messages.isEmpty()) return emptyList()
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone).toEpochDay()
    val formatter = DateTimeFormatter.ofPattern(fullPattern, Locale.getDefault())
    return messages
        .groupBy {
            Instant
                .ofEpochMilli(it.timestamp)
                .atZone(zone)
                .toLocalDate()
                .toEpochDay()
        }.toSortedMap()
        .map { (day, dayMessages) ->
            val label =
                when (day) {
                    today -> todayLabel
                    today - 1 -> yesterdayLabel
                    else -> LocalDate.ofEpochDay(day).format(formatter)
                }
            DayGroup(day, label, dayMessages)
        }
}

/**
 * LazyColumn message list with day separators, pagination support and empty state.
 *
 * Per-row enter/exit animations were removed: with a 100-message window and
 * history prepends they started N transitions at once and kept deleted rows in
 * the layout while they animated out. Rows are keyed by id and typed by message
 * type (failed-decryption rows type as "failure"), so a page prepend is a single
 * diff pass.
 *
 * @param messages Full message window (including locally-deleted rows, which are filtered here)
 * @param isLoading Whether initial load is in progress (controls empty state visibility)
 * @param selectedMessages Set of currently selected message IDs (for multi-select mode)
 * @param uploadProgressMap Map of message ID → upload progress percentage (0-100)
 * @param transportUsed Map of message ID → transport type used for sending
 * @param mediaAvailability Resolved once by the screen off the main thread: id → file exists
 * @param peerName Display name of the chat peer (used in empty state text)
 * @param listState LazyListState for external scroll control
 * @param attachmentsByGroupId Batched album attachments keyed by message groupId
 * @param replyById Reply-preview messages outside the loaded window, keyed by replyToId
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MessageList(
    attachmentsByGroupId: Map<String, List<MessageAttachmentEntity>>,
    replyById: Map<String, MessageEntity>,
    messages: List<MessageEntity>,
    isLoading: Boolean,
    selectedMessages: Set<String>,
    uploadProgressMap: Map<String, Int>,
    transportUsed: Map<String, TransportType>,
    mediaAvailability: Map<String, Boolean> = emptyMap(),
    peerName: String,
    listState: LazyListState = rememberLazyListState(),
    onLongClick: (MessageEntity, Rect) -> Unit,
    onClick: (MessageEntity, Rect) -> Unit,
    onImageClick: (String) -> Unit,
    onReaction: (String, String?) -> Unit,
    onVideoClick: (String) -> Unit = {},
    onVideoError: () -> Unit = {},
    onFileClick: (String) -> Unit = {},
    jumpTargetId: String? = null,
    jumpToken: Long = 0L,
    onJumpFailed: () -> Unit = {},
    onJumpArrived: (String) -> Unit = {},
    onCancelUpload: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val visibleMessages = remember(messages) { messages.filterNot { it.isDeletedForMe } }
    val messageById = remember(messages) { messages.associateBy { it.id } }

    val todayLabel = stringResource(R.string.chat_date_today)
    val yesterdayLabel = stringResource(R.string.chat_date_yesterday)
    val fullPattern = stringResource(R.string.chat_date_full)
    val dayGroups =
        remember(visibleMessages, todayLabel, yesterdayLabel, fullPattern) {
            buildDayGroups(visibleMessages, todayLabel, yesterdayLabel, fullPattern)
        }

    // Day headers are layout items too, so the bubble's LazyColumn index is
    // not its index in `messages`. Compute it where dayGroups is available and
    // wait for the jump target to actually enter the window.
    LaunchedEffect(jumpToken) {
        val id = jumpTargetId ?: return@LaunchedEffect
        val found =
            withTimeoutOrNull(AppConfig.ChatUi.JUMP_SCROLL_TIMEOUT_MS) {
                snapshotFlow { dayGroups }
                    .first { groups -> groups.any { group -> group.messages.any { it.id == id } } }
            }
        if (found == null) {
            onJumpFailed()
            return@LaunchedEffect
        }
        var index = 0
        var targetIndex: Int? = null
        for (group in found) {
            index++ // sticky day header precedes the group's messages
            val position = group.messages.indexOfFirst { it.id == id }
            if (position >= 0) {
                targetIndex = index + position
                break
            }
            index += group.messages.size
        }
        targetIndex?.let { index ->
            listState.animateScrollToItem(index)
            // The ViewModel's visible-highlight clock starts only now, so a
            // long scroll cannot land after the highlight has expired.
            onJumpArrived(id)
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding =
            PaddingValues(
                horizontal = MeshifyDesignSystem.Spacing.Lg,
                vertical = MeshifyDesignSystem.Spacing.Sm,
            ),
    ) {
        if (visibleMessages.isEmpty() && !isLoading) {
            item(key = "empty_state") {
                Box(
                    modifier = Modifier.fillParentMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        val badgeShape = remember { DxPolygonShape(DxExpressiveShapes.SoftBurst) }
                        Box(
                            modifier =
                                Modifier
                                    .size(AppConfig.ChatUi.EMPTY_BADGE_SIZE_DP.dp)
                                    .clip(badgeShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Default.ChatBubbleOutline,
                                contentDescription = null,
                                modifier = Modifier.size(AppConfig.ChatUi.EMPTY_BADGE_ICON_SIZE_DP.dp),
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                        Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Md))
                        Text(
                            text = stringResource(R.string.chat_empty_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Xs))
                        Text(
                            text = stringResource(R.string.chat_empty_desc, peerName),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            dayGroups.forEach { group ->
                stickyHeader(key = "day_${group.key}", contentType = "day") {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surface),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = group.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = MeshifyDesignSystem.Spacing.Xs),
                        )
                    }
                }
                messageItems(
                    messages = group.messages,
                    messageById = messageById,
                    attachmentsByGroupId = attachmentsByGroupId,
                    replyById = replyById,
                    selectedMessages = selectedMessages,
                    uploadProgressMap = uploadProgressMap,
                    transportUsed = transportUsed,
                    mediaAvailability = mediaAvailability,
                    peerName = peerName,
                    onLongClick = onLongClick,
                    onClick = onClick,
                    onImageClick = onImageClick,
                    onReaction = onReaction,
                    onVideoClick = onVideoClick,
                    onVideoError = onVideoError,
                    onFileClick = onFileClick,
                    jumpTargetId = jumpTargetId,
                    onCancelUpload = onCancelUpload,
                )
            }
        }
    }
}

/** Emits one keyed/typed item per message in a day bucket. */
private fun LazyListScope.messageItems(
    messages: List<MessageEntity>,
    messageById: Map<String, MessageEntity>,
    attachmentsByGroupId: Map<String, List<MessageAttachmentEntity>>,
    replyById: Map<String, MessageEntity>,
    selectedMessages: Set<String>,
    uploadProgressMap: Map<String, Int>,
    transportUsed: Map<String, TransportType>,
    mediaAvailability: Map<String, Boolean>,
    peerName: String,
    onLongClick: (MessageEntity, Rect) -> Unit,
    onClick: (MessageEntity, Rect) -> Unit,
    onImageClick: (String) -> Unit,
    onReaction: (String, String?) -> Unit,
    onVideoClick: (String) -> Unit = {},
    onVideoError: () -> Unit = {},
    onFileClick: (String) -> Unit = {},
    jumpTargetId: String?,
    onCancelUpload: (String) -> Unit,
) {
    itemsIndexed(
        messages,
        key = { _, m -> m.id },
        contentType = { _, m -> if (m.failureState != null) "failure" else m.type },
    ) { _, message ->
        // The in-window row is fresher than the cached out-of-window copy:
        // prefer it so a soft-delete of the quoted message shows the deleted
        // placeholder instead of the stale cached text.
        val replyMessage =
            message.replyToId?.let { messageById[it] }
                ?: message.replyToId?.let { replyById[it] }
        val attachments = message.groupId?.let { attachmentsByGroupId[it] } ?: emptyList()

        if (message.failureState != null) {
            MessageFailurePill(
                message = message,
                isSelected = message.id in selectedMessages,
                isJumpHighlighted = message.id == jumpTargetId,
                onClick = onClick,
                onLongClick = onLongClick,
            )
        } else {
            MessageBubble(
                message = message,
                replyMessage = replyMessage,
                attachments = attachments,
                peerName = peerName,
                isSelected = message.id in selectedMessages,
                uploadProgress = uploadProgressMap[message.id],
                transportType = transportUsed[message.id],
                mediaAvailable = message.mediaPath?.let { mediaAvailability[it] } ?: true,
                attachmentAvailability = mediaAvailability,
                onLongClick = { rect -> onLongClick(message, rect) },
                onClick = { rect -> onClick(message, rect) },
                onImageClick = onImageClick,
                onVideoClick = onVideoClick,
                onVideoError = onVideoError,
                onFileClick = onFileClick,
                onReactionClick = { reaction -> onReaction(message.id, reaction) },
                isJumpHighlighted = message.id == jumpTargetId,
                onCancelUpload = onCancelUpload,
            )
        }
        Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Xxs))
    }
}

/**
 * Centered standalone marker for a message that failed decryption. It is a
 * message row like any other: the same click and long-click handlers are wired
 * so the action card and selection still work. The card omits reactions for
 * failed decryption because the pill has no surface to render one on.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageFailurePill(
    message: MessageEntity,
    isSelected: Boolean,
    isJumpHighlighted: Boolean,
    onClick: (MessageEntity, Rect) -> Unit,
    onLongClick: (MessageEntity, Rect) -> Unit,
) {
    var pillBounds by remember { mutableStateOf(Rect.Zero) }
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = { onClick(message, pillBounds) },
                    onLongClick = { onLongClick(message, pillBounds) },
                ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = MeshifyDesignSystem.Shapes.Pill,
            color =
                if (isSelected || isJumpHighlighted) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.errorContainer
                },
            contentColor =
                if (isSelected || isJumpHighlighted) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onErrorContainer
                },
            modifier =
                Modifier
                    .onGloballyPositioned { pillBounds = it.boundsInWindow() }
                    .testTag("message_failure_state"),
        ) {
            Text(
                text = stringResource(R.string.chat_message_decryption_failed),
                style = MaterialTheme.typography.labelMedium,
                modifier =
                    Modifier.padding(
                        horizontal = MeshifyDesignSystem.Spacing.Md,
                        vertical = MeshifyDesignSystem.Spacing.Xs,
                    ),
            )
        }
    }
}
