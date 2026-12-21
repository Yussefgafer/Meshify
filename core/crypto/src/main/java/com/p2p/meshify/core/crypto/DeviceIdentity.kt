package com.p2p.meshify.core.crypto

import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.KeysetHandle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

class DeviceIdentity(
    private val keysetProvider: KeysetProvider,
) {
    private val _keystoreUnavailable = MutableStateFlow(false)

    private val cachedFailure = AtomicReference<KeystoreUnavailableException?>()

    /**
     * Latched failure state: once identity loading fails in the production
     * provider it stays failed for this process and every caller fails closed.
     * The first failure is cached for the process and rethrown on later calls;
     * the provider is not re-queried after a failure, so the retrying
     * `by lazy` in the provider is never reached again.
     */
    val keystoreUnavailable: StateFlow<Boolean> = _keystoreUnavailable.asStateFlow()

    fun encryptionPrivateKeyset(): KeysetHandle = loadKeyset { keysetProvider.encryptionKeyset() }

    fun signingPrivateKeyset(): KeysetHandle = loadKeyset { keysetProvider.signingKeyset() }

    private fun loadKeyset(loader: () -> KeysetHandle): KeysetHandle {
        cachedFailure.get()?.let { throw it }
        return try {
            loader()
        } catch (e: KeystoreUnavailableException) {
            cachedFailure.compareAndSet(null, e)
            _keystoreUnavailable.value = true
            throw e
        }
    }

    // Serialized once, then served from cache: handshakes export this on every
    // connect, so re-serializing per call would repeat work for the same key.
    val publicKeyBase64: String by lazy { exportPublicKeyBase64(encryptionPrivateKeyset().publicKeysetHandle) }

    // Same caching as the encryption public key above.
    val signingPublicKeyBase64: String by lazy { exportPublicKeyBase64(signingPrivateKeyset().publicKeysetHandle) }

    private fun exportPublicKeyBase64(handle: KeysetHandle): String {
        val out = ByteArrayOutputStream()
        CleartextKeysetHandle.write(handle, JsonKeysetWriter.withOutputStream(out))
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }
}
