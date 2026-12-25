package com.p2p.meshify.feature.chat.components

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.TextFieldValue
import com.p2p.meshify.core.ui.components.MediaStagingChatInput
import com.p2p.meshify.core.ui.components.StagedMediaRow
import com.p2p.meshify.core.ui.model.StagedAttachment
import com.p2p.meshify.core.ui.theme.MeshifyDesignSystem
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.feature.chat.MAX_STAGED_ATTACHMENTS

/**
 * Chat input bar with media staging, attachment buttons, and text input.
 * Handles image/video/file picker launchers and staged media display.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ChatInputBar(
    textState: TextFieldValue,
    onTextChange: (TextFieldValue) -> Unit,
    onSendClick: () -> Unit,
    stagedAttachments: List<StagedAttachment>,
    onRemoveAttachment: (String) -> Unit,
    onStageAttachment: (Uri, MessageType) -> Unit,
    onStageAttachments: (List<Uri>, MessageType) -> Unit,
    onAttachmentLimitReached: () -> Unit,
    onMissingPickerConfig: () -> Unit,
    isSending: Boolean = false,
    isStaging: Boolean = false,
    sendEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    // System Photo Picker launchers. PickMultipleVisualMedia rejects an
    // effective maxItems of 1 or less, so routing is by free staging slots:
    // one slot uses the single-select contract, two or more the multi-select
    // contract capped at the free slots. ChatViewModel.stageAttachments is
    // the authority on the cap if the staged count changes while a picker
    // is open.
    // Config of the picker most recently launched from this bar, stored at
    // click time as a saveable key so every result callback reads the type
    // paired with the launched request instead of hardcoding a type per
    // launcher. The key is a plain String held by rememberSaveable, so it
    // survives rotation and process death while the picker is open.
    var pendingPickerConfigKey by rememberSaveable { mutableStateOf<String?>(null) }
    val pendingPickerConfig = mediaPickerConfigForKey(pendingPickerConfigKey)

    val imageSingleLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            val config = pendingPickerConfig
            pendingPickerConfigKey = null
            stagePickedVisualMediaForPendingConfig(
                uri?.let { listOf(it) } ?: emptyList(),
                config,
                onStageAttachments,
                onMissingPickerConfig,
            )
        }

    val imageMultipleLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
            val config = pendingPickerConfig
            pendingPickerConfigKey = null
            stagePickedVisualMediaForPendingConfig(uris, config, onStageAttachments, onMissingPickerConfig)
        }

    val videoSingleLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            val config = pendingPickerConfig
            pendingPickerConfigKey = null
            stagePickedVisualMediaForPendingConfig(
                uri?.let { listOf(it) } ?: emptyList(),
                config,
                onStageAttachments,
                onMissingPickerConfig,
            )
        }

    val videoMultipleLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
            val config = pendingPickerConfig
            pendingPickerConfigKey = null
            stagePickedVisualMediaForPendingConfig(uris, config, onStageAttachments, onMissingPickerConfig)
        }

    // Generic file picker launcher
    val fileLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            uri?.let { onStageAttachment(it, MessageType.FILE) }
        }

    Column {
        // Reply indicator is handled by parent (passed separately)

        // Attachment read progress while the ViewModel loads bytes off-main
        AnimatedVisibility(visible = isStaging) {
            LinearWavyProgressIndicator(
                modifier =
                    Modifier.fillMaxWidth().padding(
                        horizontal = MeshifyDesignSystem.Spacing.Lg,
                        vertical = MeshifyDesignSystem.Spacing.Xs,
                    ),
            )
        }

        // Staged media row with animation
        AnimatedVisibility(
            visible = stagedAttachments.isNotEmpty(),
            enter = slideInVertically(initialOffsetY = { -it }) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { -it }) + fadeOut(),
        ) {
            StagedMediaRow(
                attachments = stagedAttachments,
                onRemoveClick = onRemoveAttachment,
                // No removal while sending (bytes already captured) or while
                // staging reads are in flight (removal would queue silently).
                removeEnabled = !isSending && !isStaging,
            )
        }

        // Chat input
        MediaStagingChatInput(
            textState = textState,
            onTextChange = onTextChange,
            onSendClick = onSendClick,
            onGalleryClick = {
                when (val launch = visualMediaLaunch(imagePickerConfig, stagedAttachments.size)) {
                    is VisualMediaLaunch.Single -> {
                        pendingPickerConfigKey = mediaPickerConfigKey(launch.config)
                        imageSingleLauncher.launch(launch.toRequest())
                    }

                    is VisualMediaLaunch.Multiple -> {
                        pendingPickerConfigKey = mediaPickerConfigKey(launch.config)
                        imageMultipleLauncher.launch(launch.toRequest())
                    }

                    VisualMediaLaunch.None -> onAttachmentLimitReached()
                }
            },
            onVideoClick = {
                when (val launch = visualMediaLaunch(videoPickerConfig, stagedAttachments.size)) {
                    is VisualMediaLaunch.Single -> {
                        pendingPickerConfigKey = mediaPickerConfigKey(launch.config)
                        videoSingleLauncher.launch(launch.toRequest())
                    }

                    is VisualMediaLaunch.Multiple -> {
                        pendingPickerConfigKey = mediaPickerConfigKey(launch.config)
                        videoMultipleLauncher.launch(launch.toRequest())
                    }

                    VisualMediaLaunch.None -> onAttachmentLimitReached()
                }
            },
            onFileClick = {
                if (remainingAttachmentSlots(stagedAttachments.size) == 0) {
                    onAttachmentLimitReached()
                } else {
                    fileLauncher.launch("*/*")
                }
            },
            hasAttachments = stagedAttachments.isNotEmpty(),
            isSending = isSending,
            isStaging = isStaging,
            sendEnabled = sendEnabled,
        )
    }
}

