package com.p2p.meshify.core.common.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Rate limiter using sliding window algorithm.
 *
 * Prevents abuse by limiting the number of requests allowed within a time window.
 * Thread-safe implementation using ConcurrentHashMap.
 *
 * @param maxRequests Maximum number of requests allowed in the window
 * @param windowMs Time window in milliseconds
 * @param maxIdentifiers Maximum number of identifiers to track (prevents memory exhaustion)
 * @param scope CoroutineScope for lifecycle management (caller must cancel when done)
 */
class RateLimiter(
    private val maxRequests: Int,
    private val windowMs: Long,
    private val maxIdentifiers: Int = 10000, // Limit total tracked identifiers to prevent memory exhaustion
    private val scope: CoroutineScope
) {
    private val timestamps = ConcurrentHashMap<String, MutableList<Long>>()

    // Periodic cleanup task to prevent memory exhaustion
    private val cleanupInterval = windowMs * 2

    // Cleanup job reference for lifecycle management
    private val cleanupJob: Job

    init {
        // Schedule periodic cleanup
        cleanupJob = scope.launch {
            try {
                while (true) {
                    delay(cleanupInterval)
                    cleanup()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Expected on close() - cleanup job cancelled
                throw e
            } catch (e: Exception) {
                // Unexpected error - log and continue cleanup loop
                kotlinx.coroutines.delay(cleanupInterval)
            }
        }
    }

    /**
     * Close the rate limiter and cancel the cleanup job.
     * Call this when the rate limiter is no longer needed to prevent resource leaks.
     */
    fun close() {
        cleanupJob.cancel()
    }

    /**
     * Cleanup old timestamps and enforce max identifiers limit.
     * Called periodically to prevent memory exhaustion.
     *
     * Eviction happens under the list lock and re-checks both emptiness and
     * mapping identity before map `remove(key, list)` with the exact list
     * instance, so a request recorded concurrently with cleanup is never
     * discarded together with the snapshotted empty list.
     *
     * @param onBeforeEmptyEviction Test seam invoked under the list lock after
     *   the list becomes empty and before the identity-safe removal re-check.
     */
    internal fun cleanup(
        nowMs: Long = System.currentTimeMillis(),
        onBeforeEmptyEviction: () -> Unit = {}
    ) {
        val windowStart = nowMs - windowMs

        timestamps.forEach { (key, requestTimestamps) ->
            synchronized(requestTimestamps) {
                requestTimestamps.removeAll { it < windowStart }
                if (requestTimestamps.isEmpty()) {
                    onBeforeEmptyEviction()
                    if (requestTimestamps.isEmpty() && timestamps[key] === requestTimestamps) {
                        timestamps.remove(key, requestTimestamps)
                    }
                }
            }
        }

        // Enforce max identifiers limit - remove oldest entries if exceeded
        if (timestamps.size > maxIdentifiers) {
            // Create a snapshot to avoid holding the map lock during sort
            val snapshot = timestamps.entries.toList()
            val oldestEntries = snapshot
                .sortedBy { entry ->
                    synchronized(entry.value) {
                        entry.value.minOrNull() ?: 0L
                    }
                }
                .take(timestamps.size - maxIdentifiers)
            oldestEntries.forEach { (key, list) ->
                synchronized(list) {
                    if (timestamps[key] === list) {
                        timestamps.remove(key, list)
                    }
                }
            }
        }
    }

    /**
     * Check if a request is allowed and record it if so.
     *
     * @param identifier Optional identifier to track rate limits per entity (e.g., chatId)
     * @return true if request is allowed, false if rate limit exceeded
     */
    fun allowRequest(identifier: String = "default"): Boolean {
        val now = System.currentTimeMillis()
        val windowStart = now - windowMs

        while (true) {
            // Get or create timestamp list for this identifier
            val requestTimestamps = timestamps.getOrPut(identifier) { mutableListOf() }

            var retryWithMappedList = false
            var allowed = false
            // Synchronize on the list to prevent concurrent modification
            synchronized(requestTimestamps) {
                if (timestamps[identifier] !== requestTimestamps) {
                    // Cleanup evicted this list after getOrPut returned it.
                    // Recording into the orphaned list would lose the
                    // request, so retry with the currently mapped list.
                    retryWithMappedList = true
                } else {
                    // Remove timestamps outside the current window
                    requestTimestamps.removeAll { it < windowStart }

                    // Check if we're at the limit, otherwise record
                    if (requestTimestamps.size < maxRequests) {
                        requestTimestamps.add(now)
                        allowed = true
                    }
                }
            }
            if (!retryWithMappedList) {
                return allowed
            }
        }
    }

    /**
     * Get the number of remaining requests allowed in the current window.
     *
     * @param identifier The identifier to check
     * @return Number of remaining requests
     */
    fun getRemainingRequests(identifier: String = "default"): Int {
        val now = System.currentTimeMillis()
        val windowStart = now - windowMs

        val requestTimestamps = timestamps[identifier] ?: return maxRequests

        synchronized(requestTimestamps) {
            // The mapping may have been evicted (and replaced) after the
            // lookup above; an orphaned list no longer counts.
            if (timestamps[identifier] !== requestTimestamps) return maxRequests
            val validTimestamps = requestTimestamps.filter { it >= windowStart }
            return maxRequests - validTimestamps.size
        }
    }

    /**
     * Reset the rate limiter for a specific identifier.
     *
     * @param identifier The identifier to reset
     */
    fun reset(identifier: String = "default") {
        timestamps.remove(identifier)
    }

    /**
     * Clear all rate limit data.
     */
    fun clear() {
        timestamps.clear()
    }
}
