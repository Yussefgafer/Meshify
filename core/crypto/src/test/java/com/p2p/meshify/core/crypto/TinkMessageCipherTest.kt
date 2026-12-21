package com.p2p.meshify.core.crypto

import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.PublicKeySign
import com.google.crypto.tink.PublicKeyVerify
import com.google.crypto.tink.aead.AeadKeyTemplates
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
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
import java.nio.ByteBuffer
import java.security.MessageDigest

@Suppress("DEPRECATION")
class TinkMessageCipherTest {
    private lateinit var deviceIdentity: DeviceIdentity
    private lateinit var store: PeerPublicKeyStore
    private lateinit var cipher: TinkMessageCipher
    private val testPeerId = "test_peer"
    private val testMessageId = "test-message-1"
    private val domainBytes = "meshify-message-v1".toByteArray(Charsets.UTF_8)

    @Before
    fun setUp() {
        TinkRegistration.register()
        deviceIdentity = DeviceIdentity(InMemoryKeysetProvider())
        store = PeerPublicKeyStore(defaultWaitTimeoutMs = 300L)
        cipher = TinkMessageCipher(deviceIdentity, store)
        setupSelfPeer(testPeerId)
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
            deviceIdentity
                .encryptionPrivateKeyset()
                .publicKeysetHandle
                .getPrimitive(HybridEncrypt::class.java)
                .encrypt(plaintext, context)
        val nonce = ByteArray(16) { it.toByte() }
        val signature =
            deviceIdentity
                .signingPrivateKeyset()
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
        store.store(peerId, deviceIdentity.publicKeyBase64)
        store.storeSigningKey(peerId, deviceIdentity.signingPublicKeyBase64)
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
        val sender = TinkMessageCipher(deviceIdentity, recipientStore)
        return (sender.encryptFor(peerId, peerId, testMessageId, plaintext) as EncryptResult.Success).ciphertext
    }

    private fun validFramedPayload(): ByteArray =
        ByteBuffer
            .allocate(1 + 16 + 4 + 1 + 1)
            .put(1.toByte())
            .put(ByteArray(16))
            .putInt(1)
            .put(ByteArray(1))
            .put(ByteArray(1))
            .array()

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

