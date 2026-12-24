package com.p2p.meshify.crypto

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2p.meshify.core.crypto.AndroidKeystoreKeysetProvider
import com.p2p.meshify.core.crypto.DeviceIdentity
import com.p2p.meshify.core.crypto.KeystoreUnavailableException
import com.p2p.meshify.core.crypto.TinkRegistration
import org.junit.After
import org.junit.Assume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore

/**
 * Runs against the app UID rather than a library test APK UID. Alias deletion
 * is the corruption mechanism because Android Keystore key material is not
 * exportable. Cleanup resets only the two app identity aliases and preferences.
 *
 * Requires the instrumentation argument {@code allow_destructive_identity_tests=true}
 * because each test deletes production master-key aliases. Without the opt-in,
 * all tests are skipped via [Assume] and no Keystore or preference state is touched.
 */
@RunWith(AndroidJUnit4::class)
class AppKeystoreFailureInstrumentedTest {
    private lateinit var context: Context
    private var destructiveOptIn = false

    @Before
    fun setUp() {
        destructiveOptIn = InstrumentationRegistry.getArguments().getString(OPT_IN_ARGUMENT) == "true"
        Assume.assumeTrue(
            "Destructive identity tests require -e $OPT_IN_ARGUMENT=true; " +
                "refusing to delete production master-key aliases without explicit opt-in",
            destructiveOptIn,
        )
        TinkRegistration.register()
        context = ApplicationProvider.getApplicationContext()
        resetIdentity()
    }

    @After
    fun tearDown() {
        if (destructiveOptIn) resetIdentity()
    }

    @Test
    fun deletedEncryptionMasterKey_failsClosedWithoutSilentRegeneration() {
        val valid = createIdentity()
        assertTrue(valid.publicKeyBase64.isNotEmpty())
        assertTrue(valid.signingPublicKeyBase64.isNotEmpty())
        val storedBefore = storedValue(ENCRYPTION_PREFERENCES, ENCRYPTION_KEY)
        assertTrue(storedBefore.isNotEmpty())

        deleteAlias(ENCRYPTION_MASTER_KEY_ALIAS)

        val failed = createIdentity()
        assertThrows(KeystoreUnavailableException::class.java) { failed.publicKeyBase64 }
        assertEquals(storedBefore, storedValue(ENCRYPTION_PREFERENCES, ENCRYPTION_KEY))
        assertFalse(keyStoreContains(ENCRYPTION_MASTER_KEY_ALIAS))
    }

    @Test
    fun deletedSigningMasterKey_failsClosedWithoutSilentRegeneration() {
        val valid = createIdentity()
        assertTrue(valid.publicKeyBase64.isNotEmpty())
        assertTrue(valid.signingPublicKeyBase64.isNotEmpty())
        val storedBefore = storedValue(SIGNING_PREFERENCES, SIGNING_KEY)
        assertTrue(storedBefore.isNotEmpty())

        deleteAlias(SIGNING_MASTER_KEY_ALIAS)

        val failed = createIdentity()
        assertThrows(KeystoreUnavailableException::class.java) { failed.signingPublicKeyBase64 }
        assertEquals(storedBefore, storedValue(SIGNING_PREFERENCES, SIGNING_KEY))
        assertFalse(keyStoreContains(SIGNING_MASTER_KEY_ALIAS))
    }

    @Test
    fun deletedEncryptionMasterKey_preservesSigningIdentity() {
        val valid = createIdentity()
        assertTrue(valid.publicKeyBase64.isNotEmpty())
        val signingPublicKey = valid.signingPublicKeyBase64
        val encryptionPreferencesBefore = storedValue(ENCRYPTION_PREFERENCES, ENCRYPTION_KEY)

        deleteAlias(ENCRYPTION_MASTER_KEY_ALIAS)

        val signingOnly = createIdentity()
        assertEquals(signingPublicKey, signingOnly.signingPublicKeyBase64)
        assertEquals(encryptionPreferencesBefore, storedValue(ENCRYPTION_PREFERENCES, ENCRYPTION_KEY))
    }

    @Test
    fun deletedSigningMasterKey_preservesEncryptionIdentity() {
        val valid = createIdentity()
        val encryptionPublicKey = valid.publicKeyBase64
        assertTrue(valid.signingPublicKeyBase64.isNotEmpty())
        val signingPreferencesBefore = storedValue(SIGNING_PREFERENCES, SIGNING_KEY)

        deleteAlias(SIGNING_MASTER_KEY_ALIAS)

        val encryptionOnly = createIdentity()
        assertEquals(encryptionPublicKey, encryptionOnly.publicKeyBase64)
        assertEquals(signingPreferencesBefore, storedValue(SIGNING_PREFERENCES, SIGNING_KEY))
    }

    private fun createIdentity(): DeviceIdentity = DeviceIdentity(AndroidKeystoreKeysetProvider(context))

    private fun resetIdentity() {
        deleteAlias(ENCRYPTION_MASTER_KEY_ALIAS)
        deleteAlias(SIGNING_MASTER_KEY_ALIAS)
        clearPreferences(ENCRYPTION_PREFERENCES)
        clearPreferences(SIGNING_PREFERENCES)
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
        const val OPT_IN_ARGUMENT = "allow_destructive_identity_tests"
        const val ENCRYPTION_PREFERENCES = "device_keyset"
        const val SIGNING_PREFERENCES = "device_signing_keyset"
        const val ENCRYPTION_KEY = "meshify_device_keyset"
        const val SIGNING_KEY = "meshify_device_signing_keyset"
        const val ENCRYPTION_MASTER_KEY_ALIAS = "meshify_keyset_master_key"
        const val SIGNING_MASTER_KEY_ALIAS = "meshify_signing_keyset_master_key"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    }
}
