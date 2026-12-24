package com.p2p.meshify.core.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundChatStateTest {
    @Test
    fun noChatVisibleByDefault() {
        val state = ForegroundChatState()

        assertFalse(state.isChatVisible("peer-a"))
    }

    @Test
    fun visibleChatReportsOnlyTheShownPeer() {
        val state = ForegroundChatState()

        state.onChatVisible("peer-a")

        assertTrue(state.isChatVisible("peer-a"))
        assertFalse(state.isChatVisible("peer-b"))
    }

    @Test
    fun hidingAnotherPeerKeepsTheVisibleMark() {
        val state = ForegroundChatState()
        state.onChatVisible("peer-a")

        state.onChatHidden("peer-b")

        assertTrue(state.isChatVisible("peer-a"))
    }

    @Test
    fun hidingTheVisiblePeerClearsTheMark() {
        val state = ForegroundChatState()
        state.onChatVisible("peer-a")

        state.onChatHidden("peer-a")

        assertFalse(state.isChatVisible("peer-a"))
    }

    @Test
    fun showingAnotherChatReplacesTheMark() {
        val state = ForegroundChatState()
        state.onChatVisible("peer-a")

        state.onChatVisible("peer-b")

        assertFalse(state.isChatVisible("peer-a"))
        assertTrue(state.isChatVisible("peer-b"))
    }
}