    @Test
    fun encryptFor_unsupportedPeer_returnsImmediatelyWithoutWaiting() =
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
                deviceIdentity
                    .encryptionPrivateKeyset()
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
            every { mockStore.isKnownUnsupported(peerId) } returns true
            io.mockk.coEvery { mockStore.awaitKey(peerId) } returns null
            val c = TinkMessageCipher(deviceIdentity, mockStore)
            val result = c.encryptFor(peerId, peerId, testMessageId, "x".toByteArray())
            assertSame(EncryptResult.PeerDoesNotSupportEncryption, result)
        }

    @Test
    fun encryptFor_awaitKeyReturnsNullAndNotUnsupported_returnsPublicKeyUnavailable() =
        runTest {
            val peerId = "second_check_unavailable"
            val mockStore = mockk<PeerPublicKeyStore>()
            every { mockStore.isKnownUnsupported(peerId) } returns false
            io.mockk.coEvery { mockStore.awaitKey(peerId) } returns null
            val c = TinkMessageCipher(deviceIdentity, mockStore)
            val result = c.encryptFor(peerId, peerId, testMessageId, "x".toByteArray())
            assertSame(EncryptResult.PublicKeyUnavailable, result)
        }

    @Test
    fun decrypt_unframedContextEncryptedPayload_isRejectedBeforeDecryption() {
        val otherKey = deviceIdentity.encryptionPrivateKeyset().publicKeysetHandle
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

    @Test
    fun encryptFor_whenPrimitiveThrows_wrapsCauseAndNamesPeer() =
        runTest {
            deviceIdentity = mockk(relaxed = true)
            val peerId = "peer-with-bad-key"
            val cause = java.security.GeneralSecurityException("primitive exploded")

            val badHandle = mockk<KeysetHandle>()
            every { badHandle.getPrimitive(HybridEncrypt::class.java) } throws cause

            val store = mockk<PeerPublicKeyStore>()
            every { store.isKnownUnsupported(peerId) } returns false
            coEvery { store.awaitKey(peerId) } returns badHandle

            val result =
                runCatching {
                    TinkMessageCipher(deviceIdentity, store).encryptFor(peerId, "sender-id", "message-1", "secret".toByteArray())
                }

            assertTrue("encryptFor must throw when the primitive fails", result.isFailure)
            val ex = result.exceptionOrNull()
            assertTrue("Expected CryptoException, got ${ex?.javaClass?.simpleName}", ex is CryptoException)
            assertEquals("Failed to encrypt message for peer $peerId", ex!!.message)
            assertSame(cause, ex.cause)
        }

    @Test
    fun encryptFor_wrongPrimitiveKeyset_wrapsWithRealTinkCause() =
        runTest {
            // The store rejects non-ECIES keys before pinning them. If a wrong
            // keyset still reaches the cipher, it must fail closed with the
            // original Tink GeneralSecurityException as the cause.
            deviceIdentity = mockk(relaxed = true)
            val peerId = "peer-with-aead-key"
            val aeadKeyset = KeysetHandle.generateNew(AeadKeyTemplates.AES128_GCM)
            val store = mockk<PeerPublicKeyStore>()
            every { store.isKnownUnsupported(peerId) } returns false
            coEvery { store.awaitKey(peerId) } returns aeadKeyset

            val result =
                runCatching {
                    TinkMessageCipher(deviceIdentity, store).encryptFor(peerId, "sender-id", "message-1", "secret".toByteArray())
                }

            assertTrue("encryptFor must throw for a non-hybrid key", result.isFailure)
            val ex = result.exceptionOrNull()
            assertTrue("Expected CryptoException, got ${ex?.javaClass?.simpleName}", ex is CryptoException)
            assertEquals("Failed to encrypt message for peer $peerId", ex!!.message)
            assertNotNull(ex.cause)
        }

    @Test
    fun encryptFor_whenPrimitiveThrowsOutOfMemoryError_rethrowsSameErrorUnwrapped() =
        runTest {
            deviceIdentity = mockk(relaxed = true)
            val peerId = "peer-with-oom-key"
            val error = OutOfMemoryError("primitive allocation failed")

            val badHandle = mockk<KeysetHandle>()
            every { badHandle.getPrimitive(HybridEncrypt::class.java) } throws error

            val store = mockk<PeerPublicKeyStore>()
            every { store.isKnownUnsupported(peerId) } returns false
            coEvery { store.awaitKey(peerId) } returns badHandle

            val result =
                runCatching {
                    TinkMessageCipher(deviceIdentity, store).encryptFor(peerId, "sender-id", "message-1", "secret".toByteArray())
                }

            assertTrue("encryptFor must throw when the primitive fails with an Error", result.isFailure)
            assertSame(error, result.exceptionOrNull())
        }

    @Test
    fun decrypt_whenVerifyPrimitiveThrowsOutOfMemoryError_rethrowsSameErrorUnwrapped() {
        deviceIdentity = mockk(relaxed = true)
        val senderId = "sender-with-bad-signing-key"
        val error = OutOfMemoryError("verifier allocation failed")

        val badSigningKey = mockk<KeysetHandle>()
        every { badSigningKey.getPrimitive(PublicKeyVerify::class.java) } throws error

        val store = mockk<PeerPublicKeyStore>()
        every { store.getSigningKeyIfKnown(senderId) } returns badSigningKey

        val result =
            runCatching {
                TinkMessageCipher(deviceIdentity, store).decrypt(validFramedPayload(), senderId, "recipient-id", "message-1")
            }

        assertTrue("decrypt must throw when the verifier fails with an Error", result.isFailure)
        assertSame(error, result.exceptionOrNull())
    }

    @Test
    fun decrypt_whenHybridDecryptPrimitiveThrowsOutOfMemoryError_rethrowsSameErrorUnwrapped() {
        deviceIdentity = mockk(relaxed = true)
        val senderId = "sender-with-good-signing-key"
        val error = OutOfMemoryError("decryptor allocation failed")

        val verifier = mockk<PublicKeyVerify>()
        every { verifier.verify(any(), any()) } just Runs
        val signingKey = mockk<KeysetHandle>()
        every { signingKey.getPrimitive(PublicKeyVerify::class.java) } returns verifier

        val badDecryptHandle = mockk<KeysetHandle>()
        every { badDecryptHandle.getPrimitive(HybridDecrypt::class.java) } throws error
        every { deviceIdentity.encryptionPrivateKeyset() } returns badDecryptHandle

        val store = mockk<PeerPublicKeyStore>()
        every { store.getSigningKeyIfKnown(senderId) } returns signingKey

        val result =
            runCatching {
                TinkMessageCipher(deviceIdentity, store).decrypt(validFramedPayload(), senderId, "recipient-id", "message-1")
            }

        assertTrue("decrypt must throw when the decryptor fails with an Error", result.isFailure)
        assertSame(error, result.exceptionOrNull())
    }
}
