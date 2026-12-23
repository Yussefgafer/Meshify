package com.p2p.meshify.feature.chat.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.ui.designsystem.components.DxReactionPicker
import com.p2p.meshify.core.ui.designsystem.foundation.DxShape
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem
import kotlin.math.roundToInt

/**
 * Floating action card anchored beside a tapped message.
 * Shows the five quick reactions on top when the message can react, and
 * icon-only Reply, Copy and Delete-for-everyone actions below. A small pointer
 * on the card edge aims back at the message bubble.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ChatContextMenu(
    message: MessageEntity?,
    anchorBounds: Rect?,
    reactionOptions: List<String>,
    reactionLabels: Map<String, String>,
    onReactionSelected: (MessageEntity, String?) -> Unit,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
    onReply: (MessageEntity) -> Unit,
    onDeleteForEveryone: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (message == null || anchorBounds == null) return

    val density = LocalDensity.current
    val marginPx = with(density) { AppConfig.ChatUi.ACTION_MENU_MARGIN_DP.dp.roundToPx() }
    val gapPx = with(density) { AppConfig.ChatUi.ACTION_MENU_GAP_DP.dp.roundToPx() }
    val topInsetPx = WindowInsets.safeDrawing.getTop(density)
    val bottomInsetPx = maxOf(WindowInsets.safeDrawing.getBottom(density), WindowInsets.ime.getBottom(density))
    val tailSize = AppConfig.ChatUi.ACTION_MENU_TAIL_DP.dp
    // The bubble sits at the layout End for own messages and Start for peers;
    // the card opens on the opposite side with its pointer facing the bubble.
    val tailOnEnd = message.isFromMe
    // Set by the position provider once the popup's real height is known: the
    // pointer sits at the top when the bubble is above the card's midpoint, and
    // at the bottom when it is below. Keyed per anchor so reopening on another
    // message never inherits the previous arrow side.
    val pointerAtTop = remember(message.id, anchorBounds) { mutableStateOf(true) }
    val positionProvider =
        remember(anchorBounds, marginPx, gapPx, topInsetPx, bottomInsetPx, message.isFromMe, pointerAtTop) {
            ChatMenuPositionProvider(
                anchor = anchorBounds,
                marginPx = marginPx,
                gapPx = gapPx,
                topInsetPx = topInsetPx,
                bottomInsetPx = bottomInsetPx,
                anchorAtEnd = message.isFromMe,
                pointerAtTop = pointerAtTop,
            )
        }
    val cardShape =
        remember(tailOnEnd, tailSize, pointerAtTop) {
            ChatMenuShape(
                cornerRadius = DxShape.LargeRadius,
                tailSize = tailSize,
                tailOnEnd = tailOnEnd,
                pointerAtTop = pointerAtTop,
            )
        }

    val isActionable =
        message.failureState == null &&
            !message.isDeletedForMe &&
            !message.isDeletedForEveryone
    val canReact = isActionable && reactionOptions.isNotEmpty()
    val canCopy = isActionable && !message.text.isNullOrBlank()
    val actionCount = if (canCopy) 3 else 2

    val contentPadding = MeshifyDesignSystem.Spacing.Sm
    val startPadding = if (tailOnEnd) contentPadding else contentPadding + tailSize
    val endPadding = if (tailOnEnd) contentPadding + tailSize else contentPadding

    Popup(
        popupPositionProvider = positionProvider,
        onDismissRequest = onDismiss,
        properties =
            PopupProperties(
                focusable = true,
                dismissOnBackPress = true,
                dismissOnClickOutside = true,
            ),
    ) {
        Surface(
            modifier = modifier.width(AppConfig.ChatUi.ACTION_MENU_WIDTH_DP.dp),
            shape = cardShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = MeshifyDesignSystem.Elevation.Level2,
            shadowElevation = MeshifyDesignSystem.Elevation.Level3,
        ) {
            Column(
                modifier =
                    Modifier.padding(
                        start = startPadding,
                        end = endPadding,
                        top = MeshifyDesignSystem.Spacing.Sm,
                        bottom = MeshifyDesignSystem.Spacing.Sm,
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (canReact) {
                    DxReactionPicker(
                        options = reactionOptions,
                        selected = message.reaction,
                        labelOf = { reactionLabels[it] ?: it },
                        onSelect = { reaction -> onReactionSelected(message, reaction) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = MeshifyDesignSystem.Spacing.Xxs),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AppConfig.ChatUi.ACTION_MENU_GROUP_SEAM_DP.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChatActionButton(
                        index = 0,
                        count = actionCount,
                        icon = Icons.AutoMirrored.Outlined.Reply,
                        contentDescription = stringResource(R.string.chat_action_reply),
                        onClick = {
                            onDismiss()
                            onReply(message)
                        },
                        modifier = Modifier.weight(1f),
                    )
                    if (canCopy) {
                        ChatActionButton(
                            index = 1,
                            count = actionCount,
                            icon = Icons.Outlined.ContentCopy,
                            contentDescription = stringResource(R.string.chat_action_copy),
                            onClick = {
                                onDismiss()
                                onCopy(message.id)
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    ChatActionButton(
                        index = actionCount - 1,
                        count = actionCount,
                        icon = Icons.Outlined.DeleteOutline,
                        contentDescription = stringResource(R.string.chat_action_delete_for_everyone),
                        tint = MaterialTheme.colorScheme.error,
                        onClick = {
                            onDismiss()
                            onDeleteForEveryone(message.id)
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** One segment of the connected action row, with outer corners rounded and inner corners tight. */
@Composable
private fun ChatActionButton(
    index: Int,
    count: Int,
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurface,
) {
    val outer = DxShape.LargeRadius
    val inner = DxShape.ExtraSmallRadius
    val startRadius = if (index == 0) outer else inner
    val endRadius = if (index == count - 1) outer else inner
    val shape =
        RoundedCornerShape(
            topStart = startRadius,
            bottomStart = startRadius,
            topEnd = endRadius,
            bottomEnd = endRadius,
        )
    Box(
        modifier =
            modifier
                .height(AppConfig.ChatUi.ACTION_MENU_BUTTON_HEIGHT_DP.dp)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics(mergeDescendants = true) { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
        )
    }
}

