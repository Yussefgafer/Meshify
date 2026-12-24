package com.p2p.meshify.core.crypto

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore

/**
 * Deletes Keystore aliases under this library test APK's own UID, which is
 * distinct from the production com.p2p.meshify UID; app-UID alias failures are
 * covered separately by AppKeystoreFailureInstrumentedTest behind an opt-in.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreFailureInstrumentedTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        TinkRegistration.register()
        context = ApplicationProvider.getApplicationContext()
        resetIdentity()
    }

    @After
    fun tearDown() {
        resetIdentity()
    }

    @Test
    fun deletedEncryptionMasterKey_failsClosedWithoutSilentRegeneration() {
        val valid = createIdentity()
        assertTrue(valid.publicKeyBase64.isNotEmpty())
        assertTrue(valid.signingPublicKeyBase64.isNotEmpty())
        val storedBefore = storedValue(
            AndroidKeystoreKeysetProvider.KEYSET_PREF_KEY,
            AndroidKeystoreKeysetProvider.KEYSET_PREF_NAME,
        )
        assertTrue(storedBefore.isNotEmpty())

        deleteAlias(ENCRYPTION_MASTER_KEY_ALIAS)

        val failed = createIdentity()
        assertThrows(KeystoreUnavailableException::class.java) { failed.publicKeyBase64 }
        assertEquals(storedBefore, storedValue(
            AndroidKeystoreKeysetProvider.KEYSET_PREF_KEY,
            AndroidKeystoreKeysetProvider.KEYSET_PREF_NAME,
        ))
        assertFalse(keyStoreContains(ENCRYPTION_MASTER_KEY_ALIAS))
    }

    @Test
    fun deletedSigningMasterKey_failsClosedWithoutSilentRegeneration() {
        val valid = createIdentity()
        assertTrue(valid.publicKeyBase64.isNotEmpty())
        assertTrue(valid.signingPublicKeyBase64.isNotEmpty())
        val storedBefore = storedValue(
            AndroidKeystoreKeysetProvider.SIGNING_KEYSET_PREF_KEY,
            AndroidKeystoreKeysetProvider.SIGNING_KEYSET_PREF_NAME,
        )
        assertTrue(storedBefore.isNotEmpty())

        deleteAlias(SIGNING_MASTER_KEY_ALIAS)

        val failed = createIdentity()
        assertThrows(KeystoreUnavailableException::class.java) { failed.signingPublicKeyBase64 }
        assertEquals(storedBefore, storedValue(
            AndroidKeystoreKeysetProvider.SIGNING_KEYSET_PREF_KEY,
            AndroidKeystoreKeysetProvider.SIGNING_KEYSET_PREF_NAME,
        ))
        assertFalse(keyStoreContains(SIGNING_MASTER_KEY_ALIAS))
    }

    @Test
    fun deletedEncryptionMasterKey_preservesSigningIdentity() {
        val valid = createIdentity()
        assertTrue(valid.publicKeyBase64.isNotEmpty())
        val signingPublicKey = valid.signingPublicKeyBase64
        val encryptionPreferencesBefore = storedValue(
            AndroidKeystoreKeysetProvider.KEYSET_PREF_KEY,
            AndroidKeystoreKeysetProvider.KEYSET_PREF_NAME,
        )

        deleteAlias(ENCRYPTION_MASTER_KEY_ALIAS)

        val signingOnly = createIdentity()
        assertEquals(signingPublicKey, signingOnly.signingPublicKeyBase64)
        assertEquals(encryptionPreferencesBefore, storedValue(
            AndroidKeystoreKeysetProvider.KEYSET_PREF_KEY,
            AndroidKeystoreKeysetProvider.KEYSET_PREF_NAME,
        ))
    }

    @Test
    fun deletedSigningMasterKey_preservesEncryptionIdentity() {
        val valid = createIdentity()
        val encryptionPublicKey = valid.publicKeyBase64
        assertTrue(valid.signingPublicKeyBase64.isNotEmpty())
        val signingPreferencesBefore = storedValue(
            AndroidKeystoreKeysetProvider.SIGNING_KEYSET_PREF_KEY,
            AndroidKeystoreKeysetProvider.SIGNING_KEYSET_PREF_NAME,
        )

        deleteAlias(SIGNING_MASTER_KEY_ALIAS)

        val encryptionOnly = createIdentity()
        assertEquals(encryptionPublicKey, encryptionOnly.publicKeyBase64)
        assertEquals(signingPreferencesBefore, storedValue(
            AndroidKeystoreKeysetProvider.SIGNING_KEYSET_PREF_KEY,
            AndroidKeystoreKeysetProvider.SIGNING_KEYSET_PREF_NAME,
        ))
    }

    private fun createIdentity(): DeviceIdentity = DeviceIdentity(AndroidKeystoreKeysetProvider(context))

    private fun resetIdentity() {
        deleteAlias(ENCRYPTION_MASTER_KEY_ALIAS)
        deleteAlias(SIGNING_MASTER_KEY_ALIAS)
        clearPreferences(AndroidKeystoreKeysetProvider.KEYSET_PREF_KEY)
        clearPreferences(AndroidKeystoreKeysetProvider.SIGNING_KEYSET_PREF_KEY)
        val fresh = createIdentity()
        assertTrue("Fresh encryption identity was not created", fresh.publicKeyBase64.isNotEmpty())
        assertTrue("Fresh signing identity was not created", fresh.signingPublicKeyBase64.isNotEmpty())
    }

    private fun clearPreferences(name: String) {
        val committed = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        assertTrue("Could not clear identity preferences $name", committed)
    }

    private fun storedValue(
        preferenceFile: String,
        key: String,
    ): String =
        context.getSharedPreferences(preferenceFile, Context.MODE_PRIVATE).getString(key, null).orEmpty()

    private fun deleteAlias(alias: String) {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }

    private fun keyStoreContains(alias: String): Boolean =
        KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }.containsAlias(alias)

    private companion object {
        const val ENCRYPTION_MASTER_KEY_ALIAS = "meshify_keyset_master_key"
        const val SIGNING_MASTER_KEY_ALIAS = "meshify_signing_keyset_master_key"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    }
}
