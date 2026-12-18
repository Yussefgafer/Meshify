package com.p2p.meshify.core.crypto

import android.content.Context
import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.hybrid.HybridKeyTemplates
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID

class DeviceKeysetManagerTest {
    private lateinit var manager: DeviceKeysetManager
    private lateinit var testDir: File

    @Before
    fun setUp() {
        HybridConfig.register()
        testDir =
            File.createTempFile("meshify_crypto_", "_${UUID.randomUUID()}").apply {
                deleteOnExit()
                delete()
            }
        val context = mockk<Context>(relaxed = true)
        every { context.getFilesDir() } returns testDir
        manager = DeviceKeysetManager(context, KeysetSource.IN_MEMORY)
    }

    @Test
    fun getPublicKeyBase64_returnsNonEmptyString() {
        val publicKey = manager.getPublicKeyBase64()
        assertTrue("Public key should not be empty", publicKey.isNotEmpty())
    }

    @Test
    fun getPrivateKeysetHandle_returnsNonNull() {
        val handle = manager.getPrivateKeysetHandle()
        assertNotNull(handle)
    }

    @Test
    fun publicAndPrivateHandlesAreConsistent() {
        val privateKeyHandle = manager.getPrivateKeysetHandle()
        val publicKeyHandle = manager.getPublicKeysetHandle()

        val plaintext = "hello meshify".toByteArray()
        val encrypted =
            publicKeyHandle
                .getPrimitive(com.google.crypto.tink.HybridEncrypt::class.java)
                .encrypt(plaintext, ByteArray(0))

        val decrypted =
            privateKeyHandle
                .getPrimitive(com.google.crypto.tink.HybridDecrypt::class.java)
                .decrypt(encrypted, ByteArray(0))

        assertEquals(String(plaintext), String(decrypted))
    }

    @Test
    fun publicAndPrivateHandlesAreDifferent() {
        val privateKeyHandle = manager.getPrivateKeysetHandle()
        val publicKeyHandle = manager.getPublicKeysetHandle()
        assert(privateKeyHandle !== publicKeyHandle)
    }
}

class PeerPublicKeyStoreTest {
    private lateinit var store: PeerPublicKeyStore

    @Before
    fun setUp() {
        HybridConfig.register()
        store = PeerPublicKeyStore(defaultWaitTimeoutMs = 100L)
    }

    @Test
    fun storeAndGetIfKnown_returnsPublicKey() {
        val peerId = "peer1"
        val publicKey = generatePublicKeyset()
        val publicKeyBase64 = exportKeyBase64(publicKey)

        store.store(peerId, publicKeyBase64)

        val retrieved = store.getIfKnown(peerId)
        assertNotNull(retrieved)
    }

    @Test
    fun awaitKey_returnsNullForUnknownPeer() =
        runTest {
            val result = store.awaitKey("unknown_peer")
            assertNull(result)
        }

    @Test
    fun awaitKey_returnsImmediatelyWhenKeyKnown() =
        runTest {
            val peerId = "peer1"
            val publicKey = generatePublicKeyset()
            val publicKeyBase64 = exportKeyBase64(publicKey)

            store.store(peerId, publicKeyBase64)

            val result = store.awaitKey(peerId)
            assertNotNull(result)
        }

    @Test
    fun awaitKey_completesWhenKeyArrivesDuringWait() =
        runTest {
            val peerId = "peer2"

            coroutineScope {
                val deferredResult = async { store.awaitKey(peerId) }
                delay(50)

                val publicKey = generatePublicKeyset()
                store.store(peerId, exportKeyBase64(publicKey))

                val result = deferredResult.await()
                assertNotNull(result)
            }
        }

    @Test
    fun markPeerAsUnsupported_preventsEncryption() =
        runTest {
            val peerId = "unsupported_peer"
            store.markPeerAsUnsupported(peerId)

            assertTrue(store.isKnownUnsupported(peerId))
            assertNull(store.awaitKey(peerId))
        }

    @Test
    fun getIfKnown_returnsNullForUnknownPeer() {
        val result = store.getIfKnown("unknown")
        assertNull(result)
    }

    @Test
    fun store_differentKeysForDifferentPeers_keepsBothAvailable() {
        val firstPeer = "peer1"
        val secondPeer = "peer2"
        store.store(firstPeer, exportKeyBase64(generatePublicKeyset()))
        store.store(secondPeer, exportKeyBase64(generatePublicKeyset()))

        assertNotNull(store.getIfKnown(firstPeer))
        assertNotNull(store.getIfKnown(secondPeer))
        assertNotEquals(store.getIfKnown(firstPeer), store.getIfKnown(secondPeer))
    }

