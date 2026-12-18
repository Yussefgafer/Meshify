package com.p2p.meshify.core.crypto

import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.signature.SignatureConfig

/**
 * Registers the Tink primitive configs this app uses: ECIES hybrid encryption
 * and Ed25519 signatures.
 *
 * Must be called once before any keyset is generated, read, or used to encrypt,
 * sign, or verify. Registration is idempotent, so test setups may call it too.
 */
object TinkRegistration {
    fun register() {
        HybridConfig.register()
        SignatureConfig.register()
    }
}
