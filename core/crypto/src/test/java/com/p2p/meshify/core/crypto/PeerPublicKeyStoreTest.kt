package com.p2p.meshify.core.crypto

import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.aead.AeadKeyTemplates
import com.p2p.meshify.core.config.AppConfig
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PeerPublicKeyStoreTest {
    private lateinit var store: PeerPublicKeyStore

    @Before
    fun setUp() {
        TinkRegistration.register()
        store = PeerPublicKeyStore(defaultWaitTimeoutMs = 200L)
    }

    @Test
    fun storeAndGetIfKnown_returnsPublicKey() {
        val peerId = "peer1"
        val publicKey = generatePublicKeyset()
        val publicKeyBase64 = exportKeyBase64(publicKey)

        store.store(peerId, publicKeyBase64)

        val retrieved = store.getIfKnown(peerId)
        assertNotNull(retrieved)
    }

    @Test
    fun awaitKey_returnsNullForUnknownPeer() =
        runTest {
            val result = store.awaitKey("unknown_peer")
            assertNull(result)
        }

    @Test
    fun awaitKey_returnsImmediatelyWhenKeyKnown() =
        runTest {
            val peerId = "peer1"
            val publicKey = generatePublicKeyset()
            val publicKeyBase64 = exportKeyBase64(publicKey)

            store.store(peerId, publicKeyBase64)

            val result = store.awaitKey(peerId)
            assertNotNull(result)
        }

    @Test
    fun awaitKey_completesWhenKeyArrivesDuringWait() =
        runTest {
            val peerId = "peer2"

            coroutineScope {
                val deferredResult = async { store.awaitKey(peerId) }
                delay(50)

                val publicKey = generatePublicKeyset()
                store.store(peerId, exportKeyBase64(publicKey))

                val result = deferredResult.await()
                assertNotNull(result)
            }
        }

    @Test
    fun markPeerAsUnsupported_preventsEncryption() =
        runTest {
            val peerId = "unsupported_peer"
            store.markPeerAsUnsupported(peerId)

            assertTrue(store.isKnownUnsupported(peerId))
            assertNull(store.awaitKey(peerId))
        }

    @Test
    fun getIfKnown_returnsNullForUnknownPeer() {
        val result = store.getIfKnown("unknown")
        assertNull(result)
    }

    @Test
    fun store_differentKeysForDifferentPeers_keepsBothAvailable() {
        val firstPeer = "peer1"
        val secondPeer = "peer2"
        store.store(firstPeer, exportKeyBase64(generatePublicKeyset()))
        store.store(secondPeer, exportKeyBase64(generatePublicKeyset()))

        assertNotNull(store.getIfKnown(firstPeer))
        assertNotNull(store.getIfKnown(secondPeer))
        assertNotEquals(store.getIfKnown(firstPeer), store.getIfKnown(secondPeer))
    }

    @Test
    fun store_differentKeyForSamePeer_isRejected() {
        val peerId = "same_peer"
        val first = exportKeyBase64(generatePublicKeyset())
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, first))
        val firstHandle = store.getIfKnown(peerId)
        assertNotNull(firstHandle)

        assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, exportKeyBase64(generatePublicKeyset())))
        assertSame(firstHandle, store.getIfKnown(peerId))
        assertEquals(first, exportKeyBase64(store.getIfKnown(peerId)!!))
    }

    @Test
    fun awaitKey_timeouts_whenKeyNeverArrives() =
        runTest {
            val storeWithTimeout = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)
            val result = storeWithTimeout.awaitKey("never_arrives")
            assertNull(result)
        }

    @Test
    fun concurrent_storeAndMarkUnsupported_consistentState() =
        runTest {
            val peerId = "race_peer"
            val publicKey = generatePublicKeyset()
            val publicKeyBase64 = exportKeyBase64(publicKey)
            val ready = kotlinx.coroutines.CompletableDeferred<Unit>()

            coroutineScope {
                val markJob =
                    launch {
                        ready.await()
                        store.markPeerAsUnsupported(peerId)
                    }

                val storeJob =
                    launch {
                        ready.await()
                        store.store(peerId, publicKeyBase64)
                    }

                ready.complete(Unit)
                markJob.join()
                storeJob.join()
            }

            val keyExists = store.getIfKnown(peerId) != null
            val unsupported = store.isKnownUnsupported(peerId)
            assertTrue(
                "State must be consistent: either key is stored or peer is unsupported, not both",
                keyExists || unsupported,
            )
            assertFalse(
                "Key and unsupported flag must not both be true",
                keyExists && unsupported,
            )
        }

    @Test
    fun hasKnownKey_falseInitially_trueAfterStore() {
        assertFalse(store.hasKnownKey("p1"))
        assertNull(store.getIfKnown("p1"))
        store.store("p1", exportPublicBase64(generateKeyset()))
        assertTrue(store.hasKnownKey("p1"))
        assertNotNull(store.getIfKnown("p1"))
    }

    @Test
    fun hasKnownKey_falseForUnknownPeer_trueOnlyForStoredPeer() {
        store.store("a", exportPublicBase64(generateKeyset()))
        assertTrue(store.hasKnownKey("a"))
        assertFalse(store.hasKnownKey("b"))
        assertFalse(store.hasKnownKey("A"))
    }

    @Test
    fun getIfKnown_returnsSameHandleStored() {
        val key = generateKeyset().publicKeysetHandle
        val b64 = exportKeyBase64(key)
        store.store("peerX", b64)
        val retrieved = store.getIfKnown("peerX")
        assertNotNull(retrieved)
        // Re-export and compare decoded bytes to ensure same key material
        val retrievedB64 = exportKeyBase64(retrieved!!)
        assertEquals(b64, retrievedB64)
    }

    // --- malformed input handling ---

    @Test
    fun store_malformedBase64_doesNotStoreAndDoesNotThrow() {
        store.store("bad1", "not-valid-base64!!!")
        assertNull(store.getIfKnown("bad1"))
        assertFalse(store.hasKnownKey("bad1"))
        assertFalse(store.isKnownUnsupported("bad1"))
    }

    @Test
    fun store_malformedJson_doesNotStoreAndDoesNotThrow() {
        val bogusJson = Base64.getEncoder().encodeToString("not json".toByteArray())
        store.store("bad2", bogusJson)
        assertNull(store.getIfKnown("bad2"))
        assertFalse(store.hasKnownKey("bad2"))
    }

    @Test
    fun store_emptyString_doesNotStoreAndDoesNotThrow() {
        store.store("bad3", "")
        assertNull(store.getIfKnown("bad3"))
        assertFalse(store.hasKnownKey("bad3"))
    }

    @Test
    fun store_malformedKey_doesNotCompletePendingWaiters() =
        runTest {
            val peerId = "malformed_waiter"
            coroutineScope {
                val awaiting = async { store.awaitKey(peerId, timeoutMs = 150L) }
                delay(20)
                store.store(peerId, "!!!bad!!!")
                val result = awaiting.await()
                assertNull("Malformed store should not satisfy waiter", result)
            }
            assertNull(store.getIfKnown(peerId))
        }

    // --- markPeerAsUnsupported ---

    @Test
    fun markPeerAsUnsupported_keepsPinnedKey() {
        val key = exportPublicBase64(generateKeyset())
        store.store("p1", key)
        assertTrue(store.hasKnownKey("p1"))
        store.markPeerAsUnsupported("p1")
        assertTrue(store.hasKnownKey("p1"))
        assertEquals(key, exportKeyBase64(store.getIfKnown("p1")!!))
        assertFalse(store.isKnownUnsupported("p1"))
    }

    @Test
    fun markPeerAsUnsupported_idempotent() {
        store.markPeerAsUnsupported("p1")
        store.markPeerAsUnsupported("p1")
        assertTrue(store.isKnownUnsupported("p1"))
    }

    @Test
    fun markPeerAsUnsupported_cancelsPendingWaiters_returnsNullQuickly() =
        runTest {
            val peerId = "cancel_peer"
            coroutineScope {
                val deferred = async { store.awaitKey(peerId, timeoutMs = 5000L) }
                delay(20)
                store.markPeerAsUnsupported(peerId)
                val result = deferred.await()
                assertNull(result)
                assertTrue(store.isKnownUnsupported(peerId))
            }
        }

    @Test
    fun markPeerAsUnsupported_thenStore_doesNotReplacePinnedKey() {
        val pinned = exportPublicBase64(generateKeyset())
        assertEquals(PeerKeyStoreResult.Stored, store.store("p1", pinned))
        store.markPeerAsUnsupported("p1")
        assertFalse(store.isKnownUnsupported("p1"))
        val differing = exportPublicBase64(generateKeyset())
        assertNotEquals(pinned, differing)
        assertEquals(PeerKeyStoreResult.Conflict, store.store("p1", differing))
        assertEquals(pinned, exportKeyBase64(store.getIfKnown("p1")!!))
    }

    @Test
    fun markPeerAsUnsupported_multiplePeers_isolated() {
        store.store("a", exportPublicBase64(generateKeyset()))
        store.markPeerAsUnsupported("b")
        assertTrue(store.hasKnownKey("a"))
        assertFalse(store.hasKnownKey("b"))
        assertTrue(store.isKnownUnsupported("b"))
        assertFalse(store.isKnownUnsupported("a"))
    }

    // --- isKnownUnsupported ---

    @Test
    fun isKnownUnsupported_falseInitially() {
        assertFalse(store.isKnownUnsupported("unknown"))
    }

    @Test
    fun isKnownUnsupported_falseAfterSuccessfulStore() {
        store.markPeerAsUnsupported("p1")
        assertTrue(store.isKnownUnsupported("p1"))
        store.store("p1", exportPublicBase64(generateKeyset()))
        assertFalse(store.isKnownUnsupported("p1"))
    }

    // --- awaitKey ---

    @Test
    fun awaitKey_returnsNullForUnknownPeer_withDefaultTimeout() =
        runTest {
            val result = store.awaitKey("ghost")
            assertNull(result)
        }

    @Test
    fun awaitKey_defaultTimeout_isBoundedToShortWait() {
        assertEquals(1_500L, AppConfig.PEER_KEY_WAIT_TIMEOUT_MS)
    }

    @Test
    fun awaitKey_returnsImmediatelyIfKeyAlreadyKnown() =
        runTest {
            store.store("fast", exportPublicBase64(generateKeyset()))
            val result = store.awaitKey("fast")
            assertNotNull(result)
        }

    @Test
    fun awaitKey_returnsNullImmediatelyIfKnownUnsupported() =
        runTest {
            store.markPeerAsUnsupported("nope")
            val result = store.awaitKey("nope", timeoutMs = 1000L)
            assertNull(result)
        }

    @Test
    fun awaitKey_respectsCustomTimeoutMs_overrideDefault() =
        runTest {
            val customStore = PeerPublicKeyStore(defaultWaitTimeoutMs = 5000L)
            val result = customStore.awaitKey("slow", timeoutMs = 60L)
            assertNull(result)
        }

    @Test
    fun awaitKey_completesWhenKeyArrivesBeforeTimeout() =
        runTest {
            val peerId = "arrives"
            coroutineScope {
                val deferred = async { store.awaitKey(peerId, timeoutMs = 500L) }
                delay(30)
                store.store(peerId, exportPublicBase64(generateKeyset()))
                val result = deferred.await()
                assertNotNull(result)
            }
        }

    @Test
    fun awaitKey_returnsNullWhenTimeoutExpires() =
        runTest {
            val shortStore = PeerPublicKeyStore(defaultWaitTimeoutMs = 40L)
            val result = shortStore.awaitKey("never")
            assertNull(result)
        }

    @Test
    fun awaitKey_nullWhenPeerMarkedUnsupportedDuringWait() =
        runTest {
            val peerId = "mid_unsupported"
            coroutineScope {
                val deferred = async { store.awaitKey(peerId, timeoutMs = 500L) }
                delay(20)
                store.markPeerAsUnsupported(peerId)
                val result = deferred.await()
                assertNull(result)
            }
            assertTrue(store.isKnownUnsupported(peerId))
        }

    @Test
    fun awaitKey_propagatesCallerCancellationWhenNotUnsupported() =
        runTest {
            val peerId = "cancel_prop"
            var caughtCancellation = false
            coroutineScope {
                val job =
                    launch {
                        try {
                            store.awaitKey(peerId, timeoutMs = 5000L)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            caughtCancellation = true
                            throw e
                        }
                    }
                delay(20)
                job.cancel()
                try {
                    job.join()
                } catch (_: Exception) {
                }
            }
            assertTrue("Caller cancellation should propagate when peer not unsupported", caughtCancellation)
        }

    @Test
    fun awaitKey_multipleWaiters_allCompleteWhenKeyArrives() =
        runTest {
            val peerId = "multi_wait"
            coroutineScope {
                val w1 = async { store.awaitKey(peerId, timeoutMs = 500L) }
                val w2 = async { store.awaitKey(peerId, timeoutMs = 500L) }
                val w3 = async { store.awaitKey(peerId, timeoutMs = 500L) }
                delay(30)
                store.store(peerId, exportPublicBase64(generateKeyset()))
                val results = awaitAll(w1, w2, w3)
                results.forEach { assertNotNull(it) }
            }
        }

    @Test
    fun awaitKey_multipleWaiters_allReturnNullWhenMarkedUnsupported() =
        runTest {
            val peerId = "multi_unsupported"
            coroutineScope {
                val w1 = async { store.awaitKey(peerId, timeoutMs = 500L) }
                val w2 = async { store.awaitKey(peerId, timeoutMs = 500L) }
                delay(20)
                store.markPeerAsUnsupported(peerId)
                val r1 = w1.await()
                val r2 = w2.await()
                assertNull(r1)
                assertNull(r2)
            }
        }

    @Test
    fun awaitKey_race_storeBeforeWaiterRegistration_stillReturnsKey() =
        runTest {
            val peerId = "race_store_first"
            val key = generateKeyset()
            // Store before any waiter exists; waiter should see it immediately via re-check
            store.store(peerId, exportPublicBase64(key))
            val result = store.awaitKey(peerId, timeoutMs = 100L)
            assertNotNull(result)
        }

    @Test
    fun awaitKey_doesNotLeakPendingWaitersAfterTimeout() =
        runTest {
            val peerId = "leak_check"
            val shortStore = PeerPublicKeyStore(defaultWaitTimeoutMs = 30L)
            val result = shortStore.awaitKey(peerId)
            assertNull(result)
            // After timeout, storing should still work for future waiters
            shortStore.store(peerId, exportPublicBase64(generateKeyset()))
            val after = shortStore.awaitKey(peerId, timeoutMs = 50L)
            assertNotNull(after)
        }

    @Test
    fun awaitKey_doesNotLeakPendingWaitersAfterSuccess() =
        runTest {
            val peerId = "no_leak_after_success"
            coroutineScope {
                val deferred = async { store.awaitKey(peerId, timeoutMs = 500L) }
                delay(20)
                store.store(peerId, exportPublicBase64(generateKeyset()))
                assertNotNull(deferred.await())
            }
            // Second waiter should get immediate result, not be stuck due to leaked list
            val second = store.awaitKey(peerId, timeoutMs = 50L)
            assertNotNull(second)
        }

    @Test
    fun store_conflictingKeyForPinnedPeer_isRejectedAndPinnedKeyRemains() {
        val peerId = "pinned"
        val firstKey = exportPublicBase64(generateKeyset())
        val secondKey = exportPublicBase64(generateKeyset())
        assertNotEquals(firstKey, secondKey)

        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, firstKey))
        val pinnedHandle = store.getIfKnown(peerId)
        assertNotNull(pinnedHandle)

        assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, secondKey))
        assertSame(pinnedHandle, store.getIfKnown(peerId))
        assertEquals(firstKey, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertFalse(store.isKnownUnsupported(peerId))
    }

    @Test
    fun store_sameKeyTwice_isAlreadyPinnedAndKeepsHandle() {
        val peerId = "same_key"
        val key = exportPublicBase64(generateKeyset())
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, key))
        val pinnedHandle = store.getIfKnown(peerId)
        assertEquals(PeerKeyStoreResult.AlreadyPinned, store.store(peerId, key))
        assertSame(pinnedHandle, store.getIfKnown(peerId))
    }

    @Test
    fun store_malformedKey_returnsInvalid() {
        assertEquals(PeerKeyStoreResult.Invalid, store.store("invalid", "not-valid-base64!!!"))
    }

    @Test
    fun store_conflictingKey_emitsConflictRejectedEvent() =
        runTest {
            val peerId = "conflict_event"
            store.store(peerId, exportPublicBase64(generateKeyset()))
            val events = mutableListOf<PeerKeyEvent>()
            val collector = launch { store.keyEvents.collect { events += it } }
            runCurrent() // subscribe before the first emit; replay is zero

            assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, exportPublicBase64(generateKeyset())))
            advanceUntilIdle()
            collector.cancel()

            assertEquals(listOf(PeerKeyEvent.ConflictRejected(peerId)), events)
        }

    @Test
    fun store_conflictingKey_awaitKeyStillReturnsPinnedKey() =
        runTest {
            val peerId = "conflict_await"
            val pinnedKey = exportPublicBase64(generateKeyset())
            store.store(peerId, pinnedKey)
            coroutineScope {
                val awaiting = async { store.awaitKey(peerId, timeoutMs = 200L) }
                store.store(peerId, exportPublicBase64(generateKeyset()))
                val result = awaiting.await()
                assertNotNull(result)
                assertEquals(pinnedKey, exportKeyBase64(result!!))
            }
        }

    @Test
    fun concurrent_storeAndAwait_allConsistent() =
        runTest {
            val peerIds = (0 until 10).map { "concurrent_$it" }
            val keys = peerIds.associateWith { exportPublicBase64(generateKeyset()) }

            // Pre-store the first half so those awaits resolve immediately via the re-check.
            val preStoreIds = peerIds.subList(0, 5)
            preStoreIds.forEach { pid -> store.store(pid, keys[pid]!!) }

            val deferreds: MutableList<Deferred<KeysetHandle?>> = mutableListOf()
            coroutineScope {
                peerIds.forEach { pid ->
                    deferreds.add(async { store.awaitKey(pid, timeoutMs = 1000L) })
                }
                // Satisfy the remaining waiters after a short virtual-time delay.
                delay(20)
                peerIds.subList(5, peerIds.size).forEach { pid -> store.store(pid, keys[pid]!!) }
            }

            // Actually await every Deferred and assert outcomes — including that every latent
            // waiter was satisfied rather than timing out via the virtual-time path.
            val results = deferreds.awaitAll()
            assertEquals(10, results.size)
            results.forEachIndexed { idx, result ->
                val pid = peerIds[idx]
                assertNotNull("awaitKey for $pid should return a handle", result)
                assertEquals(keys[pid], exportKeyBase64(result!!))
            }
            // No ghost deferred was left unawaited and no peer races into dual state.
            peerIds.forEach { pid ->
                val known = store.hasKnownKey(pid)
                val unsupported = store.isKnownUnsupported(pid)
                assertFalse("known and unsupported must not both be true for $pid", known && unsupported)
                assertTrue("Each peer should now be known for $pid", known)
            }
        }

    @Test
    fun awaitKey_timeoutZero_returnsImmediatelyIfNotKnown() =
        runTest {
            // timeoutMs = 0 should effectively not wait
            val result = store.awaitKey("zero_timeout_peer", timeoutMs = 0L)
            assertNull(result)
        }

    @Test
    fun awaitKey_timeoutZero_returnsImmediatelyIfKnown() =
        runTest {
            val peerId = "zero_known"
            store.store(peerId, exportPublicBase64(generateKeyset()))
            val result = store.awaitKey(peerId, timeoutMs = 0L)
            assertNotNull(result)
        }

    @Test
    fun store_privateKeyMaterial_isRejectedAndLeavesPeerUnknown() {
        val privateKeyset = generateKeyset()
        val privateB64 = exportKeyBase64(privateKeyset)
        assertEquals(PeerKeyStoreResult.Invalid, store.store("priv_peer", privateB64))
        assertNull(store.getIfKnown("priv_peer"))
        assertFalse(store.hasKnownKey("priv_peer"))
        assertFalse(store.isKnownUnsupported("priv_peer"))
    }

    @Test
    fun store_privateKeyMaterial_leavesPinnedKeyPendingChangeAndWaiterUntouched() =
        runTest {
            val pinnedPeer = "pinned_peer"
            val pinnedKey = exportPublicBase64(generateKeyset())
            val conflictingKey = exportPublicBase64(generateKeyset())
            assertEquals(PeerKeyStoreResult.Stored, store.store(pinnedPeer, pinnedKey))
            assertEquals(PeerKeyStoreResult.Conflict, store.store(pinnedPeer, conflictingKey))
            val pinnedHandle = store.getIfKnown(pinnedPeer)
            assertTrue(store.hasPendingKeyChange(pinnedPeer))

            val waitingPeer = "waiting_peer"
            val waiter = async { store.awaitKey(waitingPeer, timeoutMs = 1000L) }
            runCurrent()
            assertFalse(waiter.isCompleted)

            val privateB64 = exportKeyBase64(generateKeyset())
            assertEquals(PeerKeyStoreResult.Invalid, store.store(pinnedPeer, privateB64))
            assertEquals(PeerKeyStoreResult.Invalid, store.store(waitingPeer, privateB64))

            assertSame(pinnedHandle, store.getIfKnown(pinnedPeer))
            assertEquals(pinnedKey, exportKeyBase64(store.getIfKnown(pinnedPeer)!!))
            assertTrue(store.hasPendingKeyChange(pinnedPeer))
            assertFalse(store.hasKnownKey(waitingPeer))
            assertFalse(store.isKnownUnsupported(waitingPeer))
            assertFalse(waiter.isCompleted)

            assertTrue(store.acceptChangedKey(pinnedPeer))
            assertEquals(conflictingKey, exportKeyBase64(store.getIfKnown(pinnedPeer)!!))

            val waitingKey = exportPublicBase64(generateKeyset())
            store.store(waitingPeer, waitingKey)
            val resolved = waiter.await()
            assertNotNull(resolved)
            assertEquals(waitingKey, exportKeyBase64(resolved!!))
        }

    @Test
    fun store_nonHybridKeyTemplate_isRejectedAndLeavesPeerUnknown() {
        val aeadKeyset = KeysetHandle.generateNew(AeadKeyTemplates.AES128_GCM)
        val aeadB64 = exportKeyBase64(aeadKeyset)
        assertEquals(PeerKeyStoreResult.Invalid, store.store("aead_peer", aeadB64))
        assertNull(store.getIfKnown("aead_peer"))
        assertFalse(store.hasKnownKey("aead_peer"))
        assertFalse(store.isKnownUnsupported("aead_peer"))
    }
}
