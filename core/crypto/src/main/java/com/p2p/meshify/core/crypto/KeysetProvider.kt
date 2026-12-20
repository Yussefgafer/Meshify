package com.p2p.meshify.core.crypto

import com.google.crypto.tink.KeysetHandle

/**
 * Supplies the device identity keysets. The provider decides where the keys
 * live; [DeviceIdentity] never reads storage itself.
 */
interface KeysetProvider {
    /** Private ECIES keyset: decrypts what peers send to us. */
    fun encryptionKeyset(): KeysetHandle

    /** Private ED25519 keyset: signs our outgoing frames. */
    fun signingKeyset(): KeysetHandle
}
