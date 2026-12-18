package com.p2p.meshify.core.network

import android.content.Context
import com.p2p.meshify.core.crypto.DeviceKeysetManager
import com.p2p.meshify.core.crypto.EncryptResult
import com.p2p.meshify.core.crypto.KeysetSource
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.crypto.TinkMessageCipher
import com.p2p.meshify.core.crypto.TinkRegistration
import com.p2p.meshify.domain.model.Payload
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * Closes the gap between the crypto layer and the wire: real keysets, a real
 * serialized handshake, and the actual [HandshakeProtocol] parse/absorb path.
 * The crypto-layer roundtrip alone cannot catch a broken handshake format.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HandshakeCryptoFlowTest {
    private class Device(
        val id: String,
    ) {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 100L)
        val keysetManager: DeviceKeysetManager
        val cipher: TinkMessageCipher

        init {
            val dir =
                File.createTempFile("meshify_wire_${id}_", "_${UUID.randomUUID()}").apply {
                    deleteOnExit()
                    delete()
                }
            val context = mockk<Context>(relaxed = true)
            every { context.getFilesDir() } returns dir
            keysetManager = DeviceKeysetManager(context, KeysetSource.IN_MEMORY)
            cipher = TinkMessageCipher(keysetManager, store)
        }
    }

    @Before
    fun setUp() {
        TinkRegistration.register()
    }

    private fun absorb(
        receiver: Device,
        payload: Payload,
    ) {
        val parsed = HandshakeProtocol.parse(String(payload.data))
        assertTrue("Handshake must survive the wire", parsed is HandshakeProtocol.ParsedHandshake.Valid)
        HandshakeProtocol.absorb(
            receiver.store,
            payload.senderId,
            (parsed as HandshakeProtocol.ParsedHandshake.Valid).handshake,
        )
    }

    @Test
    fun freshHandshakePlusReply_enablesEncryptionInBothDirections() =
        runTest {
            val alice = Device("alice-id")
            val bob = Device("bob-id")
            assertNotEquals(
                "Two devices must not share a keyset",
                alice.keysetManager.getPublicKeyBase64(),
                bob.keysetManager.getPublicKeyBase64(),
            )

            val fresh = checkNotNull(HandshakeProtocol.buildPayload(alice.id, "Alice", null, alice.cipher, isReply = false))
            absorb(bob, fresh)
            assertTrue(bob.store.hasKnownKey(alice.id))

            val reply = checkNotNull(HandshakeProtocol.buildPayload(bob.id, "Bob", null, bob.cipher, isReply = true))
            val parsedReply = HandshakeProtocol.parse(String(reply.data)) as HandshakeProtocol.ParsedHandshake.Valid
            assertEquals(HandshakeProtocol.VERSION_REPLY, parsedReply.handshake.version)
            absorb(alice, reply)
            assertTrue(alice.store.hasKnownKey(bob.id))

            val aliceText = "hello bob".toByteArray()
            val aliceResult = alice.cipher.encryptFor(bob.id, alice.id, "alice-to-bob", aliceText)
            assertTrue(aliceResult is EncryptResult.Success)
            assertArrayEquals(
                aliceText,
                bob.cipher.decrypt((aliceResult as EncryptResult.Success).ciphertext, alice.id, bob.id, "alice-to-bob"),
            )

            val bobText = "hello alice".toByteArray()
            val bobResult = bob.cipher.encryptFor(alice.id, bob.id, "bob-to-alice", bobText)
            assertTrue(bobResult is EncryptResult.Success)
            assertArrayEquals(
                bobText,
                alice.cipher.decrypt((bobResult as EncryptResult.Success).ciphertext, bob.id, alice.id, "bob-to-alice"),
            )
        }
}
