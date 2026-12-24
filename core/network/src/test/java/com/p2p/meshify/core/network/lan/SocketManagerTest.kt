package com.p2p.meshify.core.network.lan

import com.p2p.meshify.domain.model.Payload
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for SocketManager — safe tests that avoid startListening()
 * (which blocks on ServerSocket.accept and cannot be unit-tested without
 * refactoring the accept loop into a coroutine-friendly design).
 *
 * Integration testing of the full listen→receive path requires real hardware.
 */
class SocketManagerTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        // Logger.e/w reach android.util.Log directly; stub it so failure
        // paths exercised below do not hit the unmocked Android stub.
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkStatic(android.util.Log::class)
        Dispatchers.resetMain()
    }

    @Test
    fun stopListening_beforeStart_doesNotThrow() = runTest {
        val manager = SocketManager(ioDispatcher = testDispatcher)
        manager.stopListening()
    }

    @Test
    fun stopListening_calledTwice_isIdempotent() = runTest {
        val manager = SocketManager(ioDispatcher = testDispatcher)
        manager.stopListening()
        manager.stopListening()
    }

    @Test
    fun registerKnownPeer_isNoOp() = runTest {
        val manager = SocketManager(ioDispatcher = testDispatcher)
        manager.registerKnownPeer("peer1", "192.168.1.100")
        manager.registerKnownPeer("peer2", "192.168.1.101")
    }

    @Test
    fun setKeepAliveSenderId_doesNotThrow() = runTest {
        val manager = SocketManager(ioDispatcher = testDispatcher)
        manager.setKeepAliveSenderId("test_device_id")
    }

    @Test
    fun writeWithDeadline_blockedWrite_closesAndThrowsSocketTimeout() {
        // Real IO dispatcher: the write lambda blocks its own thread on the
        // latch, exactly like a socket write blocked on a stalled peer. The
        // onTimeout callback stands in for closing the socket, which is what
        // makes such a blocked write throw.
        val manager = SocketManager(ioDispatcher = Dispatchers.IO)
        val release = CountDownLatch(1)
        val onTimeoutCalled = AtomicBoolean(false)
        var thrown: Throwable? = null

        try {
            runBlocking {
                manager.writeWithDeadline(
                    timeoutMs = 100L,
                    onTimeout = {
                        onTimeoutCalled.set(true)
                        release.countDown()
                    },
                    write = {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw IOException("write was never unblocked")
                        }
                        throw IOException("socket closed")
                    }
                )
            }
            fail("blocked write must report a timeout")
        } catch (e: SocketTimeoutException) {
            thrown = e
        }

        assertTrue(thrown is SocketTimeoutException)
        assertTrue("timeout must invoke the socket-closing callback", onTimeoutCalled.get())
    }

    @Test
    fun writeWithDeadline_fastWrite_succeedsWithoutTimeoutCallback() {
        val manager = SocketManager(ioDispatcher = Dispatchers.IO)
        val onTimeoutCalled = AtomicBoolean(false)

        runBlocking {
            manager.writeWithDeadline(
                timeoutMs = 5_000L,
                onTimeout = { onTimeoutCalled.set(true) },
                write = { /* completes immediately */ }
            )
        }

        assertFalse(onTimeoutCalled.get())
    }

    @Test
    fun writeWithDeadline_writeThrows_propagatesIOExceptionWithoutTimeoutCallback() {
        val manager = SocketManager(ioDispatcher = Dispatchers.IO)
        val onTimeoutCalled = AtomicBoolean(false)
        var thrown: Throwable? = null

        try {
            runBlocking {
                manager.writeWithDeadline(
                    timeoutMs = 5_000L,
                    onTimeout = { onTimeoutCalled.set(true) },
                    write = { throw IOException("connection reset") }
                )
            }
            fail("write failure must propagate")
        } catch (e: IOException) {
            thrown = e
        }

        assertEquals("connection reset", thrown?.message)
        assertFalse(onTimeoutCalled.get())
    }

    @Test
    fun writeWithDeadline_callerCancelled_closesAndRethrowsCancellation() = runBlocking {
        val manager = SocketManager(ioDispatcher = Dispatchers.IO)
        val release = CountDownLatch(1)
        val onTimeoutCalled = AtomicBoolean(false)

        val job = async {
            manager.writeWithDeadline(
                timeoutMs = 60_000L,
                onTimeout = {
                    onTimeoutCalled.set(true)
                    release.countDown()
                },
                write = {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw IOException("write was never unblocked")
                    }
                    throw IOException("socket closed")
                }
            )
        }

        delay(150L)
        job.cancel()

        var thrown: Throwable? = null
        try {
            job.await()
            fail("caller cancellation must propagate")
        } catch (e: CancellationException) {
            thrown = e
        }

        assertTrue(thrown is CancellationException)
        assertTrue("cancellation must invoke the socket-closing callback", onTimeoutCalled.get())
    }

    @Test
    fun sendPayload_blockedWrite_timesOutClosesSocketAndNextSendProceeds() = runBlocking {
        // Real IO dispatcher: the fake socket's write blocks its worker thread
        // until close() releases it, like a TCP write stalled on a full buffer.
        val manager = SocketManager(ioDispatcher = Dispatchers.IO, writeTimeoutMs = 250L)
        val address = "10.0.0.21"
        val stalled = BlockingWriteSocket()
        assertNotNull(manager.connectionPool.addConnection(address, stalled))

        val result = withTimeout(3_000L) {
            manager.sendPayload(address, testPayload())
        }

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SocketTimeoutException)
        assertTrue("timeout must close the blocked socket", stalled.isClosed)
        assertNull(manager.connectionPool.getPooledConnection(address))
        assertEquals(0, manager.connectionPool.getActiveConnectionCount())

        // The per-address lock and pool entry must be usable again.
        val replacement = RecordingSocket()
        assertNotNull(manager.connectionPool.addConnection(address, replacement))
        val followUp = manager.sendPayload(address, testPayload())
        assertTrue(followUp.isSuccess)
        assertTrue(replacement.writtenBytes.isNotEmpty())
    }

    @Test
    fun sendPayload_writeFailure_removesExactPooledSocketAndPreservesReplacement() = runBlocking {
        val manager = SocketManager(ioDispatcher = Dispatchers.IO, writeTimeoutMs = 5_000L)
        val address = "10.0.0.22"
        val stalled = BlockingWriteSocket()
        assertNotNull(manager.connectionPool.addConnection(address, stalled))

        val sendJob = async(Dispatchers.IO) {
            manager.sendPayload(address, testPayload())
        }
        assertTrue("blocking write must start", stalled.awaitWriteStarted())

        // A replacement lands in the pool while the failed send is still
        // unwinding; adding it closes the old socket, which fails the write.
        val replacement = RecordingSocket()
        val replacementPooled = manager.connectionPool.addConnection(address, replacement)
        assertNotNull(replacementPooled)

        val result = withTimeout(3_000L) { sendJob.await() }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IOException)
        assertSame(replacementPooled, manager.connectionPool.getPooledConnection(address))
        assertEquals(1, manager.connectionPool.getActiveConnectionCount())
        assertEquals(0, replacement.closeCount)

        val followUp = manager.sendPayload(address, testPayload())
        assertTrue(followUp.isSuccess)
        assertTrue(replacement.writtenBytes.isNotEmpty())
    }

    @Test
    fun sendPayload_cancelledWhileWriteBlocked_closesSocketAndRemovesPooledEntry() = runBlocking {
        val manager = SocketManager(ioDispatcher = Dispatchers.IO, writeTimeoutMs = 5_000L)
        val address = "10.0.0.23"
        val stalled = BlockingWriteSocket()
        assertNotNull(manager.connectionPool.addConnection(address, stalled))

        val sendJob = async(Dispatchers.IO) {
            manager.sendPayload(address, testPayload())
        }
        assertTrue("blocking write must start", stalled.awaitWriteStarted())

        sendJob.cancelAndJoin()

        assertTrue("cancellation must close the blocked socket", stalled.isClosed)
        assertNull(manager.connectionPool.getPooledConnection(address))
        assertEquals(0, manager.connectionPool.getActiveConnectionCount())
    }

    @Test
    fun cleanupConnection_stalePooledSocket_leavesReplacementIntact() {
        val manager = SocketManager(ioDispatcher = Dispatchers.IO)
        val staleSocket = mockk<Socket>(relaxed = true)
        val stale = manager.connectionPool.addConnection("10.0.0.9", staleSocket)!!
        val replacementSocket = mockk<Socket>(relaxed = true)
        val replacement = manager.connectionPool.addConnection("10.0.0.9", replacementSocket)!!

        // Cleanup for the socket the failed send used must not evict or
        // close the healthy replacement that landed in the pool meanwhile.
        manager.cleanupConnection("10.0.0.9", stale)

        assertSame(replacement, manager.connectionPool.getPooledConnection("10.0.0.9"))
        assertEquals(1, manager.connectionPool.getActiveConnectionCount())
        verify(exactly = 0) { replacementSocket.close() }

        // Cleanup with the exact pooled socket removes and closes it.
        manager.cleanupConnection("10.0.0.9", replacement)

        assertEquals(0, manager.connectionPool.getActiveConnectionCount())
        assertNull(manager.connectionPool.getPooledConnection("10.0.0.9"))
        verify(exactly = 1) { replacementSocket.close() }
    }

    private fun testPayload(): Payload = Payload(
        senderId = "self",
        type = Payload.PayloadType.TEXT,
        data = "hello".toByteArray()
    )

    /** Socket whose output stream blocks a write until [close] releases it. */
    private class BlockingWriteSocket : Socket() {
        private val writeStarted = CountDownLatch(1)
        private val released = CountDownLatch(1)
        @Volatile
        private var closed = false

        private val blockingOutput = object : OutputStream() {
            override fun write(b: Int) {
                blockUntilClosed()
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                blockUntilClosed()
            }

            private fun blockUntilClosed() {
                writeStarted.countDown()
                if (!released.await(5, TimeUnit.SECONDS)) {
                    throw IOException("write was never unblocked")
                }
                throw IOException("socket closed")
            }
        }

        override fun getOutputStream(): OutputStream = blockingOutput

        override fun isConnected(): Boolean = true

        override fun isClosed(): Boolean = closed

        override fun close() {
            closed = true
            released.countDown()
        }

        fun awaitWriteStarted(): Boolean = writeStarted.await(5, TimeUnit.SECONDS)
    }

    /** Socket that accepts writes immediately and records how many times it was closed. */
    private class RecordingSocket : Socket() {
        private val output = ByteArrayOutputStream()
        @Volatile
        private var closed = false
        var closeCount: Int = 0
            private set

        val writtenBytes: ByteArray
            get() = output.toByteArray()

        override fun getOutputStream(): OutputStream = output

        override fun isConnected(): Boolean = true

        override fun isClosed(): Boolean = closed

        override fun close() {
            closeCount++
            closed = true
        }
    }
}
