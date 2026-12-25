package com.p2p.meshify.core.common.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RateLimiterTest {

    @Test
    fun allowRequest_returnsTrueUpToLimit_thenFalse() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val limiter = RateLimiter(maxRequests = 3, windowMs = 10_000, scope = scope)

        assertTrue(limiter.allowRequest())
        assertTrue(limiter.allowRequest())
        assertTrue(limiter.allowRequest())
        assertFalse(limiter.allowRequest())
    }

    @Test
    fun allowRequest_isolatesPerIdentifier() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val limiter = RateLimiter(maxRequests = 2, windowMs = 10_000, scope = scope)

        assertTrue(limiter.allowRequest("a"))
        assertTrue(limiter.allowRequest("a"))
        assertFalse(limiter.allowRequest("a"))
        // different identifier is unaffected
        assertTrue(limiter.allowRequest("b"))
    }

    @Test
    fun getRemaining_reflectsUsedRequests() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val limiter = RateLimiter(maxRequests = 3, windowMs = 10_000, scope = scope)

        assertEquals(3, limiter.getRemainingRequests("a"))
        limiter.allowRequest("a")
        limiter.allowRequest("a")
        assertEquals(1, limiter.getRemainingRequests("a"))
    }

    @Test
    fun reset_clearsIdentifier() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val limiter = RateLimiter(maxRequests = 3, windowMs = 10_000, scope = scope)

        limiter.allowRequest("a")
        limiter.allowRequest("a")
        limiter.reset("a")
        assertEquals(3, limiter.getRemainingRequests("a"))
    }

    @Test
    fun clear_removesAllIdentifiers() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val limiter = RateLimiter(maxRequests = 3, windowMs = 10_000, scope = scope)

        limiter.allowRequest("a")
        limiter.allowRequest("b")
        limiter.clear()
        assertEquals(3, limiter.getRemainingRequests("a"))
        assertEquals(3, limiter.getRemainingRequests("b"))
    }

    @Test
    fun cleanup_afterWindowExpires_freesAllowance() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val limiter = RateLimiter(maxRequests = 2, windowMs = 1000, scope = scope)

        assertTrue(limiter.allowRequest("a"))
        assertTrue(limiter.allowRequest("a"))
        assertFalse(limiter.allowRequest("a"))

        // Simulate time past the window: cleanup prunes the expired
        // timestamps and evicts the now-empty entry.
        limiter.cleanup(nowMs = System.currentTimeMillis() + 2_000)
        assertEquals(2, limiter.getRemainingRequests("a"))

        assertTrue(limiter.allowRequest("a"))
        assertTrue(limiter.allowRequest("a"))
        assertFalse(limiter.allowRequest("a"))
    }

    @Test
    fun cleanup_keepsRequestsInsideWindow() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val limiter = RateLimiter(maxRequests = 3, windowMs = 10_000, scope = scope)

        limiter.allowRequest("a")
        limiter.allowRequest("a")
        limiter.cleanup(nowMs = System.currentTimeMillis())

        assertEquals(1, limiter.getRemainingRequests("a"))
        assertTrue(limiter.allowRequest("a"))
        assertFalse(limiter.allowRequest("a"))
    }

    @Test
    fun cleanup_evictsOldestIdentifiersOverTheLimit() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val limiter = RateLimiter(
            maxRequests = 5, windowMs = 10_000, maxIdentifiers = 1, scope = scope
        )

        limiter.allowRequest("a")
        Thread.sleep(10)
        limiter.allowRequest("b")
        Thread.sleep(10)
        limiter.allowRequest("c")

        limiter.cleanup(nowMs = System.currentTimeMillis())

        // Only the newest identifier survives; evicted ones start fresh.
        assertEquals(5, limiter.getRemainingRequests("a"))
        assertEquals(5, limiter.getRemainingRequests("b"))
        assertEquals(4, limiter.getRemainingRequests("c"))
    }

    @Test
    fun cleanup_doesNotDiscardRequestsRecordedDuringEviction() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val limiter = RateLimiter(maxRequests = 2, windowMs = 1000, scope = scope)
        assertTrue(limiter.allowRequest("a"))

        var recordedDuringEviction = false
        limiter.cleanup(
            nowMs = System.currentTimeMillis() + 2_000,
            onBeforeEmptyEviction = {
                // A request recorded into the still-mapped list must survive
                // cleanup's re-check and identity-safe eviction.
                assertTrue(limiter.allowRequest("a"))
                recordedDuringEviction = true
            }
        )
        assertTrue(recordedDuringEviction)
        assertEquals(1, limiter.getRemainingRequests("a"))
        assertTrue(limiter.allowRequest("a"))
        assertFalse(limiter.allowRequest("a"))
    }

    @Test
    fun cleanup_doesNotDiscardRequestsRecordedIntoAReplacementList() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val limiter = RateLimiter(maxRequests = 2, windowMs = 1000, scope = scope)
        assertTrue(limiter.allowRequest("a"))

        var recordedDuringEviction = false
        limiter.cleanup(
            nowMs = System.currentTimeMillis() + 2_000,
            onBeforeEmptyEviction = {
                // If the identifier is replaced with a fresh list before the
                // identity-safe removal, that replacement must stay mapped.
                limiter.reset("a")
                assertTrue(limiter.allowRequest("a"))
                recordedDuringEviction = true
            }
        )
        assertTrue(recordedDuringEviction)
        assertEquals(1, limiter.getRemainingRequests("a"))
        assertTrue(limiter.allowRequest("a"))
        assertFalse(limiter.allowRequest("a"))
    }

    @Test
    fun close_cancelsInternalCleanupJob() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val limiter = RateLimiter(maxRequests = 5, windowMs = 1000, scope = scope)

        val job: Job? = scope.coroutineContext[Job]?.children?.first()
        assertNotNull(job)
        assertFalse(job!!.isCancelled)

        limiter.close()
        assertTrue(job.isCancelled)
    }
}
