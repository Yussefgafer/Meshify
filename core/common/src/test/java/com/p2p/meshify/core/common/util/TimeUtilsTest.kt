package com.p2p.meshify.core.common.util

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Test

class TimeUtilsTest {

    @Test
    fun formatMessageTime_afternoon() {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .parse("2024-01-15 14:30:00")!!
            .time
        assertEquals("02:30 PM", formatMessageTime(timestamp))
    }

    @Test
    fun formatMessageTime_midnight() {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .parse("2024-01-15 00:00:00")!!
            .time
        assertEquals("12:00 AM", formatMessageTime(timestamp))
    }

    @Test
    fun formatMessageTime_concurrentCallsReturnSameString() {
        // SimpleDateFormat is not thread-safe; concurrent use of a shared
        // instance corrupts its internal calendar. Every caller must observe
        // the same formatted string.
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .parse("2024-01-15 14:30:00")!!
            .time
        val threadCount = 8
        val iterationsPerThread = 2_000
        val executor = Executors.newFixedThreadPool(threadCount)
        val startLatch = CountDownLatch(1)
        val mismatches = AtomicInteger(0)
        try {
            val futures = (1..threadCount).map {
                executor.submit(Runnable {
                    startLatch.await()
                    repeat(iterationsPerThread) {
                        if (formatMessageTime(timestamp) != "02:30 PM") {
                            mismatches.incrementAndGet()
                        }
                    }
                })
            }
            startLatch.countDown()
            futures.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
        assertEquals(0, mismatches.get())
    }
}
