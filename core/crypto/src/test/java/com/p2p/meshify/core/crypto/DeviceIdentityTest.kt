package com.p2p.meshify.core.crypto

import android.content.Context
import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.JsonKeysetReader
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.KeysetHandle
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

class DeviceIdentityTest {
    private lateinit var identity: DeviceIdentity

    @Before
    fun setUp() {
        TinkRegistration.register()
        identity = DeviceIdentity(InMemoryKeysetProvider())
    }

    private fun createIdentity(): DeviceIdentity = DeviceIdentity(InMemoryKeysetProvider())

    @Test
    fun publicKeyBase64_returnsNonEmptyString() {
        val publicKey = identity.publicKeyBase64
        assertTrue("Public key should not be empty", publicKey.isNotEmpty())
    }

    @Test
    fun encryptionPrivateKeyset_returnsNonNull() {
        val handle = identity.encryptionPrivateKeyset()
        assertNotNull(handle)
    }

    @Test
    fun publicAndPrivateHandlesAreConsistent() {
        val privateKeyHandle = identity.encryptionPrivateKeyset()
        val publicKeyHandle = privateKeyHandle.publicKeysetHandle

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
        val privateKeyHandle = identity.encryptionPrivateKeyset()
        val publicKeyHandle = privateKeyHandle.publicKeysetHandle
        assertNotSame(privateKeyHandle, publicKeyHandle)
    }

    @Test
    fun publicKeyBase64_isValidBase64AndJson() {
        val identity = createIdentity()
        val base64 = identity.publicKeyBase64
        assertTrue(base64.isNotEmpty())
        val decoded = Base64.getDecoder().decode(base64)
        assertTrue(decoded.isNotEmpty())
        val json = String(decoded, Charsets.UTF_8)
        assertTrue("JSON should contain primaryKeyId or keyset", json.contains("primaryKeyId") || json.contains("key"))
        val handle = CleartextKeysetHandle.read(JsonKeysetReader.withBytes(decoded))
        assertNotNull(handle)
    }

    @Test
    fun publicKeyBase64_isStableAcrossMultipleCalls_inMemoryProviderConsistent() {
        val identity = createIdentity()
        val first = identity.publicKeyBase64
        val second = identity.publicKeyBase64
        assertEquals("In-memory keyset must be consistent within same identity instance", first, second)
        val decoded1 = Base64.getDecoder().decode(first)
        val decoded2 = Base64.getDecoder().decode(second)
        assertTrue(decoded1.contentEquals(decoded2))
    }

    @Test
    fun publicKeyBase64_repeatedCallsReturnSameInstance() {
        val identity = createIdentity()
        val first = identity.publicKeyBase64
        val second = identity.publicKeyBase64
        assertSame(first, second)
    }

    @Test
    fun signingPublicKeyBase64_repeatedCallsReturnSameInstance() {
        val identity = createIdentity()
        val first = identity.signingPublicKeyBase64
        val second = identity.signingPublicKeyBase64
        assertSame(first, second)
    }

    @Test
    fun inMemoryProvider_sameIdentityPerInstanceAndDistinctAcrossInstances() {
        val first = createIdentity()
        val second = createIdentity()

        assertNotEquals(first.publicKeyBase64, second.publicKeyBase64)
        assertNotEquals(first.signingPublicKeyBase64, second.signingPublicKeyBase64)
    }

    @Test
    fun encryptionPrivateKeyset_isConsistentAcrossCalls() {
        val identity = createIdentity()
        val h1 = identity.encryptionPrivateKeyset()
        val h2 = identity.encryptionPrivateKeyset()
        assertSame(h1, h2)
        val plaintext = "consistency".toByteArray()
        val pub = identity.encryptionPrivateKeyset().publicKeysetHandle
        val encrypted =
            pub
                .getPrimitive(HybridEncrypt::class.java)
                .encrypt(plaintext, ByteArray(0))
        val decrypted1 =
            h1
                .getPrimitive(HybridDecrypt::class.java)
                .decrypt(encrypted, ByteArray(0))
        val decrypted2 =
            h2
                .getPrimitive(HybridDecrypt::class.java)
                .decrypt(encrypted, ByteArray(0))
        assertTrue(plaintext.contentEquals(decrypted1))
        assertTrue(plaintext.contentEquals(decrypted2))
    }

