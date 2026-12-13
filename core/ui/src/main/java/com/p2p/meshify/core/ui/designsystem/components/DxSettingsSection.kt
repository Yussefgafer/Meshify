package com.p2p.meshify.core.ui.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.ui.designsystem.foundation.DxShape
import com.p2p.meshify.core.ui.designsystem.foundation.DxSpacing

/**
 * Settings section: a regular-weight section label above one grouped surface.
 *
 * MD3E grouping: the group owns the outer corners, adjacent rows are separated
 * by [DxSettingsDivider] (a 2dp seam, not a drawn line), and every colour/shape
 * comes from the theme. Rows are grouped rather than physically connected.
 */
@Composable
fun DxSettingsSection(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val group = rememberDxSettingsGroupState()
    CompositionLocalProvider(LocalDxSettingsGroup provides group) {
    Column(modifier = modifier) {
        Text(
            text = title.uppercase(),
            style = MaterialTheme.typography.titleSmall.copy(
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                letterSpacing = AppConfig.SettingsUi.SECTION_TITLE_LETTER_SPACING_SP.sp
            ),
            modifier = Modifier.padding(start = DxSpacing.Sm, bottom = DxSpacing.Sm)
        )

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = DxShape.Large,
            color = MaterialTheme.colorScheme.surfaceContainer
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(DxSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(AppConfig.SettingsUi.ROW_SEAM_DP.dp)
            ) {
                content()
            }
        }
    }
    }
}
