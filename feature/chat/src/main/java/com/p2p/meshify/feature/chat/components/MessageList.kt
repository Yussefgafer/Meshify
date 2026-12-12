package com.p2p.meshify.feature.chat.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.ui.designsystem.components.DxPolygonShape
import com.p2p.meshify.core.ui.designsystem.foundation.DxExpressiveShapes
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem
import com.p2p.meshify.domain.model.TransportType
import com.p2p.meshify.core.common.R

/**
 * LazyColumn message list with theme-driven enter animations, pagination trigger, and empty/loading states.
 *
 * Displays the conversation messages in a vertically scrollable list. Each message is rendered
 * by [MessageBubble]. Handles:
 * - Empty state icon when no messages exist
 * - Loading spinner at top during pagination
 * - Theme-driven fade+slide enter animations per message
 * - Attachments rendered from a batched map (groupId → attachments) fetched by the ViewModel
 * - Reply previews resolved from the window or a batched replyById map
 * @param messages List of messages to display
 * @param isLoading Whether initial load is in progress (controls empty state visibility)
 * @param selectedMessages Set of currently selected message IDs (for multi-select mode)
 * @param uploadProgressMap Map of message ID → upload progress percentage (0-100)
 * @param transportUsed Map of message ID → transport type used for sending
 * @param peerName Display name of the chat peer (used in empty state text)
 * @param listState LazyListState for external scroll control
 * @param attachmentsByGroupId Batched album attachments keyed by message groupId
 * @param replyById Reply-preview messages outside the loaded window, keyed by replyToId
 * @param onLongClick Called when a message is long-pressed (triggers context menu or selection)
 * @param onClick Called when a message is tapped (toggles selection in multi-select mode)
 * @param onImageClick Called when an image inside a message is tapped
 * @param onReaction Called when a reaction is added/removed (messageId, reactionEmoji or null)
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MessageList(
    attachmentsByGroupId: Map<String, List<MessageAttachmentEntity>>,
    replyById: Map<String, MessageEntity>,
    messages: List<MessageEntity>,
    isLoading: Boolean,
    selectedMessages: Set<String>,
    uploadProgressMap: Map<String, Int>,
    transportUsed: Map<String, TransportType>,
    peerName: String,
    listState: LazyListState = rememberLazyListState(),
    onLongClick: (MessageEntity) -> Unit,
    onClick: (MessageEntity) -> Unit,
    onImageClick: (String) -> Unit,
    onReaction: (String, String?) -> Unit,
    modifier: Modifier = Modifier
) {
    val messageById = remember(messages) { messages.associateBy { it.id } }
    val effectsSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val fastEffectsSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val offsetSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val fastSizeSpec = MaterialTheme.motionScheme.fastSpatialSpec<IntSize>()
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
    ) {
        // Empty state when no messages exist and not loading
        if (messages.isEmpty() && !isLoading) {
            item(key = "empty_state") {
                Box(
                    modifier = Modifier.fillParentMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        val badgeShape = remember { DxPolygonShape(DxExpressiveShapes.SoftBurst) }
                        Box(
                            modifier = Modifier
                                .size(104.dp)
                                .clip(badgeShape)
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.ChatBubbleOutline,
                                contentDescription = null,
                                modifier = Modifier.size(48.dp),
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Md))
                        Text(
                            text = stringResource(R.string.chat_empty_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Xs))
                        Text(
                            text = stringResource(R.string.chat_empty_desc, peerName),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                        )
                    }
                }
            }
        }


        itemsIndexed(
            messages,
            key = { _, m -> m.id },
            contentType = { _, m -> m.type }
        ) { index, message ->
            val replyMessage = message.replyToId?.let { replyById[it] }
                ?: message.replyToId?.let { messageById[it] }

            val attachments = message.groupId?.let { attachmentsByGroupId[it] } ?: emptyList()

            val isSelected = message.id in selectedMessages
            val progressValue = uploadProgressMap[message.id]
            val messageTransportType = transportUsed[message.id]

            AnimatedVisibility(
                visible = !message.isDeletedForMe,
                enter = fadeIn(animationSpec = effectsSpec) + slideInVertically(
                    animationSpec = offsetSpec,
                    initialOffsetY = { it / 4 }
                ),
                // Leave fast, arrive late.
                exit = fadeOut(animationSpec = fastEffectsSpec) +
                    shrinkVertically(
                        animationSpec = fastSizeSpec,
                        shrinkTowards = Alignment.Top
                    )
            ) {
                MessageBubble(
                    message = message,
                    replyMessage = replyMessage,
                    attachments = attachments,
                    peerName = peerName,
                    isSelected = isSelected,
                    uploadProgress = progressValue,
                    transportType = messageTransportType,
                    onLongClick = { onLongClick(message) },
                    onClick = { onClick(message) },
                    onImageClick = onImageClick,
                    onReactionClick = { reaction -> onReaction(message.id, reaction) }
                )
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}
