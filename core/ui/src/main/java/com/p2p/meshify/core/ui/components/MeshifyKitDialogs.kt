package com.p2p.meshify.core.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.graphics.shapes.RoundedPolygon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.ui.R as UiR
import com.p2p.meshify.core.ui.designsystem.components.DxSettingsRowPosition
import com.p2p.meshify.core.ui.designsystem.components.connectedRowShape
import com.p2p.meshify.core.ui.designsystem.components.DxPolygonShape
import com.p2p.meshify.core.ui.designsystem.foundation.DxShape
import com.p2p.meshify.core.ui.designsystem.foundation.DxSpacing
import com.p2p.meshify.core.ui.hooks.HapticPattern
import com.p2p.meshify.core.ui.hooks.LocalPremiumHaptics
import com.p2p.meshify.core.ui.theme.ColorPresetAmber
import com.p2p.meshify.core.ui.theme.ColorPresetBlue
import com.p2p.meshify.core.ui.theme.ColorPresetGreen
import com.p2p.meshify.core.ui.theme.ColorPresetNeutral
import com.p2p.meshify.core.ui.theme.ColorPresetPink
import com.p2p.meshify.core.ui.theme.ColorPresetPurple
import com.p2p.meshify.core.ui.theme.ColorPresetRed
import com.p2p.meshify.core.ui.theme.ColorPresetTeal
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem
import com.p2p.meshify.domain.repository.ThemeMode
import java.io.File

@Composable
fun DeleteConfirmationDialog(
    title: String,
    text: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    MeshifyDialogCard(
        title = title,
        onDismiss = onDismiss,
        icon = Icons.Default.Delete,
        iconTint = MaterialTheme.colorScheme.error,
        confirmLabel = stringResource(R.string.dialog_btn_delete),
        onConfirm = onConfirm,
        confirmDestructive = true,
        dismissLabel = stringResource(R.string.dialog_btn_cancel)
    ) {
        Text(text)
    }
}

@Composable
fun FullImageViewer(imagePath: String, onDismiss: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.Center
    ) {
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current)
                .data(File(imagePath))
                .crossfade(true)
                .build(),
            contentDescription = stringResource(R.string.full_image_desc),
            modifier = Modifier.fillMaxWidth(),
            contentScale = ContentScale.Fit
        )
    }
}

/**
 * Simple text input dialog for editing a text value.
 *
 * The confirm button only runs [onConfirm]: it does NOT dismiss the dialog.
 * The caller owns dismissal — it must call [onDismiss] once the value is
 * accepted (e.g. after an async validation succeeded). This keeps validation
 * errors visible: a rejected value leaves [errorText] on screen because the
 * dialog stays open until the caller closes it.
 */
