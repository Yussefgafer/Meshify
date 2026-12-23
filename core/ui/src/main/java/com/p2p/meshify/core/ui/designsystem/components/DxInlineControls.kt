package com.p2p.meshify.core.ui.designsystem.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem
import kotlin.math.roundToInt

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
                    ToggleButtonDefaults.colors(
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
 * Quick-reaction row for a chat message. Each emoji is its own compact control
 * and the row scrolls horizontally, so a narrow menu card never squeezes the
 * options together. The active reaction gets a `secondaryContainer` fill and
 * re-tapping it clears the reaction.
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
    val scrollState = rememberScrollState()
    val density = LocalDensity.current
    // A narrow card hides later options: bring an already-selected reaction
    // into view so its highlight is visible when the row opens.
    LaunchedEffect(selected, options) {
        val index = options.indexOf(selected)
        if (index >= 0) {
            val step =
                with(density) {
                    (AppConfig.SettingsUi.MIN_TAP_TARGET_DP.dp + MeshifyDesignSystem.Spacing.Xxs).toPx()
                }
            scrollState.scrollTo((index * step).roundToInt())
        }
    }
    Row(
        modifier = modifier.horizontalScroll(scrollState),
        horizontalArrangement = Arrangement.spacedBy(MeshifyDesignSystem.Spacing.Xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            val containerColor by
                animateColorAsState(
                    targetValue =
                        if (isSelected) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            Color.Transparent
                        },
                    animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
                    label = "reactionContainer",
                )
            Box(
                modifier =
                    Modifier
                        .size(AppConfig.SettingsUi.MIN_TAP_TARGET_DP.dp)
                        .clip(MeshifyDesignSystem.Shapes.CardSmall)
                        .background(containerColor)
                        .toggleable(
                            value = isSelected,
                            role = Role.Checkbox,
                            onValueChange = { onSelect(if (isSelected) null else option) },
                        ).semantics(mergeDescendants = true) {
                            contentDescription = labelOf(option)
                        },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = option,
                    style = MaterialTheme.typography.titleLarge,
                    color =
                        if (isSelected) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                )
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
