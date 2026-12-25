package com.p2p.meshify.core.ui.components

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.ui.designsystem.foundation.DxShape
import com.p2p.meshify.core.ui.hooks.HapticPattern
import com.p2p.meshify.core.ui.hooks.LocalPremiumHaptics
import kotlinx.coroutines.launch
import kotlin.math.absoluteValue
import kotlin.math.roundToInt

enum class ItemPosition { ONLY, FIRST, MIDDLE, LAST }

/**
 * Spring spec for swipe motion, or an instant snap when the user prefers
 * reduced motion. Shape morphs and magnetic shifts must never be conveyed
 * by animation alone, so reduced motion removes the animation entirely.
 */
internal fun swipeAnimationSpec(
    reducedMotion: Boolean,
    springSpec: SpringSpec<Float>,
): FiniteAnimationSpec<Float> = if (reducedMotion) snap() else springSpec

/**
 * Corner radius for a swipe row edge, interpolated toward the group radius
 * while the row is unlocked. The underdamped spring can overshoot below
 * zero when a row changes position (for example FIRST to MIDDLE), and
 * RoundedCornerShape rejects negative corners, so the result is clamped.
 */
internal fun clampedSwipeCornerRadiusPx(
    animatedRadiusPx: Float,
    groupRadiusPx: Float,
    unlockProgress: Float,
): Float =
    (animatedRadiusPx + (groupRadiusPx - animatedRadiusPx) * unlockProgress)
        .coerceAtLeast(0f)

/**
 * Enhanced PhysicsSwipeToDelete with magnetic neighbor effect.
 * When swiping, adjacent items subtly shift and scale to create a magnetic pull effect.
 */
