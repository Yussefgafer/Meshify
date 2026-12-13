package com.p2p.meshify.core.network

import android.content.Context
import com.p2p.meshify.core.crypto.DeviceKeysetManager
import com.p2p.meshify.core.crypto.MessageCipher
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.domain.model.Handshake
import com.p2p.meshify.domain.model.Payload
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Contract tests for the shared handshake protocol. These pin the rules the
 * LAN and BLE transports rely on:
 *  - a fresh handshake must be answered, a reply must not be answered again;
 *  - the reply marker stays inside the old `version` field so v1.1.5 can parse;
 *  - a key-bearing handshake makes the peer encryptable, a keyless one marks
 *    the peer legacy, and malformed input changes NO key state.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HandshakeProtocolTest {
    /** Exact v1.1.5 `Handshake` shape — note: no `isReply` field. */
    @Serializable
    private data class LegacyHandshake(
        val version: Int = 4,
        val name: String,
        val avatarHash: String? = null,
        val timestamp: Long = System.currentTimeMillis(),
        val publicKeyBase64: String? = null,
    )

    private fun realPublicKey(): String {
        val context = RuntimeEnvironment.getApplication() as Context
        return DeviceKeysetManager(context).getPublicKeyBase64()
    }

    private fun valid(raw: String): Handshake {
        val parsed = HandshakeProtocol.parse(raw)
        assertTrue("Expected a valid handshake, got $parsed", parsed is HandshakeProtocol.ParsedHandshake.Valid)
        return (parsed as HandshakeProtocol.ParsedHandshake.Valid).handshake
    }

    @Test
    fun parse_jsonHandshake_readsKeyAndReplyVersion() {
        val handshake =
            Handshake(
                version = HandshakeProtocol.VERSION_REPLY,
                name = "Alice",
                avatarHash = "hash",
                publicKeyBase64 = "abc",
            )
        val raw = Json.encodeToString(Handshake.serializer(), handshake)

        val parsed = valid(raw)

        assertEquals("Alice", parsed.name)
        assertEquals("hash", parsed.avatarHash)
        assertEquals("abc", parsed.publicKeyBase64)
        assertEquals(HandshakeProtocol.VERSION_REPLY, parsed.version)
    }

    @Test
    fun parse_legacyHelo_hasNoKeyAndRequiresReply() {
        val parsed = valid("HELO_LegacyName")

        assertEquals("LegacyName", parsed.name)
        assertNull(parsed.publicKeyBase64)
        assertTrue(HandshakeProtocol.requiresReply(parsed))
    }

    @Test
    fun parse_unknownJsonFields_areIgnored() {
        val raw = """{"version":9,"name":"FuturePeer","publicKeyBase64":"k","newField":42}"""

        val parsed = valid(raw)

        assertEquals("FuturePeer", parsed.name)
        assertEquals("k", parsed.publicKeyBase64)
    }

    @Test
    fun parse_garbage_isMalformedAndNeverTouchesTheKeyStore() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)
        val key = realPublicKey()
        store.store("peerBob", key)

        val parsed = HandshakeProtocol.parse("### not a handshake ###")
        assertTrue(parsed is HandshakeProtocol.ParsedHandshake.Malformed)

        // The transport skips absorb() for Malformed; assert the key survived.
        assertTrue(store.hasKnownKey("peerBob"))
        assertFalse(store.isKnownUnsupported("peerBob"))
    }

    @Test
    fun outgoingHandshake_isStrictlyDecodableByV15() {
        val cipher = mockk<MessageCipher>()
        every { cipher.getPublicKeyBase64() } returns "our-public-key"

        val payload = checkNotNull(HandshakeProtocol.buildPayload("id", "Alice", null, cipher, isReply = true))
        val strictJson = Json { ignoreUnknownKeys = false }

        // Would throw SerializationException if a new JSON field were added to
        // Handshake — v1.1.5's strict decoder then wipes the peer's stored key.
        val legacy = strictJson.decodeFromString<LegacyHandshake>(String(payload.data))
        assertEquals("Alice", legacy.name)
        assertEquals(HandshakeProtocol.VERSION_REPLY, legacy.version)
        assertEquals("our-public-key", legacy.publicKeyBase64)
    }

    @Test
    fun absorb_keyBearingHandshake_storesUsableKey() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)
        val handshake = Handshake(name = "Bob", publicKeyBase64 = realPublicKey())

        HandshakeProtocol.absorb(store, "peerBob", handshake)

        assertTrue(store.hasKnownKey("peerBob"))
        assertFalse(store.isKnownUnsupported("peerBob"))
    }

    @Test
    fun absorb_keylessHandshake_marksPeerAsLegacy() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)

        HandshakeProtocol.absorb(store, "legacyPeer", Handshake(name = "Old App"))

        assertTrue(store.isKnownUnsupported("legacyPeer"))
        assertFalse(store.hasKnownKey("legacyPeer"))
    }

    @Test
    fun absorb_withNoStoreWired_doesNotThrow() {
        HandshakeProtocol.absorb(null, "peer", Handshake(name = "Nobody"))
    }

    @Test
    fun requiresReply_onlyForFreshVersions() {
        assertTrue(HandshakeProtocol.requiresReply(Handshake(name = "Fresh")))
        assertTrue(HandshakeProtocol.requiresReply(Handshake(name = "V15Peer", version = 4)))
        assertFalse(HandshakeProtocol.requiresReply(Handshake(name = "Answer", version = HandshakeProtocol.VERSION_REPLY)))
    }

    @Test
    fun buildPayload_roundTripsThroughParse() {
        val cipher = mockk<MessageCipher>()
        every { cipher.getPublicKeyBase64() } returns "our-public-key"

        val payload =
            checkNotNull(
                HandshakeProtocol.buildPayload(
                    senderId = "alice-id",
                    name = "Alice",
                    avatarHash = "avatar-hash",
                    cipher = cipher,
                    isReply = true,
                ),
            )

        assertEquals(Payload.PayloadType.HANDSHAKE, payload.type)
        assertEquals("alice-id", payload.senderId)
        val parsed = valid(String(payload.data))
        assertEquals("Alice", parsed.name)
        assertEquals("avatar-hash", parsed.avatarHash)
        assertEquals("our-public-key", parsed.publicKeyBase64)
        assertEquals(HandshakeProtocol.VERSION_REPLY, parsed.version)
    }

    @Test
    fun buildPayload_withoutCipher_advertisesNoKeyAndIsFresh() {
        val payload =
            checkNotNull(
                HandshakeProtocol.buildPayload(
                    senderId = "alice-id",
                    name = "Alice",
                    avatarHash = null,
                    cipher = null,
                    isReply = false,
                ),
            )

        val parsed = valid(String(payload.data))
        assertNull(parsed.publicKeyBase64)
        assertEquals(HandshakeProtocol.VERSION_FRESH, parsed.version)
    }

    @Test
    fun buildPayload_withThrowingCipher_returnsNull() {
        val cipher = mockk<MessageCipher>()
        every { cipher.getPublicKeyBase64() } throws IllegalStateException("keystore unavailable")

        val payload = HandshakeProtocol.buildPayload("id", "Alice", null, cipher, isReply = false)

        assertNull(payload)
    }

    @Test
    fun toDisplayPayload_keepsPayloadIdAndEmitsLegacyNameForm() {
        val original =
            Payload(
                senderId = "bob-id",
                type = Payload.PayloadType.HANDSHAKE,
                data = "anything".toByteArray(),
            )

        val display = HandshakeProtocol.toDisplayPayload(original, Handshake(name = "Bob"))

        assertEquals(original.id, display.id)
        assertEquals("HELO_Bob", String(display.data))
    }
}
