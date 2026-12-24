package com.p2p.meshify.feature.chat.components

import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.ui.components.AlbumMediaGrid
import com.p2p.meshify.core.ui.components.VideoPlayer
import com.p2p.meshify.core.ui.model.AttachmentUiModel
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.TransportType
import java.io.File

/**
 * Individual message bubble composable displaying message content, status, and reactions.
 *
 * Renders a single message with proper alignment (right for sender, left for peer),
 * media content, status indicators, timestamps, and optional reaction badges.
 * Supports combined click handling for selection mode (tap) and context menu (long-press).
 *
 * @param message The message entity to display
 * @param attachments List of media attachments associated with this message
 * @param peerName Display name of the chat peer (used for context)
 * @param isSelected Whether this message is currently selected in multi-select mode
 * @param uploadProgress Upload progress percentage (0-100), or null if not uploading
 * @param transportType Transport type used to send this message (LAN/BLE/BOTH)
 * @param onClick Called when the message is tapped
 * @param onLongClick Called when the message is long-pressed
 * @param onImageClick Called when an image inside the bubble is tapped (receives file path)
 * @param onReactionClick Called when a reaction badge is tapped (receives reaction string or null)
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MessageBubble(
    message: MessageEntity,
    replyMessage: MessageEntity? = null,
    attachments: List<MessageAttachmentEntity>,
    peerName: String,
    isSelected: Boolean = false,
    uploadProgress: Int? = null,
    transportType: TransportType? = null,
    /** Resolved once by the screen off the main thread; see ChatScreen's IO pass. */
    mediaAvailable: Boolean = true,
    /** Per-attachment-path availability for album items; see ChatScreen's IO pass. */
    attachmentAvailability: Map<String, Boolean> = emptyMap(),
    onClick: (Rect) -> Unit = {},
    onLongClick: (Rect) -> Unit,
    onImageClick: (String) -> Unit,
    onReactionClick: (String?) -> Unit,
    /** Video attachments open the video player, never the image viewer. */
    onVideoClick: (String) -> Unit = {},
    /** Inline video playback failures surface user feedback instead of a blank player. */
    onVideoError: () -> Unit = {},
    /** File attachments open the stored file instead of rendering plain text. */
    onFileClick: (String) -> Unit = {},
    /** Transient highlight after a jump from search; a token color change, not an alpha jump. */
    isJumpHighlighted: Boolean = false,
    onCancelUpload: (String) -> Unit,
) {
    val context = LocalContext.current
    // Stable request identity: rebuilding this inline makes Coil re-decode the
    // image on every recomposition of every visible bubble.
    val imageRequest =
        remember(context, message.mediaPath) {
            message.mediaPath?.let { path ->
                ImageRequest
                    .Builder(context)
                    .data(File(path))
                    .crossfade(true)
                    .build()
            }
        }
    val alignment = if (message.isFromMe) Alignment.End else Alignment.Start
    val containerColor =
        if (isJumpHighlighted) {
            MaterialTheme.colorScheme.secondaryContainer
        } else if (message.isFromMe) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        }
    val contentColor =
        if (isJumpHighlighted) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else if (message.isFromMe) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        }

    val bubbleShape = MeshifyDesignSystem.Shapes.Card
    var bubbleBounds by remember { mutableStateOf(Rect.Zero) }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = { onClick(bubbleBounds) },
                    onLongClick = { onLongClick(bubbleBounds) },
                ).padding(vertical = MeshifyDesignSystem.Spacing.Xxs),
        horizontalAlignment = alignment,
    ) {
        Box {
            Surface(
                modifier = Modifier.onGloballyPositioned { bubbleBounds = it.boundsInWindow() },
                shape = bubbleShape,
                color =
                    if (isSelected) {
                        containerColor.copy(alpha = AppConfig.ChatUi.SELECTED_BUBBLE_ALPHA)
                    } else {
                        containerColor
                    },
                contentColor = contentColor,
                tonalElevation = if (message.isFromMe) MeshifyDesignSystem.Elevation.Level0 else MeshifyDesignSystem.Elevation.Level1,
            ) {
                Column(
                    Modifier.padding(
                        horizontal = MeshifyDesignSystem.Spacing.Md,
                        vertical = MeshifyDesignSystem.Spacing.Xs,
                    ),
                ) {
                    if (message.isDeletedForEveryone) {
                        Text(
                            text = stringResource(R.string.chat_message_deleted),
                            style = MaterialTheme.typography.bodyMedium,
                            fontStyle = FontStyle.Italic,
                            color = contentColor.copy(alpha = AppConfig.ChatUi.DELETED_TEXT_ALPHA),
                        )
                    } else {
                        if (message.replyToId != null) {
                            // A deleted quote must not resurrect its text, and a
                            // blank caption on media reads as the media label,
                            // never an empty quote header.
                            val quoteText =
                                when {
                                    replyMessage == null -> stringResource(R.string.chat_reply_unavailable)
                                    replyMessage.isDeletedForMe || replyMessage.isDeletedForEveryone ->
                                        stringResource(R.string.chat_message_deleted)
                                    !replyMessage.text.isNullOrBlank() -> replyMessage.text ?: ""
                                    else -> stringResource(R.string.chat_reply_media)
                                }
                            Surface(
                                color = contentColor.copy(alpha = AppConfig.ChatUi.QUOTE_SURFACE_ALPHA),
                                shape = MeshifyDesignSystem.Shapes.CardSmall,
                                modifier = Modifier.padding(bottom = MeshifyDesignSystem.Spacing.Xs),
                            ) {
                                Text(
                                    text = quoteText,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = AppConfig.ChatUi.QUOTE_MAX_LINES,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier =
                                        Modifier.padding(
                                            horizontal = AppConfig.ChatUi.QUOTE_PADDING_H_DP.dp,
                                            vertical = AppConfig.ChatUi.QUOTE_PADDING_V_DP.dp,
                                        ),
                                    color =
                                        if (replyMessage?.failureState != null) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        },
                                )
                            }
                        }

                        message.text?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }

                        // Album grid for grouped attachments
                        if (attachments.isNotEmpty()) {
                            if (message.text != null) Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Xs))
                            AlbumMediaGrid(
                                attachments = attachments.map { it.toAttachmentUiModel(attachmentAvailability) },
                                caption = null,
                                onImageClick = onImageClick,
                                onVideoClick = onVideoClick,
                                onFileClick = onFileClick,
                            )
                        } else {
                            // Single media (legacy support)
                            message.mediaPath?.let { path ->
                                if (message.text != null) Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Xs))

                                if (mediaAvailable) {
                                    when (message.type) {
                                        MessageType.IMAGE -> {
                                            AsyncImage(
                                                model = imageRequest,
                                                contentDescription = stringResource(R.string.message_image),
                                                modifier =
                                                    Modifier
                                                        .sizeIn(
                                                            maxWidth = AppConfig.ChatUi.IMAGE_MAX_WIDTH_DP.dp,
                                                            maxHeight = AppConfig.ChatUi.IMAGE_MAX_HEIGHT_DP.dp,
                                                        ).clip(MeshifyDesignSystem.Shapes.CardSmall)
                                                        .clickable { onImageClick(path) },
                                                contentScale = ContentScale.Crop,
                                            )
                                        }

                                        MessageType.VIDEO -> {
                                            VideoPlayer(
                                                videoUri = Uri.fromFile(File(path)),
                                                modifier =
                                                    Modifier
                                                        .width(AppConfig.ChatUi.VIDEO_WIDTH_DP.dp)
                                                        .height(AppConfig.ChatUi.VIDEO_HEIGHT_DP.dp)
                                                        .clip(MeshifyDesignSystem.Shapes.CardSmall),
                                                onPlayerError = onVideoError,
                                            )
                                        }

                                        else -> {
                                            com.p2p.meshify.core.ui.components.FileAttachmentTile(
                                                fileName = message.fileName ?: fallbackStoredFileName(path),
                                                fileSizeBytes =
                                                    if (message.fileSizeBytes > 0L) {
                                                        message.fileSizeBytes
                                                    } else {
                                                        File(path).length()
                                                    },
                                                onClick = { onFileClick(path) },
                                            )
                                        }
                                    }
                                } else {
                                    // Placeholder when the media file is gone.
                                    Surface(
                                        color =
                                            MaterialTheme.colorScheme.errorContainer.copy(
                                                alpha = AppConfig.ChatUi.MISSING_MEDIA_ALPHA,
                                            ),
                                        shape = MeshifyDesignSystem.Shapes.Card,
                                        modifier =
                                            Modifier
                                                .sizeIn(
                                                    maxWidth = AppConfig.ChatUi.IMAGE_MAX_WIDTH_DP.dp,
                                                    maxHeight = AppConfig.ChatUi.MISSING_MEDIA_MAX_HEIGHT_DP.dp,
                                                ).padding(vertical = MeshifyDesignSystem.Spacing.Xs),
                                    ) {
                                        Row(
                                            modifier =
                                                Modifier
                                                    .fillMaxWidth()
                                                    .padding(AppConfig.ChatUi.MISSING_MEDIA_PADDING_DP.dp),
                                            horizontalArrangement = Arrangement.Center,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Icon(
                                                Icons.Default.BrokenImage,
                                                contentDescription = stringResource(R.string.chat_message_media_not_found),
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(AppConfig.ChatUi.MISSING_MEDIA_ICON_DP.dp),
                                            )
                                            Spacer(Modifier.width(AppConfig.ChatUi.MISSING_MEDIA_GAP_DP.dp))
                                            Text(
                                                text = stringResource(R.string.chat_message_media_not_found),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Upload progress with an explicit cancel action — a
                        // determinate bar alone gives the user no way out.
                        uploadProgress?.let { progress ->
                            Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Xs))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                LinearWavyProgressIndicator(
                                    progress = { progress / AppConfig.ChatUi.PROGRESS_PERCENT_MAX.toFloat() },
                                    modifier = Modifier.weight(1f),
                                    color = MaterialTheme.colorScheme.primary,
                                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                                )
                                Spacer(Modifier.width(AppConfig.ChatUi.STATUS_GAP_DP.dp))
                                Text(
                                    text = stringResource(R.string.chat_upload_progress_percent, progress),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                IconButton(
                                    onClick = { onCancelUpload(message.id) },
                                    shapes = IconButtonDefaults.shapes(),
                                    modifier = Modifier.size(AppConfig.ChatUi.ATTACH_BUTTON_SIZE_DP.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(R.string.chat_action_cancel_upload),
                                    )
                                }
                            }
                        }
                    }

                    // Timestamp and status row
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier =
                            Modifier
                                .align(Alignment.End)
                                .padding(top = MeshifyDesignSystem.Spacing.Xxs),
                    ) {
                        // A partially delivered album stays visibly incomplete
                        // until every expected attachment has arrived.
                        val expectedCount = message.expectedAttachmentCount
                        if (message.groupId != null && expectedCount != null && attachments.size < expectedCount) {
                            Text(
                                text = stringResource(R.string.chat_album_incomplete, attachments.size, expectedCount),
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColor.copy(alpha = AppConfig.ChatUi.TIMESTAMP_ALPHA),
                            )
                            Spacer(Modifier.width(AppConfig.ChatUi.STATUS_GAP_DP.dp))
                        }
                        Text(
                            text =
                                com.p2p.meshify.core.common.util
                                    .formatMessageTime(message.timestamp),
                            style = MaterialTheme.typography.labelSmall,
                            color = contentColor.copy(alpha = AppConfig.ChatUi.TIMESTAMP_ALPHA),
                        )

                        if (message.isFromMe) {
                            Spacer(Modifier.width(AppConfig.ChatUi.STATUS_GAP_DP.dp))
                            StatusIcon(message.status, contentColor)
                            // Transport type indicator (only for non-LAN)
                            transportType?.let { type ->
                                if (type != TransportType.LAN) {
                                    Spacer(Modifier.width(MeshifyDesignSystem.Spacing.Xxs / 2))
                                    TransportTypeIcon(type, contentColor)
                                }
                            }
                        }
                    }

                    // Reaction lives in layout flow. The old Modifier.offset only
                    // moved the drawing, so it painted over the next bubble (and
                    // over neighbouring text in RTL).
                    message.reaction?.let { reaction ->
                        Surface(
                            modifier =
                                Modifier
                                    .align(alignment)
                                    .padding(top = MeshifyDesignSystem.Spacing.Xxs),
                            shape = MeshifyDesignSystem.Shapes.CardSmall,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            tonalElevation = MeshifyDesignSystem.Elevation.Level2,
                            onClick = { onReactionClick(null) },
                        ) {
                            Text(
                                text = reaction,
                                modifier =
                                    Modifier.padding(
                                        horizontal = AppConfig.ChatUi.REACTION_PADDING_H_DP.dp,
                                        vertical = AppConfig.ChatUi.REACTION_PADDING_V_DP.dp,
                                    ),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }
            // End of Surface content
        }
        // End of Box
    }
}

