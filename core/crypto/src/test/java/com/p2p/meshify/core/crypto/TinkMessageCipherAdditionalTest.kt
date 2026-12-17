package com.p2p.meshify.core.crypto

import android.content.Context
import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.JsonKeysetReader
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.PublicKeySign
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.hybrid.HybridKeyTemplates
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

class TinkMessageCipherAdditionalTest {
    private lateinit var deviceManager: DeviceKeysetManager
    private lateinit var store: PeerPublicKeyStore
    private lateinit var cipher: TinkMessageCipher
    private lateinit var testDir: File
    private val testMessageId = "test-message-1"
    private val domainBytes = "meshify-message-v1".toByteArray(Charsets.UTF_8)

    @Before
    fun setUp() {
        HybridConfig.register()
        testDir =
            File.createTempFile("meshify_tink_add_", "_${UUID.randomUUID()}").apply {
                deleteOnExit()
                delete()
            }
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.getFilesDir() } returns testDir
        deviceManager = DeviceKeysetManager(ctx, KeysetSource.IN_MEMORY)
        store = PeerPublicKeyStore(defaultWaitTimeoutMs = 300L)
        cipher = TinkMessageCipher(deviceManager, store)
    }

    private fun generateKeyset(): KeysetHandle = KeysetHandle.generateNew(HybridKeyTemplates.ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM)

    private fun exportPublicBase64(handle: KeysetHandle): String {
        val os = ByteArrayOutputStream()
        CleartextKeysetHandle.write(handle.publicKeysetHandle, JsonKeysetWriter.withOutputStream(os))
        return Base64.getEncoder().encodeToString(os.toByteArray())
    }

    /**
     * Independently encodes the wire context so tests can prove each field is
     * bound without relying on the cipher's private helper.
     */
    private fun contextBytesForTest(
        senderId: String,
        recipientId: String,
        messageId: String,
        version: Int = 1,
    ): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        return ByteBuffer
            .allocate(4 + 32 * 3)
            .putInt(version)
            .put(digest.digest(senderId.toByteArray(Charsets.UTF_8)))
            .put(digest.digest(recipientId.toByteArray(Charsets.UTF_8)))
            .put(digest.digest(messageId.toByteArray(Charsets.UTF_8)))
            .array()
    }

    /** Builds a fully signed frame over a chosen context, for version-binding tests. */
    private fun signedFrameWithContext(
        plaintext: ByteArray,
        context: ByteArray,
    ): ByteArray {
        val hybridCiphertext =
            deviceManager
                .getPublicKeysetHandle()
                .getPrimitive(HybridEncrypt::class.java)
                .encrypt(plaintext, context)
        val nonce = ByteArray(16) { it.toByte() }
        val signature =
            deviceManager
                .getSigningPrivateKeysetHandle()
                .getPrimitive(PublicKeySign::class.java)
                .sign(domainBytes + context + nonce + hybridCiphertext)
        return ByteBuffer
            .allocate(1 + nonce.size + 4 + signature.size + hybridCiphertext.size)
            .put(1)
            .put(nonce)
            .putInt(signature.size)
            .put(signature)
            .put(hybridCiphertext)
            .array()
    }

    /** Self-encrypt setup: our own device is the peer, so its signing key is pinned too. */
    private fun setupSelfPeer(peerId: String) {
        store.store(peerId, deviceManager.getPublicKeyBase64())
        store.storeSigningKey(peerId, deviceManager.getSigningPublicKeyBase64())
    }

    /** Strips the [version][nonce][signature length][signature] prefix from a framed message. */
    private fun innerCiphertext(framed: ByteArray): ByteArray {
        assertEquals(1.toByte(), framed[0])
        val signatureLength = ByteBuffer.wrap(framed, 17, 4).int
        return framed.copyOfRange(21 + signatureLength, framed.size)
    }

    /**
     * Builds a validly framed message signed by our device but encrypted for a
     * different recipient. Our store knows our signing key, so verification
     * succeeds and the later decryption fails with the recipient key mismatch.
     */
    private suspend fun framedForRecipient(
        peerId: String,
        recipientPublicKeyBase64: String,
        plaintext: ByteArray,
    ): ByteArray {
        setupSelfPeer(peerId)
        val recipientStore = PeerPublicKeyStore(defaultWaitTimeoutMs = 300L)
        recipientStore.store(peerId, recipientPublicKeyBase64)
        val sender = TinkMessageCipher(deviceManager, recipientStore)
        return (sender.encryptFor(peerId, peerId, testMessageId, plaintext) as EncryptResult.Success).ciphertext
    }

    @Test
    fun getPublicKeyBase64_delegatesToDeviceManager() {
        val fromCipher = cipher.getPublicKeyBase64()
        val fromManager = deviceManager.getPublicKeyBase64()
        assertEquals(fromManager, fromCipher)
        assertTrue(fromCipher.isNotEmpty())
        val decoded = Base64.getDecoder().decode(fromCipher)
        val handle = CleartextKeysetHandle.read(JsonKeysetReader.withBytes(decoded))
        assertNotNull(handle)
    }

    @Test
    fun getPublicKeyBase64_isStableAcrossCalls() {
        val first = cipher.getPublicKeyBase64()
        val second = cipher.getPublicKeyBase64()
        assertEquals(first, second)
    }

    @Test
    fun encryptFor_unsupportedPeer_returnsImmediatelyWithoutAwait() =
        runTest {
            val peerId = "unsupported_immediate"
            store.markPeerAsUnsupported(peerId)
            val result = cipher.encryptFor(peerId, peerId, testMessageId, "hello".toByteArray())
            assertSame(EncryptResult.PeerDoesNotSupportEncryption, result)
        }

    @Test
    fun encryptFor_becomesUnsupportedDuringAwait_returnsPeerDoesNotSupportEncryption() =
        runTest {
            val peerId = "becomes_unsupported"
            coroutineScope {
                val encryptDeferred = async { cipher.encryptFor(peerId, peerId, testMessageId, "payload".toByteArray()) }
                delay(30)
                store.markPeerAsUnsupported(peerId)
                val result = encryptDeferred.await()
                assertSame(EncryptResult.PeerDoesNotSupportEncryption, result)
            }
        }

    @Test
    fun encryptFor_unknownPeer_returnsPublicKeyUnavailable_afterTimeout() =
        runTest {
            val result = cipher.encryptFor("ghost_peer", "sender", testMessageId, "test".toByteArray())
            assertSame(EncryptResult.PublicKeyUnavailable, result)
        }

    @Test
    fun encryptFor_success_thenDecrypt_roundTrip_small() =
        runTest {
            val peerId = "roundtrip_small"
            setupSelfPeer(peerId)
            val plaintext = "Hi meshify hello world".toByteArray(Charsets.UTF_8)
            val result = cipher.encryptFor(peerId, peerId, testMessageId, plaintext)
            assertTrue(result is EncryptResult.Success)
            val ciphertext = (result as EncryptResult.Success).ciphertext
            assertFalse(ciphertext.contentEquals(plaintext))
            assertTrue(ciphertext.isNotEmpty())
            val decrypted = cipher.decrypt(ciphertext, peerId, peerId, testMessageId)
            assertTrue(plaintext.contentEquals(decrypted))
            assertEquals(String(plaintext, Charsets.UTF_8), String(decrypted, Charsets.UTF_8))
        }

    @Test
    fun encryptFor_success_roundTrip_emptyPlaintext() =
        runTest {
            val peerId = "empty_plain"
            setupSelfPeer(peerId)
            val plaintext = ByteArray(0)
            val result = cipher.encryptFor(peerId, peerId, testMessageId, plaintext)
            assertTrue(result is EncryptResult.Success)
            val decrypted = cipher.decrypt((result as EncryptResult.Success).ciphertext, peerId, peerId, testMessageId)
            assertTrue(plaintext.contentEquals(decrypted))
        }

    @Test
    fun encryptFor_success_roundTrip_binaryData() =
        runTest {
            val peerId = "binary"
            setupSelfPeer(peerId)
            val plaintext = ByteArray(256) { it.toByte() }
            val result = cipher.encryptFor(peerId, peerId, testMessageId, plaintext)
            assertTrue(result is EncryptResult.Success)
            val decrypted = cipher.decrypt((result as EncryptResult.Success).ciphertext, peerId, peerId, testMessageId)
            assertTrue(plaintext.contentEquals(decrypted))
        }

    @Test
    fun encryptFor_success_roundTrip_largeMessage() =
        runTest {
            val peerId = "large"
            setupSelfPeer(peerId)
            val plaintext = ByteArray(8000) { (it % 256).toByte() }
            val result = cipher.encryptFor(peerId, peerId, testMessageId, plaintext)
            assertTrue(result is EncryptResult.Success)
            val decrypted = cipher.decrypt((result as EncryptResult.Success).ciphertext, peerId, peerId, testMessageId)
            assertTrue(plaintext.contentEquals(decrypted))
        }

    @Test
    fun encryptFor_success_eachEncryptionProducesDifferentCiphertext_dueToRandomness() =
        runTest {
            val peerId = "randomness"
            setupSelfPeer(peerId)
            val plaintext = "same plaintext".toByteArray()
            val r1 = cipher.encryptFor(peerId, peerId, testMessageId, plaintext) as EncryptResult.Success
            val r2 = cipher.encryptFor(peerId, peerId, testMessageId, plaintext) as EncryptResult.Success
            assertFalse(r1.ciphertext.contentEquals(r2.ciphertext))
            assertTrue(plaintext.contentEquals(cipher.decrypt(r1.ciphertext, peerId, peerId, testMessageId)))
            assertTrue(plaintext.contentEquals(cipher.decrypt(r2.ciphertext, peerId, peerId, testMessageId)))
        }

    @Test
    fun encryptFor_withDifferentPeerKeys_eachDecryptRequiresOwnPrivateKey() =
        runTest {
            val peerA = "peerA"
            val peerB = "peerB"
            val keysetA = generateKeyset()
            val keysetB = generateKeyset()
            store.store(peerA, exportPublicBase64(keysetA))
            store.store(peerB, exportPublicBase64(keysetB))
            val plainA = "message for A".toByteArray()
            val plainB = "message for B".toByteArray()
            val resA = cipher.encryptFor(peerA, peerA, testMessageId, plainA) as EncryptResult.Success
            val resB = cipher.encryptFor(peerB, peerB, testMessageId, plainB) as EncryptResult.Success
            assertFalse(resA.ciphertext.contentEquals(resB.ciphertext))
            val contextA = contextBytesForTest(peerA, peerA, testMessageId)
            val contextB = contextBytesForTest(peerB, peerB, testMessageId)
            val decA =
                keysetA
                    .getPrimitive(com.google.crypto.tink.HybridDecrypt::class.java)
                    .decrypt(innerCiphertext(resA.ciphertext), contextA)
            assertTrue(plainA.contentEquals(decA))
            val decB =
                keysetB
                    .getPrimitive(com.google.crypto.tink.HybridDecrypt::class.java)
                    .decrypt(innerCiphertext(resB.ciphertext), contextB)
            assertTrue(plainB.contentEquals(decB))
            try {
                keysetB
                    .getPrimitive(com.google.crypto.tink.HybridDecrypt::class.java)
                    .decrypt(innerCiphertext(resA.ciphertext), contextA)
                assertTrue("Cross-decrypt should have thrown", false)
            } catch (_: Exception) {
            }
        }

    @Test
    fun decrypt_withWrongRecipientKey_throwsCryptoDecryptionException() =
        runTest {
            val peerId = "wrong_recipient"
            val other = generateKeyset()
            val ciphertext = framedForRecipient(peerId, exportPublicBase64(other), "secret".toByteArray())
            try {
                cipher.decrypt(ciphertext, peerId, peerId, testMessageId)
                assertTrue("Should have thrown CryptoDecryptionException", false)
            } catch (e: CryptoDecryptionException) {
                assertEquals("Failed to decrypt message", e.message)
                assertNotNull(e.cause)
            }
        }

    @Test
    fun decrypt_withRandomBytes_throwsCryptoVerificationException() {
        val garbage = ByteArray(32) { (it * 7).toByte() }
        try {
            cipher.decrypt(garbage, "unknown", "unknown", testMessageId)
            assertTrue("Should have thrown", false)
        } catch (e: CryptoVerificationException) {
            assertEquals("Malformed signed message frame", e.message)
        }
    }

    @Test
    fun decrypt_withEmptyCiphertext_throwsCryptoVerificationException() {
        try {
            cipher.decrypt(ByteArray(0), "unknown", "unknown", testMessageId)
            assertTrue("Should have thrown", false)
        } catch (e: CryptoVerificationException) {
            assertEquals("Malformed signed message frame", e.message)
        }
    }

    @Test
    fun decrypt_withTruncatedCiphertext_throwsCryptoVerificationException() =
        runTest {
            val peerId = "trunc"
            setupSelfPeer(peerId)
            val result = cipher.encryptFor(peerId, peerId, testMessageId, "truncate me".toByteArray()) as EncryptResult.Success
            val truncated = result.ciphertext.copyOf(result.ciphertext.size / 2)
            try {
                cipher.decrypt(truncated, peerId, peerId, testMessageId)
                assertTrue("Should have thrown on truncated ciphertext", false)
            } catch (e: CryptoVerificationException) {
                assertNotNull(e.message)
            }
        }

    @Test
    fun decrypt_withModifiedCiphertext_throwsCryptoVerificationException() =
        runTest {
            val peerId = "modified"
            setupSelfPeer(peerId)
            val result = cipher.encryptFor(peerId, peerId, testMessageId, "modify me".toByteArray()) as EncryptResult.Success
            val modified = result.ciphertext.copyOf()
            modified[modified.size - 1] = (modified[modified.size - 1].toInt() xor 0xFF).toByte()
            modified[modified.size / 2] = (modified[modified.size / 2].toInt() xor 0xAA).toByte()
            try {
                cipher.decrypt(modified, peerId, peerId, testMessageId)
                assertTrue("Should have thrown on tampered ciphertext", false)
            } catch (e: CryptoVerificationException) {
                assertNotNull(e.message)
            }
        }

    @Test
    fun decrypt_tamperedFrameVersion_throwsVerificationException() =
        runTest {
            val peerId = "type_check"
            setupSelfPeer(peerId)
            val ct = (cipher.encryptFor(peerId, peerId, testMessageId, "x".toByteArray()) as EncryptResult.Success).ciphertext
            val tampered = ct.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }

            val caught =
                assertThrows(CryptoVerificationException::class.java) {
                    cipher.decrypt(tampered, peerId, peerId, testMessageId)
                }
            assertNotNull(caught.message)
        }

    @Test
    fun decrypt_withWrongPrivateKey_roundtripIsConsistent() =
        runTest {
            val peerId = "wrong_private_key"
            val victim = generateKeyset()
            val ciphertext = framedForRecipient(peerId, exportPublicBase64(victim), "victim".toByteArray())
            try {
                cipher.decrypt(ciphertext, peerId, peerId, testMessageId)
                assertTrue("Decrypting with the wrong private key should throw", false)
            } catch (e: CryptoDecryptionException) {
                assertEquals("Failed to decrypt message", e.message)
                assertNotNull(e.cause)
            }
        }

    @Test
    fun encrypt_bindsContext_directHybridDecryptRequiresMatchingContext() =
        runTest {
            val peerId = "context_test"
            setupSelfPeer(peerId)
            val plaintext = "context".toByteArray()
            val framed = (cipher.encryptFor(peerId, peerId, testMessageId, plaintext) as EncryptResult.Success).ciphertext
            val hybrid = innerCiphertext(framed)
            val dec =
                deviceManager
                    .getPrivateKeysetHandle()
                    .getPrimitive(com.google.crypto.tink.HybridDecrypt::class.java)

            assertThrows(Exception::class.java) { dec.decrypt(hybrid, ByteArray(0)) }
            val correctContext = contextBytesForTest(peerId, peerId, testMessageId)
            assertTrue(plaintext.contentEquals(dec.decrypt(hybrid, correctContext)))
            assertTrue(plaintext.contentEquals(cipher.decrypt(framed, peerId, peerId, testMessageId)))
        }

    @Test
    fun decrypt_wrongMessageId_failsSignatureVerification() =
        runTest {
            val peerId = "wrong_message_id"
            setupSelfPeer(peerId)
            val framed = (cipher.encryptFor(peerId, peerId, testMessageId, "secret".toByteArray()) as EncryptResult.Success).ciphertext

            assertThrows(CryptoVerificationException::class.java) {
                cipher.decrypt(framed, peerId, peerId, "different-message-id")
            }
        }

    @Test
    fun decrypt_wrongRecipientId_failsSignatureVerification() =
        runTest {
            val peerId = "wrong_recipient_id"
            setupSelfPeer(peerId)
            val framed = (cipher.encryptFor(peerId, peerId, testMessageId, "secret".toByteArray()) as EncryptResult.Success).ciphertext

            assertThrows(CryptoVerificationException::class.java) {
                cipher.decrypt(framed, peerId, "another-recipient", testMessageId)
            }
        }

    @Test
    fun decrypt_wrongSenderIdWithSameSigningKey_failsSignatureVerification() =
        runTest {
            val originalSender = "alice"
            val otherSender = "bob"
            setupSelfPeer(originalSender)
            setupSelfPeer(otherSender)
            val framed =
                (cipher.encryptFor(originalSender, originalSender, testMessageId, "secret".toByteArray()) as EncryptResult.Success)
                    .ciphertext

            assertThrows(CryptoVerificationException::class.java) {
                cipher.decrypt(framed, otherSender, originalSender, testMessageId)
            }
        }

    @Test
    fun decrypt_differentProtocolVersion_fails() =
        runTest {
            val peerId = "version_mismatch"
            setupSelfPeer(peerId)
            val otherVersionContext = contextBytesForTest(peerId, peerId, testMessageId, version = 2)
            val framed = signedFrameWithContext("secret".toByteArray(), otherVersionContext)

            assertThrows(CryptoVerificationException::class.java) {
                cipher.decrypt(framed, peerId, peerId, testMessageId)
            }
        }

    @Test
    fun decrypt_replayedFrameInNewPayload_fails() =
        runTest {
            val peerId = "replay"
            setupSelfPeer(peerId)
            val captured =
                (cipher.encryptFor(peerId, peerId, "original-message", "secret".toByteArray()) as EncryptResult.Success).ciphertext

            assertThrows(CryptoVerificationException::class.java) {
                cipher.decrypt(captured, peerId, peerId, "new-message")
            }
        }

    @Test
    fun encryptFor_concurrentCalls_allSucceed() =
        runTest {
            val peerId = "concurrent_encrypt"
            setupSelfPeer(peerId)
            val plaintexts = (0 until 10).map { "msg $it".toByteArray() }
            coroutineScope {
                val deferreds = plaintexts.map { pt -> async { cipher.encryptFor(peerId, peerId, testMessageId, pt) } }
                val results = deferreds.awaitAll()
                results.forEachIndexed { idx, r ->
                    assertTrue(r is EncryptResult.Success)
                    val ct = (r as EncryptResult.Success).ciphertext
                    val dec = cipher.decrypt(ct, peerId, peerId, testMessageId)
                    assertTrue(plaintexts[idx].contentEquals(dec))
                }
            }
        }

    @Test
    fun encryptFor_awaitKeyReturnsNullAndMarkedUnsupported_returnsPeerDoesNotSupportEncryption_notUnavailable() =
        runTest {
            val peerId = "second_check_unsupported"
            val mockStore = mockk<PeerPublicKeyStore>()
            every { mockStore.isKnownUnsupported(peerId) } returnsMany listOf(false, true)
            io.mockk.coEvery { mockStore.awaitKey(peerId) } returns null
            val c = TinkMessageCipher(deviceManager, mockStore)
            val result = c.encryptFor(peerId, peerId, testMessageId, "x".toByteArray())
            assertSame(EncryptResult.PeerDoesNotSupportEncryption, result)
            verify(exactly = 2) { mockStore.isKnownUnsupported(peerId) }
        }

    @Test
    fun encryptFor_awaitKeyReturnsNullAndNotUnsupported_returnsPublicKeyUnavailable() =
        runTest {
            val peerId = "second_check_unavailable"
            val mockStore = mockk<PeerPublicKeyStore>()
            every { mockStore.isKnownUnsupported(peerId) } returnsMany listOf(false, false)
            io.mockk.coEvery { mockStore.awaitKey(peerId) } returns null
            val c = TinkMessageCipher(deviceManager, mockStore)
            val result = c.encryptFor(peerId, peerId, testMessageId, "x".toByteArray())
            assertSame(EncryptResult.PublicKeyUnavailable, result)
        }

    @Test
    fun messageCipher_interfaceContract_exposesVerificationKey() {
        val viaInterface: MessageCipher = cipher
        assertNotNull(viaInterface.getPublicKeyBase64())
        assertNotNull(viaInterface.getSigningPublicKeyBase64())
    }

    @Test
    fun decrypt_unframedContextEncryptedPayload_isRejectedBeforeDecryption() {
        val otherKey = deviceManager.getPublicKeysetHandle()
        val encryptWithContext =
            otherKey
                .getPrimitive(com.google.crypto.tink.HybridEncrypt::class.java)
                .encrypt("with context".toByteArray(), "ctx".toByteArray())
        try {
            cipher.decrypt(encryptWithContext, "unknown", "unknown", testMessageId)
            assertTrue("Unframed ciphertext must be rejected", false)
        } catch (e: CryptoVerificationException) {
            assertEquals("Malformed signed message frame", e.message)
        }
    }

    @Test
    fun encryptFor_afterPeerKeyArrivesLate_succeedsOnRetry() =
        runTest {
            val peerId = "late_arrival_retry"
            val first = cipher.encryptFor(peerId, peerId, testMessageId, "first".toByteArray())
            assertSame(EncryptResult.PublicKeyUnavailable, first)
            setupSelfPeer(peerId)
            val second = cipher.encryptFor(peerId, peerId, testMessageId, "second".toByteArray())
            assertTrue(second is EncryptResult.Success)
            val dec = cipher.decrypt((second as EncryptResult.Success).ciphertext, peerId, peerId, testMessageId)
            assertEquals("second", String(dec))
        }
}