@Composable
fun PhysicsSwipeToDelete(
    modifier: Modifier = Modifier,
    onDelete: () -> Unit,
    deleteEnabled: Boolean = true,
    position: ItemPosition = ItemPosition.ONLY,
    groupCornerRadius: Dp = 24.dp,
    itemCornerRadius: Dp = AppConfig.SettingsUi.CONNECTED_INNER_RADIUS_DP.dp,
    itemIndex: Int = -1,
    reducedMotion: Boolean = false,
    onSwipeProgress: ((Int, Float) -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val haptics = LocalPremiumHaptics.current
    val scope = rememberCoroutineScope()
    val dragFriction = if (deleteEnabled) 0.6f else 0.15f
    val revealDistancePx = with(density) { 140.dp.toPx() }
    val unlockThresholdPx = revealDistancePx * 0.25f
    val magneticPullStrength = 0.4f
    val offsetX = remember { Animatable(0f) }
    var isUnlocked by remember { mutableStateOf(false) }
    val unlockProgress by remember { derivedStateOf { (offsetX.value.absoluteValue / unlockThresholdPx).coerceIn(0f, 1f) } }
    val groupRadiusPx = with(density) { groupCornerRadius.toPx() }
    val itemRadiusPx = with(density) { itemCornerRadius.toPx() }
    val targetTopRadius = if (position == ItemPosition.ONLY || position == ItemPosition.FIRST) groupRadiusPx else itemRadiusPx
    val targetBottomRadius = if (position == ItemPosition.ONLY || position == ItemPosition.LAST) groupRadiusPx else itemRadiusPx
    val animatedTopRadius by animateFloatAsState(
        targetTopRadius,
        swipeAnimationSpec(reducedMotion, spring(0.6f, 400f)),
        label = "swipe_top_radius",
    )
    val animatedBottomRadius by animateFloatAsState(
        targetBottomRadius,
        swipeAnimationSpec(reducedMotion, spring(0.6f, 400f)),
        label = "swipe_bottom_radius",
    )

    // Quantized progress reporting (10 steps) — parent state must not update every drag frame.
    val reportedStep = remember { mutableIntStateOf(-1) }

    fun reportSwipeProgress(progress: Float) {
        val step = (progress * 10).roundToInt()
        if (step != reportedStep.intValue) {
            reportedStep.intValue = step
            onSwipeProgress?.invoke(itemIndex, step / 10f)
        }
    }

    val shape by remember(density, groupRadiusPx) {
        derivedStateOf {
            val finalTop = clampedSwipeCornerRadiusPx(animatedTopRadius, groupRadiusPx, unlockProgress)
            val finalBottom = clampedSwipeCornerRadiusPx(animatedBottomRadius, groupRadiusPx, unlockProgress)
            RoundedCornerShape(
                topStart = with(density) { finalTop.toDp() },
                topEnd = with(density) { finalTop.toDp() },
                bottomEnd = with(density) { finalBottom.toDp() },
                bottomStart = with(density) { finalBottom.toDp() },
            )
        }
    }

    // Hidden actions stay out of composition at rest so they cannot be
    // focused or activated through accessibility while invisible.
    val actionsVisible = unlockProgress > 0f

    Box(modifier.fillMaxWidth()) {
        Row(
            Modifier.matchParentSize().padding(end = 12.dp),
            Arrangement.spacedBy(12.dp, Alignment.End),
            Alignment.CenterVertically,
        ) {
            if (deleteEnabled && actionsVisible) {
                PhysicsSwipeActionButton(
                    onClick = {
                        haptics.perform(HapticPattern.Cancel)
                        scope.launch {
                            offsetX.animateTo(0f, swipeAnimationSpec(reducedMotion, spring(0.5f)))
                            isUnlocked = false
                            reportSwipeProgress(0f)
                        }
                    },
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    alpha = unlockProgress,
                    enabled = actionsVisible,
                    reducedMotion = reducedMotion,
                ) {
                    Icon(Icons.Rounded.Close, stringResource(R.string.content_desc_close), Modifier.size(22.dp))
                }
                PhysicsSwipeActionButton(
                    onClick = {
                        haptics.perform(HapticPattern.Error)
                        onDelete()
                    },
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    alpha = unlockProgress,
                    enabled = actionsVisible,
                    reducedMotion = reducedMotion,
                ) {
                    Icon(
                        Icons.Rounded.Delete,
                        stringResource(R.string.content_desc_delete),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .pointerInput(layoutDirection) {
                    detectHorizontalDragGestures(
                        onDragStart = { },
                        onDragEnd = {
                            scope.launch {
                                if (!deleteEnabled || offsetX.value.absoluteValue < unlockThresholdPx) {
                                    if (offsetX.value.absoluteValue > 10f) haptics.perform(HapticPattern.Thud)
                                    offsetX.animateTo(0f, swipeAnimationSpec(reducedMotion, spring(0.55f)))
                                    isUnlocked = false
                                    reportSwipeProgress(0f)
                                } else {
                                    if (!isUnlocked) haptics.perform(HapticPattern.Pop)
                                    isUnlocked = true
                                    offsetX.animateTo(-revealDistancePx, swipeAnimationSpec(reducedMotion, spring(0.6f)))
                                    reportSwipeProgress(1f)
                                }
                            }
                        },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            // Physical drag amounts are not mirrored, but the revealed
                            // direction is: offsetX stays negative and Modifier.offset is
                            // layout-direction aware, so in RTL a rightward physical drag
                            // must decrease offsetX to move the row right with the finger.
                            val layoutDrag =
                                if (layoutDirection == LayoutDirection.Rtl) -dragAmount else dragAmount
                            if (layoutDrag < 0 || offsetX.value < 0) {
                                val friction =
                                    if (offsetX.value.absoluteValue < unlockThresholdPx && !isUnlocked) {
                                        dragFriction * (1f - magneticPullStrength * (offsetX.value.absoluteValue / unlockThresholdPx))
                                    } else {
                                        dragFriction
                                    }
                                val newOffset = (offsetX.value + layoutDrag * friction).coerceIn(-revealDistancePx * 1.2f, 0f)
                                scope.launch {
                                    offsetX.snapTo(newOffset)
                                    reportSwipeProgress((newOffset.absoluteValue / unlockThresholdPx).coerceIn(0f, 1f))
                                }
                                if (offsetX.value.absoluteValue < unlockThresholdPx && newOffset.absoluteValue >= unlockThresholdPx) {
                                    haptics.perform(HapticPattern.Pop)
                                }
                            }
                        },
                    )
                },
        ) { content() }
    }
}

/**
 * Wrapper that applies magnetic effect to a chat item based on neighbor swipe state.
 */
@Composable
fun MagneticChatItem(
    index: Int,
    swipingIndex: Int,
    swipeProgress: Float,
    reducedMotion: Boolean = false,
    content: @Composable () -> Unit,
) {
    // Calculate magnetic effect based on distance from swiping item
    val distance = (index - swipingIndex).absoluteValue
    val isAffected = swipingIndex >= 0 && distance in 1..2 && swipeProgress > 0f
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    val targetOffsetX =
        if (isAffected) {
            val strength = swipeProgress * (1f / distance) * 12f
            // graphicsLayer translationX is physical, unlike Modifier.offset, so the
            // magnetic shift must mirror in RTL to follow the swiped row.
            if (isRtl) strength else -strength
        } else {
            0f
        }

    val targetScale =
        if (isAffected) {
            1f - (swipeProgress * (1f / distance) * 0.015f)
        } else {
            1f
        }

    val animatedOffsetX by animateFloatAsState(
        targetValue = targetOffsetX,
        animationSpec = swipeAnimationSpec(reducedMotion, spring(dampingRatio = 0.7f, stiffness = 300f)),
        label = "magnetic_offset",
    )

    val animatedScale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = swipeAnimationSpec(reducedMotion, spring(dampingRatio = 0.7f, stiffness = 300f)),
        label = "magnetic_scale",
    )

    Box(
        modifier =
            Modifier.graphicsLayer {
                translationX = animatedOffsetX
                scaleX = animatedScale
                scaleY = animatedScale
            },
    ) {
        content()
    }
}

@Composable
private fun PhysicsSwipeActionButton(
    onClick: () -> Unit,
    containerColor: Color,
    alpha: Float,
    enabled: Boolean = true,
    reducedMotion: Boolean = false,
    content: @Composable () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed && enabled) 0.96f else 1f,
        animationSpec = swipeAnimationSpec(reducedMotion, spring(0.6f)),
        label = "swipe_action_scale",
    )
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = DxShape.Full,
        color = containerColor,
        modifier =
            Modifier.size(44.dp).graphicsLayer {
                scaleX = scale
                scaleY = scale
                this.alpha = alpha
            },
        interactionSource = interactionSource,
    ) {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}
