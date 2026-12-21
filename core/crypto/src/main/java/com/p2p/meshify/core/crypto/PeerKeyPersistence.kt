package com.p2p.meshify.core.crypto

/**
 * The pinned public keys for one peer, as canonical Base64-encoded public
 * keysets. A null half means this peer has no pinned key of that kind.
 */
data class PersistedPeerKeys(
    val encryptionPublicKeyBase64: String?,
    val signingPublicKeyBase64: String?,
)

/**
 * Storage for pinned peer public keys so they survive a process restart
 * under the same first-sight pinning rules. Keys are canonical Base64-encoded
 * public keysets only. Pending key changes and unsupported flags are not
 * persisted: after a restart a peer that never handshakes again must not be
 * treated as an explicit unsupported signal, and a pending change needs a
 * fresh explicit user decision in this process.
 */
interface PeerKeyPersistence {
    fun loadAll(): Map<String, PersistedPeerKeys>

    fun save(
        peerId: String,
        keys: PersistedPeerKeys,
    )

    fun remove(peerId: String)
}