    @Test
    fun encryptionPrivateAndPublicHandles_areDistinctButCryptographicallyLinked() {
        val identity = createIdentity()
        val priv = identity.encryptionPrivateKeyset()
        val pub = identity.encryptionPrivateKeyset().publicKeysetHandle
        assertNotSame(priv, pub)
        val plaintext = "link-test".toByteArray()
        val ciphertext =
            pub
                .getPrimitive(HybridEncrypt::class.java)
                .encrypt(plaintext, ByteArray(0))
        val decrypted =
            priv
                .getPrimitive(HybridDecrypt::class.java)
                .decrypt(ciphertext, ByteArray(0))
        assertTrue(plaintext.contentEquals(decrypted))
    }

    @Test
    fun publicKeyBase64_reimportedHandleCanEncryptForPrivateToDecrypt() {
        val identity = createIdentity()
        val base64 = identity.publicKeyBase64
        val decoded = Base64.getDecoder().decode(base64)
        val importedPub = CleartextKeysetHandle.read(JsonKeysetReader.withBytes(decoded))
        val plaintext = "reimport".toByteArray()
        val ciphertext =
            importedPub
                .getPrimitive(HybridEncrypt::class.java)
                .encrypt(plaintext, ByteArray(0))
        val decrypted =
            identity
                .encryptionPrivateKeyset()
                .getPrimitive(HybridDecrypt::class.java)
                .decrypt(ciphertext, ByteArray(0))
        assertTrue(plaintext.contentEquals(decrypted))
    }

    @Test
    fun tinkRegistration_repeatedCallDoesNotBreakInMemoryKeyGeneration() {
        // Registration is idempotent: repeated calls must still leave both
        // keys usable when the in-memory provider generates them with Tink.
        TinkRegistration.register()
        TinkRegistration.register()
        val identity = createIdentity()
        assertTrue(identity.publicKeyBase64.isNotEmpty())
        val second = createIdentity()
        assertTrue(second.publicKeyBase64.isNotEmpty())
    }

    @Test
    fun androidKeystoreProvider_failsClosedWhenMasterKeyUnavailable() {
        // The JVM has no Android Keystore, so building the master key throws
        // before any identity can be produced. No in-memory identity is used.
        val identity = DeviceIdentity(AndroidKeystoreKeysetProvider(mockk<Context>(relaxed = true)))

        assertThrows(KeystoreUnavailableException::class.java) { identity.encryptionPrivateKeyset() }
        assertThrows(KeystoreUnavailableException::class.java) { identity.encryptionPrivateKeyset().publicKeysetHandle }
        assertThrows(KeystoreUnavailableException::class.java) { identity.publicKeyBase64 }
        assertThrows(KeystoreUnavailableException::class.java) { identity.signingPrivateKeyset() }
        assertThrows(KeystoreUnavailableException::class.java) { identity.signingPublicKeyBase64 }
    }

