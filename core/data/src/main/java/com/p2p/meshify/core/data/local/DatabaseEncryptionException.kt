package com.p2p.meshify.core.data.local

/** Thrown when the database passphrase cannot be created, wrapped, unwrapped, or persisted. */
class DatabaseEncryptionException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
