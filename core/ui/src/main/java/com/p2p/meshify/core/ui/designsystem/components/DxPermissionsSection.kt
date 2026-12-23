package com.p2p.meshify.core.ui.designsystem.components

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.BluetoothSearching
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.common.permissions.AppPermission
import com.p2p.meshify.core.common.permissions.AppPermissionIcon
import com.p2p.meshify.core.common.permissions.AppPermissions
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.ui.designsystem.foundation.DxIconSize
import com.p2p.meshify.core.ui.designsystem.foundation.DxSpacing
import com.p2p.meshify.core.ui.hooks.HapticPattern
import com.p2p.meshify.core.ui.hooks.LocalPremiumHaptics

/**
 * One grouped permissions section: a [DxSettingsSection] whose rows show the
 * permission name and description with a Grant button, a Granted state, or,
 * after a permanent denial, a Settings action that opens this app's system
 * settings page. Grant state is read from Android and refreshed on resume,
 * so returning from the system settings page updates the rows.
 */
@Composable
fun DxPermissionsSection(
    title: String,
    permissions: List<AppPermission>,
    modifier: Modifier = Modifier
) {
    if (permissions.isEmpty()) return

    val context = LocalContext.current
    val activity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .firstOrNull { it is Activity } as? Activity
    }
    val haptics = LocalPremiumHaptics.current

    var grantedIds by remember(permissions) {
        mutableStateOf(
            permissions.filter { AppPermissions.isGranted(context, it) }.map { it.id }.toSet()
        )
    }
    var permanentlyDeniedIds by rememberSaveable(permissions) { mutableStateOf(emptyList<String>()) }
    var deniedIds by rememberSaveable(permissions) { mutableStateOf(emptyList<String>()) }
    var pendingPermissionId by rememberSaveable(permissions) { mutableStateOf("") }

    fun refreshGranted() {
        val nowGranted = permissions
            .filter { AppPermissions.isGranted(context, it) }
            .map { it.id }
            .toSet()
        grantedIds = nowGranted
        permanentlyDeniedIds = permanentlyDeniedIds.filterNot { it in nowGranted }
        deniedIds = deniedIds.filterNot { it in nowGranted }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val permission = permissions.firstOrNull { it.id == pendingPermissionId }
        if (permission != null && results.isNotEmpty()) {
            val denied = permission.androidPermissions.filter { results[it] == false }
            val permanentlyDenied = denied.isNotEmpty() && denied.all { androidPermission ->
                activity?.shouldShowRequestPermissionRationale(androidPermission) == false
            }
            if (denied.isNotEmpty()) {
                if (permanentlyDenied) {
                    permanentlyDeniedIds = (permanentlyDeniedIds + permission.id).distinct()
                    deniedIds = deniedIds.filterNot { it == permission.id }
                } else {
                    deniedIds = (deniedIds + permission.id).distinct()
                }
            }
        }
        pendingPermissionId = ""
        refreshGranted()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, permissions) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshGranted()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DxSettingsSection(title = title, modifier = modifier) {
        permissions.forEach { permission ->
            PermissionRow(
                permission = permission,
                isGranted = permission.id in grantedIds,
                isDenied = permission.id in deniedIds,
                isPermanentlyDenied = permission.id in permanentlyDeniedIds,
                onGrantClick = {
                    haptics.perform(HapticPattern.Pop)
                    pendingPermissionId = permission.id
                    permissionLauncher.launch(permission.androidPermissions.toTypedArray())
                },
                onOpenSettingsClick = {
                    haptics.perform(HapticPattern.Tick)
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null)
                    )
                    if (activity == null) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                }
            )
        }
    }
}

@Composable
private fun PermissionRow(
    permission: AppPermission,
    isGranted: Boolean,
    isDenied: Boolean,
    isPermanentlyDenied: Boolean,
    onGrantClick: () -> Unit,
    onOpenSettingsClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val position = rememberDxSettingsRowPosition()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(connectedRowShape(position))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(
                horizontal = AppConfig.SettingsUi.ROW_PADDING_H_DP.dp,
                vertical = AppConfig.SettingsUi.ROW_PADDING_V_DP.dp
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DxSpacing.Md)
    ) {
        Box(
            modifier = Modifier
                .size(AppConfig.SettingsUi.ROW_ICON_BOX_DP.dp)
                .clip(MaterialTheme.shapes.small)
                .background(
                    MaterialTheme.colorScheme.primary.copy(
                        alpha = AppConfig.SettingsUi.ROW_ICON_TINT_ALPHA
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = iconFor(permission.icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(AppConfig.SettingsUi.ROW_ICON_SIZE_DP.dp)
            )
        }

        Spacer(modifier = Modifier.width(DxSpacing.Xxs))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(permission.labelRes),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(DxSpacing.Xxs))
            Text(
                text = stringResource(permission.descriptionRes),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            if (isDenied && !isGranted && !isPermanentlyDenied) {
                Spacer(modifier = Modifier.height(DxSpacing.Xxs))
                Text(
                    text = stringResource(R.string.permission_denied_retry),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }

        when {
            isGranted -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(DxSpacing.Xs)
            ) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(DxIconSize.Md)
                )
                Text(
                    text = stringResource(R.string.permission_granted),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            isPermanentlyDenied -> TextButton(
                onClick = onOpenSettingsClick,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.heightIn(min = AppConfig.SettingsUi.MIN_TAP_TARGET_DP.dp)
            ) {
                Text(text = stringResource(R.string.permission_open_settings))
            }
            else -> Button(
                onClick = onGrantClick,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.heightIn(min = AppConfig.SettingsUi.MIN_TAP_TARGET_DP.dp)
            ) {
                Text(text = stringResource(R.string.permission_grant))
            }
        }
    }
}

private fun iconFor(icon: AppPermissionIcon): ImageVector = when (icon) {
    AppPermissionIcon.Wifi -> Icons.Filled.Wifi
    AppPermissionIcon.Bluetooth -> Icons.AutoMirrored.Filled.BluetoothSearching
    AppPermissionIcon.Notifications -> Icons.Filled.Notifications
    AppPermissionIcon.Location -> Icons.Filled.LocationOn
}
