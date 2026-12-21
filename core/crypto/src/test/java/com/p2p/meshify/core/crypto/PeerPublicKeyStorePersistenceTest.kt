package com.p2p.meshify.core.crypto

import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.aead.AeadKeyTemplates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class PeerPublicKeyStorePersistenceTest {
    private class InMemoryPeerKeyPersistence(
        initial: Map<String, PersistedPeerKeys> = emptyMap(),
    ) : PeerKeyPersistence {
        val entries: MutableMap<String, PersistedPeerKeys> = initial.toMutableMap()
        var saveCount = 0
        var failOnLoad = false
        var failOnSave = false

        override fun loadAll(): Map<String, PersistedPeerKeys> {
            if (failOnLoad) throw IllegalStateException("loadAll failure")
            return entries.toMap()
        }

        override fun save(
            peerId: String,
            keys: PersistedPeerKeys,
        ) {
            if (failOnSave) throw IllegalStateException("save failure")
            saveCount++
            entries[peerId] = keys
        }

        override fun remove(peerId: String) {
            entries.remove(peerId)
        }
    }

    @Before
    fun setUp() {
        TinkRegistration.register()
    }

    @Test
    fun pinnedKeys_surviveReload_bothHalvesResolveIdenticallyAndSameKeyIsAlreadyPinned() {
        val persistence = InMemoryPeerKeyPersistence()
        val peerId = "persist_roundtrip_peer"
        val encryptionKey = exportPublicBase64(generateKeyset())
        val signingKey = generateSigningPublicBase64()

        val first = PeerPublicKeyStore(persistence = persistence)
        assertEquals(PeerKeyStoreResult.Stored, first.store(peerId, encryptionKey))
        assertEquals(PeerKeyStoreResult.Stored, first.storeSigningKey(peerId, signingKey))
        val savesAfterPinning = persistence.saveCount
        assertTrue(savesAfterPinning > 0)

        val reloaded = PeerPublicKeyStore(persistence = persistence)
        // Loading persisted keys must not write them back.
        assertEquals(savesAfterPinning, persistence.saveCount)
        assertEquals(encryptionKey, exportKeyBase64(reloaded.getIfKnown(peerId)!!))
        assertEquals(signingKey, exportKeyBase64(reloaded.getSigningKeyIfKnown(peerId)!!))
        assertEquals(PeerKeyStoreResult.AlreadyPinned, reloaded.store(peerId, encryptionKey))
        assertEquals(PeerKeyStoreResult.AlreadyPinned, reloaded.storeSigningKey(peerId, signingKey))
    }

    @Test
    fun differingKeyAfterReload_returnsConflictAndPersistedPinnedKeyIsUnchanged() {
        val persistence = InMemoryPeerKeyPersistence()
        val peerId = "persist_no_repin_peer"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val pinnedSigning = generateSigningPublicBase64()

        val first = PeerPublicKeyStore(persistence = persistence)
        first.store(peerId, pinnedEncryption)
        first.storeSigningKey(peerId, pinnedSigning)

        val reloaded = PeerPublicKeyStore(persistence = persistence)
        val differingEncryption = exportPublicBase64(generateKeyset())
        assertNotEquals(pinnedEncryption, differingEncryption)
        assertEquals(PeerKeyStoreResult.Conflict, reloaded.store(peerId, differingEncryption))
        assertEquals(pinnedEncryption, exportKeyBase64(reloaded.getIfKnown(peerId)!!))

        // The conflict must not rewrite storage: the persisted entry still
        // holds the originally pinned keys.
        val persisted = persistence.entries[peerId]
        assertNotNull(persisted)
        assertEquals(pinnedEncryption, persisted!!.encryptionPublicKeyBase64)
        assertEquals(pinnedSigning, persisted.signingPublicKeyBase64)
    }

    @Test
    fun acceptChangedKey_persistsReplacement_oldKeyConflictsAndNewKeyIsAlreadyPinnedAfterReload() {
        val persistence = InMemoryPeerKeyPersistence()
        val peerId = "persist_accept_peer"
        val oldEncryption = exportPublicBase64(generateKeyset())
        val newEncryption = exportPublicBase64(generateKeyset())
        assertNotEquals(oldEncryption, newEncryption)

        val first = PeerPublicKeyStore(persistence = persistence)
        assertEquals(PeerKeyStoreResult.Stored, first.store(peerId, oldEncryption))
        assertEquals(PeerKeyStoreResult.Conflict, first.store(peerId, newEncryption))
        assertTrue(first.acceptChangedKey(peerId))
        assertEquals(newEncryption, exportKeyBase64(first.getIfKnown(peerId)!!))

        val reloaded = PeerPublicKeyStore(persistence = persistence)
        assertEquals(PeerKeyStoreResult.Conflict, reloaded.store(peerId, oldEncryption))
        assertEquals(newEncryption, exportKeyBase64(reloaded.getIfKnown(peerId)!!))
        // The conflicting offer above retained oldEncryption as a pending
        // change in the reloaded store only; drop it so the already-pinned
        // check below sees a clean pending state.
        reloaded.rejectChangedKey(peerId)
        assertEquals(PeerKeyStoreResult.AlreadyPinned, reloaded.store(peerId, newEncryption))
    }

    @Test
    fun signingKeyPinnedAfterReload_persistsAndMarkingSigningOnlyPeerUnsupportedRemovesPersistedEntry() {
        val persistence = InMemoryPeerKeyPersistence()
        val encryptionPeer = "persist_signing_after_reload_peer"
        val signingOnlyPeer = "persist_signing_only_peer"
        val encryptionKey = exportPublicBase64(generateKeyset())
        val signingKey = generateSigningPublicBase64()
        val signingOnlyKey = generateSigningPublicBase64()

        val first = PeerPublicKeyStore(persistence = persistence)
        assertEquals(PeerKeyStoreResult.Stored, first.store(encryptionPeer, encryptionKey))
        assertEquals(PeerKeyStoreResult.Stored, first.storeSigningKey(signingOnlyPeer, signingOnlyKey))
        assertNotNull(persistence.entries[signingOnlyPeer])
        assertNull(persistence.entries[signingOnlyPeer]!!.encryptionPublicKeyBase64)

        // Pin the signing key only after a reload, then verify both halves
        // survive a second reload.
        val reloaded = PeerPublicKeyStore(persistence = persistence)
        assertEquals(PeerKeyStoreResult.Stored, reloaded.storeSigningKey(encryptionPeer, signingKey))

        val secondReload = PeerPublicKeyStore(persistence = persistence)
        assertEquals(encryptionKey, exportKeyBase64(secondReload.getIfKnown(encryptionPeer)!!))
        assertEquals(signingKey, exportKeyBase64(secondReload.getSigningKeyIfKnown(encryptionPeer)!!))

        // A signing-only peer has no encryption key, so marking it
        // unsupported removes its signing key and its persisted entry.
        secondReload.markPeerAsUnsupported(signingOnlyPeer)
        assertNull(secondReload.getSigningKeyIfKnown(signingOnlyPeer))
        assertFalse(persistence.entries.containsKey(signingOnlyPeer))

        val afterRemoval = PeerPublicKeyStore(persistence = persistence)
        assertNull(afterRemoval.getSigningKeyIfKnown(signingOnlyPeer))
        assertFalse(afterRemoval.hasKnownKey(signingOnlyPeer))
    }

    @Test
    fun corruptPrivateAndWrongTemplatePersistedHalves_areSkippedWhileValidOtherHalfSurvives() {
        val validEncryption = exportPublicBase64(generateKeyset())
        val validSigning = generateSigningPublicBase64()
        val privateEncryption = exportKeyBase64(generateKeyset())
        // An AES-GCM keyset has no public half; exporting it directly is
        // still a single well-formed keyset the parser must reject by type.
        val aeadKeyset = exportKeyBase64(KeysetHandle.generateNew(AeadKeyTemplates.AES128_GCM))
        val privateSigning = generatePrivateSigningKeyBase64()

        val persistence =
            InMemoryPeerKeyPersistence(
                mapOf(
                    "persist_corrupt_encryption_peer" to PersistedPeerKeys("not-valid-base64!!!", validSigning),
                    "persist_private_encryption_peer" to PersistedPeerKeys(privateEncryption, null),
                    "persist_wrong_template_peer" to PersistedPeerKeys(aeadKeyset, validSigning),
                    "persist_private_signing_peer" to PersistedPeerKeys(validEncryption, privateSigning),
                ),
            )

        val store = PeerPublicKeyStore(persistence = persistence)

        assertNull(store.getIfKnown("persist_corrupt_encryption_peer"))
        assertEquals(validSigning, exportKeyBase64(store.getSigningKeyIfKnown("persist_corrupt_encryption_peer")!!))

        assertNull(store.getIfKnown("persist_private_encryption_peer"))
        assertNull(store.getSigningKeyIfKnown("persist_private_encryption_peer"))

        assertNull(store.getIfKnown("persist_wrong_template_peer"))
        assertEquals(validSigning, exportKeyBase64(store.getSigningKeyIfKnown("persist_wrong_template_peer")!!))

        assertEquals(validEncryption, exportKeyBase64(store.getIfKnown("persist_private_signing_peer")!!))
        assertNull(store.getSigningKeyIfKnown("persist_private_signing_peer"))
    }

    @Test
    fun loadAllThrowing_storeConstructionDoesNotCrashAndStartsEmpty() {
        val persistence = InMemoryPeerKeyPersistence()
        persistence.failOnLoad = true

        val store = PeerPublicKeyStore(persistence = persistence)
        assertNull(store.getIfKnown("persist_load_failure_peer"))

        val encryptionKey = exportPublicBase64(generateKeyset())
        assertEquals(PeerKeyStoreResult.Stored, store.store("persist_load_failure_peer", encryptionKey))
        assertEquals(encryptionKey, exportKeyBase64(store.getIfKnown("persist_load_failure_peer")!!))
    }

    @Test
    fun pendingKeyChangeAfterConflict_isNotPersisted_newStoreHasNoPendingChangeAndOriginalKeyRemainsPinned() {
        val persistence = InMemoryPeerKeyPersistence()
        val peerId = "persist_pending_peer"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val differingEncryption = exportPublicBase64(generateKeyset())
        assertNotEquals(pinnedEncryption, differingEncryption)

        val first = PeerPublicKeyStore(persistence = persistence)
        assertEquals(PeerKeyStoreResult.Stored, first.store(peerId, pinnedEncryption))
        assertEquals(PeerKeyStoreResult.Conflict, first.store(peerId, differingEncryption))
        assertTrue(first.hasPendingKeyChange(peerId))
        assertEquals(pinnedEncryption, persistence.entries[peerId]!!.encryptionPublicKeyBase64)

        val reloaded = PeerPublicKeyStore(persistence = persistence)
        assertFalse(reloaded.hasPendingKeyChange(peerId))
        assertEquals(pinnedEncryption, exportKeyBase64(reloaded.getIfKnown(peerId)!!))
        assertEquals(PeerKeyStoreResult.AlreadyPinned, reloaded.store(peerId, pinnedEncryption))
    }

    @Test
    fun store_whenPersistenceSaveThrows_stillReturnsStoredAndKeepsKeyUsable() {
        val persistence = InMemoryPeerKeyPersistence()
        val peerId = "persist_save_failure_peer"
        val encryptionKey = exportPublicBase64(generateKeyset())

        val store = PeerPublicKeyStore(persistence = persistence)
        persistence.failOnSave = true

        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, encryptionKey))
        assertEquals(encryptionKey, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(PeerKeyStoreResult.AlreadyPinned, store.store(peerId, encryptionKey))
        assertFalse(persistence.entries.containsKey(peerId))
    }

    @Test
    fun applyHandshake_pinningBothHalves_persistsExactlyOnceWithBothHalvesAndAlreadyPinnedHandshakeWritesNothing() {
        val persistence = InMemoryPeerKeyPersistence()
        val peerId = "persist_handshake_once_peer"
        val encryptionKey = exportPublicBase64(generateKeyset())
        val signingKey = generateSigningPublicBase64()
        val store = PeerPublicKeyStore(persistence = persistence)

        val result = store.applyHandshake(peerId, encryptionKey, signingKey)
        assertEquals(PeerKeyStoreResult.Stored, result.encryptionResult)
        assertEquals(PeerKeyStoreResult.Stored, result.signingResult)
        assertEquals(1, persistence.saveCount)
        val persisted = persistence.entries[peerId]
        assertNotNull(persisted)
        assertEquals(encryptionKey, persisted!!.encryptionPublicKeyBase64)
        assertEquals(signingKey, persisted.signingPublicKeyBase64)

        val savesBefore = persistence.saveCount
        val repeat = store.applyHandshake(peerId, encryptionKey, signingKey)
        assertEquals(PeerKeyStoreResult.AlreadyPinned, repeat.encryptionResult)
        assertEquals(PeerKeyStoreResult.AlreadyPinned, repeat.signingResult)
        assertEquals(savesBefore, persistence.saveCount)
    }

    @Test
    fun concurrentStoreDifferentKeysForSamePeer_exactlyOneStoredWinnerPersistedOnce() {
        val persistence = InMemoryPeerKeyPersistence()
        val peerId = "persist_race_peer"
        val store = PeerPublicKeyStore(persistence = persistence)
        val threadCount = 8
        val keys = List(threadCount) { exportPublicBase64(generateKeyset()) }
        assertEquals(threadCount, keys.toSet().size)

        val ready = CountDownLatch(threadCount)
        val go = CountDownLatch(1)
        val results = ConcurrentLinkedQueue<PeerKeyStoreResult>()
        val failure = AtomicReference<Throwable?>()
        val threads =
            (0 until threadCount).map { index ->
                Thread {
                    try {
                        ready.countDown()
                        go.await()
                        results.add(store.store(peerId, keys[index]))
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    }
                }
            }
        threads.forEach { it.start() }
        assertTrue(ready.await(30, TimeUnit.SECONDS))
        go.countDown()
        threads.forEach { it.join() }

        assertNull(failure.get())
        assertEquals(threadCount, results.size)
        assertEquals(1, results.count { it == PeerKeyStoreResult.Stored })
        assertEquals(threadCount - 1, results.count { it == PeerKeyStoreResult.Conflict })

        val winnerKey = exportKeyBase64(store.getIfKnown(peerId)!!)
        assertTrue(keys.contains(winnerKey))

        // The fake is read only after every writer thread has joined; all
        // saves for this peer ran under the peer stripe lock.
        assertEquals(1, persistence.entries.size)
        assertEquals(setOf(peerId), persistence.entries.keys)
        assertEquals(winnerKey, persistence.entries[peerId]!!.encryptionPublicKeyBase64)
        assertNull(persistence.entries[peerId]!!.signingPublicKeyBase64)
        assertEquals(1, persistence.saveCount)
    }
}
