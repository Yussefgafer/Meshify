package com.p2p.meshify.core.ui.components

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.ui.model.AttachmentUiModel
import com.p2p.meshify.core.ui.model.displayNameFromStoredPath
import com.p2p.meshify.domain.model.MessageType
import java.io.File

/**
 * Album-style media grid for grouped message attachments.
 * Layout by count:
 * - 1 item: full width, so a lone image, video or file fills the bubble
 * - 2 to 4 items: 2 columns
 * - 5 or more items: 3 columns
 *
 * Taps route by attachment type: images open the image viewer, videos open
 * the video player, and every other type is a file tile that opens the file.
 * A file is never handed to an image loader, which rendered blank cells.
 */
@Composable
fun AlbumMediaGrid(
    attachments: List<AttachmentUiModel>,
    caption: String?,
    onImageClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    onVideoClick: (String) -> Unit = {},
    onFileClick: (String) -> Unit = {},
) {
    Column(modifier = modifier) {
        if (!caption.isNullOrBlank()) {
            Text(
                text = caption,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                color = MaterialTheme.colorScheme.onSurface,
            )

            // Group seam between caption and media: MD3E uses a gap, not a line.
            Spacer(modifier = Modifier.height(2.dp))
        }

        if (attachments.isEmpty()) return@Column

        // A lazy grid is illegal here: this composable is measured inside a
        // LazyColumn item, which passes an infinite max height and makes a
        // nested vertical scrollable throw IllegalStateException. Album
        // attachments are few and already in memory, so a plain Row grid is
        // both correct and cheaper.
        val columns =
            when {
                attachments.size == 1 -> 1
                attachments.size <= 4 -> 2
                else -> 3
            }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            attachments.chunked(columns).forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    rowItems.forEach { attachment ->
                        AlbumMediaItem(
                            attachment = attachment,
                            onImageClick = onImageClick,
                            onVideoClick = onVideoClick,
                            onFileClick = onFileClick,
                            aspectRatio = singleItemAspectRatio(attachments.size),
                            modifier = Modifier
                                .weight(1f)
                                .clip(MaterialTheme.shapes.extraSmall),
                        )
                    }
                    // Keep the last row on the same column rhythm.
                    repeat(columns - rowItems.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/** A lone attachment keeps a landscape frame instead of a tall square. */
private fun singleItemAspectRatio(count: Int): Float = if (count == 1) 4f / 3f else 1f

/**
 * Individual media item in the album grid. Videos carry the play overlay;
 * non-media attachments render as a file tile with the original name and
 * size, never as an image.
 */
@Composable
private fun AlbumMediaItem(
    attachment: AttachmentUiModel,
    onImageClick: (String) -> Unit,
    onVideoClick: (String) -> Unit,
    onFileClick: (String) -> Unit,
    aspectRatio: Float,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val isVideo = attachment.type == MessageType.VIDEO
    val isImage = attachment.type == MessageType.IMAGE

    if (!attachment.available) {
        MissingAttachmentPlaceholder(
            modifier =
                if (isImage || isVideo) {
                    modifier.aspectRatio(aspectRatio)
                } else {
                    modifier
                },
        )
        return
    }

    if (!isImage && !isVideo) {
        // File tiles keep their natural height: the media aspect frame is
        // only for image/video cells, never for a name-and-size tile forged
        // into a square.
        FileAttachmentTile(
            fileName = attachment.fileName ?: displayNameFromStoredPath(attachment.filePath),
            fileSizeBytes = attachment.fileSizeBytes,
            onClick = { onFileClick(attachment.filePath) },
            modifier = modifier,
        )
        return
    }

    Box(
        modifier = modifier.aspectRatio(aspectRatio).clickable {
            if (isVideo) onVideoClick(attachment.filePath) else onImageClick(attachment.filePath)
        },
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context)
                .data(File(attachment.filePath))
                .crossfade(true)
                .build(),
            contentDescription = stringResource(
                if (isVideo) R.string.video_desc else R.string.attachment_desc,
            ),
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
        )

        if (isVideo) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.3f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = stringResource(R.string.content_desc_play_video),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(40.dp),
                )
            }
        }
    }
}

/**
 * File tile for a non-media attachment: the original file name, its size,
 * and an open affordance. The internal storage name is never shown; when no
 * original name was stored, the stored name's suffix after the last internal
 * prefix separator is used only as a last resort inside this component.
 */
@Composable
fun FileAttachmentTile(
    fileName: String,
    fileSizeBytes: Long,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val sizeLabel =
        if (fileSizeBytes > 0L) {
            Formatter.formatShortFileSize(context, fileSizeBytes)
        } else {
            stringResource(R.string.chat_file_size_unknown)
        }
    Row(
        modifier = modifier
            .clickable(onClick = onClick, onClickLabel = stringResource(R.string.chat_file_open_desc, fileName))
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.InsertDriveFile,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = fileName,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = sizeLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Broken-media placeholder for an album item whose file is gone; never clickable. */
@Composable
private fun MissingAttachmentPlaceholder(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f))
            .padding(horizontal = 12.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.BrokenImage,
            contentDescription = stringResource(R.string.chat_message_media_not_found),
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = stringResource(R.string.chat_message_media_not_found),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}
