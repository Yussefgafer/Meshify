package com.p2p.meshify.feature.home

import com.p2p.meshify.core.data.local.entity.ChatEntity

/**
 * UI State for the Recent Chats (Home) Screen.
 * Represents all possible states: loading, error, empty, and content.
 */
data class RecentChatsUiState(
    val chats: List<ChatEntity> = emptyList(),
    val onlinePeers: Set<String> = emptySet(),
    /** Peer avatar hashes learned over the wire, keyed by the same peer id as chats. */
    val peerAvatarHashes: Map<String, String> = emptyMap(),
    val peerAvatarRevisions: Map<String, Long> = emptyMap(),
    val isLoading: Boolean = true,
    val error: String? = null,
    /**
     * Monotonic count of failed chat deletions. Each failure emits a new value
     * so a second failure while a snackbar is still showing is not collapsed;
     * the screen clears it via `clearDeleteError` after showing the message.
     */
    val deleteFailureCount: Int = 0,
)
