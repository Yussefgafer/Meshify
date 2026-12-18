package com.p2p.meshify.core.crypto

import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.aead.AeadKeyTemplates
import com.google.crypto.tink.hybrid.HybridConfig
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pins the failure branch of [TinkMessageCipher.encryptFor]: a broken recipient
 * key must fail closed with a [CryptoException] that names the peer and keeps
 * the original cause, never leaking a half-built payload to the caller.
 */
@Suppress("DEPRECATION")
class TinkMessageCipherFailureTest {
    private lateinit var deviceManager: DeviceKeysetManager

    @Before
    fun setUp() {
        HybridConfig.register()
        deviceManager = mockk(relaxed = true)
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
                    TinkMessageCipher(deviceManager, store).encryptFor(peerId, "sender-id", "message-1", "secret".toByteArray())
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
                    TinkMessageCipher(deviceManager, store).encryptFor(peerId, "sender-id", "message-1", "secret".toByteArray())
                }

            assertTrue("encryptFor must throw for a non-hybrid key", result.isFailure)
            val ex = result.exceptionOrNull()
            assertTrue("Expected CryptoException, got ${ex?.javaClass?.simpleName}", ex is CryptoException)
            assertEquals("Failed to encrypt message for peer $peerId", ex!!.message)
            assertNotNull(ex.cause)
        }
}
