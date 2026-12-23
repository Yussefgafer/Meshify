package com.p2p.meshify.core.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.ui.R
import com.p2p.meshify.core.ui.designsystem.components.LocalDxSettingsGroup
import com.p2p.meshify.core.ui.designsystem.components.connectedRowShape
import com.p2p.meshify.core.ui.designsystem.components.rememberDxSettingsGroupState
import com.p2p.meshify.core.ui.designsystem.components.rememberDxSettingsRowPosition
import com.p2p.meshify.core.ui.hooks.HapticPattern
import com.p2p.meshify.core.ui.hooks.LocalPremiumHaptics
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem

/**
 * Chat input with a single attachment affordance.
 *
 * Three 44dp icon buttons used to sit in this row, leaving the caption field
 * unusably narrow on compact screens. They now live in one grouped sheet; the
 * buttons and the send action use MD3E press morphing instead of hand-rolled
 * scale animations.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MediaStagingChatInput(
    textState: TextFieldValue,
    onTextChange: (TextFieldValue) -> Unit,
    onSendClick: () -> Unit,
    onGalleryClick: () -> Unit,
    onVideoClick: () -> Unit,
    onFileClick: () -> Unit = {},
    modifier: Modifier = Modifier,
    hasAttachments: Boolean = false,
    isSending: Boolean = false,
    isStaging: Boolean = false,
    sendEnabled: Boolean = true
) {
    val haptics = LocalPremiumHaptics.current
    var showAttachSheet by remember { mutableStateOf(false) }
    val hasContent = textState.text.isNotBlank() || hasAttachments
    val canSend = sendEnabled && hasContent && !isSending && !isStaging

    if (showAttachSheet) {
        // The attach options form one connected group, so row corners are
        // derived from each row's registered position (28dp outer, 8dp inner
        // seams, 2dp gaps) instead of a uniform radius per row.
        val attachGroup = rememberDxSettingsGroupState()
        ModalBottomSheet(onDismissRequest = { showAttachSheet = false }) {
            CompositionLocalProvider(LocalDxSettingsGroup provides attachGroup) {
            Column(
                Modifier
                    .navigationBarsPadding()
                    .padding(horizontal = MeshifyDesignSystem.Spacing.Md)
                    .padding(bottom = MeshifyDesignSystem.Spacing.Lg),
                verticalArrangement = Arrangement.spacedBy(AppConfig.SettingsUi.ROW_SEAM_DP.dp)
            ) {
                AttachOption(
                    icon = Icons.Outlined.Image,
                    label = stringResource(R.string.chat_input_gallery),
                    onClick = onGalleryClick,
                    onDismiss = { showAttachSheet = false },
                    haptics = haptics
                )
                AttachOption(
                    icon = Icons.Outlined.Videocam,
                    label = stringResource(R.string.chat_input_video),
                    onClick = onVideoClick,
                    onDismiss = { showAttachSheet = false },
                    haptics = haptics
                )
                AttachOption(
                    icon = Icons.Outlined.AttachFile,
                    label = stringResource(R.string.chat_input_file),
                    onClick = onFileClick,
                    onDismiss = { showAttachSheet = false },
                    haptics = haptics
                )
            }
            }
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = MeshifyDesignSystem.Elevation.Level2
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = MeshifyDesignSystem.Spacing.Sm, vertical = MeshifyDesignSystem.Spacing.Sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MeshifyDesignSystem.Spacing.Sm)
        ) {
            IconButton(
                onClick = {
                    haptics.perform(HapticPattern.Pop)
                    showAttachSheet = true
                },
                enabled = !isStaging,
                modifier = Modifier.size(AppConfig.ChatUi.ATTACH_BUTTON_SIZE_DP.dp),
                shapes = IconButtonDefaults.shapes(),
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            ) {
                Icon(
                    imageVector = Icons.Outlined.AttachFile,
                    contentDescription = stringResource(R.string.chat_input_attach)
                )
            }

            Surface(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = AppConfig.ChatUi.ATTACH_BUTTON_SIZE_DP.dp, max = AppConfig.ChatUi.INPUT_MAX_HEIGHT_DP.dp),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = MeshifyDesignSystem.Elevation.Level1
            ) {
                BasicTextField(
                    value = textState,
                    onValueChange = onTextChange,
                    modifier = Modifier.padding(
                        horizontal = MeshifyDesignSystem.Spacing.Md,
                        vertical = MeshifyDesignSystem.Spacing.Sm
                    ),
                    textStyle = LocalTextStyle.current.copy(
                        color = LocalContentColor.current,
                        fontSize = MaterialTheme.typography.bodyLarge.fontSize,
                        fontWeight = FontWeight.Normal
                    ),
                    maxLines = AppConfig.ChatUi.INPUT_MAX_LINES,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.Send
                    ),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            if (canSend) {
                                haptics.perform(HapticPattern.Send)
                                onSendClick()
                            }
                        },
                        onDone = {
                            if (canSend) {
                                haptics.perform(HapticPattern.Send)
                                onSendClick()
                            }
                        }
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (textState.text.isBlank()) {
                                Text(
                                    text = stringResource(
                                        if (hasAttachments) {
                                            R.string.chat_input_caption_placeholder
                                        } else {
                                            R.string.chat_input_message_placeholder
                                        }
                                    ),
                                    color = LocalContentColor.current.copy(
                                        alpha = AppConfig.ChatUi.INPUT_PLACEHOLDER_ALPHA
                                    ),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                            }
                            innerTextField()
                        }
                    }
                )
            }

            IconButton(
                onClick = {
                    if (canSend) {
                        haptics.perform(HapticPattern.Send)
                        onSendClick()
                    }
                },
                modifier = Modifier.size(AppConfig.ChatUi.ATTACH_BUTTON_SIZE_DP.dp),
                enabled = canSend,
                shapes = IconButtonDefaults.shapes(),
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = if (canSend) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    contentColor = if (canSend) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                    if (isSending) {
                        LoadingIndicator(
                            modifier = Modifier.size(AppConfig.ChatUi.SEND_ICON_SIZE_DP.dp),
                            color = LocalContentColor.current
                        )
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.Send,
                            contentDescription = stringResource(R.string.chat_input_send)
                        )
                    }
                }
            }
        }
    }
}

/** One row in the attach sheet. Rows are grouped with 2dp seams, no dividers. */
@Composable
private fun AttachOption(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    onDismiss: () -> Unit,
    haptics: com.p2p.meshify.core.ui.hooks.PremiumHaptics
) {
    val position = rememberDxSettingsRowPosition()
    ListItem(
        headlineContent = { Text(label) },
        leadingContent = { Icon(icon, contentDescription = null) },
        colors = androidx.compose.material3.ListItemDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        modifier = Modifier
            .clip(connectedRowShape(position))
            .semantics(mergeDescendants = true) { contentDescription = label }
            .clickable {
                haptics.perform(HapticPattern.Pop)
                onClick()
                onDismiss()
            }
    )
}

