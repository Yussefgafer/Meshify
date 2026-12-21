package com.p2p.meshify.core.crypto

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Two devices with independent identities exchange only their exported
 * Base64 public keys, then encrypt and decrypt through the signed cipher.
 */
class TwoDeviceCryptoHandshakeTest {
    @Before
    fun setUp() {
        TinkRegistration.register()
    }

    @Test
    fun handshakeExchange_enablesRealCrossDeviceEncryptionBothWays() =
        runTest {
            val alice = CryptoTestDevice("alice-id")
            val bob = CryptoTestDevice("bob-id")

            assertNotEquals(
                "The simulated devices must not share a keyset, or this test proves nothing",
                alice.publicKey,
                bob.publicKey,
            )

            // Exactly what the transports do with a handshake: store the peer's
            // public key under the transport peer id.
            bob.store.store(alice.id, alice.publicKey)
            bob.store.storeSigningKey(alice.id, alice.signingPublicKey)
            alice.store.store(bob.id, bob.publicKey)
            alice.store.storeSigningKey(bob.id, bob.signingPublicKey)

            val aliceText = "hello from alice".toByteArray()
            val aliceResult = alice.cipher.encryptFor(bob.id, alice.id, "alice-to-bob", aliceText)
            assertTrue(aliceResult is EncryptResult.Success)
            assertArrayEquals(
                aliceText,
                bob.cipher.decrypt((aliceResult as EncryptResult.Success).ciphertext, alice.id, bob.id, "alice-to-bob"),
            )

            val bobText = "hello from bob".toByteArray()
            val bobResult = bob.cipher.encryptFor(alice.id, bob.id, "bob-to-alice", bobText)
            assertTrue(bobResult is EncryptResult.Success)
            assertArrayEquals(
                bobText,
                alice.cipher.decrypt((bobResult as EncryptResult.Success).ciphertext, bob.id, alice.id, "bob-to-alice"),
            )
        }

    @Test
    fun missingPeerKey_failsClosedInsteadOfSendingPlaintext() =
        runTest {
            val alice = CryptoTestDevice("alice-id")

            val result = alice.cipher.encryptFor("peer-without-key", alice.id, "unsent-message", "secret".toByteArray())

            assertSame(EncryptResult.PublicKeyUnavailable, result)
        }

    @Test
    fun keyReceivedAfterTheSendStarted_unblocksEncryption() =
        runTest {
            val alice = CryptoTestDevice("alice-id")
            val bob = CryptoTestDevice("bob-id")
            bob.store.storeSigningKey(alice.id, alice.signingPublicKey)

            coroutineScope {
                val pending = async { alice.cipher.encryptFor(bob.id, alice.id, "late-key-message", "late key".toByteArray()) }
                delay(50)
                alice.store.store(bob.id, bob.publicKey)
                alice.store.storeSigningKey(bob.id, bob.signingPublicKey)

                val result = pending.await()
                assertTrue(result is EncryptResult.Success)
                assertArrayEquals(
                    "late key".toByteArray(),
                    bob.cipher.decrypt((result as EncryptResult.Success).ciphertext, alice.id, bob.id, "late-key-message"),
                )
            }
        }

    @Test
    fun importedExportedKeys_enableSignedCrossDeviceRoundTrip() =
        runTest {
            val sender = CryptoTestDevice("sender-id")
            val recipient = CryptoTestDevice("recipient-id")

            // Start only from the serialized Base64 exports, as received over
            // a handshake, and import them into fresh peer stores.
            val recipientEncryptionKeyBase64 = recipient.identity.publicKeyBase64
            val recipientSigningKeyBase64 = recipient.identity.signingPublicKeyBase64
            val senderEncryptionKeyBase64 = sender.identity.publicKeyBase64
            val senderSigningKeyBase64 = sender.identity.signingPublicKeyBase64

            val senderStore = PeerPublicKeyStore(defaultWaitTimeoutMs = 100L)
            assertEquals(PeerKeyStoreResult.Stored, senderStore.store(recipient.id, recipientEncryptionKeyBase64))
            assertEquals(PeerKeyStoreResult.Stored, senderStore.storeSigningKey(recipient.id, recipientSigningKeyBase64))
            val senderCipher = TinkMessageCipher(sender.identity, senderStore)

            val recipientStore = PeerPublicKeyStore(defaultWaitTimeoutMs = 100L)
            assertEquals(PeerKeyStoreResult.Stored, recipientStore.store(sender.id, senderEncryptionKeyBase64))
            assertEquals(PeerKeyStoreResult.Stored, recipientStore.storeSigningKey(sender.id, senderSigningKeyBase64))
            val recipientCipher = TinkMessageCipher(recipient.identity, recipientStore)

            val plaintext = "signed with the imported key".toByteArray()
            val result = senderCipher.encryptFor(recipient.id, sender.id, "imported-key-message", plaintext)
            assertTrue(result is EncryptResult.Success)
            assertArrayEquals(
                plaintext,
                recipientCipher.decrypt((result as EncryptResult.Success).ciphertext, sender.id, recipient.id, "imported-key-message"),
            )
        }
}
