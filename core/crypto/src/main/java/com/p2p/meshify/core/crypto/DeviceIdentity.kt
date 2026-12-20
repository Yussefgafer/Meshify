package com.p2p.meshify.core.crypto

import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.KeysetHandle
import java.io.ByteArrayOutputStream
import java.util.Base64

class DeviceIdentity(
    private val keysetProvider: KeysetProvider,
) {
    fun encryptionPrivateKeyset(): KeysetHandle = keysetProvider.encryptionKeyset()

    fun signingPrivateKeyset(): KeysetHandle = keysetProvider.signingKeyset()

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
