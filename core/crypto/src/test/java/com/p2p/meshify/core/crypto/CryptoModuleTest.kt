package com.p2p.meshify.core.crypto

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class CryptoModuleTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        TinkRegistration.register()
        context = ApplicationProvider.getApplicationContext()
        clearPersistedPeerKeys()
    }

    @After
    fun tearDown() {
        clearPersistedPeerKeys()
    }

    private fun clearPersistedPeerKeys() {
        context
            .getSharedPreferences(SharedPreferencesPeerKeyPersistence.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun provideKeysetProvider_isAndroidKeystoreForProduction() {
        val provider = CryptoModule.provideKeysetProvider(context)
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
        val store = CryptoModule.providePeerPublicKeyStore(context)
        assertNotNull(store)
        assertTrue(store.getIfKnown("nope") == null)

        // The production provider wires SharedPreferences persistence: a
        // second store built from the same context (as after a process
        // restart) must still see the key pinned by the first store.
        val encryptionKey = exportPublicBase64(generateKeyset())
        val signingKey = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store("wiring-peer", encryptionKey))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey("wiring-peer", signingKey))

        // Persistence commits run on a background executor, so the second
        // store below may only be built once both queued writes have landed.
        awaitPersistedValue("wiring-peer", "$encryptionKey\n$signingKey")

        val restartedStore = CryptoModule.providePeerPublicKeyStore(context)
        assertNotNull(restartedStore.getIfKnown("wiring-peer"))
        assertEquals(encryptionKey, exportKeyBase64(restartedStore.getIfKnown("wiring-peer")!!))
        assertEquals(signingKey, exportKeyBase64(restartedStore.getSigningKeyIfKnown("wiring-peer")!!))
        assertEquals(PeerKeyStoreResult.AlreadyPinned, restartedStore.store("wiring-peer", encryptionKey))
    }

    @Test
    fun provideMessageCipher_returnsTinkMessageCipher_wiredToTheGivenIdentity() =
        runTest {
            val identity = CryptoModule.provideDeviceIdentity(InMemoryKeysetProvider())
            val store = CryptoModule.providePeerPublicKeyStore(context)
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

    // Peer-key writes commit on a background executor, so a store built in
    // this process only sees them after the commit lands in the prefs.
    private fun awaitPersistedValue(
        peerId: String,
        expectedValue: String,
    ) {
        val persistedPreferences =
            context.getSharedPreferences(SharedPreferencesPeerKeyPersistence.PREFS_NAME, Context.MODE_PRIVATE)
        val deadlineNanos = System.nanoTime() + PERSISTENCE_WAIT_TIMEOUT_MS * 1_000_000L
        while (System.nanoTime() < deadlineNanos) {
            if (persistedPreferences.getString(peerId, null) == expectedValue) return
            Thread.sleep(PERSISTENCE_POLL_INTERVAL_MS)
        }
        fail("persisted peer keys for $peerId did not reach storage in time")
    }

    private companion object {
        const val PERSISTENCE_WAIT_TIMEOUT_MS = 5_000L
        const val PERSISTENCE_POLL_INTERVAL_MS = 5L
    }
}
