package com.p2p.meshify.feature.chat.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Forward
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.common.R

/**
 * Context menu shown as a bottom sheet when a message is long-pressed.
 * Provides actions: reply, forward, copy, delete for me, delete for everyone.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatContextMenu(
    message: MessageEntity?,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
    onReply: (MessageEntity) -> Unit,
    onForward: (String) -> Unit,
    onDeleteForMe: (String) -> Unit,
    onDeleteForEveryone: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (message == null) return

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .navigationBarsPadding()
                .padding(bottom = 24.dp)
        ) {
            ListItem(
                headlineContent = { Text(stringResource(R.string.chat_action_reply)) },
                leadingContent = { Icon(Icons.AutoMirrored.Filled.Reply, stringResource(R.string.chat_action_reply)) },
                modifier = Modifier.clickable {
                    onReply(message)
                    onDismiss()
                }
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.chat_action_forward)) },
                leadingContent = { Icon(Icons.AutoMirrored.Filled.Forward, stringResource(R.string.chat_action_forward)) },
                modifier = Modifier.clickable {
                    onForward(message.id)
                    onDismiss()
                }
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.chat_action_copy)) },
                leadingContent = { Icon(Icons.Default.ContentCopy, stringResource(R.string.chat_action_copy)) },
                modifier = Modifier.clickable {
                    onCopy(message.id)
                    onDismiss()
                }
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.chat_action_delete_for_me)) },
                leadingContent = { Icon(Icons.Default.Delete, stringResource(R.string.content_desc_delete)) },
                modifier = Modifier.clickable {
                    onDeleteForMe(message.id)
                    onDismiss()
                }
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.chat_action_delete_for_everyone)) },
                leadingContent = {
                    Icon(
                        Icons.Default.DeleteForever,
                        stringResource(R.string.chat_action_delete_for_everyone),
                        tint = MaterialTheme.colorScheme.error
                    )
                },
                modifier = Modifier.clickable {
                    onDeleteForEveryone(message.id)
                    onDismiss()
                }
            )
        }
    }
}
