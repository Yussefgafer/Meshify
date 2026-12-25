package com.p2p.meshify.core.ui.components

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.ui.designsystem.components.DxPolygonShape
import com.p2p.meshify.core.ui.designsystem.foundation.DxExpressiveShapes
import com.p2p.meshify.core.ui.theme.StatusOnline
import com.p2p.meshify.core.util.Logger
import java.io.File
import com.p2p.meshify.core.common.R as CommonR

/**
 * A peer's avatar silhouette is picked deterministically from their name: it
 * looks random from row to row but stays the same across recompositions and
 * config changes (no flicker, no persisted state).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private val AvatarSilhouettes =
    listOf(
        DxExpressiveShapes.Cookie9Sided,
        DxExpressiveShapes.Sunny,
        DxExpressiveShapes.Clover4Leaf,
        DxExpressiveShapes.SoftBurst,
        DxExpressiveShapes.Flower,
        DxExpressiveShapes.Gem,
    )

/** Stable silhouette index for a peer; exposed for determinism tests. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun presenceSilhouetteIndex(peerName: String): Int = (peerName.hashCode() and Int.MAX_VALUE) % AvatarSilhouettes.size

/** Avatar hashes are SHA-256 hex digests; anything else can never be a stored avatar name. */
private val AVATAR_HASH_REGEX = Regex("^[0-9a-fA-F]{64}$")

/**
 * Read once per screen, not once per row. A failed settings query fails safe:
 * assume the user asked for reduced motion.
 */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        } catch (e: Exception) {
            Logger.e("PresenceAvatar -> reduced-motion query failed; assuming reduced motion", e)
            true
        }
    }
}

/**
 * Polygon avatar with an online presence cue: the silhouette rotates slowly
 * when the peer is online. The animator is mounted only while online and
 * motion is allowed; with reduced motion a static dot keeps the state visible.
 *
 * @param presenceDescription Override the announced status. Pass null when the
 *   enclosing row already shows "Online"/"Offline" as text, otherwise TalkBack
 *   would announce the status twice.
 */

/**
 * Content-addressed avatar lookup. Deliberately not remembered: the hash can be
 * learned before its file is written, so the same hash must resolve again after
 * the download lands.
 *
 * The hash is peer-controlled, so it is accepted only as a 64-character hex
 * digest and the canonical candidate path must stay inside `filesDir/avatars`
 * before any file access. That rejects separators, parent segments, and
 * symlinked entries that point outside the avatars directory.
 */
internal fun resolvePeerAvatarFile(
    context: Context,
    hash: String?,
): File? {
    if (hash == null || !AVATAR_HASH_REGEX.matches(hash)) return null
    val avatarsDir = File(context.filesDir, "avatars")
    val candidate = File(avatarsDir, hash)
    val avatarsPath = avatarsDir.canonicalPath + File.separator
    if (!candidate.canonicalPath.startsWith(avatarsPath)) return null
    return candidate.takeIf { it.exists() }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MeshifyPresenceAvatar(
    peerName: String,
    avatarHash: String?,
    isOnline: Boolean,
    reducedMotion: Boolean,
    size: Dp = AppConfig.AVATAR_DEFAULT_SIZE_DP.dp,
    presenceDescription: String? =
        stringResource(
            if (isOnline) CommonR.string.chat_status_online else CommonR.string.chat_status_offline,
        ),
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val shape =
        remember(peerName) {
            DxPolygonShape(AvatarSilhouettes[presenceSilhouetteIndex(peerName)])
        }
    val avatarFile = resolvePeerAvatarFile(context, avatarHash)
    val imageModel =
        remember(avatarFile, context) {
            avatarFile?.let {
                ImageRequest
                    .Builder(context)
                    .data(it)
                    .crossfade(true)
                    .build()
            }
        }

    Box(
        modifier =
            modifier
                .size(size)
                .then(
                    if (presenceDescription != null) {
                        Modifier.semantics { contentDescription = presenceDescription }
                    } else {
                        Modifier
                    },
                ),
        contentAlignment = Alignment.Center,
    ) {
        if (isOnline && !reducedMotion) {
            val rotation by rememberInfiniteTransition(label = "online-avatar-rotation")
                .animateFloat(
                    initialValue = 0f,
                    targetValue = AppConfig.AVATAR_FULL_TURN_DEGREES,
                    animationSpec =
                        infiniteRepeatable<Float>(
                            animation =
                                tween<Float>(
                                    durationMillis = AppConfig.AVATAR_ONLINE_ROTATION_DURATION_MS,
                                    easing = LinearEasing,
                                ),
                            repeatMode = RepeatMode.Restart,
                        ),
                    label = "online-avatar-rotation",
                )
            Silhouette(shape, size, imageModel, peerName) { rotation }
        } else {
            Silhouette(shape, size, imageModel, peerName) { 0f }
            if (isOnline) {
                Box(
                    Modifier
                        .size(size / AppConfig.AVATAR_STATUS_DOT_DIVISOR)
                        .align(Alignment.BottomEnd)
                        .background(StatusOnline)
                        .border(
                            AppConfig.AVATAR_STATUS_DOT_BORDER_DP.dp,
                            MaterialTheme.colorScheme.surface,
                        ),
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
    rotation: () -> Float,
) {
    Box(
        modifier =
            Modifier
                .size(size * AppConfig.AVATAR_SHAPE_SCALE)
                .clip(shape)
                .background(MaterialTheme.colorScheme.primaryContainer)
                .graphicsLayer { rotationZ = rotation() },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.graphicsLayer { rotationZ = -rotation() },
            contentAlignment = Alignment.Center,
        ) {
            if (imageModel != null) {
                AsyncImage(
                    model = imageModel,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Text(
                    text =
                        peerName
                            .filter { it.isLetterOrDigit() }
                            .take(AppConfig.AVATAR_INITIALS_MAX_LENGTH)
                            .uppercase()
                            .ifEmpty { "?" },
                    style = MaterialTheme.typography.titleMediumEmphasized,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
    }
}
