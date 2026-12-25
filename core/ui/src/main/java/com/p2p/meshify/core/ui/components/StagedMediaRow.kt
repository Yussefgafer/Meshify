package com.p2p.meshify.core.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.ui.designsystem.foundation.DxShape
import com.p2p.meshify.core.ui.model.StagedAttachment
import com.p2p.meshify.domain.model.MessageType

/**
 * Horizontal row showing staged media attachments with remove buttons.
 * Shows thumbnails for images/videos and a file tile for every other type,
 * each with a small "X" icon at top-right. Removal reports the staged
 * entry's stable id, never its URI, so staging the same URI twice keeps
 * each entry removable on its own.
 */
@Composable
fun StagedMediaRow(
    attachments: List<StagedAttachment>,
    onRemoveClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    removeEnabled: Boolean = true
) {
    if (attachments.isEmpty()) return

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(attachments.size) { index ->
                val attachment = attachments[index]
                StagedMediaThumbnail(
                    attachment = attachment,
                    index = index + 1,
                    onRemoveClick = onRemoveClick,
                    removeEnabled = removeEnabled
                )
            }
        }
    }
}

/**
 * Individual thumbnail for a staged attachment.
 * Shows preview image/video with remove button overlay; non-media types
 * render a file tile and never reach the image loader.
 */
@Composable
private fun StagedMediaThumbnail(
    attachment: StagedAttachment,
    index: Int,
    onRemoveClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    removeEnabled: Boolean = true
) {
    val context = LocalContext.current
    val fallbackFileName = stringResource(R.string.attachment_desc)

    Box(modifier = modifier) {
        if (attachment.type == MessageType.IMAGE || attachment.type == MessageType.VIDEO) {
            // Thumbnail
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(attachment.uri)
                    .crossfade(true)
                    .build(),
                contentDescription = stringResource(R.string.content_desc_staged_media),
                modifier = Modifier
                    .size(80.dp)
                    .clip(MaterialTheme.shapes.small),
                contentScale = ContentScale.Crop
            )

            // Play icon overlay for videos
            if (attachment.type == MessageType.VIDEO) {
                Box(
                    modifier = Modifier
                        .size(80.dp)
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.3f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = stringResource(R.string.content_desc_video_icon),
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(32.dp)
                    )
                }
            }
        } else {
            StagedFileTile(
                fileName = attachment.fileName?.takeIf { it.isNotBlank() }
                    ?: attachment.uri.lastPathSegment
                        ?.substringAfterLast('/')
                        ?.takeIf { it.isNotBlank() }
                    ?: fallbackFileName
            )
        }

        // Remove button (X icon at top-right). Disabled while a send has
        // captured these bytes or a staging read is in flight: removal then
        // would erase a thumbnail for an item that is still being sent, or
        // queue silently behind the staging mutex with no visible response.
        val removeBackgroundAlpha = if (removeEnabled) 0.9f else 0.35f
        val removeDescription = stringResource(R.string.content_desc_remove_attachment)
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(4.dp)
                .size(20.dp)
                .clip(DxShape.Full)
                .background(MaterialTheme.colorScheme.error.copy(alpha = removeBackgroundAlpha))
                .semantics(mergeDescendants = true) { contentDescription = removeDescription }
                .clickable(enabled = removeEnabled) { onRemoveClick(attachment.id) },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onError.copy(alpha = removeBackgroundAlpha),
                modifier = Modifier.size(14.dp)
            )
        }

        // Index badge
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(4.dp)
                .size(18.dp)
                .clip(DxShape.Full)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "$index",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}

/** File tile for a staged non-media attachment: file icon plus its display name. */
@Composable
private fun StagedFileTile(fileName: String) {
    Box(
        modifier = Modifier
            .size(80.dp)
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.InsertDriveFile,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp)
            )
            Text(
                text = fileName,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
