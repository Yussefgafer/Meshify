package com.p2p.meshify.core.crypto

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Sender authentication: a signing key pins alongside the encryption key and
 * every framed message is verified against the sender's pinned key before the
 * hybrid ciphertext is decrypted. A third device with the recipient's public
 * key cannot impersonate another sender.
 */
class SenderAuthenticationTest {
    private val testMessageId = "auth-test-message"

    private fun expectVerificationException(block: () -> Unit): CryptoVerificationException {
        try {
            block()
        } catch (e: CryptoVerificationException) {
            return e
        }
        throw AssertionError("Expected CryptoVerificationException")
    }

    @Before
    fun setUp() {
        TinkRegistration.register()
    }

    @Test
    fun signedMessage_betweenIndependentDevices_decryptsAfterKeyExchange() =
        runTest {
            val alice = CryptoTestDevice("alice")
            val bob = CryptoTestDevice("bob")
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
            val alice = CryptoTestDevice("alice")
            val bob = CryptoTestDevice("bob")
            val attacker = CryptoTestDevice("attacker")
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
            val alice = CryptoTestDevice("alice")
            val bob = CryptoTestDevice("bob")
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
            val alice = CryptoTestDevice("alice")
            val bob = CryptoTestDevice("bob")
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
            val alice = CryptoTestDevice("alice")
            val bob = CryptoTestDevice("bob")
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
        val first = CryptoTestDevice("first").signingPublicKey
        val second = CryptoTestDevice("second").signingPublicKey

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

        assertEquals(PeerKeyStoreResult.Invalid, store.storeSigningKey("private", generatePrivateSigningKeyBase64()))
        assertNull(store.getSigningKeyIfKnown("private"))
        assertEquals(PeerKeyStoreResult.Invalid, store.storeSigningKey("malformed", "not-a-keyset"))
        assertNull(store.getSigningKeyIfKnown("malformed"))
    }

    @Test
    fun markPeerAsUnsupported_clearsSigningKeyWhenNoEncryptionKeyIsPinned() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 100L)
        val signingKey = CryptoTestDevice("signer").signingPublicKey

        store.storeSigningKey("signing_only", signingKey)
        assertNotNull(store.getSigningKeyIfKnown("signing_only"))
        store.markPeerAsUnsupported("signing_only")
        assertNull(store.getSigningKeyIfKnown("signing_only"))
    }
}
