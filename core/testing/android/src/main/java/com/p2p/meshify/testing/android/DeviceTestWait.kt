package com.p2p.meshify.testing.android

import android.os.SystemClock

/** Blocking wait helpers for instrumentation tests that run off the main thread. */
object DeviceTestWait {
    const val DEFAULT_TIMEOUT_MS: Long = 5_000L
    const val DEFAULT_POLL_MS: Long = 100L

    @JvmStatic
    @JvmOverloads
    fun waitUntil(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        pollMs: Long = DEFAULT_POLL_MS,
        condition: () -> Boolean,
    ) {
        require(timeoutMs >= 0L) { "timeoutMs must be non-negative" }
        require(pollMs > 0L) { "pollMs must be positive" }

        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            if (condition()) return

            val remainingMs = deadline - SystemClock.uptimeMillis()
            if (remainingMs <= 0L) {
                throw AssertionError("Condition was not met within ${timeoutMs} ms")
            }
            Thread.sleep(minOf(pollMs, remainingMs))
        }
    }
}
