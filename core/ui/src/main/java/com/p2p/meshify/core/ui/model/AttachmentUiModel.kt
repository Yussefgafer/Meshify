package com.p2p.meshify.core.ui.model

import com.p2p.meshify.domain.model.MessageType

/**
 * UI model for a message attachment, used in UI components like AlbumMediaGrid.
 * This replaces direct dependency on [com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity]
 * to keep core:ui free of data-layer dependencies.
 */
data class AttachmentUiModel(
    val id: String,
    val type: MessageType,
    val filePath: String,
    /** Original file name for the file tile; falls back to a stored name. */
    val fileName: String? = null,
    /** Attachment size in bytes; 0 when unknown. */
    val fileSizeBytes: Long = 0L,
    /** Whether the stored file still exists; missing files render a placeholder. */
    val available: Boolean = true,
)

/**
 * Display name for rows stored before original names were kept. Internal
 * storage names embed the original after a known prefix
 * (`received_<id>_`, `received_album_<id>_<index>_`, `sent_album_<id>_<index>_`):
 * strip that prefix only, so underscores inside the original name survive.
 * Names with no known prefix are returned unchanged.
 */
fun displayNameFromStoredPath(path: String): String {
    val stored = path.substringAfterLast('/').substringAfterLast('\\')
    val stripped =
        stored
            .replace(Regex("^received_album_[^_]+_\\d+_"), "")
            .replace(Regex("^sent_album_[^_]+_\\d+_"), "")
            .replace(Regex("^received_[^_]+_"), "")
    val candidate = stripped.takeIf { it.isNotBlank() && '.' in it && !it.startsWith('.') }
    return candidate ?: stored
}
