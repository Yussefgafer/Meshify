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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class PeerPublicKeyStore(
    private val defaultWaitTimeoutMs: Long = AppConfig.PEER_KEY_WAIT_TIMEOUT_MS,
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
    private val peerLocks = ConcurrentHashMap<String, ReentrantLock>()

    // Rejected or pending keys retained until the user explicitly decides.
    // The conflict branches of store()/storeSigningKey() write this tracker;
    // acceptChangedKey() and rejectChangedKey() are the only paths that
    // consume it.
    private val pendingKeyChanges = PeerPendingKeyChanges()

    private fun peerLock(peerId: String) = peerLocks.getOrPut(peerId) { ReentrantLock() }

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

    /** [store] body without locking; the caller must already hold the peer lock. */
    private fun storeLocked(
        peerId: String,
        publicKeyBase64: String,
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
        knownKeys[peerId] = handle
        keyFingerprints[peerId] = fingerprint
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

    /** [storeSigningKey] body without locking; the caller must already hold the peer lock. */
    private fun storeSigningKeyLocked(
        peerId: String,
        signingPublicKeyBase64: String,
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
     */
    fun applyHandshake(
        peerId: String,
        encryptionPublicKeyBase64: String,
        signingPublicKeyBase64: String?,
    ): HandshakeStoreResult =
        peerLock(peerId).withLock {
            val encryptionResult = storeLocked(peerId, encryptionPublicKeyBase64)
            val signingResult =
                if (signingPublicKeyBase64 == null) {
                    null
                } else {
                    when (encryptionResult) {
                        PeerKeyStoreResult.Stored,
                        PeerKeyStoreResult.AlreadyPinned,
                        -> storeSigningKeyLocked(peerId, signingPublicKeyBase64)

                        PeerKeyStoreResult.Conflict -> retainSigningKeyCandidateLocked(peerId, signingPublicKeyBase64)

                        PeerKeyStoreResult.Invalid -> null
                    }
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

    /** SHA-256 of the canonical public keyset JSON, used to compare identities. */
    private fun fingerprintOf(publicHandle: KeysetHandle): String {
        val output = ByteArrayOutputStream()
        CleartextKeysetHandle.write(publicHandle, JsonKeysetWriter.withOutputStream(output))
        return HexUtil.toHex(MessageDigest.getInstance("SHA-256").digest(output.toByteArray()))
    }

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
            knownSigningKeys.remove(peerId)
            signingFingerprints.remove(peerId)
            pendingKeyChanges.remove(peerId)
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
     * Returns null if timeout expires or peer is unsupported.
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

        // Re-check to avoid race condition where store() occurred before registering waiter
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
                // The waiter may have been cancelled by markPeerAsUnsupported()
                // when the peer was marked unsupported during our wait. This is
                // a normal null-result case, not a caller cancellation. A genuine
                // caller cancellation (scope cancelled) re-throws.
                if (isKnownUnsupported(peerId)) null else throw e
            } finally {
                list.remove(deferred)
                if (list.isEmpty()) pendingWaiters.remove(peerId, list)
            }
        }
    }
}
