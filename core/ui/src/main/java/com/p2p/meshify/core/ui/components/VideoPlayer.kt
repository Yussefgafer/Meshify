package com.p2p.meshify.core.ui.components

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.p2p.meshify.core.common.R
import java.io.File

/**
 * ExoPlayer-based video player composable.
 * Shows a lightweight play placeholder until tapped; the player pipeline is
 * only built, prepared and auto-played on that first tap (tap-to-load).
 * The player is released when the composable leaves composition or [videoUri]
 * changes (dispose runs before the new key takes effect, so the old instance
 * is always the one released).
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoPlayer(
    videoUri: Uri,
    modifier: Modifier = Modifier.fillMaxWidth().height(250.dp),
    autoPlay: Boolean = false,
    onPlayerError: () -> Unit = {},
) {
    val context = LocalContext.current
    var playerState by remember { mutableStateOf<ExoPlayer?>(null) }
    val currentOnPlayerError by rememberUpdatedState(onPlayerError)

    fun buildPlayer(): ExoPlayer =
        ExoPlayer.Builder(context).build().apply {
            addListener(
                object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        currentOnPlayerError()
                    }
                },
            )
            setMediaItem(MediaItem.fromUri(videoUri))
            prepare()
            playWhenReady = true
        }

    // Full-screen viewing starts playback on open instead of asking for a
    // second tap on the placeholder; inline bubbles keep tap-to-load.
    LaunchedEffect(videoUri, autoPlay) {
        if (autoPlay && playerState == null) {
            playerState = buildPlayer()
        }
    }

    DisposableEffect(videoUri) {
        onDispose {
            playerState?.release()
            playerState = null
        }
    }

    val activePlayer = playerState
    if (activePlayer == null) {
        Box(
            modifier = modifier
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable {
                    playerState = buildPlayer()
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = stringResource(R.string.content_desc_play_video),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(56.dp)
            )
        }
    } else {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = activePlayer
                    useController = true
                    setShowNextButton(false)
                    setShowPreviousButton(false)
                }
            },
            modifier = modifier
        )
    }
}

/**
 * Full-screen video viewing for an album video tap. Playback starts on open
 * and the player keeps its own controls; the close action sits above the
 * surface so it stays reachable without covering the controller.
 */
@OptIn(UnstableApi::class)
@Composable
fun FullVideoViewer(
    videoPath: String,
    onDismiss: () -> Unit,
    onError: () -> Unit = {},
) {
    val fileExists = remember(videoPath) { File(videoPath).exists() }
    // A missing file or a player error must never leave a black screen:
    // dismiss through the caller's error path (which surfaces a message).
    LaunchedEffect(videoPath, fileExists) {
        if (!fileExists) onError()
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim),
        contentAlignment = Alignment.Center,
    ) {
        if (fileExists) {
            VideoPlayer(
                videoUri = Uri.fromFile(File(videoPath)),
                modifier = Modifier.fillMaxSize(),
                autoPlay = true,
                onPlayerError = onError,
            )
        }
        IconButton(
            onClick = onDismiss,
            shapes = IconButtonDefaults.shapes(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(16.dp)
                .size(48.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = stringResource(R.string.content_desc_close),
                tint = Color.White,
            )
        }
    }
}
