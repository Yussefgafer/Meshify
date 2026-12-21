package com.p2p.meshify.core.crypto

import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.hybrid.HybridKeyTemplates
import com.google.crypto.tink.signature.SignatureKeyTemplates
import java.io.ByteArrayOutputStream
import java.util.Base64

@Suppress("DEPRECATION")
internal fun generateKeyset(): KeysetHandle = KeysetHandle.generateNew(HybridKeyTemplates.ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM)

internal fun generatePublicKeyset(): KeysetHandle = generateKeyset().publicKeysetHandle

@Suppress("DEPRECATION")
internal fun exportKeyBase64(handle: KeysetHandle): String {
    val output = ByteArrayOutputStream()
    CleartextKeysetHandle.write(handle, JsonKeysetWriter.withOutputStream(output))
    return Base64.getEncoder().encodeToString(output.toByteArray())
}

internal fun exportPublicBase64(handle: KeysetHandle): String = exportKeyBase64(handle.publicKeysetHandle)

@Suppress("DEPRECATION")
internal fun generateSigningPublicBase64(): String {
    val handle = KeysetHandle.generateNew(SignatureKeyTemplates.ED25519)
    return exportKeyBase64(handle.publicKeysetHandle)
}

@Suppress("DEPRECATION")
internal fun generatePrivateSigningKeyBase64(): String {
    val handle = KeysetHandle.generateNew(SignatureKeyTemplates.ED25519)
    return exportKeyBase64(handle)
}

internal class CryptoTestDevice(
    val id: String,
) {
    val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 100L)
    val identity: DeviceIdentity = DeviceIdentity(InMemoryKeysetProvider())
    val cipher: TinkMessageCipher = TinkMessageCipher(identity, store)

    val publicKey: String
        get() = identity.publicKeyBase64

    val signingPublicKey: String
        get() = identity.signingPublicKeyBase64

    fun learnPeer(peer: CryptoTestDevice) {
        store.store(peer.id, peer.publicKey)
        store.storeSigningKey(peer.id, peer.signingPublicKey)
    }
}