    @Test
    fun store_differentKeyForSamePeer_isRejected() {
        val peerId = "same_peer"
        val first = exportKeyBase64(generatePublicKeyset())
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, first))
        val firstHandle = store.getIfKnown(peerId)
        assertNotNull(firstHandle)

        assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, exportKeyBase64(generatePublicKeyset())))
        assertSame(firstHandle, store.getIfKnown(peerId))
        assertEquals(first, exportKeyBase64(store.getIfKnown(peerId)!!))
    }

    @Test
    fun awaitKey_timeouts_whenKeyNeverArrives() =
        runTest {
            val storeWithTimeout = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)
            val result = storeWithTimeout.awaitKey("never_arrives")
            assertNull(result)
        }

    @Test
    fun concurrent_storeAndMarkUnsupported_consistentState() =
        runTest {
            val peerId = "race_peer"
            val publicKey = generatePublicKeyset()
            val publicKeyBase64 = exportKeyBase64(publicKey)
            val ready = kotlinx.coroutines.CompletableDeferred<Unit>()

            coroutineScope {
                val markJob =
                    launch {
                        ready.await()
                        store.markPeerAsUnsupported(peerId)
                    }

                val storeJob =
                    launch {
                        ready.await()
                        store.store(peerId, publicKeyBase64)
                    }

                ready.complete(Unit)
                markJob.join()
                storeJob.join()
            }

            val keyExists = store.getIfKnown(peerId) != null
            val unsupported = store.isKnownUnsupported(peerId)
            assertTrue(
                "State must be consistent: either key is stored or peer is unsupported, not both",
                keyExists || unsupported,
            )
            assertFalse(
                "Key and unsupported flag must not both be true",
                keyExists && unsupported,
            )
        }

    private fun generatePublicKeyset(): com.google.crypto.tink.KeysetHandle =
        com.google.crypto.tink.KeysetHandle
            .generateNew(
                com.google.crypto.tink.hybrid.HybridKeyTemplates.ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM,
            ).publicKeysetHandle

    private fun exportKeyBase64(handle: com.google.crypto.tink.KeysetHandle): String {
        val os = java.io.ByteArrayOutputStream()
        CleartextKeysetHandle.write(handle, JsonKeysetWriter.withOutputStream(os))
        val bytes = os.toByteArray()
        return java.util.Base64
            .getEncoder()
            .encodeToString(bytes)
    }
}

class TinkMessageCipherTest {
    private lateinit var cipher: TinkMessageCipher
    private lateinit var localKeysetManager: DeviceKeysetManager
    private lateinit var store: PeerPublicKeyStore
    private lateinit var testDir: File
    private val testPeerId = "test_peer"
    private val testMessageId = "crypto-test-message"

    @Before
    fun setUp() {
        HybridConfig.register()
        testDir =
            File.createTempFile("meshify_crypto_", "_${UUID.randomUUID()}").apply {
                deleteOnExit()
                delete()
            }
        val context = mockk<Context>(relaxed = true)
        every { context.getFilesDir() } returns testDir
        localKeysetManager = DeviceKeysetManager(context, KeysetSource.IN_MEMORY)
        val publicKeyBase64 = localKeysetManager.getPublicKeyBase64()
        val signingPublicKeyBase64 = localKeysetManager.getSigningPublicKeyBase64()
        store = PeerPublicKeyStore(defaultWaitTimeoutMs = 100L)
        store.store(testPeerId, publicKeyBase64)
        store.storeSigningKey(testPeerId, signingPublicKeyBase64)
        cipher = TinkMessageCipher(localKeysetManager, store)
    }

    @Test
    fun encryptAndDecrypt_roundtrip() =
        runTest {
            val peerId = testPeerId
            val plaintext = "Hello Meshify!".toByteArray()
            val result = cipher.encryptFor(peerId, peerId, testMessageId, plaintext)

            assertTrue(result is EncryptResult.Success)
            val ciphertext = (result as EncryptResult.Success).ciphertext
            val decrypted = cipher.decrypt(ciphertext, peerId, peerId, testMessageId)

            assertTrue(plaintext.contentEquals(decrypted))
        }

    @Test
    fun encryptFor_unsupportedPeer_returnsDoesNotSupportEncryption() =
        runTest {
            val peerId = "unsupported"
            store.markPeerAsUnsupported(peerId)

            val result = cipher.encryptFor(peerId, peerId, testMessageId, "test".toByteArray())
            assertSame(EncryptResult.PeerDoesNotSupportEncryption, result)
        }

    @Test
    fun encryptFor_unknownPeer_returnsPublicKeyUnavailable() =
        runTest {
            val result = cipher.encryptFor("unknown_peer", "sender", testMessageId, "test".toByteArray())
            assertSame(EncryptResult.PublicKeyUnavailable, result)
        }

    @Test
    fun decrypt_unsignedHybridCiphertext_isRejectedBeforeDecryption() {
        // A raw hybrid ciphertext has no signature frame, so it must be
        // rejected as a verification failure rather than reaching decryption.
        val otherKeyset = generateKeyset()
        val encrypted =
            otherKeyset.publicKeysetHandle
                .getPrimitive(com.google.crypto.tink.HybridEncrypt::class.java)
                .encrypt("test".toByteArray(), ByteArray(0))

        assertThrows(CryptoVerificationException::class.java) {
            cipher.decrypt(encrypted, testPeerId, testPeerId, testMessageId)
        }
    }

