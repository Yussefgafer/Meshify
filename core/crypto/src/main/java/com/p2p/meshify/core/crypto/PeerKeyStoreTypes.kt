package com.p2p.meshify.core.crypto

/** Outcome of offering a public key for a peer. */
sealed interface PeerKeyStoreResult {
    data object Stored : PeerKeyStoreResult

    /** The offered key matches the key already pinned for this peer. */
    data object AlreadyPinned : PeerKeyStoreResult

    /** The offered key differs from the pinned key and was not stored. */
    data object Conflict : PeerKeyStoreResult

    /** The offered value could not be decoded as a keyset; no state changed. */
    data object Invalid : PeerKeyStoreResult
}

/**
 * Outcome of applying one handshake's keys atomically under a single peer lock.
 *
 * [signingResult] is null when no signing key was advertised, or when the
 * encryption key was invalid and the signing key was left untouched. When the
 * encryption result is [PeerKeyStoreResult.Conflict], a signing result of
 * [PeerKeyStoreResult.Conflict] means the advertised signing key differs from
 * the pinned one (or none is pinned yet) and was retained as the signing half
 * of the pending change; [PeerKeyStoreResult.AlreadyPinned] means it matched
 * the pinned signing key, so no signing candidate is pending.
 */
data class HandshakeStoreResult(
    val encryptionResult: PeerKeyStoreResult,
    val signingResult: PeerKeyStoreResult?,
)

/** Notifications about rejected keys that tried to replace a pinned identity. */
sealed interface PeerKeyEvent {
    val peerId: String

    data class ConflictRejected(
        override val peerId: String,
    ) : PeerKeyEvent
}
