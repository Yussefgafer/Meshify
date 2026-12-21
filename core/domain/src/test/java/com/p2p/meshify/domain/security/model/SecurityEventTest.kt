package com.p2p.meshify.domain.security.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [SecurityEvent].
 *
 * The event set contains send failures, rejected peer-key changes, failed
 * sender-signature checks, decryption failures, and device identity
 * unavailability. This suite pins the event types, the default field values,
 * the factories, and equality semantics.
 */
class SecurityEventTest {
    @Test
    fun `event type set contains send failures, key changes, verification failures, decryption failures and keystore failures`() {
        val types = SecurityEvent.EventType.values().toSet()
        assertTrue(SecurityEvent.EventType.MESSAGE_SEND_FAILED in types)
        assertTrue(SecurityEvent.EventType.PEER_KEY_CHANGED in types)
        assertTrue(SecurityEvent.EventType.SIGNATURE_VERIFICATION_FAILED in types)
        assertTrue(SecurityEvent.EventType.DECRYPTION_FAILED in types)
        assertTrue(SecurityEvent.EventType.KEYSTORE_UNAVAILABLE in types)
    }

    @Test
    fun `factory messageSendFailed populates all fields`() {
        val event =
            SecurityEvent.messageSendFailed(
                messageId = "msg-1",
                peerId = "peer-9",
                reason = "socket closed",
            )
        assertEquals(SecurityEvent.EventType.MESSAGE_SEND_FAILED, event.type)
        assertEquals("msg-1", event.messageId)
        assertEquals("peer-9", event.peerId)
        assertEquals("socket closed", event.reason)
    }

    @Test
    fun `factory peerKeyChanged populates peerId and reason`() {
        val event = SecurityEvent.peerKeyChanged(peerId = "peer-9", reason = "peer key conflict")

        assertEquals(SecurityEvent.EventType.PEER_KEY_CHANGED, event.type)
        assertEquals("peer-9", event.peerId)
        assertEquals("peer key conflict", event.reason)
        assertEquals("", event.messageId)
    }

    @Test
    fun `factory signatureVerificationFailed populates messageId peerId and reason`() {
        val event =
            SecurityEvent.signatureVerificationFailed(
                messageId = "msg-1",
                peerId = "peer-9",
                reason = "signature verification failed",
            )

        assertEquals(SecurityEvent.EventType.SIGNATURE_VERIFICATION_FAILED, event.type)
        assertEquals("msg-1", event.messageId)
        assertEquals("peer-9", event.peerId)
        assertEquals("signature verification failed", event.reason)
    }

    @Test
    fun `factory decryptionFailed populates messageId peerId and reason`() {
        val event =
            SecurityEvent.decryptionFailed(
                messageId = "msg-1",
                peerId = "peer-9",
                reason = "decryption failed",
            )

        assertEquals(SecurityEvent.EventType.DECRYPTION_FAILED, event.type)
        assertEquals("msg-1", event.messageId)
        assertEquals("peer-9", event.peerId)
        assertEquals("decryption failed", event.reason)
    }

    @Test
    fun `factory keystoreUnavailable populates reason and blank ids`() {
        val event = SecurityEvent.keystoreUnavailable(reason = "device identity unavailable")

        assertEquals(SecurityEvent.EventType.KEYSTORE_UNAVAILABLE, event.type)
        assertEquals("device identity unavailable", event.reason)
        assertEquals("", event.messageId)
        assertEquals("", event.peerId)
    }

    @Test
    fun `fields default to empty strings on direct construction`() {
        val event = SecurityEvent(type = SecurityEvent.EventType.MESSAGE_SEND_FAILED)
        assertEquals("", event.messageId)
        assertEquals("", event.peerId)
        assertEquals("", event.reason)
        assertEquals(SecurityEvent.EventType.MESSAGE_SEND_FAILED, event.type)
    }

    @Test
    fun `equality is value-based across all fields`() {
        val a = SecurityEvent(SecurityEvent.EventType.MESSAGE_SEND_FAILED, "m1", "p1", "r1", timestampNanos = 42L)
        val b = SecurityEvent(SecurityEvent.EventType.MESSAGE_SEND_FAILED, "m1", "p1", "r1", timestampNanos = 42L)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun `different reason makes events unequal`() {
        val a = SecurityEvent(SecurityEvent.EventType.MESSAGE_SEND_FAILED, "m1", "p1", "r1", timestampNanos = 42L)
        val b = SecurityEvent(SecurityEvent.EventType.MESSAGE_SEND_FAILED, "m1", "p1", "r2", timestampNanos = 42L)
        assertNotEquals(a, b)
    }

    @Test
    fun `different messageId makes events unequal`() {
        val a = SecurityEvent(SecurityEvent.EventType.MESSAGE_SEND_FAILED, "m1", "p1", "r1", timestampNanos = 42L)
        val b = SecurityEvent(SecurityEvent.EventType.MESSAGE_SEND_FAILED, "m2", "p1", "r1", timestampNanos = 42L)
        assertNotEquals(a, b)
    }

    @Test
    fun `different timestamp makes events unequal`() {
        val a = SecurityEvent(SecurityEvent.EventType.MESSAGE_SEND_FAILED, "m1", "p1", "r1", timestampNanos = 42L)
        val b = SecurityEvent(SecurityEvent.EventType.MESSAGE_SEND_FAILED, "m1", "p1", "r1", timestampNanos = 43L)
        assertNotEquals(a, b)
    }

    @Test
    fun `copy overrides targeted fields and preserves the rest`() {
        val original =
            SecurityEvent(
                SecurityEvent.EventType.MESSAGE_SEND_FAILED,
                "m1",
                "p1",
                "r1",
                timestampNanos = 42L,
            )
        val updated = original.copy(reason = "timeout")
        assertEquals("m1", updated.messageId)
        assertEquals("p1", updated.peerId)
        assertEquals("timeout", updated.reason)
        assertEquals(42L, updated.timestampNanos)
        assertEquals(SecurityEvent.EventType.MESSAGE_SEND_FAILED, updated.type)
        assertEquals("r1", original.reason)
    }

    @Test
    fun `empty strings are valid field values`() {
        val event =
            SecurityEvent(
                type = SecurityEvent.EventType.MESSAGE_SEND_FAILED,
                messageId = "",
                peerId = "",
                reason = "",
            )
        assertTrue(event.messageId.isEmpty())
        assertTrue(event.peerId.isEmpty())
        assertTrue(event.reason.isEmpty())
    }
}
