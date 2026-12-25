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
 * strip exactly one matching prefix, so an original name that itself starts
 * with a known prefix keeps the rest of its name untouched. Names with no
 * known prefix are returned unchanged.
 */
fun displayNameFromStoredPath(path: String): String {
    val stored = path.substringAfterLast('/').substringAfterLast('\\')
    val stripped =
        when {
            stored.startsWith("received_album_") ->
                stored.replaceFirst(Regex("^received_album_[^_]+_\\d+_"), "")
            stored.startsWith("sent_album_") ->
                stored.replaceFirst(Regex("^sent_album_[^_]+_\\d+_"), "")
            stored.startsWith("received_") ->
                stored.replaceFirst(Regex("^received_[^_]+_"), "")
            else -> stored
        }
    val candidate = stripped.takeIf { it.isNotBlank() && '.' in it && !it.startsWith('.') }
    return candidate ?: stored
}
