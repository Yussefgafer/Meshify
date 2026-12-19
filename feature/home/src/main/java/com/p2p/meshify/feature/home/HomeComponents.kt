package com.p2p.meshify.feature.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.ui.components.MeshifyPresenceAvatar
import com.p2p.meshify.core.ui.components.presenceSilhouetteIndex
import com.p2p.meshify.core.ui.designsystem.foundation.DxShape

/** Stable silhouette index for a peer; exposed for determinism tests. */
internal fun avatarSilhouetteIndex(peerName: String): Int = presenceSilhouetteIndex(peerName)

/**
 * Expressive MD3E section header for the home screen.
 * Tight padding, labelMedium, primary color.
 */
@Composable
fun ExpressiveChatSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 12.dp, top = 16.dp, bottom = 8.dp),
    )
}

/**
 * Expressive MD3E chat list item.
 * A surfaceContainer row using the expressive medium shape (20dp), designed to
 * be used inside PhysicsSwipeToDelete (with groupCornerRadius = 28dp).
 */
@Composable
fun ExpressiveChatItem(
    peerName: String,
    lastMessage: String?,
    timestamp: Long,
    unreadCount: Int,
    isOnline: Boolean,
    avatarHash: String?,
    reducedMotion: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    lastMessageFailed: Boolean = false,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.medium,
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier =
                Modifier
                    .padding(12.dp)
                    .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Deterministic random silhouette; online state is a slow rotation
            // of the shape, with a static dot only when motion is reduced.
            MeshifyPresenceAvatar(
                peerName = peerName,
                avatarHash = avatarHash,
                isOnline = isOnline,
                reducedMotion = reducedMotion,
                size = 56.dp,
            )

            Spacer(Modifier.width(12.dp))

            // Text content
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = peerName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                if (lastMessageFailed) {
                    Text(
                        text = stringResource(R.string.chat_message_decryption_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (lastMessage != null) {
                    Text(
                        text = lastMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(Modifier.width(8.dp))

            // Trailing: time + unread badge
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text =
                        com.p2p.meshify.core.common.util
                            .formatMessageTime(timestamp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (unreadCount > 0) {
                    val displayText = if (unreadCount >= 99) "99+" else unreadCount.toString()
                    Surface(
                        shape = DxShape.Full,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.height(20.dp),
                    ) {
                        Text(
                            text = displayText,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmallEmphasized,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                    }
                }
            }
        }
    }
}
