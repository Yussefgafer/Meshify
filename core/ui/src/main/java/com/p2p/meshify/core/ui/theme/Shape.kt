package com.p2p.meshify.core.ui.theme

import androidx.compose.material3.Shapes
import com.p2p.meshify.core.ui.designsystem.foundation.DxShape

/**
 * The single expressive shape scale for the app.
 *
 * Previously this held only three MD3 tokens (8/16/24dp). MD3E needs the
 * five-token scale so components can morph between corner sizes, so it now
 * delegates to [DxShape], the canonical token source.
 */
val Shapes = Shapes(
    extraSmall = DxShape.ExtraSmall,
    small = DxShape.Small,
    medium = DxShape.Medium,
    large = DxShape.Large,
    extraLarge = DxShape.ExtraLarge
)
