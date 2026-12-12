package com.p2p.meshify.core.ui.designsystem.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.ui.designsystem.foundation.DxSpacing
import com.p2p.meshify.core.ui.hooks.HapticPattern
import com.p2p.meshify.core.ui.hooks.LocalPremiumHaptics

/**
 * Expressive switch row. The whole row toggles the switch; the thumb icon fade
 * and the press scale use [MaterialTheme.motionScheme] rather than fixed
 * durations. The Switch itself is left unwrapped so its own motion stands.
 */
@Composable
fun DxSwitchSettingItem(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    iconTint: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.primary,
    enabled: Boolean = true,
    position: DxSettingsRowPosition = DxSettingsRowPosition.Single
) {
    val haptics = LocalPremiumHaptics.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val thumbSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val scale by animateFloatAsState(
        targetValue = if (isPressed && enabled) AppConfig.SettingsUi.ROW_PRESSED_SCALE else 1f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "dx_switch_item_scale"
    )
    val rowAlpha = if (enabled) 1f else AppConfig.SettingsUi.DISABLED_CONTENT_ALPHA

    Row(
        modifier = modifier
            .fillMaxWidth()
            .scale(scale)
            .clip(rememberPressedRowShape(position, isPressed))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(
                interactionSource = interactionSource,
                indication = null
            ) {
                if (enabled) {
                    haptics.perform(HapticPattern.Tick)
                    onCheckedChange(!checked)
                }
            }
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
                .background(iconTint.copy(alpha = AppConfig.SettingsUi.ROW_ICON_TINT_ALPHA * rowAlpha)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint.copy(alpha = rowAlpha),
                modifier = Modifier.size(AppConfig.SettingsUi.ROW_ICON_SIZE_DP.dp)
            )
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = rowAlpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(DxSpacing.Xxs))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = rowAlpha),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        Switch(
            checked = checked,
            onCheckedChange = { newValue ->
                if (enabled) {
                    haptics.perform(HapticPattern.Tick)
                    onCheckedChange(newValue)
                }
            },
            enabled = enabled,
            thumbContent = {
                AnimatedContent(
                    targetState = checked,
                    transitionSpec = {
                        fadeIn(animationSpec = thumbSpec) togetherWith fadeOut(animationSpec = thumbSpec)
                    },
                    label = "switch_thumb_icon"
                ) { isChecked ->
                    Icon(
                        imageVector = if (isChecked) Icons.Rounded.Check else Icons.Rounded.Close,
                        contentDescription = null,
                        modifier = Modifier.size(SwitchDefaults.IconSize)
                    )
                }
            },
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                checkedTrackColor = MaterialTheme.colorScheme.primary,
                checkedIconColor = MaterialTheme.colorScheme.primary,
                uncheckedThumbColor = MaterialTheme.colorScheme.onSurface,
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                uncheckedIconColor = MaterialTheme.colorScheme.surfaceContainerHighest
            )
        )
    }
}
