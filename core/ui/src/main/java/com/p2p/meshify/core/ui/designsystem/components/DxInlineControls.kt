package com.p2p.meshify.core.ui.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.config.AppConfig

/**
 * The app's one inline choice control: connected, icon-only toggle buttons.
 * Selection is a filled `secondaryContainer` (never white); the connected
 * shapes morph toward the pill on press via MD3E, symmetrically. No hover
 * shape change. Every icon carries the visible option label as its description.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun <T> DxInlineOptionGroup(
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    iconOf: (T) -> ImageVector,
    /** Short visible text for options whose icon alone is ambiguous (e.g. EN / ع). */
    shortLabelOf: (T) -> String? = { null },
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { index, option ->
            val isSelected = option == selected
            ToggleButton(
                checked = isSelected,
                onCheckedChange = { if (!isSelected) onSelect(option) },
                shapes =
                    when {
                        options.size == 1 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                        index == 0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                        index == options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                    },
                colors =
                    ToggleButtonDefaults.toggleButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        checkedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                        checkedContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                modifier =
                    Modifier
                        .weight(1f)
                        .heightIn(min = AppConfig.SettingsUi.MIN_TAP_TARGET_DP.dp)
                        .semantics(mergeDescendants = true) {
                            role = Role.RadioButton
                            contentDescription = labelOf(option)
                        },
            ) {
                val shortLabel = shortLabelOf(option)
                if (shortLabel != null) {
                    Text(shortLabel, style = MaterialTheme.typography.labelLargeEmphasized)
                } else {
                    Icon(
                        imageVector = iconOf(option),
                        contentDescription = null,
                        modifier = Modifier.size(AppConfig.SettingsUi.INLINE_ICON_MIN_DP.dp),
                    )
                }
            }
        }
    }
}

/**
 * Inline quick-reaction group under a chat message. It reuses the same connected
 * MD3E toggle language as [DxInlineOptionGroup]: filled `secondaryContainer` for
 * the active reaction, no white selection, and shapes that morph toward the pill
 * on press. Re-tapping the active reaction clears it, matching the reaction badge.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DxReactionPicker(
    options: List<String>,
    selected: String?,
    labelOf: (String) -> String,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { index, option ->
            val isSelected = option == selected
            ToggleButton(
                checked = isSelected,
                onCheckedChange = { onSelect(if (isSelected) null else option) },
                shapes =
                    when {
                        options.size == 1 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                        index == 0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                        index == options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                    },
                colors =
                    ToggleButtonDefaults.toggleButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        checkedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                        checkedContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                modifier =
                    Modifier
                        .heightIn(min = AppConfig.SettingsUi.MIN_TAP_TARGET_DP.dp)
                        // ToggleButton's own toggle semantics announce the
                        // checked state; forcing RadioButton would claim a
                        // non-deselectable control even though re-tapping clears.
                        .semantics(mergeDescendants = true) {
                            contentDescription = labelOf(option)
                        },
            ) {
                Text(option, style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

/** MD3E slider used for every continuous inline setting (currently font scale). */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DxInlineSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    label: String,
    modifier: Modifier = Modifier,
) {
    Slider(
        value = value,
        onValueChange = onValueChange,
        valueRange = valueRange,
        steps = steps,
        modifier =
            modifier
                .fillMaxWidth()
                .semantics { contentDescription = label },
    )
}
