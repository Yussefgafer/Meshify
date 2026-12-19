package com.p2p.meshify.core.network

import android.content.Context
import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.hybrid.HybridKeyTemplates
import com.google.crypto.tink.signature.SignatureKeyTemplates
import com.p2p.meshify.core.crypto.DeviceKeysetManager
import com.p2p.meshify.core.crypto.KeysetSource
import com.p2p.meshify.core.crypto.MessageCipher
import com.p2p.meshify.core.crypto.PeerKeyEvent
import com.p2p.meshify.core.crypto.PeerKeyStoreResult
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.crypto.TinkRegistration
import com.p2p.meshify.domain.model.Handshake
import com.p2p.meshify.domain.model.Payload
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Contract tests for the shared handshake protocol. These pin the rules the
 * LAN and BLE transports rely on:
 *  - a fresh handshake must be answered, a reply must not be answered again;
 *  - the reply marker stays inside the `version` field;
 *  - a key-bearing handshake pins the peer's encryption key and verification
 *    key on first sight, a keyless one marks an unpinned peer legacy but never
 *    deletes a pinned key, and malformed input changes NO key state.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HandshakeProtocolTest {
    /** The current `Handshake` shape, decoded with strict unknown-key handling. */
    @Serializable
    private data class CurrentHandshake(
        val version: Int = 4,
        val name: String,
        val avatarHash: String? = null,
        val timestamp: Long = System.currentTimeMillis(),
        val publicKeyBase64: String? = null,
        val signingPublicKeyBase64: String? = null,
    )

    /** The previous schema, kept to pin the deliberate wire-format break. */
    @Serializable
    private data class PreviousHandshake(
        val version: Int = 4,
        val name: String,
        val avatarHash: String? = null,
        val timestamp: Long = System.currentTimeMillis(),
        val publicKeyBase64: String? = null,
    )

    private fun realPublicKey(): String {
        TinkRegistration.register()
        val context = RuntimeEnvironment.getApplication() as Context
        return DeviceKeysetManager(context, KeysetSource.IN_MEMORY).getPublicKeyBase64()
    }

    private fun realSigningPublicKey(): String {
        TinkRegistration.register()
        val context = RuntimeEnvironment.getApplication() as Context
        return DeviceKeysetManager(context, KeysetSource.IN_MEMORY).getSigningPublicKeyBase64()
    }

    /** A second, independent public key without depending on Keystore failure. */
    private fun otherDevicePublicKey(): String {
        TinkRegistration.register()
        val output = ByteArrayOutputStream()
        CleartextKeysetHandle.write(
            KeysetHandle.generateNew(HybridKeyTemplates.ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM).publicKeysetHandle,
            JsonKeysetWriter.withOutputStream(output),
        )
        return Base64.getEncoder().encodeToString(output.toByteArray())
    }

    /** A distinct verification key for conflict tests. */
    private fun otherDeviceSigningPublicKey(): String {
        TinkRegistration.register()
        val output = ByteArrayOutputStream()
        CleartextKeysetHandle.write(
            KeysetHandle.generateNew(SignatureKeyTemplates.ED25519).publicKeysetHandle,
            JsonKeysetWriter.withOutputStream(output),
        )
        return Base64.getEncoder().encodeToString(output.toByteArray())
    }

    private fun valid(raw: String): Handshake {
        val parsed = HandshakeProtocol.parse(raw)
        assertTrue("Expected a valid handshake, got $parsed", parsed is HandshakeProtocol.ParsedHandshake.Valid)
        return (parsed as HandshakeProtocol.ParsedHandshake.Valid).handshake
    }

    private fun exportPublicBase64(handle: KeysetHandle): String {
        val output = ByteArrayOutputStream()
        CleartextKeysetHandle.write(handle, JsonKeysetWriter.withOutputStream(output))
        return Base64.getEncoder().encodeToString(output.toByteArray())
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
    fun parse_legacyHelo_isMalformed() {
        val parsed = HandshakeProtocol.parse("HELO_LegacyName")

        assertTrue(parsed is HandshakeProtocol.ParsedHandshake.Malformed)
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
    fun outgoingHandshake_isStrictlyDecodableByCurrentSchema() {
        val cipher = mockk<MessageCipher>()
        every { cipher.getPublicKeyBase64() } returns "our-public-key"
        every { cipher.getSigningPublicKeyBase64() } returns "our-signing-key"

        val payload = checkNotNull(HandshakeProtocol.buildPayload("id", "Alice", null, cipher, isReply = true))
        val strictJson = Json { ignoreUnknownKeys = false }

        val decoded = strictJson.decodeFromString<CurrentHandshake>(String(payload.data))
        assertEquals("Alice", decoded.name)
        assertEquals(HandshakeProtocol.VERSION_REPLY, decoded.version)
        assertEquals("our-public-key", decoded.publicKeyBase64)
        assertEquals("our-signing-key", decoded.signingPublicKeyBase64)
    }

    @Test
    fun outgoingHandshake_isIntentionallyNotDecodableByPreviousSchema() {
        val cipher = mockk<MessageCipher>()
        every { cipher.getPublicKeyBase64() } returns "our-public-key"
        every { cipher.getSigningPublicKeyBase64() } returns "our-signing-key"

        val payload = checkNotNull(HandshakeProtocol.buildPayload("id", "Alice", null, cipher, isReply = false))
        val strictPreviousJson = Json { ignoreUnknownKeys = false }

        assertThrows(SerializationException::class.java) {
            strictPreviousJson.decodeFromString<PreviousHandshake>(String(payload.data))
        }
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
    fun absorb_keyBearingHandshake_pinsSigningKeyAlongsideEncryptionKey() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)
        val handshake =
            Handshake(
                name = "Bob",
                publicKeyBase64 = realPublicKey(),
                signingPublicKeyBase64 = realSigningPublicKey(),
            )

        HandshakeProtocol.absorb(store, "peerBob", handshake)

        assertTrue(store.hasKnownKey("peerBob"))
        assertNotNull(store.getSigningKeyIfKnown("peerBob"))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun absorb_differingSigningKeyForKnownPeer_keepsPinnedKeyAndReportsRejection() =
        runTest {
            val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)
            val encryptionKey = realPublicKey()
            val pinnedSigningKey = realSigningPublicKey()
            val differingSigningKey = otherDeviceSigningPublicKey()
            assertEquals(PeerKeyStoreResult.Stored, store.store("peerBob", encryptionKey))
            assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey("peerBob", pinnedSigningKey))
            val pinned = store.getSigningKeyIfKnown("peerBob")
            assertNotNull(pinned)

            val events = mutableListOf<PeerKeyEvent>()
            val collector = launch { store.keyEvents.collect { events += it } }
            runCurrent()

            HandshakeProtocol.absorb(
                store,
                "peerBob",
                Handshake(
                    name = "Bob",
                    publicKeyBase64 = encryptionKey,
                    signingPublicKeyBase64 = differingSigningKey,
                ),
            )

            advanceUntilIdle()
            collector.cancel()
            assertSame(pinned, store.getSigningKeyIfKnown("peerBob"))
            assertEquals(listOf(PeerKeyEvent.ConflictRejected("peerBob")), events)
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun absorb_differentKeyForKnownPeer_keepsPinnedKeyAndReportsRejection() =
        runTest {
            val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)
            val pinnedKey = realPublicKey()
            val differingKey = otherDevicePublicKey()
            assertNotEquals("Two device instances must advertise different keys", pinnedKey, differingKey)
            assertEquals(PeerKeyStoreResult.Stored, store.store("peerBob", pinnedKey))

            val events = mutableListOf<PeerKeyEvent>()
            val collector = launch { store.keyEvents.collect { events += it } }
            runCurrent() // subscribe before the emit; replay is zero

            HandshakeProtocol.absorb(store, "peerBob", Handshake(name = "Bob", publicKeyBase64 = differingKey))

            advanceUntilIdle()
            collector.cancel()
            assertTrue(store.hasKnownKey("peerBob"))
            // The pinned key is still on file: offering it again is idempotent.
            assertEquals(PeerKeyStoreResult.AlreadyPinned, store.store("peerBob", pinnedKey))
            assertEquals(listOf(PeerKeyEvent.ConflictRejected("peerBob")), events)
        }

    @Test
    fun absorb_conflictWithPinnedSigningKey_retainsBothRejectedKeysForExplicitAccept() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)
        val pinnedEncryption = realPublicKey()
        val differingEncryption = otherDevicePublicKey()
        val pinnedSigning = realSigningPublicKey()
        val differingSigning = otherDeviceSigningPublicKey()
        assertEquals(PeerKeyStoreResult.Stored, store.store("peerBob", pinnedEncryption))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey("peerBob", pinnedSigning))

        HandshakeProtocol.absorb(
            store,
            "peerBob",
            Handshake(
                name = "Bob",
                publicKeyBase64 = differingEncryption,
                signingPublicKeyBase64 = differingSigning,
            ),
        )

        assertTrue(store.hasPendingKeyChange("peerBob"))
        // Neither pinned key changes before the explicit user accept.
        assertEquals(pinnedEncryption, exportPublicBase64(store.getIfKnown("peerBob")!!))
        assertEquals(pinnedSigning, exportPublicBase64(store.getSigningKeyIfKnown("peerBob")!!))

        assertTrue(store.acceptChangedKey("peerBob"))
        assertEquals(differingEncryption, exportPublicBase64(store.getIfKnown("peerBob")!!))
        assertEquals(differingSigning, exportPublicBase64(store.getSigningKeyIfKnown("peerBob")!!))
    }

    @Test
    fun absorb_conflictWithoutPinnedSigningKey_retainsAdvertisedSigningKeyUntilAccept() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)
        val pinnedEncryption = realPublicKey()
        val differingEncryption = otherDevicePublicKey()
        val advertisedSigning = otherDeviceSigningPublicKey()
        assertEquals(PeerKeyStoreResult.Stored, store.store("peerBob", pinnedEncryption))

        HandshakeProtocol.absorb(
            store,
            "peerBob",
            Handshake(
                name = "Bob",
                publicKeyBase64 = differingEncryption,
                signingPublicKeyBase64 = advertisedSigning,
            ),
        )

        assertNull(store.getSigningKeyIfKnown("peerBob"))
        assertTrue(store.hasPendingKeyChange("peerBob"))
        // Accepting the retained encryption change also pins the signing key
        // advertised with it, since the user confirmed the peer identity.
        assertTrue(store.acceptChangedKey("peerBob"))
        assertEquals(differingEncryption, exportPublicBase64(store.getIfKnown("peerBob")!!))
        assertEquals(advertisedSigning, exportPublicBase64(store.getSigningKeyIfKnown("peerBob")!!))
    }

    @Test
    fun absorb_keylessHandshake_marksPeerAsLegacy() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)

        HandshakeProtocol.absorb(store, "legacyPeer", Handshake(name = "Old App"))

        assertTrue(store.isKnownUnsupported("legacyPeer"))
        assertFalse(store.hasKnownKey("legacyPeer"))
    }

    @Test
    fun absorb_keylessHandshake_keepsPinnedKey() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)
        val pinned = realPublicKey()
        val pinnedSigning = realSigningPublicKey()
        assertEquals(PeerKeyStoreResult.Stored, store.store("peerBob", pinned))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey("peerBob", pinnedSigning))

        HandshakeProtocol.absorb(store, "peerBob", Handshake(name = "Old App"))

        assertTrue(store.hasKnownKey("peerBob"))
        assertEquals(pinned, exportPublicBase64(store.getIfKnown("peerBob")!!))
        assertEquals(pinnedSigning, exportPublicBase64(store.getSigningKeyIfKnown("peerBob")!!))
        assertFalse(store.isKnownUnsupported("peerBob"))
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
        every { cipher.getSigningPublicKeyBase64() } returns "our-signing-key"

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
        assertEquals("our-signing-key", parsed.signingPublicKeyBase64)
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
    fun toDisplayPayload_keepsPayloadIdAndEmitsJsonHandshake() {
        val original =
            Payload(
                senderId = "bob-id",
                type = Payload.PayloadType.HANDSHAKE,
                data = "anything".toByteArray(),
            )

        val display = HandshakeProtocol.toDisplayPayload(original, Handshake(name = "Bob", avatarHash = "avatar-hash"))

        assertEquals(original.id, display.id)
        val raw = String(display.data)
        assertFalse("legacy name form must not be emitted", raw.startsWith("HELO_"))
        val emitted = Json.decodeFromString<Handshake>(raw)
        assertEquals("Bob", emitted.name)
        assertEquals("avatar-hash", emitted.avatarHash)
    }
}
