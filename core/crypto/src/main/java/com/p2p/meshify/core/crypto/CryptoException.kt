package com.p2p.meshify.core.crypto

open class CryptoException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

open class CryptoDecryptionException(
    message: String,
    cause: Throwable? = null,
) : CryptoException(message, cause)

/**
 * The device identity could not be loaded from Android Keystore. Sending stays
 * blocked: a replacement identity would be rejected by peers that pinned the
 * original key.
 */
class KeystoreUnavailableException(
    message: String = "Device identity could not be loaded from Android Keystore; sending is blocked",
    cause: Throwable? = null,
) : CryptoException(message, cause)

/** The message signature is missing, malformed, or does not verify. */
class CryptoVerificationException(
    message: String,
    cause: Throwable? = null,
) : CryptoException(message, cause)
