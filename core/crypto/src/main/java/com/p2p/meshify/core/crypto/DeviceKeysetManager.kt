package com.p2p.meshify.core.crypto

import android.content.Context
import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.hybrid.HybridKeyTemplates
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.proto.KeyTemplate
import com.google.crypto.tink.signature.SignatureKeyTemplates
import com.p2p.meshify.core.util.Logger
import java.io.ByteArrayOutputStream
import java.util.Base64

/** Selects where a [DeviceKeysetManager] keeps the device identity keys. */
enum class KeysetSource {
    /** Keystore-backed keys; a load failure blocks sending. */
    ANDROID_KEYSTORE,

    /** Process-local keys, generated once per manager instance. */
    IN_MEMORY,
}

class DeviceKeysetManager(
    private val context: Context,
    private val keysetSource: KeysetSource = KeysetSource.ANDROID_KEYSTORE,
) {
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
        when (keysetSource) {
            KeysetSource.ANDROID_KEYSTORE -> {
                loadFromKeystore(
                    prefName = KEYSET_PREF_NAME,
                    prefKey = KEYSET_PREF_KEY,
                    template = HybridKeyTemplates.ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM,
                    masterKeyUri = MASTER_KEY_URI,
                    label = "encryption",
                )
            }

            KeysetSource.IN_MEMORY -> {
                KeysetHandle.generateNew(HybridKeyTemplates.ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM)
            }
        }
    }

    private val signingKeysetHandle: KeysetHandle by lazy {
        when (keysetSource) {
            KeysetSource.ANDROID_KEYSTORE -> {
                loadFromKeystore(
                    prefName = SIGNING_KEYSET_PREF_NAME,
                    prefKey = SIGNING_KEYSET_PREF_KEY,
                    template = SignatureKeyTemplates.ED25519,
                    masterKeyUri = SIGNING_MASTER_KEY_URI,
                    label = "signing",
                )
            }

            KeysetSource.IN_MEMORY -> {
                KeysetHandle.generateNew(SignatureKeyTemplates.ED25519)
            }
        }
    }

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

    /** Private keyset handle for local decryption */
    fun getPrivateKeysetHandle(): KeysetHandle = encryptionKeysetHandle

    /** Public keyset handle for sharing with peers */
    fun getPublicKeysetHandle(): KeysetHandle = getPrivateKeysetHandle().publicKeysetHandle

    /** Exports the given public keyset as a Base64 encoded JSON string. */
    private fun exportPublicKeyBase64(handle: KeysetHandle): String {
        val outputStream = ByteArrayOutputStream()
        CleartextKeysetHandle.write(
            handle,
            JsonKeysetWriter.withOutputStream(outputStream),
        )
        return Base64.getEncoder().encodeToString(outputStream.toByteArray())
    }

    // Serialized once, then served from cache: handshakes export this on every
    // connect, so re-serializing per call would repeat work for the same key.
    private val cachedPublicKeyBase64: String by lazy { exportPublicKeyBase64(getPublicKeysetHandle()) }

    /** Exports our public key as a Base64 encoded JSON string to put in Handshake */
    fun getPublicKeyBase64(): String = cachedPublicKeyBase64

    /** Private signing keyset handle used to authenticate outgoing messages */
    fun getSigningPrivateKeysetHandle(): KeysetHandle = signingKeysetHandle

    /** Public half of the signing keyset, shared so peers can verify our messages */
    fun getSigningPublicKeysetHandle(): KeysetHandle = getSigningPrivateKeysetHandle().publicKeysetHandle

    // Same caching as the encryption public key above.
    private val cachedSigningPublicKeyBase64: String by lazy { exportPublicKeyBase64(getSigningPublicKeysetHandle()) }

    /** Exports our verification key as a Base64 encoded JSON string to put in Handshake */
    fun getSigningPublicKeyBase64(): String = cachedSigningPublicKeyBase64
}
