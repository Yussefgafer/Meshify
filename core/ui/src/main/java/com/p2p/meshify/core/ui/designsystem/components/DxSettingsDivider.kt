package com.p2p.meshify.core.ui.designsystem.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.p2p.meshify.core.ui.designsystem.foundation.DxSpacing

/**
 * The 2dp seam between two rows of one [DxSettingsSection] group.
 *
 * MD3E groups adjacent related items by shape and a small gap; a drawn
 * divider is deliberately not used. The name is kept so existing call sites
 * do not need to change, but the visual is now a gap, not a line.
 */
@Composable
fun DxSettingsDivider(modifier: Modifier = Modifier) {
    Spacer(modifier = modifier.fillMaxWidth().height(DxSpacing.Xxs))
}