/**
 * Message status indicator icon.
 * Displays different icons based on the message status: queued, sending, sent, delivered,
 * received, read, or failed.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun StatusIcon(
    status: MessageStatus,
    tint: Color,
) {
    when (status) {
        MessageStatus.QUEUED -> {
            Icon(
                Icons.Default.Schedule,
                stringResource(R.string.message_status_queued),
                modifier = Modifier.size(AppConfig.ChatUi.STATUS_ICON_SIZE_DP.dp),
                tint = tint.copy(AppConfig.ChatUi.STATUS_ALPHA_QUEUED),
            )
        }

        MessageStatus.SENDING -> {
            val sendingDesc = stringResource(R.string.message_status_sending)
            LoadingIndicator(
                modifier =
                    Modifier
                        .size(AppConfig.ChatUi.STATUS_ICON_SMALL_SIZE_DP.dp)
                        .semantics { contentDescription = sendingDesc },
                color = tint,
            )
        }

        MessageStatus.SENT -> {
            Icon(
                Icons.Default.Check,
                stringResource(R.string.message_status_sent),
                modifier = Modifier.size(AppConfig.ChatUi.STATUS_ICON_SIZE_DP.dp),
                tint = tint.copy(AppConfig.ChatUi.STATUS_ALPHA_DEFAULT),
            )
        }

        MessageStatus.DELIVERED -> {
            Icon(
                Icons.Default.DoneAll,
                stringResource(R.string.message_status_delivered),
                modifier = Modifier.size(AppConfig.ChatUi.STATUS_ICON_SIZE_DP.dp),
                tint = tint.copy(AppConfig.ChatUi.STATUS_ALPHA_DEFAULT),
            )
        }

        MessageStatus.RECEIVED -> {
            Icon(
                Icons.Default.Done,
                stringResource(R.string.message_status_received),
                modifier = Modifier.size(AppConfig.ChatUi.STATUS_ICON_SIZE_DP.dp),
                tint = tint.copy(AppConfig.ChatUi.STATUS_ALPHA_DEFAULT),
            )
        }

        MessageStatus.READ -> {
            Icon(
                Icons.Default.DoneAll,
                stringResource(R.string.message_status_read),
                modifier = Modifier.size(AppConfig.ChatUi.STATUS_ICON_SIZE_DP.dp),
                tint = MaterialTheme.colorScheme.tertiary,
            )
        }

        MessageStatus.FAILED -> {
            Icon(
                Icons.Default.Error,
                stringResource(R.string.message_status_failed),
                modifier = Modifier.size(AppConfig.ChatUi.STATUS_ICON_SIZE_DP.dp),
                tint = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/**
 * Transport type indicator icon — shown next to message status for non-LAN sends.
 * Displays Bluetooth icon for BLE, grid icon for BOTH, and nothing for LAN.
 */
