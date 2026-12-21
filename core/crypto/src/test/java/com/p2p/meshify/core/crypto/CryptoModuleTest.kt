package com.p2p.meshify.core.crypto

import android.content.Context
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CryptoModuleTest {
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
}
