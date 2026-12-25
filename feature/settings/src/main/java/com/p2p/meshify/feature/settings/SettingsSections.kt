package com.p2p.meshify.feature.settings

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.BluetoothSearching
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ColorLens
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.common.permissions.AppPermissions
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.ui.components.SeedColorPickerGrid
import com.p2p.meshify.core.ui.designsystem.components.DxInlineOptionGroup
import com.p2p.meshify.core.ui.designsystem.components.DxInlineSlider
import com.p2p.meshify.core.ui.designsystem.components.DxPermissionsSection
import com.p2p.meshify.core.ui.designsystem.components.DxSettingsItem
import com.p2p.meshify.core.ui.designsystem.components.rememberDxSettingsRowPosition
import com.p2p.meshify.core.ui.designsystem.components.rememberPressedRowShape
import com.p2p.meshify.core.ui.designsystem.components.DxSettingsSection
import com.p2p.meshify.core.ui.designsystem.components.DxSwitchSettingItem
import com.p2p.meshify.core.ui.designsystem.components.connectedRowShape
import com.p2p.meshify.core.ui.designsystem.foundation.DxSpacing
import com.p2p.meshify.core.ui.hooks.HapticPattern
import com.p2p.meshify.core.ui.hooks.PremiumHaptics
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.repository.ThemeMode
import java.text.NumberFormat

/**
 * Row that hosts an inline control (toggle group, slider, text field).
 * It uses the same connected shape, container color and press morph as the
 * standard settings rows — the control itself owns the interaction.
 */
@Composable
private fun InlineSettingRow(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    control: @Composable ColumnScope.() -> Unit
) {
    val position = rememberDxSettingsRowPosition()
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) AppConfig.SettingsUi.ROW_PRESSED_SCALE else 1f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "inline_setting_row_scale"
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .scale(scale)
            .clip(rememberPressedRowShape(position, isPressed))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            // Observe unconsumed downs on the row without adding clickable
            // semantics: the hosted control owns the interaction, and this
            // observer maps press release or cancellation to the interaction
            // source that morphs the row shape.
            .pointerInput(interactionSource) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val press = PressInteraction.Press(down.position)
                    interactionSource.tryEmit(press)
                    val up = waitForUpOrCancellation()
                    interactionSource.tryEmit(
                        if (up != null) PressInteraction.Release(press)
                        else PressInteraction.Cancel(press)
                    )
                }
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
                .background(
                    MaterialTheme.colorScheme.primary.copy(
                        alpha = AppConfig.SettingsUi.ROW_ICON_TINT_ALPHA
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(AppConfig.SettingsUi.ROW_ICON_SIZE_DP.dp)
            )
        }
        Spacer(Modifier.width(DxSpacing.Lg))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(DxSpacing.Xxs)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            control()
        }
    }
}

