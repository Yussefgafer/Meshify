package com.p2p.meshify.feature.chat.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.ui.components.MeshifyDialogCard

/**
 * Confirmation shown when leaving a chat with an unsaved draft.
 * Every non-empty draft is confirmed — no character-count heuristic.
 */
@Composable
fun BackConfirmationDialog(
    onDismiss: () -> Unit,
    onDiscard: () -> Unit
) {
    MeshifyDialogCard(
        title = stringResource(R.string.dialog_discard_message_title),
        onDismiss = onDismiss,
        icon = Icons.Default.Edit,
        iconTint = MaterialTheme.colorScheme.primary,
        confirmLabel = stringResource(R.string.dialog_discard_message_confirm),
        onConfirm = onDiscard,
        confirmDestructive = true,
        dismissLabel = stringResource(R.string.dialog_discard_message_cancel)
    ) {
        Text(stringResource(R.string.dialog_discard_message_text))
    }
}
