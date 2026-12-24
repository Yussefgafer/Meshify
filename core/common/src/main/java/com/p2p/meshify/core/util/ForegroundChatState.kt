package com.p2p.meshify.core.util

/**
 * Process-wide record of the chat currently visible to the user.
 *
 * The chat screen marks its peer visible while resumed and clears the mark
 * when paused or disposed, so a message arriving in the open conversation
 * does not post a notification over it. A single volatile peer id keeps the
 * visible check atomic: the mark is either this peer or absent. Tests inject
 * their own instance; production shares [shared].
 */
class ForegroundChatState {
    @Volatile
    private var visiblePeerId: String? = null

    /** Marks [peerId] as the chat the user is currently looking at. */
    fun onChatVisible(peerId: String) {
        visiblePeerId = peerId
    }

    /** Clears the visible mark, but only when it still belongs to [peerId]. */
    fun onChatHidden(peerId: String) {
        if (visiblePeerId == peerId) {
            visiblePeerId = null
        }
    }

    /** True only while [peerId] is the chat currently shown to the user. */
    fun isChatVisible(peerId: String): Boolean = visiblePeerId == peerId

    companion object {
        /** The instance shared by the chat screen and the data layer in production. */
        val shared: ForegroundChatState = ForegroundChatState()
    }
}
