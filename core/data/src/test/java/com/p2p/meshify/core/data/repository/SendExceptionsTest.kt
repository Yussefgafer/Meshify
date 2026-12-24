package com.p2p.meshify.core.data.repository

import com.p2p.meshify.core.crypto.CryptoException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class SendExceptionsTest {
    @Test
    fun peerUnsupportedEncryptionException_defaultMessageIncludesPeerId() {
        val ex = PeerUnsupportedEncryptionException("peer-123")
        assertEquals(Exception::class.java, PeerUnsupportedEncryptionException::class.java.superclass)
        val asException: Exception = ex
        assertFalse(asException is CryptoException)
        assertEquals("peer-123", ex.peerId)
        assertEquals("Peer peer-123 does not support encryption", ex.message)
        assertNull(ex.cause)
    }

    @Test
    fun peerUnsupportedEncryptionException_customMessagePreserved() {
        val ex = PeerUnsupportedEncryptionException("peer-xyz", "custom")
        assertEquals("peer-xyz", ex.peerId)
        assertEquals("custom", ex.message)
    }

    @Test
    fun peerPublicKeyUnavailableException_defaultMessageIncludesPeerId() {
        val ex = PeerPublicKeyUnavailableException("peer-abc")
        assertEquals(Exception::class.java, PeerPublicKeyUnavailableException::class.java.superclass)
        val asException: Exception = ex
        assertFalse(asException is CryptoException)
        assertEquals("peer-abc", ex.peerId)
        assertEquals("Encryption key for peer peer-abc is not yet available", ex.message)
        assertNull(ex.cause)
    }

    @Test
    fun peerPublicKeyUnavailableException_customMessagePreserved() {
        val ex = PeerPublicKeyUnavailableException("peer-abc", "pending")
        assertEquals("pending", ex.message)
        assertEquals("peer-abc", ex.peerId)
    }

    @Test
    fun messageSendInProgressException_defaultMessageIncludesMessageId() {
        val ex = MessageSendInProgressException("msg-1")
        assertEquals(Exception::class.java, MessageSendInProgressException::class.java.superclass)
        assertEquals("msg-1", ex.messageId)
        assertEquals("Message msg-1 is already being sent", ex.message)
        assertNull(ex.cause)
    }
}