/** Display name edited in place; DB writes are debounced so backspacing a long name is cheap. */
@Composable
private fun InlineNameField(
    value: String,
    label: String,
    error: String?,
    onCommit: (String) -> Unit
) {
    var draft by rememberSaveable(value) { mutableStateOf(value) }
    LaunchedEffect(draft) {
        // Retyping the saved name after a rejected blank draft must commit
        // again: the saved value never changed, so skipping the commit here
        // would leave its validation error under a now-valid name.
        if (draft == value && error == null) return@LaunchedEffect
        delay(AppConfig.SettingsUi.INLINE_EDIT_DEBOUNCE_MS)
        // Blank drafts commit too, so the repository validation error
        // surfaces below instead of the input being silently dropped.
        onCommit(draft)
    }
    BasicTextField(
        value = draft,
        onValueChange = { draft = it },
        singleLine = true,
        maxLines = 1,
        textStyle = LocalTextStyle.current.copy(
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = MaterialTheme.typography.bodyMedium.fontSize
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = label }
    )
    if (error != null) {
        Text(text = error, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
    }
}

@Composable
fun IdentitySection(
    state: SettingsUiState,
    onNameChanged: (String) -> Unit = {}
) {
    val displayNameLabel = stringResource(R.string.setting_display_name)
    DxSettingsSection(title = stringResource(R.string.settings_section_identity)) {
        InlineSettingRow(
            icon = Icons.Filled.Person,
            title = displayNameLabel,
        ) {
            InlineNameField(
                value = state.displayName,
                label = displayNameLabel,
                error = state.displayNameError?.let { stringResource(it) },
                onCommit = onNameChanged
            )
        }
    }
}

@Composable
fun AppearanceSection(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    haptics: PremiumHaptics
) {
    val seedColor = remember(state.seedColor) { Color(state.seedColor) }
    val pickerVisible = !state.dynamicColorEnabled
    val systemThemeLabel = stringResource(R.string.settings_theme_system)
    val lightThemeLabel = stringResource(R.string.settings_theme_light)
    val darkThemeLabel = stringResource(R.string.settings_theme_dark)

    DxSettingsSection(title = stringResource(R.string.settings_section_appearance)) {
    InlineSettingRow(
        icon = Icons.Filled.Palette,
        title = stringResource(R.string.settings_theme_mode),
    ) {
        DxInlineOptionGroup(
            options = ThemeMode.entries,
            selected = state.themeMode,
            labelOf = { mode ->
                when (mode) {
                    ThemeMode.SYSTEM -> systemThemeLabel
                    ThemeMode.LIGHT -> lightThemeLabel
                    ThemeMode.DARK -> darkThemeLabel
                }
            },
            iconOf = { mode ->
                when (mode) {
                    ThemeMode.SYSTEM -> Icons.Filled.BrightnessAuto
                    ThemeMode.LIGHT -> Icons.Filled.LightMode
                    ThemeMode.DARK -> Icons.Filled.DarkMode
                }
            },
            onSelect = { viewModel.setThemeMode(it) }
        )
    }

    DxSwitchSettingItem(
        icon = Icons.Filled.ColorLens,
        title = stringResource(R.string.settings_dynamic_colors),
        subtitle = stringResource(R.string.settings_dynamic_colors_desc),
        checked = state.dynamicColorEnabled,
        onCheckedChange = { viewModel.setDynamicColor(it) },
    )

    // Flattened into the group: a Surface inside the section Surface was a
    // card-in-card that doubled padding and broke the connected shape.
    if (pickerVisible) {
        AccentColorPickerRow(
            seedColor = seedColor,
            onColorSelected = { color ->
                haptics.perform(HapticPattern.Pop)
                viewModel.setSeedColor(color)
            }
        )
    }
    }
}

/** Accent picker registered in the group like every other row, so its corners follow the visible rows. */
@Composable
private fun AccentColorPickerRow(
    seedColor: Color,
    onColorSelected: (Color) -> Unit
) {
    val position = rememberDxSettingsRowPosition()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(connectedRowShape(position))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(DxSpacing.Lg),
        verticalArrangement = Arrangement.spacedBy(DxSpacing.Sm)
    ) {
        Text(
            text = stringResource(R.string.settings_label_accent_color),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        SeedColorPickerGrid(
            selectedColor = seedColor,
            onColorSelected = onColorSelected
        )
    }
}

@Composable
fun PrivacySection(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    haptics: PremiumHaptics
) {
    DxSettingsSection(title = stringResource(R.string.settings_section_privacy)) {
        DxSwitchSettingItem(
            icon = Icons.Filled.Visibility,
            title = stringResource(R.string.settings_visibility),
            subtitle = stringResource(R.string.settings_visibility_desc),
            checked = state.isNetworkVisible,
            onCheckedChange = { viewModel.setNetworkVisibility(it) }
        )
    }
}

@Composable
fun NetworkSection(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    haptics: PremiumHaptics
) {
    val multiPathLabel = stringResource(R.string.ble_transport_mode_multipath)
    val lanOnlyLabel = stringResource(R.string.ble_transport_mode_lan)
    val bleOnlyLabel = stringResource(R.string.ble_transport_mode_ble)
    val autoLabel = stringResource(R.string.ble_transport_mode_auto)
    val bleActiveLabel = stringResource(R.string.setting_bluetooth_status_active)
    val bleInactiveLabel = stringResource(R.string.setting_bluetooth_status_inactive)
    DxSettingsSection(title = stringResource(R.string.settings_section_network)) {
        DxSwitchSettingItem(
            icon = Icons.Filled.Bluetooth,
            title = stringResource(R.string.setting_bluetooth),
            subtitle = stringResource(R.string.setting_bluetooth_desc),
            checked = state.bleEnabled,
            onCheckedChange = { viewModel.setBleEnabled(it) },
        )

        // No dead control: transport mode is meaningless while BLE is off.
        if (state.bleEnabled) {
            InlineSettingRow(
                icon = Icons.AutoMirrored.Filled.BluetoothSearching,
                title = stringResource(R.string.ble_transport_mode_title),
            ) {
                Text(
                    text = if (state.bleRuntimeActive) bleActiveLabel else bleInactiveLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                DxInlineOptionGroup(
                    options = TransportMode.entries.toList(),
                    selected = state.transportMode,
                    labelOf = { mode ->
                        when (mode) {
                            TransportMode.MULTI_PATH -> multiPathLabel
                            TransportMode.LAN_ONLY -> lanOnlyLabel
                            TransportMode.BLE_ONLY -> bleOnlyLabel
                            TransportMode.AUTO -> autoLabel
                        }
                    },
                    iconOf = { mode ->
                        when (mode) {
                            TransportMode.LAN_ONLY -> Icons.Filled.Computer
                            TransportMode.BLE_ONLY -> Icons.Filled.Bluetooth
                            TransportMode.AUTO -> Icons.Filled.BrightnessAuto
                            TransportMode.MULTI_PATH -> Icons.AutoMirrored.Filled.BluetoothSearching
                        }
                    },
                    onSelect = { viewModel.setTransportMode(it) }
                )
            }
        }
    }
}

@Composable
fun PermissionsSection() {
    DxPermissionsSection(
        title = stringResource(R.string.settings_section_permissions),
        permissions = AppPermissions.all()
    )
}

@Composable
fun AppSettingsSection(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    haptics: PremiumHaptics,
    onClearCache: () -> Unit,
    /** Language needs an Activity recreate after the DB write, so the screen owns the callback. */
    onLanguageSelected: (String) -> Unit = { viewModel.setAppLanguage(it) }
) {
    val englishLabel = stringResource(R.string.settings_language_english)
    val arabicLabel = stringResource(R.string.settings_language_arabic)
    val fontSizeLabel = stringResource(R.string.setting_font_size)
    DxSettingsSection(title = stringResource(R.string.settings_group_app)) {
        InlineSettingRow(
            icon = Icons.Filled.Language,
            title = stringResource(R.string.setting_language),
        ) {
            DxInlineOptionGroup(
                options = listOf("en", "ar"),
                selected = state.appLanguage,
                labelOf = { lang -> if (lang == "ar") arabicLabel else englishLabel },
                iconOf = { lang -> if (lang == "ar") Icons.Filled.Translate else Icons.Filled.Language },
                shortLabelOf = { lang -> if (lang == "ar") "ع" else "EN" },
                onSelect = onLanguageSelected
            )
        }

        var fontDraft by rememberSaveable(state.fontSizeScale) { mutableStateOf(state.fontSizeScale) }
        LaunchedEffect(fontDraft) {
            if (fontDraft == state.fontSizeScale) return@LaunchedEffect
            delay(AppConfig.SettingsUi.INLINE_EDIT_DEBOUNCE_MS)
            viewModel.setFontSizeScale(fontDraft)
        }
        InlineSettingRow(
            icon = Icons.Filled.TextFields,
            title = fontSizeLabel,
        ) {
            val percent = stringResource(
                R.string.settings_font_size_value,
                NumberFormat.getIntegerInstance().format(
                    (fontDraft * AppConfig.SettingsUi.FONT_SIZE_PERCENT).toInt()
                )
            )
            Text(text = percent, style = MaterialTheme.typography.labelMedium)
            DxInlineSlider(
                value = fontDraft,
                onValueChange = { fontDraft = it },
                valueRange = AppConfig.SettingsUi.FONT_SCALE_MIN..AppConfig.SettingsUi.FONT_SCALE_MAX,
                steps = AppConfig.SettingsUi.FONT_SCALE_STEPS,
                label = fontSizeLabel
            )
        }

        DxSwitchSettingItem(
            icon = Icons.Filled.Notifications,
            title = stringResource(R.string.setting_notifications),
            subtitle = if (state.notificationsEnabled) stringResource(R.string.settings_status_enabled)
                else stringResource(R.string.settings_status_disabled),
            checked = state.notificationsEnabled,
            onCheckedChange = { viewModel.setNotificationsEnabled(it) },
        )

        DxSwitchSettingItem(
            icon = Icons.Filled.Vibration,
            title = stringResource(R.string.setting_haptic_feedback),
            subtitle = stringResource(R.string.setting_haptic_feedback_desc),
            checked = state.hapticFeedbackEnabled,
            onCheckedChange = { viewModel.setHapticFeedback(it) },
        )

        DxSwitchSettingItem(
            icon = Icons.AutoMirrored.Filled.VolumeUp,
            title = stringResource(R.string.setting_notification_sound),
            subtitle = stringResource(R.string.setting_notification_sound_desc),
            checked = state.notificationSound,
            enabled = state.notificationsEnabled,
            onCheckedChange = { viewModel.setNotificationSound(it) },
        )

        DxSwitchSettingItem(
            icon = Icons.Filled.Vibration,
            title = stringResource(R.string.setting_vibration),
            subtitle = stringResource(R.string.setting_vibration_desc),
            checked = state.notificationVibrate,
            enabled = state.notificationsEnabled,
            onCheckedChange = { viewModel.setNotificationVibrate(it) },
        )

        DxSettingsItem(
            icon = Icons.Filled.DeleteSweep,
            title = stringResource(R.string.setting_clear_cache),
            subtitle = stringResource(R.string.setting_clear_cache_desc),
            onClick = onClearCache,
            showChevron = true,
        )
    }
}

@Composable
fun AboutSection(
    appVersion: String,
    haptics: PremiumHaptics,
    onDeveloperModeClick: () -> Unit,
    onOpenGithub: () -> Unit
) {
    val versionTapCount = rememberSaveable { mutableStateOf(0) }
    val lastTapTime = rememberSaveable { mutableStateOf(0L) }

    DxSettingsSection(title = stringResource(R.string.settings_section_info)) {
        DxSettingsItem(
            icon = Icons.Filled.Info,
            title = stringResource(R.string.setting_app_version),
            subtitle = appVersion,
            onClick = {
                val now = System.currentTimeMillis()
                if (now - lastTapTime.value > AppConfig.SettingsUi.DEVELOPER_TAP_RESET_MS) {
                    versionTapCount.value = 1
                } else {
                    versionTapCount.value++
                }
                lastTapTime.value = now
                haptics.perform(HapticPattern.Tick)

                if (versionTapCount.value >= AppConfig.SettingsUi.DEVELOPER_TAPS_REQUIRED) {
                    versionTapCount.value = 0
                    haptics.perform(HapticPattern.Success)
                    onDeveloperModeClick()
                }
            },
            showChevron = true,
        )

        DxSettingsItem(
            icon = Icons.Filled.Code,
            title = stringResource(R.string.settings_label_github_repo),
            subtitle = stringResource(R.string.settings_label_github_desc),
            onClick = onOpenGithub,
            showChevron = true,
        )
    }
}