/**
 * The one popup shell used by every dialog in the app: pinned emphasized
 * header, grouped body and pinned pill actions. No plain [AlertDialog] for
 * choosing an option, no transparent rows, no bold-only selection.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MeshifyDialogCard(
    title: String,
    onDismiss: () -> Unit,
    icon: ImageVector? = null,
    iconTint: Color = MaterialTheme.colorScheme.primary,
    iconBackground: Color = iconTint.copy(alpha = AppConfig.SettingsUi.DIALOG_ICON_ALPHA),
    polygon: RoundedPolygon? = null,
    confirmLabel: String? = null,
    onConfirm: (() -> Unit)? = null,
    confirmDestructive: Boolean = false,
    dismissLabel: String? = null,
    body: @Composable ColumnScope.() -> Unit
) {
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(
            shape = DxShape.Dialog,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = MeshifyDesignSystem.Elevation.Level3,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(MeshifyDesignSystem.Spacing.Lg)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MeshifyDesignSystem.Spacing.Md)
                ) {
                    if (icon != null) {
                        Box(
                            modifier = Modifier
                                .size(AppConfig.SettingsUi.DIALOG_ICON_BADGE_SIZE_DP.dp)
                                .clip(
                                    polygon?.let { DxPolygonShape(it) }
                                        ?: MeshifyDesignSystem.Shapes.IconContainer
                                )
                                .background(iconBackground),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = iconTint,
                                modifier = Modifier.size(AppConfig.SettingsUi.DIALOG_ICON_SIZE_DP.dp)
                            )
                        }
                    }
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLargeEmphasized,
                        modifier = Modifier.weight(1f)
                    )
                    FilledTonalIconButton(
                        onClick = onDismiss,
                        shapes = IconButtonDefaults.shapes(),
                        modifier = Modifier.size(AppConfig.SettingsUi.DIALOG_CLOSE_SIZE_DP.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.dialog_btn_cancel)
                        )
                    }
                }
                Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Md))
                Column(modifier = Modifier.fillMaxWidth(), content = body)
                if (confirmLabel != null || dismissLabel != null) {
                    Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Lg))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        dismissLabel?.let { label ->
                            TextButton(onClick = onDismiss) { Text(label) }
                        }
                        confirmLabel?.let { label ->
                            if (confirmDestructive) {
                                Button(
                                    onClick = { onConfirm?.invoke() },
                                    shapes = ButtonDefaults.shapes(),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.error,
                                        contentColor = MaterialTheme.colorScheme.onError
                                    )
                                ) { Text(label) }
                            } else {
                                FilledTonalButton(
                                    onClick = { onConfirm?.invoke() },
                                    shapes = ButtonDefaults.shapes()
                                ) { Text(label) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MeshifyTextInputDialog(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    placeholder: String = "",
    errorText: String? = null
) {
    MeshifyDialogCard(
        title = title,
        onDismiss = onDismiss,
        confirmLabel = stringResource(R.string.dialog_btn_save),
        onConfirm = onConfirm,
        dismissLabel = stringResource(R.string.dialog_btn_cancel)
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = { Text(placeholder) },
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            singleLine = true,
            isError = errorText != null,
            supportingText = errorText?.let { { Text(it, color = MaterialTheme.colorScheme.error) } }
        )
    }
}

/** Selection dialog: connected option rows, selected = filled container + check. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun <T> MeshifySelectionDialog(
    title: String,
    options: List<T>,
    selectedOption: T,
    onOptionSelected: (T) -> Unit,
    onDismiss: () -> Unit,
    optionLabel: (T) -> String,
    optionIcon: (T) -> ImageVector? = { null }
) {
    MeshifyDialogCard(title = title, onDismiss = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(AppConfig.SettingsUi.ROW_SEAM_DP.dp)
        ) {
            options.forEachIndexed { index, option ->
                val isSelected = option == selectedOption
                val position = when {
                    options.size == 1 -> DxSettingsRowPosition.Single
                    index == 0 -> DxSettingsRowPosition.First
                    index == options.lastIndex -> DxSettingsRowPosition.Last
                    else -> DxSettingsRowPosition.Middle
                }
                val haptics = LocalPremiumHaptics.current
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(connectedRowShape(position))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerHighest
                        )
                        .selectable(
                            selected = isSelected,
                            onClick = {
                                haptics.perform(HapticPattern.Pop)
                                onOptionSelected(option)
                                onDismiss()
                            }
                        )
                        .padding(MeshifyDesignSystem.Spacing.Md),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MeshifyDesignSystem.Spacing.Md)
                ) {
                    optionIcon(option)?.let { icon ->
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = if (isSelected) MaterialTheme.colorScheme.onSecondaryContainer
                                else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = optionLabel(option),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (isSelected) MaterialTheme.colorScheme.onSecondaryContainer
                            else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = stringResource(R.string.dialog_selected),
                            tint = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }
        }
    }
}

/**
 * Bottom sheet for theme selection with radio buttons.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThemeSelectionBottomSheet(
    currentTheme: ThemeMode,
    onThemeSelected: (ThemeMode) -> Unit,
    onDismiss: () -> Unit
) {
    val systemLabel = stringResource(R.string.settings_theme_system)
    val lightLabel = stringResource(R.string.settings_theme_light)
    val darkLabel = stringResource(R.string.settings_theme_dark)

    val themes = listOf(
        ThemeMode.SYSTEM to systemLabel,
        ThemeMode.LIGHT to lightLabel,
        ThemeMode.DARK to darkLabel
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        shape = DxShape.Sheet,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = MeshifyDesignSystem.Spacing.Md)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Spacer(
                    modifier = Modifier
                        .size(
                            AppConfig.SettingsUi.SHEET_HANDLE_WIDTH_DP.dp,
                            AppConfig.SettingsUi.SHEET_HANDLE_HEIGHT_DP.dp
                        )
                        .clip(MeshifyDesignSystem.Shapes.Pill)
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(AppConfig.SettingsUi.SHEET_HANDLE_ALPHA))
                )
            }
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MeshifyDesignSystem.Spacing.Md)
        ) {
            Text(
                text = stringResource(R.string.settings_dialog_choose_theme),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.ExtraBold,
                modifier = Modifier.padding(bottom = MeshifyDesignSystem.Spacing.Lg)
            )
            Row(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)
            ) {
                themes.forEachIndexed { index, (theme, label) ->
                    val isSelected = theme == currentTheme
                    ToggleButton(
                        checked = isSelected,
                        onCheckedChange = {
                            onThemeSelected(theme)
                            onDismiss()
                        },
                        shapes = when (index) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            themes.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = AppConfig.SettingsUi.MIN_TAP_TARGET_DP.dp)
                            .semantics { role = Role.RadioButton }
                    ) {
                        Text(text = label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    }
                }
            }
            Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Lg))
        }
    }
}

/**
 * Enhanced color picker grid for seed color selection. Swatches wrap onto
 * extra rows in compact widths instead of clipping, and each swatch is a
 * labeled radio button so the selection is announced to assistive tech.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SeedColorPickerGrid(
    selectedColor: Color,
    onColorSelected: (Color) -> Unit
) {
    val presets: List<Pair<Color, Int>> = listOf(
        ColorPresetTeal to UiR.string.seed_color_teal,
        ColorPresetPurple to UiR.string.seed_color_purple,
        ColorPresetGreen to UiR.string.seed_color_green,
        ColorPresetRed to UiR.string.seed_color_red,
        ColorPresetAmber to UiR.string.seed_color_amber,
        ColorPresetBlue to UiR.string.seed_color_blue,
        ColorPresetPink to UiR.string.seed_color_pink,
        ColorPresetNeutral to UiR.string.seed_color_neutral
    )

    FlowRow(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalArrangement = Arrangement.spacedBy(DxSpacing.Sm)
    ) {
        presets.forEach { (color, labelRes) ->
            val isSelected = selectedColor == color
            val label = stringResource(labelRes)
            Box(
                modifier = Modifier
                    .size(AppConfig.SettingsUi.SWATCH_SIZE_DP.dp)
                    .clip(MeshifyDesignSystem.Shapes.Pill)
                    .background(color)
                    .then(
                        if (isSelected) {
                            Modifier.border(
                                AppConfig.SettingsUi.SWATCH_SELECTED_BORDER_DP.dp,
                                MaterialTheme.colorScheme.onSurface,
                                MeshifyDesignSystem.Shapes.Pill
                            )
                        } else {
                            Modifier.border(
                                AppConfig.SettingsUi.SWATCH_BORDER_DP.dp,
                                color.copy(AppConfig.SettingsUi.SWATCH_BORDER_ALPHA),
                                MeshifyDesignSystem.Shapes.Pill
                            )
                        }
                    )
                    .semantics { contentDescription = label }
                    .selectable(
                        selected = isSelected,
                        role = Role.RadioButton,
                        onClick = { onColorSelected(color) }
                    )
            )
        }
    }
}
