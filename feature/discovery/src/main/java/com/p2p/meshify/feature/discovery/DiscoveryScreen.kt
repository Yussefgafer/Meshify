package com.p2p.meshify.feature.discovery

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.common.R
import com.p2p.meshify.feature.discovery.R as DiscoveryR
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.ui.components.MeshifyAvatar
import com.p2p.meshify.core.ui.designsystem.components.DxPolygonShape
import com.p2p.meshify.core.ui.designsystem.components.DxSettingsSection
import com.p2p.meshify.core.ui.designsystem.components.rememberDxSettingsRowPosition
import com.p2p.meshify.core.ui.designsystem.components.rememberPressedRowShape
import com.p2p.meshify.core.ui.designsystem.foundation.DxExpressiveShapes
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.domain.model.PeerDevice
import com.p2p.meshify.domain.model.SignalStrength
import com.p2p.meshify.domain.model.TransportType
import kotlinx.coroutines.launch

/** Refresh icon tint: emphasized while a refresh runs, muted while it cannot run, plain otherwise. */
internal fun discoveryRefreshIconTint(
    isRefreshing: Boolean,
    isEnabled: Boolean,
    refreshingColor: Color,
    disabledColor: Color,
    enabledColor: Color
): Color = when {
    isRefreshing -> refreshingColor
    !isEnabled -> disabledColor
    else -> enabledColor
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DiscoveryScreen(
    viewModel: DiscoveryViewModel,
    onPeerClick: (PeerDevice) -> Unit,
    onBackClick: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val wifiSettingsOpenFailed = stringResource(R.string.discovery_wifi_settings_open_failed)
    val settingsOpenFailed = stringResource(DiscoveryR.string.discovery_settings_open_failed)
    val nonFatalErrorRes = uiState.nonFatalErrorRes
    val nonFatalErrorMessage = uiState.nonFatalError ?: if (nonFatalErrorRes != null) {
        stringResource(nonFatalErrorRes)
    } else {
        null
    }

    // The fatal error is shown full-screen with a retry action below, so it
    // is not also sent to the Snackbar. Only non-fatal errors use the Snackbar.
    // The token restarts this effect when a repeated error reuses the same text.
    LaunchedEffect(nonFatalErrorMessage, uiState.nonFatalErrorToken) {
        nonFatalErrorMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearNonFatalError(uiState.nonFatalErrorToken)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(text = stringResource(R.string.discovery_screen_title))
                },
                navigationIcon = {
                    FilledTonalIconButton(
                        onClick = onBackClick,
                        shapes = IconButtonDefaults.shapes()
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.content_desc_back))
                    }
                },
                actions = {
                    // Manual refresh restarts discovery.
                    val refreshEnabled =
                        !uiState.isRefreshing && uiState.canDiscover && uiState.hasLoadedSettings
                    IconButton(
                        onClick = { viewModel.refresh() },
                        enabled = refreshEnabled,
                        shapes = IconButtonDefaults.shapes()
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.content_desc_refresh),
                            tint = discoveryRefreshIconTint(
                                isRefreshing = uiState.isRefreshing,
                                isEnabled = refreshEnabled,
                                refreshingColor = MaterialTheme.colorScheme.primary,
                                disabledColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                enabledColor = MaterialTheme.colorScheme.onSurface
                            )
                        )
                    }
                }
            )
        }
    ) { padding ->
        val context = LocalContext.current

        LaunchedEffect(Unit) {
            viewModel.checkWifiState()
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // Retained peers and a fatal error outrank the blocked states, so
            // losing discovery capability never hides either one. The blocked
            // states also wait for the settings flows to emit, so the
            // provisional defaults cannot flash them on entry.
            val errorMessageRes = uiState.errorMessageRes
            val errorMessage = uiState.errorMessage ?: if (errorMessageRes != null) {
                stringResource(errorMessageRes)
            } else {
                null
            }
            val blockedUi = when {
                // Only LAN_ONLY truly requires Wi-Fi; BLE can discover without it.
                uiState.showWifiRequired && uiState.hasLoadedSettings -> BlockedDiscoveryUi(
                    title = stringResource(R.string.discovery_wifi_disabled_title),
                    message = stringResource(R.string.discovery_wifi_disabled_message),
                    iconDescription = stringResource(R.string.discovery_wifi_off_desc),
                    buttonText = stringResource(R.string.discovery_open_wifi_settings),
                    onOpenSettings = {
                        try {
                            val intent = Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
                            context.startActivity(intent)
                        } catch (e: ActivityNotFoundException) {
                            Logger.w("DiscoveryScreen -> No activity can open Wi-Fi settings: ${e.message}")
                            scope.launch { snackbarHostState.showSnackbar(wifiSettingsOpenFailed) }
                        }
                    }
                )
                !uiState.canDiscover && uiState.hasLoadedSettings -> BlockedDiscoveryUi(
                    title = stringResource(DiscoveryR.string.discovery_unavailable_title),
                    message = stringResource(DiscoveryR.string.discovery_unavailable_message),
                    iconDescription = stringResource(DiscoveryR.string.discovery_unavailable_desc),
                    buttonText = stringResource(DiscoveryR.string.discovery_open_settings),
                    onOpenSettings = {
                        try {
                            val intent = Intent(android.provider.Settings.ACTION_SETTINGS)
                            context.startActivity(intent)
                        } catch (e: ActivityNotFoundException) {
                            Logger.w("DiscoveryScreen -> No activity can open Settings: ${e.message}")
                            scope.launch { snackbarHostState.showSnackbar(settingsOpenFailed) }
                        }
                    }
                )
                else -> null
            }
            when {
                uiState.discoveredPeers.isNotEmpty() -> PeerList(
                    modifier = Modifier.fillMaxSize(),
                    peers = uiState.discoveredPeers,
                    onPeerClick = onPeerClick
                )
                errorMessage != null -> ErrorState(
                    message = errorMessage,
                    // Refresh is a no-op when discovery is disabled, so the
                    // retained error still offers the action that can fix it.
                    onRetry = blockedUi?.onOpenSettings ?: { viewModel.refresh() },
                    actionText = blockedUi?.buttonText ?: stringResource(R.string.discovery_error_retry),
                    actionIcon = if (blockedUi != null) Icons.Default.Settings else Icons.Default.Refresh,
                    actionIconDescription = if (blockedUi != null) null else stringResource(R.string.content_desc_retry),
                )
                blockedUi != null -> DiscoveryBlockedState(
                    title = blockedUi.title,
                    message = blockedUi.message,
                    iconDescription = blockedUi.iconDescription,
                    buttonText = blockedUi.buttonText,
                    onOpenSettings = blockedUi.onOpenSettings
                )
                uiState.isSearching -> {
                    // MD3E: the loading indicator is the focus of the screen.
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        val scanningDesc = stringResource(R.string.discovery_scanning_desc)
                        ContainedLoadingIndicator(
                            modifier = Modifier
                                .size(56.dp)
                                .semantics { contentDescription = scanningDesc }
                        )
                    }
                }
                else -> EmptyDiscoveryState(
                    modifier = Modifier.fillMaxSize(),
                    onRefresh = { viewModel.refresh() }
                )
            }
        }
    }
}

