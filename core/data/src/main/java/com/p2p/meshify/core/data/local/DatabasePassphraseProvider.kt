package com.p2p.meshify.core.data.local

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.p2p.meshify.core.util.Logger
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface DatabaseKeyWrapper {
    fun wrap(passphrase: ByteArray): String

    fun unwrap(wrapped: String): ByteArray
}

internal class AndroidKeystoreKeyWrapper : DatabaseKeyWrapper {
    override fun wrap(passphrase: ByteArray): String {
        val key = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv.size == IV_LENGTH_BYTES) { "Unexpected database passphrase IV length" }
        val ciphertext = cipher.doFinal(passphrase)
        val blob = iv + ciphertext
        return Base64.encodeToString(blob, Base64.NO_WRAP)
    }

    override fun unwrap(wrapped: String): ByteArray {
        val key = requireExistingKey()
        val blob = Base64.decode(wrapped, Base64.NO_WRAP)
        val ivLength = blob.size - DatabasePassphraseProvider.PASSPHRASE_BYTES - TAG_LENGTH_BYTES
        require(ivLength > 0) { "Stored database passphrase blob is too short" }
        val iv = blob.copyOfRange(0, ivLength)
        val ciphertext = blob.copyOfRange(ivLength, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    private fun getOrCreateKey(): SecretKey {
        loadKeyStore().let { keyStore ->
            existingKey(keyStore)?.let { return it }
        }
        val spec =
            KeyGenParameterSpec
                .Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun requireExistingKey(): SecretKey =
        existingKey(loadKeyStore())
            ?: throw IllegalStateException("Database passphrase key is missing from the Android Keystore")

    private fun existingKey(keyStore: KeyStore): SecretKey? {
        val entry = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        return entry?.secretKey
    }

    private fun loadKeyStore(): KeyStore {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER)
        keyStore.load(null)
        return keyStore
    }

    companion object {
        internal const val KEY_ALIAS = "meshify_db_passphrase_key"
        internal const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        internal const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH_BYTES = 12
        private const val TAG_LENGTH_BYTES = 16
        private const val TAG_LENGTH_BITS = 128
    }
}

internal class DatabasePassphraseProvider(
    private val context: Context,
    private val keyWrapper: DatabaseKeyWrapper = AndroidKeystoreKeyWrapper(),
) {
    fun hasStoredPassphrase(): Boolean = preferences().getString(PREF_WRAPPED_PASSPHRASE, null) != null

    fun getOrCreatePassphrase(): ByteArray {
        synchronized(LOCK) {
            val prefs = preferences()
            val stored = prefs.getString(PREF_WRAPPED_PASSPHRASE, null)
            if (stored != null) {
                return try {
                    keyWrapper.unwrap(stored)
                } catch (e: Exception) {
                    Logger.e("Stored database passphrase could not be unwrapped", e, tag = TAG)
                    throw DatabaseEncryptionException("Stored database passphrase could not be unwrapped", e)
                }
            }

            val passphrase = ByteArray(PASSPHRASE_BYTES).also { SecureRandom().nextBytes(it) }
            val wrapped =
                try {
                    keyWrapper.wrap(passphrase)
                } catch (e: Exception) {
                    Logger.e("Database passphrase could not be wrapped", e, tag = TAG)
                    throw DatabaseEncryptionException("Database passphrase could not be wrapped", e)
                }

            val committed = prefs.edit().putString(PREF_WRAPPED_PASSPHRASE, wrapped).commit()
            if (!committed) {
                Logger.e("Database passphrase could not be persisted", tag = TAG)
                throw DatabaseEncryptionException("Database passphrase could not be persisted")
            }
            return passphrase
        }
    }

    private fun preferences() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        internal const val PREFS_NAME = "meshify_db_security"
        internal const val PREF_WRAPPED_PASSPHRASE = "wrapped_passphrase"
        internal const val PASSPHRASE_BYTES = 32
        private const val TAG = "DatabaseEncryption"
        private val LOCK = Any()
    }
}
