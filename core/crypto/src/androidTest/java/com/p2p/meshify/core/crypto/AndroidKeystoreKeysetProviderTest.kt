package com.p2p.meshify.core.crypto

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device tests for the production [AndroidKeystoreKeysetProvider] identity.
 *
 * A second [DeviceIdentity] backed by a fresh [AndroidKeystoreKeysetProvider]
 * re-reads SharedPreferences and the Android Keystore master key from scratch.
 * This covers storage reloads; the app's host-driven process-death suite covers
 * identity persistence across an actual force-stop and fresh process.
 */
@RunWith(AndroidJUnit4::class)
class AndroidKeystoreKeysetProviderTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        // The app's startup registration does not run under instrumentation.
        TinkRegistration.register()
        context = ApplicationProvider.getApplicationContext()
        clearStoredKeysets()
    }

    @After
    fun tearDown() {
        clearStoredKeysets()
    }

    private fun createIdentity(): DeviceIdentity = DeviceIdentity(AndroidKeystoreKeysetProvider(context))

    @Test
    fun identitySurvivesRestart_secondInstanceExportsSameKeysAndDecryptsFirstInstanceCiphertext() {
        val first = createIdentity()
        val firstPublicKey = first.publicKeyBase64
        val firstSigningKey = first.signingPublicKeyBase64
        assertTrue(firstPublicKey.isNotEmpty())
        assertTrue(firstSigningKey.isNotEmpty())

        val plaintext = "keystore persistence proof".toByteArray(Charsets.UTF_8)
        val ciphertext =
            first
                .encryptionPrivateKeyset()
                .publicKeysetHandle
                .getPrimitive(HybridEncrypt::class.java)
                .encrypt(plaintext, ByteArray(0))

        val second = createIdentity()
        assertEquals(firstPublicKey, second.publicKeyBase64)
        assertEquals(firstSigningKey, second.signingPublicKeyBase64)

        // Same private key, not just the same public export: the second
        // instance decrypts what the first instance's public key encrypted.
        val decrypted =
            second
                .encryptionPrivateKeyset()
                .getPrimitive(HybridDecrypt::class.java)
                .decrypt(ciphertext, ByteArray(0))
        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun corruptedEncryptionPreferences_preserveSigningIdentityWithoutRegeneration() {
        val valid = createIdentity()
        val signingPublicKey = valid.signingPublicKeyBase64

        corruptStoredKeyset(
            prefFileName = AndroidKeystoreKeysetProvider.KEYSET_PREF_KEY,
            prefKey = AndroidKeystoreKeysetProvider.KEYSET_PREF_NAME,
        )

        val corrupted = createIdentity()
        assertThrows(KeystoreUnavailableException::class.java) { corrupted.publicKeyBase64 }

        val signingOnly = createIdentity()
        assertEquals(signingPublicKey, signingOnly.signingPublicKeyBase64)
        assertEquals(
            CORRUPTED_KEYSET_VALUE,
            context
                .getSharedPreferences(
                    AndroidKeystoreKeysetProvider.KEYSET_PREF_KEY,
                    Context.MODE_PRIVATE,
                ).getString(AndroidKeystoreKeysetProvider.KEYSET_PREF_NAME, null),
        )
    }

    @Test
    fun corruptedStoredKeyset_throwsKeystoreUnavailable() {
        // Create a valid identity first so the master keys and stored
        // keysets exist, then corrupt the stored entries.
        val valid = createIdentity()
        assertTrue(valid.publicKeyBase64.isNotEmpty())
        assertTrue(valid.signingPublicKeyBase64.isNotEmpty())

        corruptStoredKeyset(
            prefFileName = AndroidKeystoreKeysetProvider.KEYSET_PREF_KEY,
            prefKey = AndroidKeystoreKeysetProvider.KEYSET_PREF_NAME,
        )
        corruptStoredKeyset(
            prefFileName = AndroidKeystoreKeysetProvider.SIGNING_KEYSET_PREF_KEY,
            prefKey = AndroidKeystoreKeysetProvider.SIGNING_KEYSET_PREF_NAME,
        )

        val corrupted = createIdentity()
        assertThrows(KeystoreUnavailableException::class.java) { corrupted.publicKeyBase64 }
        assertThrows(KeystoreUnavailableException::class.java) { corrupted.signingPublicKeyBase64 }
    }

    // The production constants are passed to
    // AndroidKeysetManager.withSharedPref(context, keysetName, prefFileName),
    // so the KEY constant is the SharedPreferences file and the NAME constant
    // is the key stored inside that file.
    private fun corruptStoredKeyset(
        prefFileName: String,
        prefKey: String,
    ) {
        val committed =
            context
                .getSharedPreferences(prefFileName, Context.MODE_PRIVATE)
                .edit()
                .putString(prefKey, CORRUPTED_KEYSET_VALUE)
                .commit()
        assertTrue(committed)
    }

    private fun clearStoredKeysets() {
        for (prefFileName in listOf(AndroidKeystoreKeysetProvider.KEYSET_PREF_KEY, AndroidKeystoreKeysetProvider.SIGNING_KEYSET_PREF_KEY)) {
            context
                .getSharedPreferences(prefFileName, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
        }
    }

    private companion object {
        const val CORRUPTED_KEYSET_VALUE = "corrupted-keyset-value-not-hex"
    }
}
