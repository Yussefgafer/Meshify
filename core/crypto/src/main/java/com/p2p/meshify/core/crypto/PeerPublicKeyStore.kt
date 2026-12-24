package com.p2p.meshify.core.crypto

import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.JsonKeysetReader
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.signature.SignatureConfig
import com.p2p.meshify.core.common.util.HexUtil
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.util.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Pins the first valid public keys seen for each peer and rejects differing
 * keys until the user explicitly accepts a change. When a [PeerKeyPersistence]
 * is supplied, pinned keys are loaded from it at construction and every pin,
 * accepted change, and signing-key removal is written back under the peer
 * stripe lock; pending changes and unsupported flags stay memory-only.
 */
class PeerPublicKeyStore(
    private val defaultWaitTimeoutMs: Long = AppConfig.PEER_KEY_WAIT_TIMEOUT_MS,
    private val persistence: PeerKeyPersistence? = null,
) {
    private val _keyEvents =
        MutableSharedFlow<PeerKeyEvent>(
            replay = 0,
            extraBufferCapacity = 16,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val keyEvents: SharedFlow<PeerKeyEvent> = _keyEvents.asSharedFlow()

    private val knownKeys = ConcurrentHashMap<String, KeysetHandle>()
    private val keyFingerprints = ConcurrentHashMap<String, String>()
    private val knownSigningKeys = ConcurrentHashMap<String, KeysetHandle>()
    private val signingFingerprints = ConcurrentHashMap<String, String>()
    private val pendingWaiters = ConcurrentHashMap<String, CopyOnWriteArrayList<CompletableDeferred<KeysetHandle>>>()
    private val knownUnsupportedPeers = ConcurrentHashMap.newKeySet<String>()

    // Fixed striped locks instead of one lock per peer. Evicting a per-peer
    // lock from a map is unsafe: two threads could then create two different
    // locks for the same peer and lose mutual exclusion between them. A
    // fixed-size array bounds lock memory no matter how many peer ids the
    // transport observes. Two peers can share a stripe; that only affects
    // contention, never correctness, because no code path in this class
    // holds two peer locks at once: store, storeSigningKey, applyHandshake,
    // acceptChangedKey, rejectChangedKey, markPeerAsUnsupported and
    // isKnownUnsupported each take exactly one stripe, and awaitKey only
    // takes a stripe through isKnownUnsupported without holding another.
    // Persistence writes also happen while holding the stripe, so a persisted
    // entry always reflects one consistent pinned state for that peer.
    private val lockStripes = Array(LOCK_STRIPES) { ReentrantLock() }

    // Rejected or pending keys retained until the user explicitly decides.
    // The conflict branches of store()/storeSigningKey() write this tracker;
    // acceptChangedKey() and rejectChangedKey() are the only paths that
    // consume it.
    private val pendingKeyChanges = PeerPendingKeyChanges()

    private fun peerLock(peerId: String): ReentrantLock = lockStripes[Math.floorMod(peerId.hashCode(), LOCK_STRIPES)]

    init {
        loadPersistedKeys()
    }

    /**
     * Restores pinned keys from persistence so first-sight pinning survives a
     * process restart. Each half is validated independently through the same
     * public-only parsing used for advertised keys; invalid, private, or
     * corrupt halves are skipped. Loaded handles are never written back.
     * Pending changes and unsupported flags are not restored.
     */
    private fun loadPersistedKeys() {
        val storage = persistence ?: return
        val loaded =
            try {
                storage.loadAll()
            } catch (e: Exception) {
                Logger.e(
                    "PeerPublicKeyStore -> Failed to load persisted peer keys; starting with an empty store",
                    e,
                    tag = "Crypto",
                )
                emptyMap()
            }
        for ((peerId, keys) in loaded) {
            keys.encryptionPublicKeyBase64?.let { encryptionBase64 ->
                parseEncryptionPublicKey(peerId, encryptionBase64)?.let { (handle, fingerprint) ->
                    knownKeys[peerId] = handle
                    keyFingerprints[peerId] = fingerprint
                }
            }
            keys.signingPublicKeyBase64?.let { signingBase64 ->
                parseSigningPublicKey(peerId, signingBase64)?.let { (handle, fingerprint) ->
                    knownSigningKeys[peerId] = handle
                    signingFingerprints[peerId] = fingerprint
                }
            }
        }
    }

    /**
     * Writes the currently pinned keys for [peerId] to persistence. The caller
     * must hold the peer lock so both persisted halves come from one
     * consistent pinned state. Storage failures are logged and swallowed: the
     * in-memory pin or removal that triggered this call must never fail
     * because storage did. The accepted behavior on a storage failure is to
     * continue with in-memory pinning for the rest of the process; after a
     * restart the store falls back to first-sight pinning for the affected
     * peer. Messages are never sent unencrypted as a fallback; pinned public
     * keys are stored as Base64-encoded public keysets only.
     */
    private fun persistLocked(peerId: String) {
        val storage = persistence ?: return
        try {
            val encryptionBase64 = knownKeys[peerId]?.let { canonicalPublicKeyBase64(it) }
            val signingBase64 = knownSigningKeys[peerId]?.let { canonicalPublicKeyBase64(it) }
            if (encryptionBase64 == null && signingBase64 == null) {
                storage.remove(peerId)
            } else {
                storage.save(peerId, PersistedPeerKeys(encryptionBase64, signingBase64))
            }
        } catch (e: Exception) {
            Logger.e("PeerPublicKeyStore -> Failed to persist peer keys for $peerId", e, tag = "Crypto")
        }
    }

    /**
     * Pins the first valid key seen for a peer. Only a single public ECIES
     * keyset is accepted; private material and other key templates are rejected
     * as [PeerKeyStoreResult.Invalid] without touching state. Repeating that key
     * is idempotent; a different key is rejected because the sender id comes
     * from the transport and is not bound to the advertised key. A rejection
     * keeps the pinned key, its fingerprint and the waiters untouched, and
     * retains the rejected key as a pending change for an explicit user decision.
     */
    fun store(
        peerId: String,
        publicKeyBase64: String,
    ): PeerKeyStoreResult = peerLock(peerId).withLock { storeLocked(peerId, publicKeyBase64) }

    /**
     * [store] body without locking; the caller must already hold the peer lock.
     * With [persist] false the caller owns persistence and writes the final
     * pinned state itself (see [applyHandshake]).
     */
    private fun storeLocked(
        peerId: String,
        publicKeyBase64: String,
        persist: Boolean = true,
    ): PeerKeyStoreResult {
        val (handle, fingerprint) =
            parseEncryptionPublicKey(peerId, publicKeyBase64)
                ?: return PeerKeyStoreResult.Invalid

        val pinned = knownKeys[peerId]
        if (pinned != null) {
            if (fingerprint == keyFingerprints[peerId]) {
                // The advertiser is back on the pinned key, so the whole
                // pending change is dropped: the user must never accept a
                // change the peer no longer advertises.
                pendingKeyChanges.remove(peerId)
                pendingWaiters.remove(peerId)?.forEach { waiter ->
                    if (!waiter.isCompleted) waiter.complete(pinned)
                }
                return PeerKeyStoreResult.AlreadyPinned
            }
            Logger.e(
                "PeerPublicKeyStore -> Rejected a differing advertised key for pinned peer $peerId; kept the pinned key",
                tag = "Crypto",
            )
            // Retain the rejected key so an explicit user accept can replace
            // the pinned one. Replacing the whole entry drops any older
            // signing candidate that this handshake did not re-advertise.
            pendingKeyChanges.retainEncryptionConflict(peerId, handle)
            _keyEvents.tryEmit(PeerKeyEvent.ConflictRejected(peerId))
            return PeerKeyStoreResult.Conflict
        }

        knownUnsupportedPeers.remove(peerId)
        pendingKeyChanges.remove(peerId)
        // The pinned key must be written to knownKeys before the waiter list
        // below is removed and completed. Otherwise an awaitKey call that
        // registers a waiter in between store() writing the key and
        // completing the waiters could see neither the key on its re-check
        // nor a completed waiter, and time out with the key already available.
        knownKeys[peerId] = handle
        keyFingerprints[peerId] = fingerprint
        // On the direct store() path, enqueue persistence before completing the
        // waiters so a waiter cannot observe Stored before the write is queued
        // for this pin. applyHandshake passes persist = false: the waiters below
        // still complete here, and the final pinned state is enqueued once after
        // both halves are applied under the same lock.
        if (persist) {
            persistLocked(peerId)
        }
        pendingWaiters.remove(peerId)?.forEach { waiter ->
            if (!waiter.isCompleted) waiter.complete(handle)
        }
        return PeerKeyStoreResult.Stored
    }

    /**
     * Pins the first ED25519 verification key seen for a peer, using the same
     * first-sight/conflict rules as the encryption key. Only a public signing
     * keyset is accepted so a peer cannot hand us private material.
     */
    fun storeSigningKey(
        peerId: String,
        signingPublicKeyBase64: String,
    ): PeerKeyStoreResult = peerLock(peerId).withLock { storeSigningKeyLocked(peerId, signingPublicKeyBase64) }

    /**
     * [storeSigningKey] body without locking; the caller must already hold the
     * peer lock. With [persist] false the caller owns persistence and writes
     * the final pinned state itself (see [applyHandshake]).
     */
    private fun storeSigningKeyLocked(
        peerId: String,
        signingPublicKeyBase64: String,
        persist: Boolean = true,
    ): PeerKeyStoreResult {
        val (handle, fingerprint) =
            parseSigningPublicKey(peerId, signingPublicKeyBase64)
                ?: return PeerKeyStoreResult.Invalid

        val pinned = knownSigningKeys[peerId]
        if (pinned != null) {
            if (fingerprint == signingFingerprints[peerId]) {
                // Same rule as the encryption key: the advertiser returned
                // to the pinned signing key, so only the signing half of a
                // pending change is dropped while any pending encryption
                // change survives.
                pendingKeyChanges.dropSigningCandidate(peerId)
                return PeerKeyStoreResult.AlreadyPinned
            }
            Logger.e(
                "PeerPublicKeyStore -> Rejected a differing signing key for pinned peer $peerId; kept the pinned key",
                tag = "Crypto",
            )
            pendingKeyChanges.retainSigningConflict(peerId, handle)
            _keyEvents.tryEmit(PeerKeyEvent.ConflictRejected(peerId))
            return PeerKeyStoreResult.Conflict
        }

        knownSigningKeys[peerId] = handle
        signingFingerprints[peerId] = fingerprint
        // Pinning the first signing key drops only a pending signing
        // candidate; a pending encryption change survives for its own
        // explicit accept.
        pendingKeyChanges.dropSigningCandidate(peerId)
        if (persist) {
            persistLocked(peerId)
        }
        return PeerKeyStoreResult.Stored
    }

    /**
     * Retains an advertised signing key as the signing half of the pending
     * change without pinning it and without emitting an event. A valid key
     * matching an already pinned signing key drops only the signing half, and
     * an entry with no remaining half is removed. Returns
     * [PeerKeyStoreResult.Conflict] when a candidate was retained,
     * [PeerKeyStoreResult.AlreadyPinned] when the advertised key matches the
     * pinned signing key, and [PeerKeyStoreResult.Invalid] when it could not be
     * decoded. The caller must already hold the peer lock.
     */
    private fun retainSigningKeyCandidateLocked(
        peerId: String,
        signingPublicKeyBase64: String,
    ): PeerKeyStoreResult {
        val (handle, fingerprint) =
            parseSigningPublicKey(peerId, signingPublicKeyBase64)
                ?: return PeerKeyStoreResult.Invalid
        val pinned = knownSigningKeys[peerId]
        val signingCandidate: KeysetHandle? =
            if (pinned == null) {
                handle
            } else if (fingerprint == signingFingerprints[peerId]) {
                null
            } else {
                Logger.e(
                    "PeerPublicKeyStore -> Retained a differing signing key for pinned peer $peerId; kept the pinned key",
                    tag = "Crypto",
                )
                handle
            }
        pendingKeyChanges.setSigningCandidate(peerId, signingCandidate)
        return if (signingCandidate == null) PeerKeyStoreResult.AlreadyPinned else PeerKeyStoreResult.Conflict
    }

    /**
     * Applies one handshake's encryption key and, when advertised, its signing
     * key under a single peer lock, so the two halves can never be mixed from
     * different handshakes. The signing half follows the encryption outcome:
     * stored or already pinned pins it, a conflict retains it as a pending
     * candidate, and an invalid encryption key leaves signing state untouched.
     * Persistence is deferred while both halves are applied and enqueued once,
     * before returning, when at least one half was newly pinned; a handshake
     * that pins nothing new writes nothing to storage.
     */
    fun applyHandshake(
        peerId: String,
        encryptionPublicKeyBase64: String,
        signingPublicKeyBase64: String?,
    ): HandshakeStoreResult =
        peerLock(peerId).withLock {
            val encryptionResult = storeLocked(peerId, encryptionPublicKeyBase64, persist = false)
            val signingResult =
                if (signingPublicKeyBase64 == null) {
                    null
                } else {
                    when (encryptionResult) {
                        PeerKeyStoreResult.Stored,
                        PeerKeyStoreResult.AlreadyPinned,
                        -> storeSigningKeyLocked(peerId, signingPublicKeyBase64, persist = false)

                        PeerKeyStoreResult.Conflict -> retainSigningKeyCandidateLocked(peerId, signingPublicKeyBase64)

                        PeerKeyStoreResult.Invalid -> null
                    }
                }
            if (encryptionResult == PeerKeyStoreResult.Stored || signingResult == PeerKeyStoreResult.Stored) {
                persistLocked(peerId)
            }
            HandshakeStoreResult(encryptionResult, signingResult)
        }

    /** Decodes and validates a single public ECIES keyset; private material is rejected. */
    private fun parseEncryptionPublicKey(
        peerId: String,
        encryptionPublicKeyBase64: String,
    ): Pair<KeysetHandle, String>? =
        try {
            val bytes = Base64.getDecoder().decode(encryptionPublicKeyBase64)
            val handle = CleartextKeysetHandle.read(JsonKeysetReader.withBytes(bytes))
            val keyInfo = handle.keysetInfo
            val keys = keyInfo.keyInfoList
            val primary = keys.singleOrNull { it.keyId == keyInfo.primaryKeyId }
            if (keys.size != 1 ||
                primary == null ||
                primary.typeUrl != HybridConfig.ECIES_AEAD_HKDF_PUBLIC_KEY_TYPE_URL
            ) {
                Logger.e("PeerPublicKeyStore -> Encryption key from $peerId is not a single public ECIES key", tag = "Crypto")
                null
            } else {
                handle to fingerprintOf(handle)
            }
        } catch (e: Exception) {
            Logger.e("PeerPublicKeyStore -> Malformed public key from $peerId, ignoring", e, tag = "Crypto")
            null
        }

    /** Decodes and validates a single public ED25519 keyset. */
    private fun parseSigningPublicKey(
        peerId: String,
        signingPublicKeyBase64: String,
    ): Pair<KeysetHandle, String>? =
        try {
            val bytes = Base64.getDecoder().decode(signingPublicKeyBase64)
            val handle = CleartextKeysetHandle.read(JsonKeysetReader.withBytes(bytes))
            val keyInfo = handle.keysetInfo
            val keys = keyInfo.keyInfoList
            val primary = keys.singleOrNull { it.keyId == keyInfo.primaryKeyId }
            if (keys.size != 1 ||
                primary == null ||
                primary.typeUrl != SignatureConfig.ED25519_PUBLIC_KEY_TYPE_URL
            ) {
                Logger.e("PeerPublicKeyStore -> Signing key from $peerId is not a single public ED25519 key", tag = "Crypto")
                null
            } else {
                handle to fingerprintOf(handle)
            }
        } catch (e: Exception) {
            Logger.e("PeerPublicKeyStore -> Malformed signing key from $peerId, ignoring", e, tag = "Crypto")
            null
        }

    /** Canonical public keyset JSON bytes, the single serialization used for fingerprints and persistence. */
    private fun canonicalPublicKeyBytes(publicHandle: KeysetHandle): ByteArray {
        val output = ByteArrayOutputStream()
        CleartextKeysetHandle.write(publicHandle, JsonKeysetWriter.withOutputStream(output))
        return output.toByteArray()
    }

    /** SHA-256 of the canonical public keyset JSON, used to compare identities. */
    private fun fingerprintOf(publicHandle: KeysetHandle): String =
        HexUtil.toHex(MessageDigest.getInstance("SHA-256").digest(canonicalPublicKeyBytes(publicHandle)))

    /** Base64 of the canonical public keyset JSON, the form stored by persistence. */
    private fun canonicalPublicKeyBase64(publicHandle: KeysetHandle): String =
        Base64.getEncoder().encodeToString(canonicalPublicKeyBytes(publicHandle))

    /** Direct non-blocking lookup */
    fun getIfKnown(peerId: String): KeysetHandle? = knownKeys[peerId]

    /** Direct non-blocking lookup of the peer's verification key */
    fun getSigningKeyIfKnown(peerId: String): KeysetHandle? = knownSigningKeys[peerId]

    /** True when a public key is already stored for this peer. */
    fun hasKnownKey(peerId: String): Boolean = knownKeys.containsKey(peerId)

    /**
     * Replaces the pinned keys with the pending change retained from the last
     * conflict, but only when the user explicitly confirmed the change.
     * Returns false and changes nothing when no change is pending for this
     * peer. The whole pending change is consumed before the pinned state is
     * written, so one rejected change can never be applied twice.
     */
    fun acceptChangedKey(peerId: String): Boolean =
        peerLock(peerId).withLock {
            val pending = pendingKeyChanges.take(peerId) ?: return@withLock false
            if (pending.isEmpty) {
                return@withLock false
            }
            pending.encryptionKey?.let { handle ->
                // Same ordering rule as storeLocked(): write the accepted key
                // to knownKeys before removing and completing the waiter
                // list, so an awaitKey that registers in between always pairs
                // its re-check with a visible key.
                knownKeys[peerId] = handle
                keyFingerprints[peerId] = fingerprintOf(handle)
                pendingWaiters.remove(peerId)?.forEach { waiter ->
                    if (!waiter.isCompleted) waiter.complete(handle)
                }
            }
            pending.signingKey?.let { handle ->
                knownSigningKeys[peerId] = handle
                signingFingerprints[peerId] = fingerprintOf(handle)
            }
            // Both halves are replaced now; enqueue persisting them together
            // on the background writer before reporting the accept.
            persistLocked(peerId)
            Logger.i(
                "PeerPublicKeyStore -> Replaced the pinned key for $peerId after explicit user accept of the advertised change",
                tag = "Crypto",
            )
            true
        }

    /**
     * True while a rejected key change is retained for this peer, waiting for
     * an explicit user decision. Read without the peer lock, same as [getIfKnown],
     * so a collector can tell a fresh conflict from a replayed event.
     */
    fun hasPendingKeyChange(peerId: String): Boolean = pendingKeyChanges.has(peerId)

    /**
     * Drops a retained key change after the user explicitly rejected it. The
     * pinned keys and every other piece of state stay untouched; only the
     * pending change is cleared, so a replayed conflict event cannot reopen
     * the confirmation dialog.
     */
    fun rejectChangedKey(peerId: String) {
        peerLock(peerId).withLock {
            pendingKeyChanges.remove(peerId)
        }
    }

    /**
     * Marks a peer as not supporting encryption when it has no pinned key.
     * A pinned key is never removed: a keyless handshake must not be able to
     * drop the identity and let a following handshake pin a different key.
     */
    fun markPeerAsUnsupported(peerId: String) {
        peerLock(peerId).withLock {
            if (knownKeys.containsKey(peerId)) return@withLock
            keyFingerprints.remove(peerId)
            val signingKeyRemoved = knownSigningKeys.remove(peerId) != null
            signingFingerprints.remove(peerId)
            pendingKeyChanges.remove(peerId)
            // Only a signing key actually removed by this call can leave a
            // stale persisted entry behind; knownKeys is absent here, so
            // persistLocked removes the peer's storage entry. An unknown or
            // already unsupported peer writes nothing to storage.
            if (signingKeyRemoved) {
                persistLocked(peerId)
            }
            // Cancelling the waiters here, under the same peer lock that
            // isKnownUnsupported() takes, is what makes awaitKey's wake
            // classification safe: a waiter already suspended wakes with a
            // CancellationException from its cancelled deferred and is then
            // classified by caller activity plus the current store state
            // (see the catch in awaitKey), while a waiter registering after
            // this block sees the unsupported flag on its re-check.
            knownUnsupportedPeers.add(peerId)
            pendingWaiters.remove(peerId)?.forEach { it.cancel() }
        }
    }

    fun isKnownUnsupported(peerId: String): Boolean =
        peerLock(peerId).withLock {
            peerId in knownUnsupportedPeers
        }

    /**
     * Waits up to timeoutMs for the peer's public key if not yet known.
     * Returns null immediately if the peer is unsupported, or when timeout expires.
     */
    suspend fun awaitKey(
        peerId: String,
        timeoutMs: Long = defaultWaitTimeoutMs,
    ): KeysetHandle? {
        if (isKnownUnsupported(peerId)) {
            return null
        }

        knownKeys[peerId]?.let { return it }

        val deferred = CompletableDeferred<KeysetHandle>()
        val list = pendingWaiters.getOrPut(peerId) { CopyOnWriteArrayList() }
        list.add(deferred)

        // Re-check after registering the waiter to avoid the race where
        // store() wrote the key before this waiter was added to the list.
        // This pairs with the write order in storeLocked() and
        // acceptChangedKey(), which publish the key to knownKeys before
        // removing and completing any registered waiters: either this
        // re-check sees the key, or this waiter is already in the list the
        // writer drains, so no wakeup can be lost.
        knownKeys[peerId]?.let {
            list.remove(deferred)
            if (list.isEmpty()) pendingWaiters.remove(peerId, list)
            return it
        }

        if (isKnownUnsupported(peerId)) {
            list.remove(deferred)
            if (list.isEmpty()) pendingWaiters.remove(peerId, list)
            return null
        }

        return withTimeoutOrNull(timeoutMs) {
            try {
                deferred.await()
            } catch (e: CancellationException) {
                // A waiter already suspended when markPeerAsUnsupported()
                // cancels its deferred wakes here with that deferred's
                // CancellationException, while this coroutine itself may
                // still be active. Classify by caller activity plus current
                // store state, not by the flag alone: the activity check
                // comes FIRST because a genuine caller cancellation and the
                // withTimeoutOrNull timeout both cancel this coroutine, so
                // rethrowing the same e preserves caller cancellation and
                // lets withTimeoutOrNull convert its own timeout into null.
                // When this coroutine is still active, the unsupported
                // check (which acquires the stripe, waiting out any
                // in-progress store) must precede reading knownKeys: reading
                // the key first could race the window where a store has
                // cleared the flag but not yet written the key. Once the
                // flag check returns false, knownKeys holds the pinned key
                // if a store completed after the cancel landed, and
                // returning it matches what that store tried to deliver.
                // The final throw is defensive: the flag is cleared only by
                // storeLocked(), which pins under the same lock, so no
                // current writer can leave flag-clear with no key.
                if (!currentCoroutineContext().isActive) throw e
                if (isKnownUnsupported(peerId)) null else knownKeys[peerId] ?: throw e
            } finally {
                list.remove(deferred)
                if (list.isEmpty()) pendingWaiters.remove(peerId, list)
            }
        }
    }

    private companion object {
        const val LOCK_STRIPES = 64
    }
}
