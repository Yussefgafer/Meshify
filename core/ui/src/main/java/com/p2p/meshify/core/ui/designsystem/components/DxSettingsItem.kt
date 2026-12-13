package com.p2p.meshify.core.ui.designsystem.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.ui.designsystem.foundation.DxSpacing
import com.p2p.meshify.core.ui.hooks.HapticPattern
import com.p2p.meshify.core.ui.hooks.LocalPremiumHaptics

/** Where a row sits inside one [DxSettingsSection] group. */
enum class DxSettingsRowPosition { Single, First, Middle, Last }

/**
 * Derive a row's position from the number of rows actually visible. Never
 * hardcode First/Last: a conditional row (e.g. BLE mode while Bluetooth is
 * off) must leave the remaining row fully rounded on both ends.
 */
fun rowPosition(index: Int, visibleCount: Int): DxSettingsRowPosition = when {
    visibleCount <= 1 -> DxSettingsRowPosition.Single
    index <= 0 -> DxSettingsRowPosition.First
    index >= visibleCount - 1 -> DxSettingsRowPosition.Last
    else -> DxSettingsRowPosition.Middle
}

/** Rows register themselves here; the group, not the caller, decides the corners. */
class DxSettingsGroupState internal constructor() {
    private val registered = mutableStateListOf<Any>()

    internal fun register(key: Any) {
        if (key !in registered) registered.add(key)
    }

    internal fun unregister(key: Any) {
        registered.remove(key)
    }

    internal fun positionOf(key: Any): DxSettingsRowPosition {
        val index = registered.indexOf(key)
        return if (index < 0) DxSettingsRowPosition.Single
        else rowPosition(index, registered.size)
    }
}

val LocalDxSettingsGroup = compositionLocalOf<DxSettingsGroupState?> { null }

@Composable
fun rememberDxSettingsGroupState(): DxSettingsGroupState = remember { DxSettingsGroupState() }

/**
 * Position derived from the rows currently registered in the enclosing group.
 * No caller passes First/Last any more; hiding a row automatically re-rounds
 * its neighbour.
 */
@Composable
fun rememberDxSettingsRowPosition(): DxSettingsRowPosition {
    val group = LocalDxSettingsGroup.current
    val key = remember { Any() }
    DisposableEffect(group, key) {
        group?.register(key)
        onDispose { group?.unregister(key) }
    }
    return group?.positionOf(key) ?: DxSettingsRowPosition.Single
}

/** Outer corners fully rounded, inner seams sharper — the MD3E group language. */
fun connectedRowShape(
    position: DxSettingsRowPosition,
    innerRadius: androidx.compose.ui.unit.Dp = AppConfig.SettingsUi.CONNECTED_INNER_RADIUS_DP.dp
): Shape {
    val outer = AppConfig.SettingsUi.CONNECTED_OUTER_RADIUS_DP.dp
    val top = if (position == DxSettingsRowPosition.First || position == DxSettingsRowPosition.Single) outer else innerRadius
    val bottom = if (position == DxSettingsRowPosition.Last || position == DxSettingsRowPosition.Single) outer else innerRadius
    return RoundedCornerShape(
        topStart = top,
        topEnd = top,
        bottomStart = bottom,
        bottomEnd = bottom
    )
}

/**
 * The contract's press morph: inner corners move toward the pill (8dp → 28dp)
 * while outer corners stay fixed. Symmetric, motion-scheme driven, and never
 * sharpened on press. Hover/focus does not affect shape.
 */
@Composable
fun rememberPressedRowShape(
    position: DxSettingsRowPosition,
    pressed: Boolean
): Shape {
    val progress by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "dx_row_corner_morph"
    )
    val innerRadius = (
        AppConfig.SettingsUi.CONNECTED_INNER_RADIUS_DP +
            (AppConfig.SettingsUi.CONNECTED_OUTER_RADIUS_DP - AppConfig.SettingsUi.CONNECTED_INNER_RADIUS_DP) * progress
        ).dp
    return connectedRowShape(position, innerRadius)
}

@Composable
private fun rememberRowScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true
): Float {
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed && enabled) AppConfig.SettingsUi.ROW_PRESSED_SCALE else 1f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "dx_settings_row_scale"
    )
    return scale
}

/** Expressive settings row: connected group shape and a motion-scheme press scale. */
@Composable
fun DxSettingsItem(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconTint: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.primary,
    showChevron: Boolean = false
) {
    val haptics = LocalPremiumHaptics.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale = rememberRowScale(interactionSource)
    val position = rememberDxSettingsRowPosition()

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
                haptics.perform(HapticPattern.Pop)
                onClick()
            }
            .padding(
                horizontal = AppConfig.SettingsUi.ROW_PADDING_H_DP.dp,
                vertical = AppConfig.SettingsUi.ROW_PADDING_V_DP.dp
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(AppConfig.SettingsUi.ROW_ICON_BOX_DP.dp)
                .clip(MaterialTheme.shapes.small)
                .background(iconTint.copy(alpha = AppConfig.SettingsUi.ROW_ICON_TINT_ALPHA)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(AppConfig.SettingsUi.ROW_ICON_SIZE_DP.dp)
            )
        }

        Spacer(modifier = Modifier.width(DxSpacing.Lg))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(DxSpacing.Xxs))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (showChevron) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(DxSpacing.Xl)
            )
        }
    }
}
