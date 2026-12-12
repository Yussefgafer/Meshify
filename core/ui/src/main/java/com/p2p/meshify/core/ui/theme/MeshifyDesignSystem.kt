package com.p2p.meshify.core.ui.theme

import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.ui.designsystem.foundation.DxShape
import com.p2p.meshify.core.ui.designsystem.foundation.DxSpacing

/**
 * Semantic aliases over the one MD3E token scale.
 *
 * Kept as a separate object so existing call sites do not need to change, but
 * the values now come from [DxShape] / [DxSpacing] rather than a second,
 * MD3-era scale that made cards and pills visually inconsistent.
 */
object MeshifyDesignSystem {

    object Spacing {
        val Xxs = DxSpacing.Xs
        val Xs = DxSpacing.Sm
        val Sm = DxSpacing.Md
        val Md = DxSpacing.Lg
        val Lg = DxSpacing.Xl
        val Xl = DxSpacing.Xxl
        val Xxl = DxSpacing.Xxxl
    }

    object Shapes {
        val Card = DxShape.Card
        val CardSmall = DxShape.Small
        val Button = DxShape.Large
        val Input = DxShape.Small
        val Pill = DxShape.Full
        val Avatar = DxShape.Full
        val IconContainer = DxShape.Small
        val Dialog = DxShape.Dialog
    }

    object IconSizes {
        val Small = 18.dp
        val Medium = 22.dp
        val Large = 24.dp
        val XL = 32.dp
        val XXL = 40.dp
    }

    object Elevation {
        val Level0 = 0.dp
        val Level1 = 1.dp
        val Level2 = 2.dp
        val Level3 = 4.dp
    }
}
