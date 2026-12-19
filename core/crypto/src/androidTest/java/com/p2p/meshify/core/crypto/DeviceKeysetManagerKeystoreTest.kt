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
 * On-device tests for the production [KeysetSource.ANDROID_KEYSTORE] identity.
 *
 * A second [DeviceKeysetManager] instance re-reads SharedPreferences and the
 * Android Keystore master key from scratch, which is exactly what a new
 * process does after a restart: all state lives in SharedPreferences plus
 * the Keystore master key, so instance A to instance B is the persistence
 * proof for a process restart.
 */
@RunWith(AndroidJUnit4::class)
class DeviceKeysetManagerKeystoreTest {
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

    @Test
    fun identitySurvivesRestart_secondInstanceExportsSameKeysAndDecryptsFirstInstanceCiphertext() {
        val first = DeviceKeysetManager(context, KeysetSource.ANDROID_KEYSTORE)
        val firstPublicKey = first.getPublicKeyBase64()
        val firstSigningKey = first.getSigningPublicKeyBase64()
        assertTrue(firstPublicKey.isNotEmpty())
        assertTrue(firstSigningKey.isNotEmpty())

        val plaintext = "keystore persistence proof".toByteArray(Charsets.UTF_8)
        val ciphertext =
            first
                .getPublicKeysetHandle()
                .getPrimitive(HybridEncrypt::class.java)
                .encrypt(plaintext, ByteArray(0))

        val second = DeviceKeysetManager(context, KeysetSource.ANDROID_KEYSTORE)
        assertEquals(firstPublicKey, second.getPublicKeyBase64())
        assertEquals(firstSigningKey, second.getSigningPublicKeyBase64())

        // Same private key, not just the same public export: the second
        // instance decrypts what the first instance's public key encrypted.
        val decrypted =
            second
                .getPrivateKeysetHandle()
                .getPrimitive(HybridDecrypt::class.java)
                .decrypt(ciphertext, ByteArray(0))
        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun corruptedStoredKeyset_throwsKeystoreUnavailable() {
        // Create a valid identity first so the master keys and stored
        // keysets exist, then corrupt the stored entries.
        val valid = DeviceKeysetManager(context, KeysetSource.ANDROID_KEYSTORE)
        assertTrue(valid.getPublicKeyBase64().isNotEmpty())
        assertTrue(valid.getSigningPublicKeyBase64().isNotEmpty())

        corruptStoredKeyset(
            prefFileName = DeviceKeysetManager.KEYSET_PREF_KEY,
            prefKey = DeviceKeysetManager.KEYSET_PREF_NAME,
        )
        corruptStoredKeyset(
            prefFileName = DeviceKeysetManager.SIGNING_KEYSET_PREF_KEY,
            prefKey = DeviceKeysetManager.SIGNING_KEYSET_PREF_NAME,
        )

        val corrupted = DeviceKeysetManager(context, KeysetSource.ANDROID_KEYSTORE)
        assertThrows(KeystoreUnavailableException::class.java) { corrupted.getPublicKeyBase64() }
        assertThrows(KeystoreUnavailableException::class.java) { corrupted.getSigningPublicKeyBase64() }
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
        for (prefFileName in listOf(DeviceKeysetManager.KEYSET_PREF_KEY, DeviceKeysetManager.SIGNING_KEYSET_PREF_KEY)) {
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