/** Number of attachments that can still be staged before [MAX_STAGED_ATTACHMENTS] is reached. */
internal fun remainingAttachmentSlots(stagedCount: Int): Int = (MAX_STAGED_ATTACHMENTS - stagedCount).coerceAtLeast(0)

/**
 * Single source pairing a picker's [MessageType] with its Photo Picker
 * [ActivityResultContracts.PickVisualMedia.VisualMediaType], so the launch
 * request and the result callback cannot drift apart.
 */
internal data class MediaPickerConfig(
    val messageType: MessageType,
    val visualMediaType: ActivityResultContracts.PickVisualMedia.VisualMediaType,
)

internal val imagePickerConfig =
    MediaPickerConfig(MessageType.IMAGE, ActivityResultContracts.PickVisualMedia.ImageOnly)

internal val videoPickerConfig =
    MediaPickerConfig(MessageType.VIDEO, ActivityResultContracts.PickVisualMedia.VideoOnly)

/** How a Photo Picker tap routes, based on the free staging slots. */
internal sealed interface VisualMediaLaunch {
    data class Single(
        val config: MediaPickerConfig,
    ) : VisualMediaLaunch

    data class Multiple(
        val config: MediaPickerConfig,
        val maxItems: Int,
    ) : VisualMediaLaunch

    data object None : VisualMediaLaunch
}

/**
 * Routes a picker tap by free staging slots: none left routes to [VisualMediaLaunch.None]
 * (the caller surfaces the limit message instead of launching), exactly one
 * routes to the single-select contract, and two or more route to the
 * multi-select contract capped at the free slots.
 */
internal fun visualMediaLaunch(
    config: MediaPickerConfig,
    stagedCount: Int,
): VisualMediaLaunch {
    val remaining = remainingAttachmentSlots(stagedCount)
    return when {
        remaining == 0 -> VisualMediaLaunch.None
        remaining == 1 -> VisualMediaLaunch.Single(config)
        else -> VisualMediaLaunch.Multiple(config, remaining)
    }
}

