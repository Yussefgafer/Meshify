package com.p2p.meshify.core.crypto

import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.PublicKeyVerify
import com.google.crypto.tink.aead.AeadKeyTemplates
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Pins the failure branch of [TinkMessageCipher.encryptFor]: a broken recipient
 * key must fail closed with a [CryptoException] that names the peer and keeps
 * the original cause, never leaking a half-built payload to the caller.
 */
@Suppress("DEPRECATION")
class TinkMessageCipherFailureTest {
    private lateinit var deviceIdentity: DeviceIdentity

    @Before
    fun setUp() {
        TinkRegistration.register()
        deviceIdentity = mockk(relaxed = true)
    }

    @Test
    fun encryptFor_whenPrimitiveThrows_wrapsCauseAndNamesPeer() =
        runTest {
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

    private fun validFramedPayload(): ByteArray =
        ByteBuffer
            .allocate(1 + 16 + 4 + 1 + 1)
            .put(1.toByte())
            .put(ByteArray(16))
            .putInt(1)
            .put(ByteArray(1))
            .put(ByteArray(1))
            .array()
}
