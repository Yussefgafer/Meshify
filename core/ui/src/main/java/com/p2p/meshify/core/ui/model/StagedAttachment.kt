package com.p2p.meshify.core.ui.model

import android.net.Uri
import com.p2p.meshify.domain.model.MessageType
import java.util.UUID

/**
 * Represents a media attachment staged for sending.
 * Holds the URI, raw bytes, type, and the picker's display name before being
 * sent. The display name is the original file name; it is null when the
 * provider did not supply one, and the send path then falls back to a
 * type-based name instead of losing the name entirely.
 */
data class StagedAttachment(
    val uri: Uri,
    val bytes: ByteArray,
    val type: MessageType,
    val fileName: String? = null,
    /**
     * Stable identity of this staged entry. The same URI can be staged more
     * than once, so removal targets this id rather than the first URI match.
     */
    val id: String = UUID.randomUUID().toString(),
)
