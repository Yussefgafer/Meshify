package com.p2p.meshify.feature.chat.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.ui.components.MeshifyDialogCard

/**
 * Confirmation shown when a pinned peer advertises a different security key.
 * The pinned key is only replaced after the user picks "Use new key";
 * dismissing keeps the current key.
 */
@Composable
fun KeyChangeConfirmationDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    MeshifyDialogCard(
        title = stringResource(R.string.dialog_key_change_title),
        onDismiss = onDismiss,
        icon = Icons.Default.Lock,
        iconTint = MaterialTheme.colorScheme.primary,
        confirmLabel = stringResource(R.string.dialog_key_change_accept),
        onConfirm = onConfirm,
        dismissLabel = stringResource(R.string.dialog_key_change_keep),
    ) {
        Text(stringResource(R.string.dialog_key_change_message))
    }
}
