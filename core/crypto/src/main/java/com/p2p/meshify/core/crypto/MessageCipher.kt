package com.p2p.meshify.core.crypto

sealed class EncryptResult {
    data class Success(
        val ciphertext: ByteArray,
    ) : EncryptResult() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Success) return false
            return ciphertext.contentEquals(other.ciphertext)
        }

        override fun hashCode(): Int = ciphertext.contentHashCode()
    }

    /**
     * Waiting timeout expired without receiving recipient's public key.
     * Caller should fallback to offline queueing / retry.
     */
    data object PublicKeyUnavailable : EncryptResult()

    /**
     * Peer explicitly signaled it does not support encryption (e.g. handshake without public key).
     * Caller must not send automatically; requires explicit unencrypted user action.
     */
    data object PeerDoesNotSupportEncryption : EncryptResult()
}

interface MessageCipher {
    /**
     * Encrypts plaintext for [recipientId] and binds the ciphertext to
     * [senderId], [recipientId], [messageId] and the protocol version. The
     * receiving side must supply the same ids or verification and decryption
     * both fail.
     */
    suspend fun encryptFor(
        recipientId: String,
        senderId: String,
        messageId: String,
        plaintext: ByteArray,
    ): EncryptResult

    /**
     * Verifies the sender's signature before decrypting with our private key.
     * [senderId] selects the verification key pinned for that peer and, together
     * with [recipientId] and [messageId], must match the context used to encrypt.
     */
    fun decrypt(
        ciphertext: ByteArray,
        senderId: String,
        recipientId: String,
        messageId: String,
    ): ByteArray

    /** Returns this device's public key as a Base64-encoded JSON string, for sharing in Handshake */
    fun getPublicKeyBase64(): String

    /** Returns this device's verification key as a Base64-encoded JSON string, for sharing in Handshake */
    fun getSigningPublicKeyBase64(): String?
}
