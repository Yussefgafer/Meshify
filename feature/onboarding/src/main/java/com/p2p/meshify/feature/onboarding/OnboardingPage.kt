package com.p2p.meshify.feature.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.common.R as CommonR
import com.p2p.meshify.core.common.permissions.AppPermissions
import com.p2p.meshify.core.ui.designsystem.components.DxPermissionsSection
import com.p2p.meshify.core.ui.designsystem.components.DxPolygonShape
import com.p2p.meshify.core.ui.designsystem.foundation.DxExpressiveShapes
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun WelcomePage(
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = MeshifyDesignSystem.Spacing.Xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        val badgeShape = remember { DxPolygonShape(DxExpressiveShapes.Cookie9Sided) }
        Box(
            modifier = Modifier
                .size(140.dp)
                .clip(badgeShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Default.Hub,
                contentDescription = null,
                modifier = Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Xl))

        Text(
            text = stringResource(R.string.ob_welcome_title),
            style = MaterialTheme.typography.displayMediumEmphasized,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Md))

        Text(
            text = stringResource(R.string.ob_welcome_desc),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
fun PermissionsPage(
    modifier: Modifier = Modifier
) {
    val requiredPermissions = AppPermissions.all().filter { it.isRequired }
    val optionalPermissions = AppPermissions.all().filter { !it.isRequired }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MeshifyDesignSystem.Spacing.Md),
        verticalArrangement = Arrangement.spacedBy(MeshifyDesignSystem.Spacing.Lg)
    ) {
        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Xxs))
        if (requiredPermissions.isNotEmpty()) {
            DxPermissionsSection(
                title = stringResource(CommonR.string.permissions_group_required),
                permissions = requiredPermissions
            )
        }
        if (optionalPermissions.isNotEmpty()) {
            DxPermissionsSection(
                title = stringResource(CommonR.string.permissions_group_optional),
                permissions = optionalPermissions
            )
        }
        Spacer(modifier = Modifier.height(MeshifyDesignSystem.Spacing.Xxs))
    }
}
