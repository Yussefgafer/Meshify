package com.p2p.meshify.feature.onboarding

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.p2p.meshify.core.ui.components.MeshifyDialogCard

@Composable
fun SkipConfirmationDialog(onStayClick: () -> Unit, onLeaveClick: () -> Unit) {
    MeshifyDialogCard(
        title = stringResource(R.string.ob_skip_confirm_title),
        onDismiss = onStayClick,
        icon = Icons.Default.Warning,
        iconTint = MaterialTheme.colorScheme.primary,
        confirmLabel = stringResource(R.string.ob_skip_confirm_leave),
        onConfirm = onLeaveClick,
        dismissLabel = stringResource(R.string.ob_skip_confirm_stay)
    ) {
        Text(
            text = stringResource(R.string.ob_skip_confirm_desc),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