    @Test
    fun encryptAndDecrypt_withEmptyMessage() =
        runTest {
            val peerId = testPeerId
            val plaintext = ByteArray(0)
            val result = cipher.encryptFor(peerId, peerId, testMessageId, plaintext)

            assertTrue(result is EncryptResult.Success)
            val ciphertext = (result as EncryptResult.Success).ciphertext
            val decrypted = cipher.decrypt(ciphertext, peerId, peerId, testMessageId)

            assertTrue(plaintext.contentEquals(decrypted))
        }

    @Test
    fun encryptAndDecrypt_withLongMessage() =
        runTest {
            val peerId = testPeerId
            val plaintext = "A".repeat(10000).toByteArray()
            val result = cipher.encryptFor(peerId, peerId, testMessageId, plaintext)

            assertTrue(result is EncryptResult.Success)
            val ciphertext = (result as EncryptResult.Success).ciphertext
            val decrypted = cipher.decrypt(ciphertext, peerId, peerId, testMessageId)

            assertTrue(plaintext.contentEquals(decrypted))
        }

    private fun generateKeyset(): com.google.crypto.tink.KeysetHandle =
        com.google.crypto.tink.KeysetHandle.generateNew(
            com.google.crypto.tink.hybrid.HybridKeyTemplates.ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM,
        )

    private fun exportKeyBase64(handle: com.google.crypto.tink.KeysetHandle): String {
        val os = java.io.ByteArrayOutputStream()
        CleartextKeysetHandle.write(handle, JsonKeysetWriter.withOutputStream(os))
        val bytes = os.toByteArray()
        return java.util.Base64
            .getEncoder()
            .encodeToString(bytes)
    }
}

/**
 * Regression: the roundtrip tests above store the LOCAL device's own public key
 * as the peer key, so encryption and decryption always run against one keyset
 * and a cross-device failure is invisible. These tests simulate two real
 * devices with independent keysets exchanging keys exactly like a handshake.
 */
class TwoDeviceCryptoHandshakeTest {
    private class TestDevice(
        val deviceId: String,
    ) {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 100L)
        val keysetManager: DeviceKeysetManager
        val cipher: TinkMessageCipher

        init {
            val dir =
                File.createTempFile("meshify_device_${deviceId}_", "_${UUID.randomUUID()}").apply {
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
    }

    @Before
    fun setUp() {
        HybridConfig.register()
    }

    @Test
    fun handshakeExchange_enablesRealCrossDeviceEncryptionBothWays() =
        runTest {
            val alice = TestDevice("alice-id")
            val bob = TestDevice("bob-id")

            assertNotEquals(
                "The simulated devices must not share a keyset, or this test proves nothing",
                alice.publicKey,
                bob.publicKey,
            )

            // Exactly what the transports do with a handshake: store the peer's
            // public key under the transport peer id.
            bob.store.store(alice.deviceId, alice.publicKey)
            bob.store.storeSigningKey(alice.deviceId, alice.signingPublicKey)
            alice.store.store(bob.deviceId, bob.publicKey)
            alice.store.storeSigningKey(bob.deviceId, bob.signingPublicKey)

            val aliceText = "hello from alice".toByteArray()
            val aliceResult = alice.cipher.encryptFor(bob.deviceId, alice.deviceId, "alice-to-bob", aliceText)
            assertTrue(aliceResult is EncryptResult.Success)
            assertArrayEquals(
                aliceText,
                bob.cipher.decrypt((aliceResult as EncryptResult.Success).ciphertext, alice.deviceId, bob.deviceId, "alice-to-bob"),
            )

            val bobText = "hello from bob".toByteArray()
            val bobResult = bob.cipher.encryptFor(alice.deviceId, bob.deviceId, "bob-to-alice", bobText)
            assertTrue(bobResult is EncryptResult.Success)
            assertArrayEquals(
                bobText,
                alice.cipher.decrypt((bobResult as EncryptResult.Success).ciphertext, bob.deviceId, alice.deviceId, "bob-to-alice"),
            )
        }

    @Test
    fun missingPeerKey_failsClosedInsteadOfSendingPlaintext() =
        runTest {
            val alice = TestDevice("alice-id")

            val result = alice.cipher.encryptFor("peer-without-key", alice.deviceId, "unsent-message", "secret".toByteArray())

            assertSame(EncryptResult.PublicKeyUnavailable, result)
        }

    @Test
    fun keyReceivedAfterTheSendStarted_unblocksEncryption() =
        runTest {
            val alice = TestDevice("alice-id")
            val bob = TestDevice("bob-id")
            bob.store.storeSigningKey(alice.deviceId, alice.signingPublicKey)

            coroutineScope {
                val pending = async { alice.cipher.encryptFor(bob.deviceId, alice.deviceId, "late-key-message", "late key".toByteArray()) }
                delay(50)
                alice.store.store(bob.deviceId, bob.publicKey)
                alice.store.storeSigningKey(bob.deviceId, bob.signingPublicKey)

                val result = pending.await()
                assertTrue(result is EncryptResult.Success)
                assertArrayEquals(
                    "late key".toByteArray(),
                    bob.cipher.decrypt((result as EncryptResult.Success).ciphertext, alice.deviceId, bob.deviceId, "late-key-message"),
                )
            }
        }
}