@Composable
fun PeerList(
    modifier: Modifier = Modifier,
    peers: List<PeerDevice>,
    onPeerClick: (PeerDevice) -> Unit
) {
    // One grouped section: the shared group state assigns each row its
    // position automatically, so corners re-round when peers appear or go.
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(
                horizontal = MeshifyDesignSystem.Spacing.Md,
                vertical = MeshifyDesignSystem.Spacing.Sm
            )
    ) {
        DxSettingsSection(title = stringResource(R.string.discovery_peers_found)) {
            // Keying by peer id keeps each row's remembered state with its
            // peer when peers appear, leave, or reorder around it.
            peers.forEach { peer ->
                key(peer.id) {
                    PeerListItem(
                        peer = peer,
                        onClick = { onPeerClick(peer) }
                    )
                }
            }
        }
    }
}

@Composable
private fun PeerListItem(
    peer: PeerDevice,
    onClick: () -> Unit
) {
    val position = rememberDxSettingsRowPosition()
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) AppConfig.SettingsUi.ROW_PRESSED_SCALE else 1f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "discovery_peer_row_scale"
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .scale(scale)
            .clip(rememberPressedRowShape(position, isPressed))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(
                interactionSource = interactionSource,
                indication = null
            ) { onClick() }
            .padding(MeshifyDesignSystem.Spacing.Md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        MeshifyAvatar(
            initials = peer.name.take(2),
            size = 48.dp
        )

        Spacer(modifier = Modifier.width(MeshifyDesignSystem.Spacing.Md))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = peer.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            // Presentation only: strip any IPv6 zone suffix and use a
            // friendly label for link-local peers instead of the raw,
            // wrapping address. The peer address itself is unchanged.
            val subtitle = when (val display = formatPeerAddressForDisplay(peer.address)) {
                is PeerAddressDisplay.Address -> display.text
                PeerAddressDisplay.LocalNetwork -> stringResource(R.string.discovery_peer_local_network)
                PeerAddressDisplay.Unavailable -> stringResource(R.string.discovery_peer_address_unavailable)
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        // Transport badge identifies how this peer was discovered.
        TransportBadge(peer.transportType)

        Spacer(modifier = Modifier.width(MeshifyDesignSystem.Spacing.Sm))

        SignalStrengthIndicator(peer.signalStrength)
    }
}

