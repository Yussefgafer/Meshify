package com.p2p.meshify.feature.discovery

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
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
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.common.R
import com.p2p.meshify.feature.discovery.R as DiscoveryR
import com.p2p.meshify.core.ui.components.MeshifyAvatar
import com.p2p.meshify.core.ui.designsystem.components.DxPolygonShape
import com.p2p.meshify.core.ui.designsystem.foundation.DxExpressiveShapes
import com.p2p.meshify.core.ui.designsystem.foundation.DxShape
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem
import com.p2p.meshify.domain.model.PeerDevice
import com.p2p.meshify.domain.model.SignalStrength
import com.p2p.meshify.domain.model.TransportType

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DiscoveryScreen(
    viewModel: DiscoveryViewModel,
    onPeerClick: (PeerDevice) -> Unit,
    onBackClick: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.errorMessage) {
        uiState.errorMessage?.let {
            snackbarHostState.showSnackbar(it)
        }
    }

    LaunchedEffect(uiState.nonFatalError) {
        uiState.nonFatalError?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearNonFatalError()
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
                    // UX-04: Refresh button in app bar
                    IconButton(
                        onClick = { viewModel.refresh() },
                        enabled = !uiState.isRefreshing && uiState.canDiscover,
                        shapes = IconButtonDefaults.shapes()
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.content_desc_refresh),
                            tint = when {
                                uiState.isRefreshing -> MaterialTheme.colorScheme.primary
                                !uiState.canDiscover -> MaterialTheme.colorScheme.onSurfaceVariant
                                else -> MaterialTheme.colorScheme.onSurface
                            }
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
            // Only LAN_ONLY truly requires Wi-Fi; BLE can discover without it.
            if (uiState.showWifiRequired) {
                WifiDisabledState(
                    onOpenSettings = {
                        val intent = Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
                        context.startActivity(intent)
                    }
                )
            } else if (!uiState.canDiscover) {
                DiscoveryUnavailableState(
                    onOpenSettings = {
                        val intent = Intent(android.provider.Settings.ACTION_SETTINGS)
                        context.startActivity(intent)
                    }
                )
            }
            // P0-4: Error state — display error message with retry
            else {
                val errorMessage = uiState.errorMessage
                if (errorMessage != null) {
                    ErrorState(
                        message = errorMessage,
                        padding = padding,
                        onRetry = { viewModel.refresh() }
                    )
                } else if (uiState.isSearching && uiState.discoveredPeers.isEmpty()) {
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
                } else if (uiState.discoveredPeers.isEmpty()) {
                    EmptyDiscoveryState(
                        modifier = Modifier.fillMaxSize(),
                        onRefresh = { viewModel.refresh() }
                    )
                } else {
                    PeerList(
                        modifier = Modifier.fillMaxSize(),
                        peers = uiState.discoveredPeers,
                        onPeerClick = onPeerClick,
                        listState = listState
                    )
                }
            }
        }
    }
}

@Composable
fun PeerList(
    modifier: Modifier = Modifier,
    peers: List<PeerDevice>,
    onPeerClick: (PeerDevice) -> Unit,
    listState: LazyListState = rememberLazyListState()
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(
            horizontal = MeshifyDesignSystem.Spacing.Md,
            vertical = MeshifyDesignSystem.Spacing.Sm
        ),
        verticalArrangement = Arrangement.spacedBy(MeshifyDesignSystem.Spacing.Xxs)
    ) {
        itemsIndexed(peers, key = { _, peer -> peer.id }) { index, peer ->
            PeerListItem(
                peer = peer,
                shape = groupShape(index, peers.size),
                onClick = { onPeerClick(peer) }
            )
        }
    }
}

/** MD3E group shape: rounded outer ends, sharp inner seams, driven by tokens. */
private fun groupShape(index: Int, count: Int): RoundedCornerShape {
    val outer = DxShape.Large.topStart
    val inner = DxShape.ExtraSmall.topStart
    if (count == 1) return RoundedCornerShape(outer)
    val top = if (index == 0) outer else inner
    val bottom = if (index == count - 1) outer else inner
    return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}

@Composable
private fun PeerListItem(
    peer: PeerDevice,
    shape: RoundedCornerShape,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        onClick = onClick
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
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

            // T3: Transport type badge
            TransportBadge(peer.transportType)

            Spacer(modifier = Modifier.width(MeshifyDesignSystem.Spacing.Sm))

            SignalStrengthIndicator(peer.signalStrength)
        }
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

    Row(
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
private fun WifiDisabledState(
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
                contentDescription = stringResource(R.string.discovery_wifi_off_desc),
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(52.dp)
            )
        }

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Md))

        Text(
            text = stringResource(R.string.discovery_wifi_disabled_title),
            style = MaterialTheme.typography.titleLargeEmphasized,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Sm))

        Text(
            text = stringResource(R.string.discovery_wifi_disabled_message),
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
                contentDescription = stringResource(R.string.content_desc_open_wifi_settings),
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.discovery_open_wifi_settings))
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DiscoveryUnavailableState(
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
                contentDescription = stringResource(DiscoveryR.string.discovery_unavailable_desc),
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(52.dp)
            )
        }

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Md))

        Text(
            text = stringResource(DiscoveryR.string.discovery_unavailable_title),
            style = MaterialTheme.typography.titleLargeEmphasized,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Sm))

        Text(
            text = stringResource(DiscoveryR.string.discovery_unavailable_message),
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
            Text(stringResource(DiscoveryR.string.discovery_open_settings))
        }
    }
}

// P0-4: Error state composable for discovery errors
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ErrorState(
    message: String,
    padding: PaddingValues,
    onRetry: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding),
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
                imageVector = Icons.Default.Refresh,
                contentDescription = stringResource(R.string.content_desc_retry),
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(MeshifyDesignSystem.Spacing.Sm))
            Text(stringResource(R.string.discovery_error_retry))
        }
    }
}
