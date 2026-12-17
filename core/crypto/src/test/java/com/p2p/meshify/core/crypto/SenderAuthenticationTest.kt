package com.p2p.meshify.core.crypto

import android.content.Context
import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.signature.SignatureConfig
import com.google.crypto.tink.signature.SignatureKeyTemplates
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID

/**
 * Sender authentication: a signing key pins alongside the encryption key and
 * every framed message is verified against the sender's pinned key before the
 * hybrid ciphertext is decrypted. A third device with the recipient's public
 * key cannot impersonate another sender.
 */
class SenderAuthenticationTest {
    private val testMessageId = "auth-test-message"

    private class TestDevice(
        val id: String,
    ) {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 100L)
        val keysetManager: DeviceKeysetManager
        val cipher: TinkMessageCipher

        init {
            val dir =
                File.createTempFile("meshify_auth_${id}_", "_${UUID.randomUUID()}").apply {
                    deleteOnExit()
                    delete()
                }
            val context = mockk<Context>(relaxed = true)
            every { context.getFilesDir() } returns dir
            keysetManager = DeviceKeysetManager(context, KeysetSource.IN_MEMORY)
            cipher = TinkMessageCipher(keysetManager, store)
        }

        val publicKey: String
            get() = keysetManager.getPublicKeyBase64()

        val signingPublicKey: String
            get() = keysetManager.getSigningPublicKeyBase64()

        fun learnPeer(peer: TestDevice) {
            store.store(peer.id, peer.publicKey)
            store.storeSigningKey(peer.id, peer.signingPublicKey)
        }
    }

    private fun expectVerificationException(block: () -> Unit): CryptoVerificationException {
        try {
            block()
        } catch (e: CryptoVerificationException) {
            return e
        }
        throw AssertionError("Expected CryptoVerificationException")
    }

    private fun exportPrivateSigningKeyBase64(): String {
        val output = ByteArrayOutputStream()
        CleartextKeysetHandle.write(
            KeysetHandle.generateNew(SignatureKeyTemplates.ED25519),
            JsonKeysetWriter.withOutputStream(output),
        )
        return Base64.getEncoder().encodeToString(output.toByteArray())
    }

    @Before
    fun setUp() {
        HybridConfig.register()
        SignatureConfig.register()
    }

    @Test
    fun signedMessage_betweenIndependentDevices_decryptsAfterKeyExchange() =
        runTest {
            val alice = TestDevice("alice")
            val bob = TestDevice("bob")
            alice.learnPeer(bob)
            bob.learnPeer(alice)

            val plaintext = "authenticated hello".toByteArray()
            val result = alice.cipher.encryptFor(bob.id, alice.id, testMessageId, plaintext)
            assertTrue(result is EncryptResult.Success)

            assertNotNull(bob.store.getSigningKeyIfKnown(alice.id))
            assertTrue(
                plaintext.contentEquals(bob.cipher.decrypt((result as EncryptResult.Success).ciphertext, alice.id, bob.id, testMessageId)),
            )
        }

    @Test
    fun forgedMessage_claimingAnotherSender_isRejected() =
        runTest {
            val alice = TestDevice("alice")
            val bob = TestDevice("bob")
            val attacker = TestDevice("attacker")
            bob.learnPeer(alice)
            // The attacker only needs the recipient's public key, which is not secret.
            attacker.store.store(bob.id, bob.publicKey)

            val forged = attacker.cipher.encryptFor(bob.id, alice.id, testMessageId, "pretending to be alice".toByteArray())
            assertTrue(forged is EncryptResult.Success)

            val error =
                expectVerificationException {
                    bob.cipher.decrypt((forged as EncryptResult.Success).ciphertext, alice.id, bob.id, testMessageId)
                }
            assertEquals("Signature verification failed for sender alice", error.message)
        }

    @Test
    fun tamperedSignature_isRejectedBeforeDecryption() =
        runTest {
            val alice = TestDevice("alice")
            val bob = TestDevice("bob")
            alice.learnPeer(bob)
            bob.learnPeer(alice)
            val framed =
                (alice.cipher.encryptFor(bob.id, alice.id, testMessageId, "hello".toByteArray()) as EncryptResult.Success).ciphertext

            val signatureLength = ByteBuffer.wrap(framed, 17, 4).int
            val tampered = framed.copyOf()
            tampered[21 + signatureLength / 2] = (tampered[21 + signatureLength / 2].toInt() xor 0xFF).toByte()

            val error = expectVerificationException { bob.cipher.decrypt(tampered, alice.id, bob.id, testMessageId) }
            assertEquals("Signature verification failed for sender alice", error.message)
        }

    @Test
    fun tamperedCiphertext_isRejectedBySignature() =
        runTest {
            val alice = TestDevice("alice")
            val bob = TestDevice("bob")
            alice.learnPeer(bob)
            bob.learnPeer(alice)
            val framed =
                (alice.cipher.encryptFor(bob.id, alice.id, testMessageId, "authenticated".toByteArray()) as EncryptResult.Success)
                    .ciphertext

            val tampered = framed.copyOf()
            tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0xFF).toByte()

            val error = expectVerificationException { bob.cipher.decrypt(tampered, alice.id, bob.id, testMessageId) }
            assertEquals("Signature verification failed for sender alice", error.message)
        }

    @Test
    fun missingVerificationKey_isRejected() =
        runTest {
            val alice = TestDevice("alice")
            val bob = TestDevice("bob")
            alice.store.store(bob.id, bob.publicKey)
            // Bob has Alice's encryption key only; no verification key was exchanged.
            bob.store.store(alice.id, alice.publicKey)
            val framed =
                (
                    alice.cipher.encryptFor(bob.id, alice.id, testMessageId, "unsigned from bob's view".toByteArray())
                        as EncryptResult.Success
                ).ciphertext

            val error = expectVerificationException { bob.cipher.decrypt(framed, alice.id, bob.id, testMessageId) }
            assertEquals("No verification key pinned for sender alice", error.message)
        }

    @Test
    fun storeSigningKey_pinsFirstKey_rejectsDifferingKeyAndKeepsOriginal() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 100L)
        val first = TestDevice("first").signingPublicKey
        val second = TestDevice("second").signingPublicKey

        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey("peer", first))
        val pinned = store.getSigningKeyIfKnown("peer")
        assertNotNull(pinned)
        assertEquals(PeerKeyStoreResult.AlreadyPinned, store.storeSigningKey("peer", first))
        assertEquals(PeerKeyStoreResult.Conflict, store.storeSigningKey("peer", second))
        assertSame(pinned, store.getSigningKeyIfKnown("peer"))
    }

    @Test
    fun storeSigningKey_rejectsPrivateKeysetAndMalformedInput() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 100L)

        assertEquals(PeerKeyStoreResult.Invalid, store.storeSigningKey("private", exportPrivateSigningKeyBase64()))
        assertNull(store.getSigningKeyIfKnown("private"))
        assertEquals(PeerKeyStoreResult.Invalid, store.storeSigningKey("malformed", "not-a-keyset"))
        assertNull(store.getSigningKeyIfKnown("malformed"))
    }

    @Test
    fun markPeerAsUnsupported_clearsSigningKeyWhenNoEncryptionKeyIsPinned() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 100L)
        val signingKey = TestDevice("signer").signingPublicKey

        store.storeSigningKey("signing_only", signingKey)
        assertNotNull(store.getSigningKeyIfKnown("signing_only"))
        store.markPeerAsUnsupported("signing_only")
        assertNull(store.getSigningKeyIfKnown("signing_only"))
    }
}