@Composable
private fun TransportBadge(transportType: TransportType) {
    val icon: androidx.compose.ui.graphics.vector.ImageVector
    val label: String
    val badgeColor: androidx.compose.ui.graphics.Color
    val contentDescRes: String

    when (transportType) {
        TransportType.BLE -> {
            icon = Icons.Default.Bluetooth
            label = stringResource(R.string.discovery_transport_ble)
            badgeColor = MaterialTheme.colorScheme.primary
            contentDescRes = stringResource(R.string.content_desc_transport_badge)
        }
        TransportType.LAN -> {
            icon = Icons.Default.Wifi
            label = stringResource(R.string.discovery_transport_lan)
            badgeColor = MaterialTheme.colorScheme.secondary
            contentDescRes = stringResource(R.string.content_desc_transport_badge)
        }
        TransportType.BOTH -> {
            icon = Icons.Default.Wifi
            label = stringResource(R.string.discovery_transport_both)
            badgeColor = MaterialTheme.colorScheme.onSurfaceVariant
            contentDescRes = stringResource(R.string.content_desc_transport_badge)
        }
    }

    Surface(
        shape = MeshifyDesignSystem.Shapes.Pill,
        color = badgeColor.copy(alpha = 0.12f),
        contentColor = badgeColor
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = MeshifyDesignSystem.Spacing.Xs,
                vertical = MeshifyDesignSystem.Spacing.Xxs
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MeshifyDesignSystem.Spacing.Xxs)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescRes,
                modifier = Modifier.size(14.dp),
                tint = badgeColor
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = badgeColor
            )
            if (transportType == TransportType.BOTH) {
                Icon(
                    imageVector = Icons.Default.Bluetooth,
                    contentDescription = stringResource(R.string.content_desc_transport_badge),
                    modifier = Modifier.size(14.dp),
                    tint = badgeColor
                )
            }
        }
    }
}

