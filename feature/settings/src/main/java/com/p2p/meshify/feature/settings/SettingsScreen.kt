package com.p2p.meshify.feature.settings

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.ui.components.MeshifyAvatar
import com.p2p.meshify.core.ui.designsystem.foundation.DxShape
import com.p2p.meshify.core.ui.hooks.HapticPattern
import com.p2p.meshify.core.ui.hooks.LocalPremiumHaptics
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem
import kotlinx.coroutines.launch

/**
 * Settings screen — every simple choice is an inline control inside its row.
 * No dialogs are opened from this screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBackClick: () -> Unit,
    onDeveloperModeClick: () -> Unit = {}
) {
    val context = LocalContext.current
    val haptics = LocalPremiumHaptics.current

    val state by viewModel.settingsUiState.collectAsStateWithLifecycle()
    val errorMessageRes by viewModel.errorMessage.collectAsStateWithLifecycle()
    val errorMessage = errorMessageRes?.let { stringResource(it) }

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri -> uri?.let { viewModel.updateAvatar(context, it) } }

    val cacheSuccess = stringResource(R.string.settings_cache_cleared_success)
    val cacheError = stringResource(R.string.settings_cache_cleared_error)
    val deviceIdLabel = stringResource(R.string.setting_device_id)
    val deviceIdCopied = stringResource(R.string.settings_device_id_copied)
    val editAvatarDescription = stringResource(R.string.settings_edit_avatar_desc)
    val removeAvatarDescription = stringResource(R.string.settings_remove_avatar_desc)

    val openGithubFailed = stringResource(
        com.p2p.meshify.feature.settings.R.string.settings_error_open_browser_failed
    )
    val onOpenGithub: () -> Unit = {
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, "https://github.com/Yussefgafer/Meshify".toUri())
            )
        } catch (e: ActivityNotFoundException) {
            scope.launch { snackbarHostState.showSnackbar(openGithubFailed) }
        }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.screen_settings_title),
                        style = MaterialTheme.typography.titleLargeEmphasized
                    )
                },
                navigationIcon = {
                    FilledTonalIconButton(
                        onClick = onBackClick,
                        shapes = IconButtonDefaults.shapes()
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.settings_content_desc_back)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer
                ),
                scrollBehavior = scrollBehavior
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = MeshifyDesignSystem.Spacing.Md),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Lg))

            // Avatar: MD3E polygon, explicit edit badge, explicit remove path.
            Box {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = DxShape.Large,
                    modifier = Modifier
                        .clip(DxShape.Large)
                        .clickable {
                            haptics.perform(HapticPattern.Pop)
                            imagePickerLauncher.launch("image/*")
                        }
                ) {
                    Box(
                        modifier = Modifier.padding(MeshifyDesignSystem.Spacing.Md),
                        contentAlignment = Alignment.Center
                    ) {
                        MeshifyAvatar(
                            avatarHash = state.avatarHash,
                            initials = state.displayName.take(2),
                            size = AppConfig.SettingsUi.AVATAR_SIZE_DP.dp
                        )
                    }
                }
                Surface(
                    onClick = {
                        haptics.perform(HapticPattern.Pop)
                        imagePickerLauncher.launch("image/*")
                    },
                    shape = DxShape.Full,
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(AppConfig.SettingsUi.AVATAR_EDIT_BADGE_SIZE_DP.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = editAvatarDescription,
                            modifier = Modifier.size(AppConfig.SettingsUi.AVATAR_EDIT_ICON_DP.dp)
                        )
                    }
                }
                if (state.avatarHash != null) {
                    Surface(
                        onClick = {
                            haptics.perform(HapticPattern.Tick)
                            viewModel.removeAvatar()
                        },
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(AppConfig.SettingsUi.AVATAR_EDIT_BADGE_SIZE_DP.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = removeAvatarDescription,
                                modifier = Modifier.size(AppConfig.SettingsUi.AVATAR_EDIT_ICON_DP.dp)
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Md))

            Text(
                text = state.displayName,
                style = MaterialTheme.typography.headlineLargeEmphasized
            )

            Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Xs))

            // Device ID pill — tap to copy; feedback uses the one Snackbar host.
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = CircleShape,
                modifier = Modifier
                    .clip(CircleShape)
                    .semantics { contentDescription = deviceIdLabel }
                    .clickable(enabled = state.deviceIdLoaded) {
                        haptics.perform(HapticPattern.Success)
                        val clipboard =
                            context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText(deviceIdLabel, state.deviceId))
                        scope.launch { snackbarHostState.showSnackbar(deviceIdCopied) }
                    }
            ) {
                Text(
                    text = if (state.deviceIdLoaded) {
                        state.deviceId.take(AppConfig.SettingsUi.DEVICE_ID_PREVIEW_LENGTH).uppercase()
                    } else stringResource(R.string.settings_device_id_loading),
                    style = MaterialTheme.typography.labelMediumEmphasized,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(
                        horizontal = MeshifyDesignSystem.Spacing.Md,
                        vertical = MeshifyDesignSystem.Spacing.Xxs
                    )
                )
            }

            Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Lg))

            IdentitySection(
                state = state,
                onNameChanged = { viewModel.updateDisplayName(it) }
            )
            AppearanceSection(state = state, viewModel = viewModel, haptics = haptics)
            PrivacySection(state = state, viewModel = viewModel, haptics = haptics)
            NetworkSection(state = state, viewModel = viewModel, haptics = haptics)
            PermissionsSection()
            AppSettingsSection(
                state = state,
                viewModel = viewModel,
                haptics = haptics,
                onLanguageSelected = { lang ->
                    viewModel.setAppLanguage(lang) {
                        // Locale is read at attachBaseContext — recreate is required.
                        (context as? ComponentActivity)?.recreate()
                    }
                },
                onClearCache = {
                    haptics.perform(HapticPattern.Pop)
                    viewModel.clearCache { result ->
                        scope.launch {
                            snackbarHostState.showSnackbar(
                                if (result.isSuccess) cacheSuccess else cacheError
                            )
                        }
                    }
                }
            )
            AboutSection(
                appVersion = viewModel.appVersion,
                haptics = haptics,
                onDeveloperModeClick = onDeveloperModeClick,
                onOpenGithub = onOpenGithub
            )

            Spacer(Modifier.height(MeshifyDesignSystem.Spacing.Xxl))
        }
    }

    LaunchedEffect(errorMessage) {
        errorMessage?.let { message ->
            snackbarHostState.showSnackbar(message)
            viewModel.clearError()
        }
    }
}