@Composable
private fun TransportTypeIcon(
    transportType: TransportType,
    tint: Color,
) {
    when (transportType) {
        TransportType.BLE -> {
            Icon(
                imageVector = Icons.Default.Bluetooth,
                contentDescription = stringResource(R.string.chat_content_desc_transport_icon),
                modifier = Modifier.size(MeshifyDesignSystem.Spacing.Xxs),
                tint = tint.copy(alpha = AppConfig.ChatUi.TRANSPORT_ICON_ALPHA),
            )
        }

        TransportType.BOTH -> {
            Icon(
                imageVector = Icons.Default.GridView,
                contentDescription = stringResource(R.string.chat_content_desc_transport_icon),
                modifier = Modifier.size(MeshifyDesignSystem.Spacing.Xxs),
                tint = tint.copy(alpha = AppConfig.ChatUi.TRANSPORT_ICON_ALPHA),
            )
        }

        TransportType.LAN -> {
            // No icon for LAN — it's the default behavior
        }
    }
}

/**
 * Maps a [MessageAttachmentEntity] to an [AttachmentUiModel] for use in UI components
 * that should not depend on data-layer entities directly.
 */
private fun MessageAttachmentEntity.toAttachmentUiModel(availability: Map<String, Boolean> = emptyMap()) =
    AttachmentUiModel(
        id = id,
        type = type,
        filePath = filePath,
        fileName = fileName,
        fileSizeBytes = fileSizeBytes,
        available = availability[filePath] ?: true,
    )

/**
 * Last-resort display name for single-file rows stored before original names
 * were kept: users see the name embedded after the internal storage prefix,
 * never the full `sent_...`/`received_...` storage name.
 */
private fun fallbackStoredFileName(path: String): String =
    com.p2p.meshify.core.ui.model.displayNameFromStoredPath(path)
