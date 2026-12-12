package com.p2p.meshify.core.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val Typography = Typography(
    displayLarge = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 48.sp,
        lineHeight = 56.sp,
        letterSpacing = 0.sp
    ),
    displayMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 36.sp,
        lineHeight = 44.sp,
        letterSpacing = 0.sp
    ),
    displaySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 30.sp,
        lineHeight = 38.sp,
        letterSpacing = 0.sp
    ),
    headlineLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 32.sp,
        lineHeight = 40.sp,
        letterSpacing = 0.sp
    ),
    headlineMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 36.sp,
        letterSpacing = 0.sp
    ),
    headlineSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 32.sp,
        letterSpacing = 0.sp
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = 0.sp
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.15.sp
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp
    ),
    bodyLarge = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.5.sp
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.25.sp
    ),
    bodySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.4.sp
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.5.sp
    ),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.5.sp
    )
).withEmphasizedStyles()

/**
 * MD3E derives emphasized styles from the regular ones by weight alone.
 * Defining them explicitly keeps them in [scaled], so the font-size setting
 * applies to the one emphasized title on a screen as well.
 */
private fun Typography.withEmphasizedStyles(): Typography = copy(
    displayLargeEmphasized = displayLarge.copy(fontWeight = FontWeight.ExtraBold),
    displayMediumEmphasized = displayMedium.copy(fontWeight = FontWeight.ExtraBold),
    displaySmallEmphasized = displaySmall.copy(fontWeight = FontWeight.Bold),
    headlineLargeEmphasized = headlineLarge.copy(fontWeight = FontWeight.Bold),
    headlineMediumEmphasized = headlineMedium.copy(fontWeight = FontWeight.Bold),
    headlineSmallEmphasized = headlineSmall.copy(fontWeight = FontWeight.Bold),
    titleLargeEmphasized = titleLarge.copy(fontWeight = FontWeight.Medium),
    titleMediumEmphasized = titleMedium.copy(fontWeight = FontWeight.SemiBold),
    titleSmallEmphasized = titleSmall.copy(fontWeight = FontWeight.SemiBold),
    bodyLargeEmphasized = bodyLarge.copy(fontWeight = FontWeight.Medium),
    bodyMediumEmphasized = bodyMedium.copy(fontWeight = FontWeight.Medium),
    bodySmallEmphasized = bodySmall.copy(fontWeight = FontWeight.Medium),
    labelLargeEmphasized = labelLarge.copy(fontWeight = FontWeight.Bold),
    labelMediumEmphasized = labelMedium.copy(fontWeight = FontWeight.Bold),
    labelSmallEmphasized = labelSmall.copy(fontWeight = FontWeight.Bold)
)

private fun TextStyle.scaledBy(factor: Float): TextStyle = copy(
    fontSize = (fontSize.value * factor).sp,
    lineHeight = (lineHeight.value * factor).sp
)

fun Typography.scaled(scale: Float): Typography =
    if (scale == 1f) {
        this
    } else {
        copy(
            displayLarge = displayLarge.scaledBy(scale),
            displayMedium = displayMedium.scaledBy(scale),
            displaySmall = displaySmall.scaledBy(scale),
            headlineLarge = headlineLarge.scaledBy(scale),
            headlineMedium = headlineMedium.scaledBy(scale),
            headlineSmall = headlineSmall.scaledBy(scale),
            titleLarge = titleLarge.scaledBy(scale),
            titleMedium = titleMedium.scaledBy(scale),
            titleSmall = titleSmall.scaledBy(scale),
            bodyLarge = bodyLarge.scaledBy(scale),
            bodyMedium = bodyMedium.scaledBy(scale),
            bodySmall = bodySmall.scaledBy(scale),
            labelLarge = labelLarge.scaledBy(scale),
            labelMedium = labelMedium.scaledBy(scale),
            labelSmall = labelSmall.scaledBy(scale),
            displayLargeEmphasized = displayLargeEmphasized.scaledBy(scale),
            displayMediumEmphasized = displayMediumEmphasized.scaledBy(scale),
            displaySmallEmphasized = displaySmallEmphasized.scaledBy(scale),
            headlineLargeEmphasized = headlineLargeEmphasized.scaledBy(scale),
            headlineMediumEmphasized = headlineMediumEmphasized.scaledBy(scale),
            headlineSmallEmphasized = headlineSmallEmphasized.scaledBy(scale),
            titleLargeEmphasized = titleLargeEmphasized.scaledBy(scale),
            titleMediumEmphasized = titleMediumEmphasized.scaledBy(scale),
            titleSmallEmphasized = titleSmallEmphasized.scaledBy(scale),
            bodyLargeEmphasized = bodyLargeEmphasized.scaledBy(scale),
            bodyMediumEmphasized = bodyMediumEmphasized.scaledBy(scale),
            bodySmallEmphasized = bodySmallEmphasized.scaledBy(scale),
            labelLargeEmphasized = labelLargeEmphasized.scaledBy(scale),
            labelMediumEmphasized = labelMediumEmphasized.scaledBy(scale),
            labelSmallEmphasized = labelSmallEmphasized.scaledBy(scale)
        )
    }
