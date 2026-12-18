package com.p2p.meshify.core.crypto

import com.google.crypto.tink.KeysetHandle
import java.util.concurrent.ConcurrentHashMap

/**
 * Holds at most one pending key change per peer. The encryption and signing
 * halves stay in one entry so they are retained, replaced, accepted, or
 * dropped together.
 *
 * Mutations are not synchronized here: [PeerPublicKeyStore] performs every
 * write while holding that peer's lock, which also serializes accepted
 * changes against handshakes. Reads via [has] are safe from any thread.
 */
internal class PeerPendingKeyChanges {
    data class PendingKeyChange(
        val encryptionKey: KeysetHandle? = null,
        val signingKey: KeysetHandle? = null,
    ) {
        val isEmpty: Boolean
            get() = encryptionKey == null && signingKey == null
    }

    private val pending = ConcurrentHashMap<String, PendingKeyChange>()

    fun has(peerId: String): Boolean = pending.containsKey(peerId)

    /** Replaces the whole entry with a differing encryption key. */
    fun retainEncryptionConflict(
        peerId: String,
        encryptionKey: KeysetHandle,
    ) {
        pending[peerId] = PendingKeyChange(encryptionKey = encryptionKey)
    }

    /** Keeps any pending encryption half and replaces the signing half. */
    fun retainSigningConflict(
        peerId: String,
        signingKey: KeysetHandle,
    ) {
        pending[peerId] =
            PendingKeyChange(
                encryptionKey = pending[peerId]?.encryptionKey,
                signingKey = signingKey,
            )
    }

    /** Sets or drops the signing half without touching the encryption half. */
    fun setSigningCandidate(
        peerId: String,
        signingKey: KeysetHandle?,
    ) {
        val updated =
            PendingKeyChange(
                encryptionKey = pending[peerId]?.encryptionKey,
                signingKey = signingKey,
            )
        if (updated.isEmpty) {
            pending.remove(peerId)
        } else {
            pending[peerId] = updated
        }
    }

    fun dropSigningCandidate(peerId: String) = setSigningCandidate(peerId, null)

    /** Removes and returns the pending change so it can be applied once. */
    fun take(peerId: String): PendingKeyChange? = pending.remove(peerId)

    fun remove(peerId: String) {
        pending.remove(peerId)
    }
}
