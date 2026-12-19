package com.p2p.meshify.core.crypto

import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.hybrid.HybridKeyTemplates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Concurrency coverage for [PeerPublicKeyStore]: the lost-wakeup protocol
 * between [PeerPublicKeyStore.awaitKey] waiters and concurrent store /
 * mark-as-unsupported writers on real threads, the wake classification when
 * a suspended waiter is cancelled by a mark and a following store pins a key
 * before the waiter wakes (and when no store follows), conflicting
 * concurrent stores and store-versus-mark races with participant failures
 * surfaced instead of swallowed, plus the bounded striped-lock structure
 * under many distinct peers.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PeerPublicKeyStoreConcurrencyTest {
    private lateinit var store: PeerPublicKeyStore

    @Before
    fun setUp() {
        TinkRegistration.register()
        store = PeerPublicKeyStore(defaultWaitTimeoutMs = 200L)
    }

    private fun generateKeyset(): KeysetHandle = KeysetHandle.generateNew(HybridKeyTemplates.ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM)

    private fun exportKeyBase64(handle: KeysetHandle): String {
        val output = ByteArrayOutputStream()
        CleartextKeysetHandle.write(handle, JsonKeysetWriter.withOutputStream(output))
        return Base64.getEncoder().encodeToString(output.toByteArray())
    }

    private fun exportPublicBase64(handle: KeysetHandle): String = exportKeyBase64(handle.publicKeysetHandle)

    /**
     * Blocks until [expected] waiters are registered for [peerId]. Registration
     * is an internal detail with no callback, so this polls the waiter map:
     * once the count is reached every awaiter has passed registration and is
     * either suspended on its deferred or about to await an already-registered
     * deferred, which is the same cancelled-deferred wake path either way.
     */
    private fun awaitWaitersRegistered(
        peerId: String,
        expected: Int,
    ) {
        val field = PeerPublicKeyStore::class.java.getDeclaredField("pendingWaiters")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val waiters = field.get(store) as Map<String, List<*>>
        val deadlineNanos = System.nanoTime() + WAIT_REGISTRATION_TIMEOUT_MS * 1_000_000L
        while (System.nanoTime() < deadlineNanos) {
            if (waiters[peerId]?.size == expected) return
            Thread.sleep(1L)
        }
        fail("expected $expected registered waiters for $peerId, saw ${waiters[peerId]?.size}")
    }

    private fun assertNoThreadFailure(
        failure: AtomicReference<Throwable>,
        who: String,
    ) {
        val thrown = failure.get()
        assertTrue("$who failed on its thread: $thrown", thrown == null)
    }

    @Test
    fun awaitKey_waiterRegisteredBeforeStore_receivesTheStoredKey() =
        runTest(StandardTestDispatcher()) {
            val peerId = "lost-wakeup-peer"
            val storedKeyBase64 = exportPublicBase64(generateKeyset())

            // Launch the waiter and run it until it has registered itself in
            // the waiter list and suspended on its deferred.
            val waiter = async { store.awaitKey(peerId, timeoutMs = 5_000L) }
            runCurrent()
            assertFalse(waiter.isCompleted)

            // The store happens after registration, from the test body. The
            // waiter must be woken with exactly the stored handle, not left
            // to time out with the key already available.
            assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, storedKeyBase64))
            runCurrent()
            advanceUntilIdle()

            val received = waiter.await()
            assertNotNull(received)
            assertSame(store.getIfKnown(peerId), received)
            assertEquals(storedKeyBase64, exportKeyBase64(received!!))
        }

    @Test
    fun awaitKey_keyStoredBeforeAwait_returnsImmediatelyWithoutWaiting() =
        runTest(StandardTestDispatcher()) {
            val peerId = "already-stored-peer"
            val storedKeyBase64 = exportPublicBase64(generateKeyset())
            assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, storedKeyBase64))

            // No virtual time passes between launching the await and the
            // assertions, so completion here proves the key was returned
            // from the already-known check instead of a timeout wait.
            val awaiting = async { store.awaitKey(peerId, timeoutMs = 5_000L) }
            runCurrent()

            assertTrue(awaiting.isCompleted)
            val received = awaiting.await()
            assertNotNull(received)
            assertEquals(storedKeyBase64, exportKeyBase64(received!!))
        }

    @Test
    fun concurrentAwaitersAndStore_allAwaitersReceiveTheStoredKey() =
        runBlocking {
            // Real dispatchers, not virtual time: scheduling varies between
            // rounds, but every awaiter must observe the one stored key.
            val storedKeyBase64 = exportPublicBase64(generateKeyset())
            val awaiterCount = 8
            repeat(STRESS_ROUNDS) { round ->
                val peerId = "stress-peer-$round"
                val startGate = CountDownLatch(1)
                coroutineScope {
                    val awaiters =
                        (1..awaiterCount).map {
                            async(Dispatchers.Default) {
                                startGate.await()
                                store.awaitKey(peerId, timeoutMs = 5_000L)
                            }
                        }
                    val storer =
                        async(Dispatchers.Default) {
                            startGate.await()
                            store.store(peerId, storedKeyBase64)
                        }
                    startGate.countDown()

                    val results = withTimeout(15_000L) { awaiters.awaitAll() }
                    assertEquals(PeerKeyStoreResult.Stored, storer.await())
                    assertEquals(awaiterCount, results.size)
                    results.forEach { received ->
                        assertNotNull("round $round: an awaiter timed out or saw no key", received)
                        assertEquals(storedKeyBase64, exportKeyBase64(received!!))
                    }
                }
                assertEquals(storedKeyBase64, exportKeyBase64(store.getIfKnown(peerId)!!))
            }
        }

    @Test
    fun awaitKey_suspendedWaiterMarkThenStore_receivesStoredKeyNotCancellation() =
        runBlocking {
            // Regression: a waiter suspended on its deferred is cancelled by
            // markPeerAsUnsupported(), then a keyed handshake pins a key under
            // the same stripe before the waiter wakes and re-checks. The
            // waiter must return the pinned key, not throw the deferred's
            // CancellationException (its own coroutine was never cancelled)
            // and not return null.
            val peerId = "mark-then-store-peer"
            val storedKeyBase64 = exportPublicBase64(generateKeyset())
            val awaiterCount = 4
            val failures = AtomicReferenceArray<Throwable?>(awaiterCount)
            // Awaiters run on a dedicated fixed pool so every pool thread can
            // be occupied after the awaiters suspend: their wake resumptions
            // then cannot run until the store below has landed, which
            // reproduces the mark-cancels-then-store-pins interleaving
            // deterministically instead of racing the store thread against
            // whichever awaiter the scheduler runs first.
            val pool = Executors.newFixedThreadPool(awaiterCount)
            val dispatcher = pool.asCoroutineDispatcher()
            // Released in finally as well as on the success path: a failure
            // before the success-path countDown must still unblock the parked
            // pool threads, otherwise runBlocking waits on them forever and
            // the test hangs instead of reporting the failure.
            val releaseBlockers = CountDownLatch(1)
            try {
                val awaiters =
                    (0 until awaiterCount).map { index ->
                        async(dispatcher) {
                            try {
                                // Long timeout: only the mark/store wake can
                                // complete this awaiter well before it expires.
                                store.awaitKey(peerId, timeoutMs = 60_000L)
                            } catch (thrown: Throwable) {
                                failures.set(index, thrown)
                                null
                            }
                        }
                    }
                awaitWaitersRegistered(peerId, awaiterCount)
                // Let the registered awaiters reach the suspension point.
                Thread.sleep(50L)

                val blockersStarted = CountDownLatch(awaiterCount)
                val blockers =
                    (0 until awaiterCount).map {
                        async(dispatcher) {
                            blockersStarted.countDown()
                            releaseBlockers.await()
                        }
                    }
                assertTrue(
                    "pool blocker threads did not start",
                    blockersStarted.await(5L, TimeUnit.SECONDS),
                )

                store.markPeerAsUnsupported(peerId)
                assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, storedKeyBase64))

                releaseBlockers.countDown()
                val results = withTimeout(5_000L) { awaiters.awaitAll() }
                blockers.awaitAll()
                for (index in 0 until awaiterCount) {
                    assertTrue(
                        "awaiter $index must not fail, was ${failures.get(index)}",
                        failures.get(index) == null,
                    )
                }
                val pinned = store.getIfKnown(peerId)
                assertNotNull(pinned)
                results.forEach { received ->
                    assertNotNull("a mark-then-store awaiter returned null instead of the pinned key", received)
                    assertSame(pinned, received)
                    assertEquals(storedKeyBase64, exportKeyBase64(received!!))
                }
            } finally {
                releaseBlockers.countDown()
                dispatcher.close()
            }
        }

    @Test
    fun awaitKey_suspendedWaiterMarkOnly_returnsNullPromptly() =
        runBlocking {
            val peerId = "mark-only-peer"
            val awaiterCount = 4
            val failures = AtomicReferenceArray<Throwable?>(awaiterCount)
            val awaiters =
                (0 until awaiterCount).map { index ->
                    async(Dispatchers.Default) {
                        try {
                            store.awaitKey(peerId, timeoutMs = 60_000L)
                        } catch (thrown: Throwable) {
                            failures.set(index, thrown)
                            null
                        }
                    }
                }
            awaitWaitersRegistered(peerId, awaiterCount)
            Thread.sleep(50L)

            store.markPeerAsUnsupported(peerId)

            // The 5s outer bound is far below the 60s await timeout, so
            // completion proves the mark woke the waiters promptly.
            val results = withTimeout(5_000L) { awaiters.awaitAll() }
            for (index in 0 until awaiterCount) {
                assertTrue(
                    "awaiter $index must not fail, was ${failures.get(index)}",
                    failures.get(index) == null,
                )
            }
            results.forEach { received ->
                assertTrue("a mark-only awaiter must return null, was $received", received == null)
            }
            assertTrue(store.isKnownUnsupported(peerId))
        }

    @Test
    fun concurrentConflictingStores_exactlyOneStoredAndPinnedHandleIsStable() {
        val peerId = "conflicting-store-peer"
        val threadCount = 16
        val keysByThread = (1..threadCount).map { exportPublicBase64(generateKeyset()) }
        assertEquals(threadCount, keysByThread.toSet().size)

        val results = arrayOfNulls<PeerKeyStoreResult>(threadCount)
        val startGate = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val threads =
            (0 until threadCount).map { index ->
                Thread {
                    try {
                        startGate.await()
                        results[index] = store.store(peerId, keysByThread[index])
                    } catch (thrown: Throwable) {
                        failure.compareAndSet(null, thrown)
                    }
                }
            }
        threads.forEach(Thread::start)
        startGate.countDown()
        threads.forEach { it.join(10_000L) }
        threads.forEach { assertFalse("store thread did not finish", it.isAlive) }
        assertNoThreadFailure(failure, "a conflicting-store thread")

        assertEquals(1, results.count { it == PeerKeyStoreResult.Stored })
        results.filter { it != PeerKeyStoreResult.Stored }.filterNotNull().forEach { result ->
            assertTrue(
                "a losing store must be rejected, was $result",
                result == PeerKeyStoreResult.Conflict ||
                    result == PeerKeyStoreResult.AlreadyPinned,
            )
        }

        val winnerIndex = results.indexOfFirst { it == PeerKeyStoreResult.Stored }
        val pinned = store.getIfKnown(peerId)
        assertNotNull(pinned)
        assertEquals(keysByThread[winnerIndex], exportKeyBase64(pinned!!))
        // Repeated reads all return the single pinned handle instance.
        repeat(100) {
            assertSame(pinned, store.getIfKnown(peerId))
        }
    }

    @Test
    fun concurrentStoreAndMarkUnsupported_endsPinnedAndSupported() {
        val storedKeyBase64 = exportPublicBase64(generateKeyset())
        repeat(RACE_ROUNDS) { round ->
            val peerId = "store-vs-unsupported-peer-$round"
            val startGate = CountDownLatch(1)
            val failure = AtomicReference<Throwable>()
            val storeThread =
                Thread {
                    try {
                        startGate.await()
                        store.store(peerId, storedKeyBase64)
                    } catch (thrown: Throwable) {
                        failure.compareAndSet(null, thrown)
                    }
                }
            val unsupportedThread =
                Thread {
                    try {
                        startGate.await()
                        store.markPeerAsUnsupported(peerId)
                    } catch (thrown: Throwable) {
                        failure.compareAndSet(null, thrown)
                    }
                }
            storeThread.start()
            unsupportedThread.start()
            startGate.countDown()
            storeThread.join(10_000L)
            unsupportedThread.join(10_000L)
            assertFalse("store thread did not finish", storeThread.isAlive)
            assertFalse("unsupported thread did not finish", unsupportedThread.isAlive)
            assertNoThreadFailure(failure, "a store-vs-mark thread")

            // Both serial orders converge here: mark-then-store clears the
            // flag and pins, store-then-mark hits the pinned-key early
            // return. Unsupported-without-key would mean the mark wiped a
            // pinned key, which the per-peer locking must prevent.
            assertTrue("round $round: key must be pinned", store.hasKnownKey(peerId))
            assertFalse("round $round: peer must not stay unsupported", store.isKnownUnsupported(peerId))
            val pinned = store.getIfKnown(peerId)
            assertNotNull("round $round: pinned handle missing", pinned)
            assertEquals(storedKeyBase64, exportKeyBase64(pinned!!))
        }
    }

    @Test
    fun storingKeysForManyPeers_stillResolvesEveryPeer() {
        // The lock stripes are a fixed-size array allocated once, so their
        // count cannot grow with the number of distinct peers by
        // construction; storing for many peers and resolving each one is
        // the strongest behavioural check available without exposing the
        // stripe array through a test-only accessor. One generated keyset
        // is reused for every peer because peer identity, not key
        // distinctness, is what this exercises.
        val storedKeyBase64 = exportPublicBase64(generateKeyset())
        val peerCount = 5_000
        repeat(peerCount) { index ->
            assertEquals(
                PeerKeyStoreResult.Stored,
                store.store("bulk-peer-$index", storedKeyBase64),
            )
        }
        repeat(peerCount) { index ->
            val resolved = store.getIfKnown("bulk-peer-$index")
            assertNotNull("peer $index did not resolve", resolved)
            assertEquals(storedKeyBase64, exportKeyBase64(resolved!!))
        }
    }

    private companion object {
        const val STRESS_ROUNDS = 25
        const val RACE_ROUNDS = 50
        const val WAIT_REGISTRATION_TIMEOUT_MS = 5_000L
    }
}