/** Rounded card with a small pointer on one side edge, aimed at the message's vertical position. */
private class ChatMenuShape(
    private val cornerRadius: Dp,
    private val tailSize: Dp,
    private val tailOnEnd: Boolean,
    private val pointerAtTop: State<Boolean>,
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val radius = with(density) { cornerRadius.toPx() }.coerceAtMost(minOf(size.width, size.height) / 2f)
        val tail = with(density) { tailSize.toPx() }.coerceAtMost(minOf(size.width, size.height) / 2f)
        val pointerOnRight =
            if (layoutDirection == LayoutDirection.Rtl) {
                !tailOnEnd
            } else {
                tailOnEnd
            }
        val bodyLeft = if (pointerOnRight) 0f else tail
        val bodyRight = if (pointerOnRight) size.width - tail else size.width
        val body =
            Path().apply {
                addRoundRect(
                    RoundRect(
                        left = bodyLeft,
                        top = 0f,
                        right = bodyRight,
                        bottom = size.height,
                        cornerRadius = CornerRadius(radius),
                    ),
                )
            }
        val pointerHalfBase = tail * 0.9f
        // Keep the triangle base on the straight part of the side edge so it
        // always joins the rounded corner cleanly.
        val edgeInset = (radius + pointerHalfBase * 0.5f).coerceAtMost(size.height / 2f)
        val pointerCenterY =
            if (pointerAtTop.value) {
                edgeInset
            } else {
                size.height - edgeInset
            }
        val pointer =
            Path().apply {
                if (pointerOnRight) {
                    moveTo(bodyRight, pointerCenterY - pointerHalfBase)
                    lineTo(size.width, pointerCenterY)
                    lineTo(bodyRight, pointerCenterY + pointerHalfBase)
                } else {
                    moveTo(bodyLeft, pointerCenterY - pointerHalfBase)
                    lineTo(0f, pointerCenterY)
                    lineTo(bodyLeft, pointerCenterY + pointerHalfBase)
                }
                close()
            }
        return Outline.Generic(body.or(pointer))
    }
}

/** Places the card beside the tapped bubble and keeps it inside the safe window bounds. */
private class ChatMenuPositionProvider(
    private val anchor: Rect,
    private val marginPx: Int,
    private val gapPx: Int,
    private val topInsetPx: Int,
    private val bottomInsetPx: Int,
    private val anchorAtEnd: Boolean,
    private val pointerAtTop: MutableState<Boolean>,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val popupWidth = popupContentSize.width
        val popupHeight = popupContentSize.height
        val minX = marginPx
        val maxX = (windowSize.width - popupWidth - marginPx).coerceAtLeast(minX)
        val placeOnRight = anchorAtEnd == (layoutDirection == LayoutDirection.Rtl)
        val rawX =
            if (placeOnRight) {
                anchor.right.roundToInt() + gapPx
            } else {
                anchor.left.roundToInt() - gapPx - popupWidth
            }
        val x = rawX.coerceIn(minX, maxX)

        val minY = topInsetPx + marginPx
        val maxY = (windowSize.height - bottomInsetPx - popupHeight - marginPx).coerceAtLeast(minY)
        val y = (anchor.top.roundToInt() - gapPx).coerceIn(minY, maxY)
        pointerAtTop.value = anchor.center.y < y + popupHeight / 2f
        return IntOffset(x, y)
    }
}
