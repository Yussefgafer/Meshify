package com.p2p.meshify.feature.chat.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.ui.components.MeshifyDialogCard
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem
import com.p2p.meshify.domain.model.DeleteType

/** Sealed interface representing pending delete actions awaiting confirmation. */
sealed interface DeleteAction {
    data class Single(
        val messageId: String,
        val deleteType: DeleteType,
    ) : DeleteAction

    data class Multiple(
        val messageIds: Set<String>,
    ) : DeleteAction
}

/** Destructive confirmation built on the one shared MD3E dialog card. */
@Composable
fun DeleteConfirmationDialog(
    action: DeleteAction,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    hapticTick: () -> Unit = {},
) {
    MeshifyDialogCard(
        title =
            stringResource(
                when (action) {
                    is DeleteAction.Single -> R.string.dialog_delete_single_title
                    is DeleteAction.Multiple -> R.string.dialog_delete_multiple_title
                },
            ),
        onDismiss = onDismiss,
        icon = Icons.Default.Delete,
        iconTint = MaterialTheme.colorScheme.error,
        confirmLabel = stringResource(R.string.dialog_delete_confirm),
        onConfirm = {
            hapticTick()
            onConfirm()
        },
        confirmDestructive = true,
        dismissLabel = stringResource(R.string.dialog_btn_cancel),
    ) {
        Column {
            Text(
                text =
                    when (action) {
                        is DeleteAction.Single -> {
                            stringResource(
                                if (action.deleteType == DeleteType.DELETE_FOR_EVERYONE) {
                                    R.string.dialog_delete_single_text
                                } else {
                                    R.string.dialog_delete_single_text_undoable
                                },
                            )
                        }

                        is DeleteAction.Multiple -> {
                            pluralStringResource(
                                R.plurals.dialog_delete_multiple_text,
                                action.messageIds.size,
                                action.messageIds.size,
                            )
                        }
                    },
            )
            if (action is DeleteAction.Single && action.deleteType == DeleteType.DELETE_FOR_EVERYONE) {
                Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Xs))
                Text(
                    text = stringResource(R.string.dialog_delete_everyone_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