    @Test
    fun differentIdentityInstances_haveDistinctInMemoryIdentities() {
        val first = createIdentity()
        val second = createIdentity()
        val firstKeyBase64 = first.publicKeyBase64
        val secondKeyBase64 = second.publicKeyBase64
        assertTrue(firstKeyBase64.isNotEmpty())
        assertTrue(secondKeyBase64.isNotEmpty())
        assertNotEquals(
            "Distinct in-memory identities should generate different keys",
            firstKeyBase64,
            secondKeyBase64,
        )

        val pt = "distinct".toByteArray()
        val pub1 = CleartextKeysetHandle.read(JsonKeysetReader.withBytes(Base64.getDecoder().decode(firstKeyBase64)))
        val pub2 = CleartextKeysetHandle.read(JsonKeysetReader.withBytes(Base64.getDecoder().decode(secondKeyBase64)))
        val ct1 = pub1.getPrimitive(HybridEncrypt::class.java).encrypt(pt, ByteArray(0))
        val ct2 = pub2.getPrimitive(HybridEncrypt::class.java).encrypt(pt, ByteArray(0))

        // Self-decrypt works for each identity
        assertTrue(
            pt
                .contentEquals(
                    first
                        .encryptionPrivateKeyset()
                        .getPrimitive(HybridDecrypt::class.java)
                        .decrypt(ct1, ByteArray(0)),
                ),
        )
        assertTrue(
            pt
                .contentEquals(
                    second
                        .encryptionPrivateKeyset()
                        .getPrimitive(HybridDecrypt::class.java)
                        .decrypt(ct2, ByteArray(0)),
                ),
        )

        // Cross-decrypt must fail: identity A cannot decrypt identity B's ciphertext
        var crossFailed = false
        try {
            first
                .encryptionPrivateKeyset()
                .getPrimitive(HybridDecrypt::class.java)
                .decrypt(ct2, ByteArray(0))
        } catch (_: Exception) {
            crossFailed = true
        }
        assertTrue("Cross-identity decryption should fail for distinct identities", crossFailed)
    }

    @Test
    fun publicKeyBase64_producesDifferentBytesThanPrivateSerialization() {
        val identity = createIdentity()
        val pubB64 = identity.publicKeyBase64
        val pubBytes = Base64.getDecoder().decode(pubB64)
        val privStream = ByteArrayOutputStream()
        CleartextKeysetHandle.write(
            identity.encryptionPrivateKeyset(),
            JsonKeysetWriter
                .withOutputStream(privStream),
        )
        val privBytes = privStream.toByteArray()
        assertTrue(pubBytes.isNotEmpty())
        assertTrue(privBytes.isNotEmpty())
        assertFalse(pubBytes.contentEquals(privBytes))
    }

    private class FailingKeysetProvider(
        private val failEncryption: Boolean = true,
        private val failSigning: Boolean = true,
    ) : KeysetProvider {
        private val delegate = InMemoryKeysetProvider()

        override fun encryptionKeyset(): KeysetHandle =
            if (failEncryption) {
                throw KeystoreUnavailableException("keystore unavailable")
            } else {
                delegate.encryptionKeyset()
            }

        override fun signingKeyset(): KeysetHandle =
            if (failSigning) {
                throw KeystoreUnavailableException("keystore unavailable")
            } else {
                delegate.signingKeyset()
            }
    }

    @Test
    fun keystoreUnavailable_startsFalseAndStaysFalseAfterSuccessfulAccess() {
        val identity = createIdentity()

        assertFalse(identity.keystoreUnavailable.value)
        assertNotNull(identity.encryptionPrivateKeyset())
        assertNotNull(identity.signingPrivateKeyset())
        assertTrue(identity.publicKeyBase64.isNotEmpty())
        assertTrue(identity.signingPublicKeyBase64.isNotEmpty())
        assertFalse(identity.keystoreUnavailable.value)
    }

    @Test
    fun encryptionPrivateKeyset_keystoreFailure_latchesUnavailableAndRethrows() {
        val identity = DeviceIdentity(FailingKeysetProvider())

        assertFalse(identity.keystoreUnavailable.value)
        assertThrows(KeystoreUnavailableException::class.java) { identity.encryptionPrivateKeyset() }
        assertTrue(identity.keystoreUnavailable.value)
        // The failure stays latched and later calls keep failing closed.
        assertThrows(KeystoreUnavailableException::class.java) { identity.encryptionPrivateKeyset() }
        assertTrue(identity.keystoreUnavailable.value)
    }

