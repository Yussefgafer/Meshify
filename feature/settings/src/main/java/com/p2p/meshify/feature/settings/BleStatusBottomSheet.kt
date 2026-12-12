package com.p2p.meshify.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.BluetoothSearching
import androidx.compose.material.icons.filled.BluetoothDisabled
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.ui.designsystem.foundation.DxShape
import com.p2p.meshify.core.ui.hooks.HapticPattern
import com.p2p.meshify.core.ui.hooks.LocalPremiumHaptics
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem
import com.p2p.meshify.domain.model.TransportMode

/**
 * BLE Status Bottom Sheet — surfaces BLE state and transport mode selector.
 *
 * Reflects the runtime state of the BLE transport as observed by the UI:
 * - [bleRuntimeActive] is the transport's actual runtime state (GATT up + advertising),
 *   NOT the bleEnabled user preference. The preference can be true while BLE failed to
 *   start (Bluetooth off, permission denied, service-add failure); this sheet therefore
 *   shows the real state so a failed-but-enabled BLE no longer reads as "Active".
 * - The connection state of individual peers lives in BleTransportImpl.onlinePeers,
 *   not here; this sheet only shows whether BLE is enabled at all.
 *
 * Style: MD3E — primaryContainer status surface, expressive top corners, subtle
 * chip selection motion.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BleStatusBottomSheet(
    bleRuntimeActive: Boolean,
    transportMode: TransportMode,
    onModeSelected: (TransportMode) -> Unit,
    onDismiss: () -> Unit
) {
    val haptics = LocalPremiumHaptics.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = DxShape.Sheet
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MeshifyDesignSystem.Spacing.Md)
                .verticalScroll(rememberScrollState())
        ) {
            Text(
                text = stringResource(R.string.ble_sheet_title),
                style = MaterialTheme.typography.titleLargeEmphasized,
                modifier = Modifier.padding(bottom = MeshifyDesignSystem.Spacing.Md)
            )

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.small,
                color = if (bleRuntimeActive) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
            ) {
                Column(
                    modifier = Modifier.padding(MeshifyDesignSystem.Spacing.Md)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MeshifyDesignSystem.Spacing.Sm)
                    ) {
                        Icon(
                            imageVector = if (bleRuntimeActive) Icons.AutoMirrored.Filled.BluetoothSearching else Icons.Default.BluetoothDisabled,
                            contentDescription = null,
                            tint = if (bleRuntimeActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (bleRuntimeActive) stringResource(R.string.ble_sheet_active) else stringResource(R.string.ble_sheet_inactive),
                            style = MaterialTheme.typography.titleMedium,
                            color = if (bleRuntimeActive) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Md))

            Text(
                text = stringResource(R.string.ble_transport_mode_title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = MeshifyDesignSystem.Spacing.Sm)
            )

            Row(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TransportMode.entries.forEachIndexed { index, mode ->
                    val isSelected = mode == transportMode
                    ToggleButton(
                        checked = isSelected,
                        onCheckedChange = { checked ->
                            if (checked) haptics.perform(HapticPattern.Tick)
                            onModeSelected(mode)
                        },
                        shapes = when (index) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            TransportMode.entries.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        },
                        contentPadding = PaddingValues(horizontal = 4.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .semantics { role = Role.RadioButton }
                    ) {
                        Text(
                            text = when (mode) {
                                TransportMode.MULTI_PATH -> stringResource(R.string.ble_transport_mode_multipath)
                                TransportMode.LAN_ONLY -> stringResource(R.string.ble_transport_mode_lan)
                                TransportMode.BLE_ONLY -> stringResource(R.string.ble_transport_mode_ble)
                                TransportMode.AUTO -> stringResource(R.string.ble_transport_mode_auto)
                            },
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1
                        )
                    }
                }
            }

            Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Lg))
        }
    }
}
