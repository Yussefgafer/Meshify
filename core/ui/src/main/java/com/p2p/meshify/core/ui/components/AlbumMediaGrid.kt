package com.p2p.meshify.core.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material.icons.Icons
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
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.p2p.meshify.core.ui.model.AttachmentUiModel
import com.p2p.meshify.domain.model.MessageType
import java.io.File

/**
 * Album-style media grid for grouped message attachments.
 * Layout logic:
 * - 1 image: Full size
 * - 2-4 images: 2x2 Grid
 * - 5+ images: 3x3 Grid (Telegram/WhatsApp style)
 */
@Composable
fun AlbumMediaGrid(
    attachments: List<AttachmentUiModel>,
    caption: String?,
    onImageClick: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        // Caption (if exists)
        if (!caption.isNullOrBlank()) {
            Text(
                text = caption,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                color = MaterialTheme.colorScheme.onSurface
            )

            // Group seam between caption and media: MD3E uses a gap, not a line.
            Spacer(modifier = Modifier.height(2.dp))
        }

        // A lazy grid is illegal here: this composable is measured inside a
        // LazyColumn item, which passes an infinite max height and makes a
        // nested vertical scrollable throw IllegalStateException. Album
        // attachments are few and already in memory, so a plain Row grid is
        // both correct and cheaper.
        val columns = 3

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            attachments.chunked(columns).forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    rowItems.forEach { attachment ->
                        AlbumMediaItem(
                            attachment = attachment,
                            onClick = onImageClick,
                            modifier = Modifier
                                .weight(1f)
                                .aspectRatio(1f)
                                .clip(MaterialTheme.shapes.extraSmall)
                        )
                    }
                    // Keep the last row on the same 3-column rhythm.
                    repeat(columns - rowItems.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/**
 * Individual media item in the album grid.
 * Shows play icon overlay for videos.
 */
@Composable
private fun AlbumMediaItem(
    attachment: AttachmentUiModel,
    onClick: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    Box(
        modifier = modifier
            .clickable { onClick(attachment.filePath) }
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context)
                .data(File(attachment.filePath))
                .crossfade(true)
                .build(),
            contentDescription = "Attachment",
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop
        )

        // Play icon overlay for videos
        if (attachment.type == MessageType.VIDEO) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.3f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = "Video",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(40.dp)
                )
            }
        }
    }
}
