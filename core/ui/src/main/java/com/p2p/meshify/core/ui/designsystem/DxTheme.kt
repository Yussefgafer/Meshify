package com.p2p.meshify.core.ui.designsystem

import androidx.compose.runtime.Composable
import com.p2p.meshify.core.ui.theme.MeshifyTheme

/**
 * Expressive theme retained for the `Dx*` component previews and test harnesses.
 *
 * It is a thin delegate to [MeshifyTheme], which is the single expressive root
 * of the app (dynamic colors, MaterialKolor seed fallback, scaled typography,
 * expressive shapes, expressive motion and status-bar styling). Keeping one
 * implementation avoids the old split where production ran a plain MD3 scheme
 * while previews/tests ran a separate, hard-coded purple scheme.
 */
@Composable
fun DxTheme(
    themeMode: String = "SYSTEM",
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    MeshifyTheme(
        themeMode = themeMode,
        dynamicColor = dynamicColor,
        content = content
    )
}
