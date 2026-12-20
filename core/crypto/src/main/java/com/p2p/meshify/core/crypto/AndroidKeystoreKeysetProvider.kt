package com.p2p.meshify.core.crypto

import android.content.Context
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.hybrid.HybridKeyTemplates
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.proto.KeyTemplate
import com.google.crypto.tink.signature.SignatureKeyTemplates
import com.p2p.meshify.core.util.Logger

class AndroidKeystoreKeysetProvider(
    private val context: Context,
) : KeysetProvider {
    companion object {
        // internal so the instrumented Keystore test corrupts and clears the
        // exact SharedPreferences locations the production keysets live in.
        // Tink's withSharedPref(context, keysetName, prefFileName) takes the
        // NAME constant as the key inside the file the KEY constant names.
        internal const val KEYSET_PREF_NAME = "meshify_device_keyset"
        internal const val KEYSET_PREF_KEY = "device_keyset"
        private const val MASTER_KEY_URI = "android-keystore://meshify_keyset_master_key"

        internal const val SIGNING_KEYSET_PREF_NAME = "meshify_device_signing_keyset"
        internal const val SIGNING_KEYSET_PREF_KEY = "device_signing_keyset"
        private const val SIGNING_MASTER_KEY_URI = "android-keystore://meshify_signing_keyset_master_key"
    }

    private val encryptionKeysetHandle: KeysetHandle by lazy {
        loadFromKeystore(
            prefName = KEYSET_PREF_NAME,
            prefKey = KEYSET_PREF_KEY,
            template = HybridKeyTemplates.ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM,
            masterKeyUri = MASTER_KEY_URI,
            label = "encryption",
        )
    }

    private val signingKeysetHandle: KeysetHandle by lazy {
        loadFromKeystore(
            prefName = SIGNING_KEYSET_PREF_NAME,
            prefKey = SIGNING_KEYSET_PREF_KEY,
            template = SignatureKeyTemplates.ED25519,
            masterKeyUri = SIGNING_MASTER_KEY_URI,
            label = "signing",
        )
    }

    override fun encryptionKeyset(): KeysetHandle = encryptionKeysetHandle

    override fun signingKeyset(): KeysetHandle = signingKeysetHandle

    /**
     * Loads one device identity from Android Keystore. A failure is terminal for
     * that identity: no process-local key is generated as a substitute.
     */
    private fun loadFromKeystore(
        prefName: String,
        prefKey: String,
        template: KeyTemplate,
        masterKeyUri: String,
        label: String,
    ): KeysetHandle =
        try {
            // withSharedPref(context, keysetName, prefFileName) stores the keyset
            // under `keysetName` inside the SharedPreferences file `prefFileName`.
            AndroidKeysetManager
                .Builder()
                .withSharedPref(context, prefName, prefKey)
                .withKeyTemplate(template)
                .withMasterKeyUri(masterKeyUri)
                .build()
                .keysetHandle
        } catch (e: Exception) {
            Logger.e("Device $label identity could not be loaded from Android Keystore", e, tag = "Crypto")
            throw KeystoreUnavailableException("Device $label identity could not be loaded", e)
        }
}