    @Test
    fun publicKeyBase64_keystoreFailure_latchesUnavailableAndRethrows() {
        val identity = DeviceIdentity(FailingKeysetProvider())

        assertThrows(KeystoreUnavailableException::class.java) { identity.publicKeyBase64 }
        assertTrue(identity.keystoreUnavailable.value)
        assertThrows(KeystoreUnavailableException::class.java) { identity.publicKeyBase64 }
        assertTrue(identity.keystoreUnavailable.value)
    }

    @Test
    fun signingPrivateKeyset_keystoreFailure_latchesUnavailableAndRethrows() {
        val identity = DeviceIdentity(FailingKeysetProvider(failEncryption = false))

        assertFalse(identity.keystoreUnavailable.value)
        assertThrows(KeystoreUnavailableException::class.java) { identity.signingPrivateKeyset() }
        assertTrue(identity.keystoreUnavailable.value)
        assertThrows(KeystoreUnavailableException::class.java) { identity.signingPrivateKeyset() }
        assertTrue(identity.keystoreUnavailable.value)
    }

    @Test
    fun signingPublicKeyBase64_keystoreFailure_latchesUnavailableAndRethrows() {
        val identity = DeviceIdentity(FailingKeysetProvider(failEncryption = false))

        assertThrows(KeystoreUnavailableException::class.java) { identity.signingPublicKeyBase64 }
        assertTrue(identity.keystoreUnavailable.value)
        assertThrows(KeystoreUnavailableException::class.java) { identity.signingPublicKeyBase64 }
        assertTrue(identity.keystoreUnavailable.value)
    }

    /** Throws on the first call of each accessor and would succeed afterwards. */
    private class FlakyKeysetProvider : KeysetProvider {
        private val delegate = InMemoryKeysetProvider()

        var encryptionCalls = 0
            private set

        var signingCalls = 0
            private set

        override fun encryptionKeyset(): KeysetHandle {
            encryptionCalls++
            if (encryptionCalls == 1) throw KeystoreUnavailableException("keystore unavailable")
            return delegate.encryptionKeyset()
        }

        override fun signingKeyset(): KeysetHandle {
            signingCalls++
            if (signingCalls == 1) throw KeystoreUnavailableException("keystore unavailable")
            return delegate.signingKeyset()
        }
    }

    @Test
    fun encryptionPrivateKeyset_failureIsTerminalCached_providerNotRequeried() {
        val provider = FlakyKeysetProvider()
        val identity = DeviceIdentity(provider)

        assertThrows(KeystoreUnavailableException::class.java) { identity.encryptionPrivateKeyset() }
        assertTrue(identity.keystoreUnavailable.value)
        assertEquals(1, provider.encryptionCalls)

        // The provider would succeed now, but the cached failure is rethrown
        // without re-querying it, for either keyset.
        assertThrows(KeystoreUnavailableException::class.java) { identity.encryptionPrivateKeyset() }
        assertThrows(KeystoreUnavailableException::class.java) { identity.signingPrivateKeyset() }
        assertEquals(1, provider.encryptionCalls)
        assertEquals(0, provider.signingCalls)
        assertTrue(identity.keystoreUnavailable.value)
    }

    @Test
    fun signingPrivateKeyset_failureIsTerminalCached_providerNotRequeried() {
        val provider = FlakyKeysetProvider()
        val identity = DeviceIdentity(provider)

        assertThrows(KeystoreUnavailableException::class.java) { identity.signingPrivateKeyset() }
        assertTrue(identity.keystoreUnavailable.value)
        assertEquals(1, provider.signingCalls)

        assertThrows(KeystoreUnavailableException::class.java) { identity.signingPrivateKeyset() }
        assertThrows(KeystoreUnavailableException::class.java) { identity.encryptionPrivateKeyset() }
        assertEquals(1, provider.signingCalls)
        assertEquals(0, provider.encryptionCalls)
        assertTrue(identity.keystoreUnavailable.value)
    }
}
