package com.p2p.meshify.feature.chat.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.ui.components.MeshifyPresenceAvatar
import com.p2p.meshify.core.ui.components.rememberReducedMotion
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem

/**
 * Chat top app bar showing peer avatar, name, and online status.
 * Displays a back button, peer avatar with name, and connection status.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatTopBar(
    peerName: String,
    avatarHash: String? = null,
    isOnline: Boolean,
    isPeerTyping: Boolean = false,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier,
    onSearchClick: (() -> Unit)? = null,
) {
    TopAppBar(
        modifier = modifier,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MeshifyDesignSystem.Spacing.Md),
            ) {
                // Same deterministic silhouette and online rotation as the
                // recent-chats list; status text below already announces state,
                // so the avatar does not duplicate it for TalkBack.
                MeshifyPresenceAvatar(
                    peerName = peerName,
                    avatarHash = avatarHash,
                    isOnline = isOnline,
                    reducedMotion = rememberReducedMotion(),
                    size = AppConfig.ChatUi.TOP_BAR_AVATAR_SIZE_DP.dp,
                    presenceDescription = null,
                )
                Column(verticalArrangement = Arrangement.Center) {
                    Text(
                        text = peerName,
                        style = MaterialTheme.typography.titleMediumEmphasized,
                    )
                    // Typing replaces presence in the same subtitle slot: one
                    // status at a time, no extra shape or animation.
                    if (isPeerTyping) {
                        Text(
                            text = stringResource(R.string.typing_indicator),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else if (isOnline) {
                        Text(
                            text = stringResource(R.string.chat_status_online),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.chat_status_offline),
                            style = MaterialTheme.typography.labelSmall,
                            color =
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                    alpha = AppConfig.ChatUi.OFFLINE_STATUS_ALPHA,
                                ),
                        )
                    }
                }
            }
        },
        navigationIcon = {
            IconButton(onClick = onBackClick, shapes = IconButtonDefaults.shapes()) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.content_desc_back),
                )
            }
        },
        actions = {
            if (onSearchClick != null) {
                IconButton(onClick = onSearchClick, shapes = IconButtonDefaults.shapes()) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = stringResource(R.string.content_desc_search),
                    )
                }
            }
        },
        colors =
            TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface,
                scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
            ),
    )
}
