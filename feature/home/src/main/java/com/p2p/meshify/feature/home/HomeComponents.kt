package com.p2p.meshify.feature.home

import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.core.common.R as CommonR
import com.p2p.meshify.core.ui.designsystem.components.DxPolygonShape
import com.p2p.meshify.core.ui.designsystem.foundation.DxExpressiveShapes
import com.p2p.meshify.core.ui.designsystem.foundation.DxShape
import com.p2p.meshify.core.ui.theme.StatusOnline
import com.p2p.meshify.core.util.FileUtils
import java.io.File

/**
 * A peer's avatar silhouette is picked deterministically from their name: it
 * looks random from row to row but stays the same across recompositions and
 * config changes (no flicker, no persisted state).
 */
/** Stable silhouette index for a peer; exposed for determinism tests. */
internal fun avatarSilhouetteIndex(peerName: String): Int =
    (peerName.hashCode() and Int.MAX_VALUE) % AvatarSilhouettes.size

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private val AvatarSilhouettes = listOf(
    DxExpressiveShapes.Cookie9Sided,
    DxExpressiveShapes.Sunny,
    DxExpressiveShapes.Clover4Leaf,
    DxExpressiveShapes.SoftBurst,
    DxExpressiveShapes.Flower,
    DxExpressiveShapes.Gem
)

/**
 * Read once by the screen, not once per chat row. A failed settings query
 * fails safe: assume the user asked for reduced motion.
 */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) == 0f
        } catch (e: Exception) {
            Logger.e("HomeComponents -> reduced-motion query failed; assuming reduced motion", e)
            true
        }
    }
}

/**
 * Online peers are signalled by a slow rotation of the silhouette instead of
 * a separate dot. The animator is mounted only while the peer is online and
 * motion is allowed; offline rows have no animation running at all.
 */
@Composable
private fun ExpressiveChatAvatar(
    peerName: String,
    avatarHash: String?,
    isOnline: Boolean,
    reducedMotion: Boolean,
    size: Dp = 56.dp
) {
    val context = LocalContext.current
    val shape = remember(peerName) {
        DxPolygonShape(AvatarSilhouettes[avatarSilhouetteIndex(peerName)])
    }
    val avatarFile = remember(avatarHash, context) {
        avatarHash?.let { hash ->
            FileUtils.getFilePath(context, hash, "avatars")?.let(::File)
        }
    }
    val imageModel = remember(avatarFile, context) {
        avatarFile?.let { ImageRequest.Builder(context).data(it).crossfade(true).build() }
    }
    val statusLabel = stringResource(
        if (isOnline) CommonR.string.chat_status_online else CommonR.string.chat_status_offline
    )
    // Only the status is described here; the row's own text supplies the name.
    // Including the name would create a duplicate text node for the peer name.
    Box(
        modifier = Modifier
            .size(size)
            .semantics {
                contentDescription = statusLabel
            },
        contentAlignment = Alignment.Center
    ) {
        if (isOnline && !reducedMotion) {
            val rotation by rememberInfiniteTransition(label = "online-avatar-rotation")
                .animateFloat(
                    initialValue = 0f,
                    targetValue = AppConfig.AVATAR_FULL_TURN_DEGREES,
                    animationSpec = infiniteRepeatable<Float>(
                        animation = tween<Float>(
                            durationMillis = AppConfig.AVATAR_ONLINE_ROTATION_DURATION_MS,
                            easing = LinearEasing
                        ),
                        repeatMode = RepeatMode.Restart
                    ),
                    label = "online-avatar-rotation"
                )
            Silhouette(shape, size, imageModel, peerName) { rotation }
        } else {
            Silhouette(shape, size, imageModel, peerName) { 0f }
            if (isOnline) {
                // Reduced motion: keep a static presence cue so online state
                // stays visible and is not conveyed by animation alone.
                Box(
                    Modifier
                        .size(size / AppConfig.AVATAR_STATUS_DOT_DIVISOR)
                        .align(Alignment.BottomEnd)
                        .background(StatusOnline)
                        .border(
                            AppConfig.AVATAR_STATUS_DOT_BORDER_DP.dp,
                            MaterialTheme.colorScheme.surface
                        )
                )
            }
        }
    }
}

/** The clipped polygon; only the silhouette rotates, its content stays upright. */
@Composable
private fun Silhouette(
    shape: Shape,
    size: Dp,
    imageModel: ImageRequest?,
    peerName: String,
    rotation: () -> Float
) {
    Box(
        modifier = Modifier
            .size(size * AppConfig.AVATAR_SHAPE_SCALE)
            .clip(shape)
            .background(MaterialTheme.colorScheme.primaryContainer)
            .graphicsLayer { rotationZ = rotation() },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier.graphicsLayer { rotationZ = -rotation() },
            contentAlignment = Alignment.Center
        ) {
            if (imageModel != null) {
                AsyncImage(
                    model = imageModel,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
            } else {
                Text(
                    text = peerName
                        .filter { it.isLetterOrDigit() }
                        .take(AppConfig.AVATAR_INITIALS_MAX_LENGTH)
                        .uppercase()
                        .ifEmpty { "?" },
                    style = MaterialTheme.typography.titleMediumEmphasized,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
    }
}

/**
 * Expressive MD3E section header for the home screen.
 * Tight padding, labelMedium, primary color.
 */
@Composable
fun ExpressiveChatSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 12.dp, top = 16.dp, bottom = 8.dp)
    )
}

/**
 * Expressive MD3E chat list item.
 * A surfaceContainer row using the expressive medium shape (20dp), designed to
 * be used inside PhysicsSwipeToDelete (with groupCornerRadius = 28dp).
 */
@Composable
fun ExpressiveChatItem(
    peerName: String,
    lastMessage: String?,
    timestamp: Long,
    unreadCount: Int,
    isOnline: Boolean,
    avatarHash: String?,
    reducedMotion: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.medium,
        onClick = onClick,
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .padding(12.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Deterministic random silhouette; online state is a slow rotation
            // of the shape, with a static dot only when motion is reduced.
            ExpressiveChatAvatar(
                peerName = peerName,
                avatarHash = avatarHash,
                isOnline = isOnline,
                reducedMotion = reducedMotion,
                size = 56.dp
            )

            Spacer(Modifier.width(12.dp))

            // Text content
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = peerName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                if (lastMessage != null) {
                    Text(
                        text = lastMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(Modifier.width(8.dp))

            // Trailing: time + unread badge
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = com.p2p.meshify.core.common.util.formatMessageTime(timestamp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (unreadCount > 0) {
                    val displayText = if (unreadCount >= 99) "99+" else unreadCount.toString()
                    Surface(
                        shape = DxShape.Full,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.height(20.dp)
                    ) {
                        Text(
                            text = displayText,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmallEmphasized,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                }
            }
        }
    }
}
