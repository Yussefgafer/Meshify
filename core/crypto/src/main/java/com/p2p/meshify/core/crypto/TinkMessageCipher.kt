package com.p2p.meshify.core.crypto

import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.PublicKeySign
import com.google.crypto.tink.PublicKeyVerify
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom

class TinkMessageCipher(
    private val deviceKeysetManager: DeviceKeysetManager,
    private val peerPublicKeyStore: PeerPublicKeyStore,
) : MessageCipher {
    private val secureRandom = SecureRandom()

    override suspend fun encryptFor(
        recipientId: String,
        senderId: String,
        messageId: String,
        plaintext: ByteArray,
    ): EncryptResult {
        if (peerPublicKeyStore.isKnownUnsupported(recipientId)) {
            return EncryptResult.PeerDoesNotSupportEncryption
        }

        val recipientPublicKey =
            peerPublicKeyStore.awaitKey(recipientId)
                ?: return if (peerPublicKeyStore.isKnownUnsupported(recipientId)) {
                    EncryptResult.PeerDoesNotSupportEncryption
                } else {
                    EncryptResult.PublicKeyUnavailable
                }

        return try {
            val context = contextBytes(senderId, recipientId, messageId, CONTEXT_VERSION)
            val hybridEncrypt = recipientPublicKey.getPrimitive(HybridEncrypt::class.java)
            val hybridCiphertext = hybridEncrypt.encrypt(plaintext, context)
            val signer = deviceKeysetManager.getSigningPrivateKeysetHandle().getPrimitive(PublicKeySign::class.java)
            val nonce = ByteArray(NONCE_LENGTH_BYTES).also(secureRandom::nextBytes)
            val signature = signer.sign(DOMAIN + context + nonce + hybridCiphertext)
            EncryptResult.Success(frameCiphertext(nonce, signature, hybridCiphertext))
        } catch (e: KeystoreUnavailableException) {
            // The local identity cannot be loaded; preserve the type so the UI
            // can explain that this device is at fault, not the peer.
            throw e
        } catch (e: GeneralSecurityException) {
            throw CryptoException("Failed to encrypt message for peer $recipientId", e)
        }
    }

    override fun decrypt(
        ciphertext: ByteArray,
        senderId: String,
        recipientId: String,
        messageId: String,
    ): ByteArray {
        val frame = parseFrame(ciphertext)
        val verificationKey =
            peerPublicKeyStore.getSigningKeyIfKnown(senderId)
                ?: throw CryptoVerificationException("No verification key pinned for sender $senderId")
        val context = contextBytes(senderId, recipientId, messageId, CONTEXT_VERSION)

        try {
            val verifier = verificationKey.getPrimitive(PublicKeyVerify::class.java)
            verifier.verify(frame.signature, DOMAIN + context + frame.nonce + frame.hybridCiphertext)
        } catch (e: GeneralSecurityException) {
            throw CryptoVerificationException("Signature verification failed for sender $senderId", e)
        }

        return try {
            val hybridDecrypt = deviceKeysetManager.getPrivateKeysetHandle().getPrimitive(HybridDecrypt::class.java)
            hybridDecrypt.decrypt(frame.hybridCiphertext, context)
        } catch (e: GeneralSecurityException) {
            throw CryptoDecryptionException("Failed to decrypt message", e)
        }
    }

    /**
     * Binds a message to its sender, recipient, id and protocol version. Each
     * string becomes a fixed-length SHA-256 digest so boundaries cannot be
     * shifted by choosing longer ids, and the version is a fixed 4-byte prefix.
     */
    private fun contextBytes(
        senderId: String,
        recipientId: String,
        messageId: String,
        version: Int,
    ): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        return ByteBuffer
            .allocate(INT_LENGTH_BYTES + SHA256_LENGTH_BYTES * STRING_FIELD_COUNT)
            .putInt(version)
            .put(digest.digest(senderId.toByteArray(Charsets.UTF_8)))
            .put(digest.digest(recipientId.toByteArray(Charsets.UTF_8)))
            .put(digest.digest(messageId.toByteArray(Charsets.UTF_8)))
            .array()
    }

    override fun getPublicKeyBase64(): String = deviceKeysetManager.getPublicKeyBase64()

    override fun getSigningPublicKeyBase64(): String = deviceKeysetManager.getSigningPublicKeyBase64()

    private fun frameCiphertext(
        nonce: ByteArray,
        signature: ByteArray,
        hybridCiphertext: ByteArray,
    ): ByteArray =
        ByteBuffer
            .allocate(HEADER_LENGTH_BYTES + signature.size + hybridCiphertext.size)
            .put(FORMAT_VERSION)
            .put(nonce)
            .putInt(signature.size)
            .put(signature)
            .put(hybridCiphertext)
            .array()

    private fun parseFrame(ciphertext: ByteArray): Frame {
        if (ciphertext.size < HEADER_LENGTH_BYTES || ciphertext[0] != FORMAT_VERSION) {
            throw CryptoVerificationException("Malformed signed message frame")
        }
        val signatureLength = ByteBuffer.wrap(ciphertext, SIGNATURE_LENGTH_OFFSET, INT_LENGTH_BYTES).int
        if (signatureLength < 0 || HEADER_LENGTH_BYTES.toLong() + signatureLength > ciphertext.size) {
            throw CryptoVerificationException("Malformed signed message frame")
        }
        val signatureEnd = HEADER_LENGTH_BYTES + signatureLength
        return Frame(
            nonce = ciphertext.copyOfRange(NONCE_OFFSET, SIGNATURE_LENGTH_OFFSET),
            signature = ciphertext.copyOfRange(HEADER_LENGTH_BYTES, signatureEnd),
            hybridCiphertext = ciphertext.copyOfRange(signatureEnd, ciphertext.size),
        )
    }

    private data class Frame(
        val nonce: ByteArray,
        val signature: ByteArray,
        val hybridCiphertext: ByteArray,
    )

    private companion object {
        const val MESSAGE_VERSION = 1
        const val FORMAT_VERSION: Byte = MESSAGE_VERSION.toByte()
        const val CONTEXT_VERSION = MESSAGE_VERSION
        const val NONCE_LENGTH_BYTES = 16
        const val INT_LENGTH_BYTES = 4
        const val SHA256_LENGTH_BYTES = 32
        const val STRING_FIELD_COUNT = 3
        const val NONCE_OFFSET = 1
        const val SIGNATURE_LENGTH_OFFSET = NONCE_OFFSET + NONCE_LENGTH_BYTES
        const val HEADER_LENGTH_BYTES = SIGNATURE_LENGTH_OFFSET + INT_LENGTH_BYTES
        val DOMAIN: ByteArray = "meshify-message-v1".toByteArray(Charsets.UTF_8)
    }
}