@Composable
private fun SignalStrengthIndicator(signalStrength: SignalStrength) {
    val (bars, color) = when (signalStrength) {
        SignalStrength.STRONG -> 3 to MaterialTheme.colorScheme.primary
        SignalStrength.MEDIUM -> 2 to MaterialTheme.colorScheme.secondary
        SignalStrength.WEAK -> 1 to MaterialTheme.colorScheme.tertiary
        SignalStrength.OFFLINE -> 0 to MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
    }
    val description = stringResource(
        when (signalStrength) {
            SignalStrength.STRONG -> R.string.signal_strong
            SignalStrength.MEDIUM -> R.string.signal_medium
            SignalStrength.WEAK -> R.string.signal_weak
            SignalStrength.OFFLINE -> R.string.signal_offline
        }
    )

    Row(
        modifier = Modifier.semantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        repeat(3) { index ->
            val height = when (index) {
                0 -> 8.dp
                1 -> 12.dp
                2 -> 16.dp
                else -> 8.dp
            }
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(height)
                    .background(
                        if (index < bars) color
                        else color.copy(alpha = 0.2f),
                        MeshifyDesignSystem.Shapes.Pill
                    )
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun EmptyDiscoveryState(
    modifier: Modifier = Modifier,
    onRefresh: () -> Unit = {}
) {
    Column(
        modifier = modifier.padding(MeshifyDesignSystem.Spacing.Xl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        val badgeShape = remember { DxPolygonShape(DxExpressiveShapes.Sunny) }
        Box(
            modifier = Modifier
                .size(112.dp)
                .clip(badgeShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Outlined.WifiOff,
                contentDescription = stringResource(R.string.content_desc_no_devices),
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(52.dp)
            )
        }

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Md))

        Text(
            text = stringResource(R.string.discovery_no_devices),
            style = MaterialTheme.typography.titleLargeEmphasized,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Xs))

        Text(
            text = stringResource(R.string.discovery_wifi_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Lg))

        FilledTonalButton(onClick = onRefresh, shapes = ButtonDefaults.shapes()) {
            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(MeshifyDesignSystem.Spacing.Sm))
            Text(stringResource(R.string.discovery_error_retry))
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DiscoveryBlockedState(
    title: String,
    message: String,
    iconDescription: String,
    buttonText: String,
    onOpenSettings: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(MeshifyDesignSystem.Spacing.Xl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        val badgeShape = remember { DxPolygonShape(DxExpressiveShapes.Cookie9Sided) }
        Box(
            modifier = Modifier
                .size(112.dp)
                .clip(badgeShape)
                .background(MaterialTheme.colorScheme.errorContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Outlined.WifiOff,
                contentDescription = iconDescription,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(52.dp)
            )
        }

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Md))

        Text(
            text = title,
            style = MaterialTheme.typography.titleLargeEmphasized,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Sm))

        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 32.dp)
        )

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Lg))

        Button(
            onClick = onOpenSettings,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.height(48.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(buttonText)
        }
    }
}

private data class BlockedDiscoveryUi(
    val title: String,
    val message: String,
    val iconDescription: String,
    val buttonText: String,
    val onOpenSettings: () -> Unit,
)

// Full-screen discovery error with a retry action. The parent Box already
// applies the Scaffold padding, so this column adds no inset of its own.
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ErrorState(
    message: String,
    onRetry: () -> Unit,
    actionText: String = stringResource(R.string.discovery_error_retry),
    actionIcon: androidx.compose.ui.graphics.vector.ImageVector = Icons.Default.Refresh,
    actionIconDescription: String? = stringResource(R.string.content_desc_retry),
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        val badgeShape = remember { DxPolygonShape(DxExpressiveShapes.Cookie9Sided) }
        Box(
            modifier = Modifier
                .size(88.dp)
                .clip(badgeShape)
                .background(MaterialTheme.colorScheme.errorContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Error,
                contentDescription = stringResource(R.string.content_desc_error_icon),
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(44.dp)
            )
        }

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Md))

        Text(
            text = stringResource(R.string.discovery_error_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Xs))

        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = MeshifyDesignSystem.Spacing.Xl)
        )

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Lg))

        Button(
            onClick = onRetry,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.height(48.dp)
        ) {
            Icon(
                imageVector = actionIcon,
                contentDescription = actionIconDescription,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(MeshifyDesignSystem.Spacing.Sm))
            Text(actionText)
        }
    }
}
