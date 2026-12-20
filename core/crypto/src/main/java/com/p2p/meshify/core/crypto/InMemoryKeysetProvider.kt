package com.p2p.meshify.core.crypto

import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.hybrid.HybridKeyTemplates
import com.google.crypto.tink.signature.SignatureKeyTemplates

/**
 * Test implementation of [KeysetProvider]: generates a fresh identity in
 * process memory once per instance. It is never wired into the production
 * graph and must not be used in production because a restart would silently
 * replace the device key.
 */
class InMemoryKeysetProvider : KeysetProvider {
    private val encryptionKeysetHandle: KeysetHandle by lazy {
        KeysetHandle.generateNew(HybridKeyTemplates.ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM)
    }

    private val signingKeysetHandle: KeysetHandle by lazy {
        KeysetHandle.generateNew(SignatureKeyTemplates.ED25519)
    }

    override fun encryptionKeyset(): KeysetHandle = encryptionKeysetHandle

    override fun signingKeyset(): KeysetHandle = signingKeysetHandle
}
