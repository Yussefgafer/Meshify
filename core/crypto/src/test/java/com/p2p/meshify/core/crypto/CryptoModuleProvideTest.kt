package com.p2p.meshify.core.crypto

import android.content.Context
import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.JsonKeysetWriter
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

class CryptoModuleProvideTest {
    @Before
    fun setUp() {
        TinkRegistration.register()
    }

    @Test
    fun provideKeysetProvider_isAndroidKeystoreForProduction() {
        val provider = CryptoModule.provideKeysetProvider(mockk<Context>(relaxed = true))
        assertNotNull(provider)
        assertTrue(provider is AndroidKeystoreKeysetProvider)
    }

    @Test
    fun provideDeviceIdentity_returnsNonNullAndUsable() {
        val identity = CryptoModule.provideDeviceIdentity(InMemoryKeysetProvider())
        assertNotNull(identity)
        assertNotNull(identity.encryptionPrivateKeyset())
        assertTrue(identity.publicKeyBase64.isNotEmpty())
    }

    @Test
    fun providePeerPublicKeyStore_returnsNonNullAndFunctional() {
        val store = CryptoModule.providePeerPublicKeyStore()
        assertNotNull(store)
        assertTrue(store.getIfKnown("nope") == null)
    }

    @Test
    fun directObjectModuleCalls_createNewInstances_eachTime() {
        // Known limitation: calling the @Provides factory methods directly on CryptoModule
        // creates new instances every call. Hilt @Singleton scoping is enforced by the
        // Hilt component graph, not by these plain object methods, and cannot be verified
        // in a unit test without a Hilt test runner / Robolectric @HiltAndroidTest.
        val a = CryptoModule.providePeerPublicKeyStore()
        val b = CryptoModule.providePeerPublicKeyStore()
        assertTrue(a !== b)
        val m1 = CryptoModule.provideDeviceIdentity(InMemoryKeysetProvider())
        val m2 = CryptoModule.provideDeviceIdentity(InMemoryKeysetProvider())
        assertTrue(m1 !== m2)
    }

    @Test
    fun provideMessageCipher_returnsTinkMessageCipher_wiredToTheGivenIdentity() =
        runTest {
            val identity = CryptoModule.provideDeviceIdentity(InMemoryKeysetProvider())
            val store = CryptoModule.providePeerPublicKeyStore()
            val cipher: MessageCipher = CryptoModule.provideMessageCipher(identity, store)
            assertTrue(cipher is TinkMessageCipher)

            // Self-encrypt: the cipher must sign and decrypt with the identity it
            // was given. A cipher built with another identity would fail here even
            // though every other assertion in this file still passes.
            store.store("self", identity.publicKeyBase64)
            store.storeSigningKey("self", identity.signingPublicKeyBase64)
            val plaintext = "wired identity".toByteArray()
            val result = cipher.encryptFor("self", "self", "wiring-message", plaintext)
            assertTrue(result is EncryptResult.Success)
            assertArrayEquals(
                plaintext,
                cipher.decrypt((result as EncryptResult.Success).ciphertext, "self", "self", "wiring-message"),
            )
        }

    @Test
    fun semanticSingletonSafe_sameIdentityInstance_stablePublicKeyAndRoundTrip() {
        val identity = CryptoModule.provideDeviceIdentity(InMemoryKeysetProvider())
        val first = identity.publicKeyBase64
        val second = identity.publicKeyBase64
        assertEquals(first, second)

        val pub = identity.encryptionPrivateKeyset().publicKeysetHandle
        val priv = identity.encryptionPrivateKeyset()
        val plaintext = "singleton-semantics".toByteArray()
        val ciphertext =
            pub
                .getPrimitive(com.google.crypto.tink.HybridEncrypt::class.java)
                .encrypt(plaintext, ByteArray(0))
        val decrypted =
            priv
                .getPrimitive(com.google.crypto.tink.HybridDecrypt::class.java)
                .decrypt(ciphertext, ByteArray(0))
        assertTrue(plaintext.contentEquals(decrypted))
    }

    @Test
    fun semanticSingletonSafe_samePeerStoreInstance_storeThenAwaitConsistent() =
        runTest {
            // This exercises the same-store instance path; Hilt-scoped sharing is assumed
            // from the module declaration and not unit-testable here.
            val store = CryptoModule.providePeerPublicKeyStore()
            val publicKeyBase64 = identityPublicKeyBase64FromNewIdentity()
            store.store("hilt_singleton_proxy", publicKeyBase64)
            val awaited = store.awaitKey("hilt_singleton_proxy", timeoutMs = 1000L)
            assertNotNull(awaited)
            val reexport = exportKeyBase64(awaited!!)
            assertEquals(publicKeyBase64, reexport)
        }

    @Test
    fun provideMessageCipher_sameIdentityAndStore_instancesShareOneIdentity() =
        runTest {
            val identity = CryptoModule.provideDeviceIdentity(InMemoryKeysetProvider())
            val store = CryptoModule.providePeerPublicKeyStore()
            val cipher1 = CryptoModule.provideMessageCipher(identity, store)
            val cipher2 = CryptoModule.provideMessageCipher(identity, store)
            assertTrue(cipher1 !== cipher2)

            // The second cipher must verify and decrypt what the first one signed,
            // so both factory calls resolve to the same device identity.
            store.store("self", identity.publicKeyBase64)
            store.storeSigningKey("self", identity.signingPublicKeyBase64)
            val plaintext = "shared identity".toByteArray()
            val result = cipher1.encryptFor("self", "self", "shared-message", plaintext)
            assertTrue(result is EncryptResult.Success)
            assertArrayEquals(
                plaintext,
                cipher2.decrypt((result as EncryptResult.Success).ciphertext, "self", "self", "shared-message"),
            )
        }

    private fun identityPublicKeyBase64FromNewIdentity(): String =
        CryptoModule.provideDeviceIdentity(InMemoryKeysetProvider()).publicKeyBase64

    private fun exportKeyBase64(handle: com.google.crypto.tink.KeysetHandle): String {
        val os = ByteArrayOutputStream()
        CleartextKeysetHandle.write(
            handle,
            JsonKeysetWriter.withOutputStream(os),
        )
        return Base64.getEncoder().encodeToString(os.toByteArray())
    }
}
