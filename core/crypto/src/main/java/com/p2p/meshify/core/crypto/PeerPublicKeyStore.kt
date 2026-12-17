package com.p2p.meshify.core.crypto

import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.JsonKeysetReader
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.KeysetHandle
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

/** Notifications about rejected keys that tried to replace a pinned identity. */
sealed interface PeerKeyEvent {
    val peerId: String

    data class ConflictRejected(
        override val peerId: String,
    ) : PeerKeyEvent
}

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

    private fun peerLock(peerId: String) = peerLocks.getOrPut(peerId) { ReentrantLock() }

    /**
     * Pins the first valid key seen for a peer. Repeating that key is idempotent;
     * a different key is rejected because the sender id comes from the transport
     * and is not bound to the advertised key. A rejection leaves every piece of
     * state for the peer untouched.
     */
    fun store(
        peerId: String,
        publicKeyBase64: String,
    ): PeerKeyStoreResult {
        peerLock(peerId).withLock {
            val handle: KeysetHandle
            val fingerprint: String
            try {
                val bytes = Base64.getDecoder().decode(publicKeyBase64)
                handle = CleartextKeysetHandle.read(JsonKeysetReader.withBytes(bytes))
                // The advertised keyset is already the peer's public handle.
                // Asking it for publicKeysetHandle would throw.
                fingerprint = fingerprintOf(handle)
            } catch (e: Exception) {
                Logger.e("PeerPublicKeyStore -> Malformed public key from $peerId, ignoring", e, tag = "Crypto")
                return PeerKeyStoreResult.Invalid
            }

            val pinned = knownKeys[peerId]
            if (pinned != null) {
                if (fingerprint == keyFingerprints[peerId]) {
                    pendingWaiters.remove(peerId)?.forEach { waiter ->
                        if (!waiter.isCompleted) waiter.complete(pinned)
                    }
                    return PeerKeyStoreResult.AlreadyPinned
                }
                Logger.e(
                    "PeerPublicKeyStore -> Rejected a differing advertised key for pinned peer $peerId; kept the pinned key",
                    tag = "Crypto",
                )
                _keyEvents.tryEmit(PeerKeyEvent.ConflictRejected(peerId))
                return PeerKeyStoreResult.Conflict
            }

            knownUnsupportedPeers.remove(peerId)
            knownKeys[peerId] = handle
            keyFingerprints[peerId] = fingerprint
            pendingWaiters.remove(peerId)?.forEach { waiter ->
                if (!waiter.isCompleted) waiter.complete(handle)
            }
            return PeerKeyStoreResult.Stored
        }
    }

    /**
     * Pins the first ED25519 verification key seen for a peer, using the same
     * first-sight/conflict rules as the encryption key. Only a public signing
     * keyset is accepted so a peer cannot hand us private material.
     */
    fun storeSigningKey(
        peerId: String,
        signingPublicKeyBase64: String,
    ): PeerKeyStoreResult {
        peerLock(peerId).withLock {
            val handle: KeysetHandle
            val fingerprint: String
            try {
                val bytes = Base64.getDecoder().decode(signingPublicKeyBase64)
                handle = CleartextKeysetHandle.read(JsonKeysetReader.withBytes(bytes))
                val keyInfo = handle.keysetInfo
                val keys = keyInfo.keyInfoList
                val primary = keys.singleOrNull { it.keyId == keyInfo.primaryKeyId }
                if (keys.size != 1 ||
                    primary == null ||
                    primary.typeUrl != SignatureConfig.ED25519_PUBLIC_KEY_TYPE_URL
                ) {
                    Logger.e("PeerPublicKeyStore -> Signing key from $peerId is not a single public ED25519 key", tag = "Crypto")
                    return PeerKeyStoreResult.Invalid
                }
                fingerprint = fingerprintOf(handle)
            } catch (e: Exception) {
                Logger.e("PeerPublicKeyStore -> Malformed signing key from $peerId, ignoring", e, tag = "Crypto")
                return PeerKeyStoreResult.Invalid
            }

            val pinned = knownSigningKeys[peerId]
            if (pinned != null) {
                if (fingerprint == signingFingerprints[peerId]) {
                    return PeerKeyStoreResult.AlreadyPinned
                }
                Logger.e(
                    "PeerPublicKeyStore -> Rejected a differing signing key for pinned peer $peerId; kept the pinned key",
                    tag = "Crypto",
                )
                _keyEvents.tryEmit(PeerKeyEvent.ConflictRejected(peerId))
                return PeerKeyStoreResult.Conflict
            }

            knownSigningKeys[peerId] = handle
            signingFingerprints[peerId] = fingerprint
            return PeerKeyStoreResult.Stored
        }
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