/**
 * Builds the ordered-selection Photo Picker request for a routable launch.
 * [VisualMediaLaunch.None] must never be launched; callers route it to the
 * limit message instead.
 */
internal fun VisualMediaLaunch.toRequest(): PickVisualMediaRequest =
    when (this) {
        is VisualMediaLaunch.Single -> visualMediaRequest(config, maxItems = 1)
        is VisualMediaLaunch.Multiple -> visualMediaRequest(config, maxItems)
        VisualMediaLaunch.None -> error("VisualMediaLaunch.None has no picker request")
    }

internal fun visualMediaRequest(
    config: MediaPickerConfig,
    maxItems: Int,
): PickVisualMediaRequest =
    PickVisualMediaRequest
        .Builder()
        .setMediaType(config.visualMediaType)
        .setMaxItems(maxItems)
        .setOrderedSelection(true)
        .build()

/**
 * Hands a Photo Picker result to the batch staging callback as one ordered
 * list with its picker type. Cancellation and an empty selection arrive as
 * an empty list and stage nothing. The staging cap is enforced by the
 * batch callback, which also reports any truncation; duplicates are
 * preserved because the staging path does not de-duplicate.
 */
internal fun stagePickedVisualMedia(
    uris: List<Uri>,
    type: MessageType,
    onStageAttachments: (List<Uri>, MessageType) -> Unit,
) {
    if (uris.isEmpty()) return
    onStageAttachments(uris, type)
}

/**
 * Hands a Photo Picker result to the batch callback using the config stored
 * when the picker was launched. A non-empty result without a pending config
 * (a callback whose launch state was lost) surfaces [onMissingConfig]
 * instead of silently dropping the pick; an empty/cancelled result is
 * silent either way.
 */
internal fun stagePickedVisualMediaForPendingConfig(
    uris: List<Uri>,
    pendingConfig: MediaPickerConfig?,
    onStageAttachments: (List<Uri>, MessageType) -> Unit,
    onMissingConfig: () -> Unit,
) {
    val config = pendingConfig
    if (config == null) {
        if (uris.isNotEmpty()) onMissingConfig()
        return
    }
    stagePickedVisualMedia(uris, config.messageType, onStageAttachments)
}

/** Stable saveable key for a [MediaPickerConfig]: message type plus media-type key. */
internal fun mediaPickerConfigKey(config: MediaPickerConfig): String =
    "${config.messageType.name}:${visualMediaTypeKey(config.visualMediaType)}"

/** Restores the config for [mediaPickerConfigKey], or null for a missing/unknown key. */
internal fun mediaPickerConfigForKey(key: String?): MediaPickerConfig? {
    if (key.isNullOrBlank()) return null
    val parts = key.split(":", limit = 2)
    if (parts.size != 2) return null
    val messageType = MessageType.entries.firstOrNull { it.name == parts[0] } ?: return null
    val visualMediaType = visualMediaTypeForKey(parts[1]) ?: return null
    return MediaPickerConfig(messageType, visualMediaType)
}

internal fun visualMediaTypeKey(type: ActivityResultContracts.PickVisualMedia.VisualMediaType): String =
    when (type) {
        ActivityResultContracts.PickVisualMedia.ImageOnly -> "IMAGE_ONLY"
        ActivityResultContracts.PickVisualMedia.VideoOnly -> "VIDEO_ONLY"
        ActivityResultContracts.PickVisualMedia.ImageAndVideo -> "IMAGE_AND_VIDEO"
        else -> type.javaClass.simpleName
    }

internal fun visualMediaTypeForKey(key: String): ActivityResultContracts.PickVisualMedia.VisualMediaType? =
    when (key) {
        "IMAGE_ONLY" -> ActivityResultContracts.PickVisualMedia.ImageOnly
        "VIDEO_ONLY" -> ActivityResultContracts.PickVisualMedia.VideoOnly
        "IMAGE_AND_VIDEO" -> ActivityResultContracts.PickVisualMedia.ImageAndVideo
        else -> null
    }
