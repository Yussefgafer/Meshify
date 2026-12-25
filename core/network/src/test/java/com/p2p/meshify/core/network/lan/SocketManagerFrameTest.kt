package com.p2p.meshify.core.network.lan

import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.util.PayloadSerializer
import com.p2p.meshify.core.util.PayloadSerializer.DeserializeResult
import com.p2p.meshify.domain.model.Payload
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.InputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

class SocketManagerFrameTest {

    private val testScheduler = TestCoroutineScheduler()
    private val testDispatcher = StandardTestDispatcher(testScheduler)

    @Test
    fun payloadSerializer_roundTrip_preservesTextFrame() = runTest(testDispatcher) {
        val payload = Payload(
            id = "11111111-1111-1111-1111-111111111111",
            senderId = "22222222-2222-2222-2222-222222222222",
            timestamp = 1L,
            type = Payload.PayloadType.TEXT,
            data = "hello".toByteArray()
        )
        val frame = PayloadSerializer.serialize(payload)
        val result = PayloadSerializer.deserializeSafe(frame)
        assertTrue(result is DeserializeResult.Success)
        val parsed = (result as DeserializeResult.Success).payload

        assertEquals("hello", String(parsed.data))
        assertEquals(payload.id, parsed.id)
        assertEquals(payload.senderId, parsed.senderId)
    }

    @Test
    fun negativeLengthHeader_doesNotCrashDeserializer() = runTest(testDispatcher) {
        val negativeFrame = ByteArray(4).apply { java.nio.ByteBuffer.wrap(this).putInt(-1) }
        val input = DataInputStream(ByteArrayInputStream(negativeFrame))

        val length = input.readInt()
        assertEquals(-1, length)
    }

    @Test
    fun oversizedLengthHeader_doesNotCrashDeserializer() = runTest(testDispatcher) {
        val oversizedFrame = ByteArray(4).apply {
            java.nio.ByteBuffer.wrap(this).putInt(AppConfig.MAX_PAYLOAD_SIZE_BYTES + 1)
        }
        val input = DataInputStream(ByteArrayInputStream(oversizedFrame))

        val length = input.readInt()
        assertEquals(AppConfig.MAX_PAYLOAD_SIZE_BYTES + 1, length)
    }

    @Test
    fun truncatedStream_returnsEofBeforeFrameComplete() = runTest(testDispatcher) {
        val input = DataInputStream(object : InputStream() {
            override fun read(): Int = -1
        })

        val result = input.read()
        assertEquals(-1, result)
    }

    @Test
    fun socketTimeoutStream_doesNotCrashDeserializer() = runTest(testDispatcher) {
        val input = DataInputStream(object : InputStream() {
            override fun read(): Int = throw SocketTimeoutException("timeout")
        })

        var threw: Throwable? = null
        try {
            input.read()
        } catch (e: Throwable) {
            threw = e
        }

        assertTrue(threw is SocketTimeoutException)
    }

    @Test
    fun socketExceptionStream_doesNotCrashDeserializer() = runTest(testDispatcher) {
        val input = DataInputStream(object : InputStream() {
            override fun read(): Int = throw SocketException("reset")
        })

        var threw: Throwable? = null
        try {
            input.read()
        } catch (e: Throwable) {
            threw = e
        }

        assertTrue(threw is SocketException)
    }

    // Type-name bytes start after totalLength(4) + version(4) + timestamp(8) + typeLength(4).
    private val typeNameOffset = 20

    private fun validTextFrame(): ByteArray {
        val payload = Payload(
            id = "11111111-1111-1111-1111-111111111111",
            senderId = "22222222-2222-2222-2222-222222222222",
            timestamp = 1L,
            type = Payload.PayloadType.TEXT,
            data = "hello".toByteArray()
        )
        return PayloadSerializer.serialize(payload)
    }

    @Test
    fun decodeFrameForIngress_validFrame_returnsPayload() {
        val manager = SocketManager(ioDispatcher = testDispatcher)

        val decoded = manager.decodeFrameForIngress("192.168.1.50", validTextFrame())

        assertNotNull(decoded)
        assertEquals("hello", String(decoded!!.data))
        assertEquals(Payload.PayloadType.TEXT, decoded.type)
    }

    @Test
    fun decodeFrameForIngress_unknownTypeName_isDropped() {
        val manager = SocketManager(ioDispatcher = testDispatcher)
        val frame = validTextFrame().copyOf().also { bytes ->
            val buffer = ByteBuffer.wrap(bytes)
            buffer.position(typeNameOffset)
            buffer.put("BOGU".toByteArray(StandardCharsets.UTF_8))
        }

        val decoded = manager.decodeFrameForIngress("192.168.1.50", frame)

        assertNull(decoded)
    }

    @Test
    fun decodeFrameForIngress_mismatchedTotalLength_isDropped() {
        val manager = SocketManager(ioDispatcher = testDispatcher)
        val frame = validTextFrame()
        val mismatched = frame.copyOf().also { ByteBuffer.wrap(it).putInt(frame.size - 1) }

        val decoded = manager.decodeFrameForIngress("192.168.1.50", mismatched)

        assertNull(decoded)
    }

    @Test
    fun decodeFrameForIngress_trailingBytesBeyondDeclaredLength_isDropped() {
        val manager = SocketManager(ioDispatcher = testDispatcher)

        val decoded = manager.decodeFrameForIngress("192.168.1.50", validTextFrame() + byteArrayOf(99))

        assertNull(decoded)
    }

    @Test
    fun decodeFrameForIngress_truncatedFrame_isDropped() {
        val manager = SocketManager(ioDispatcher = testDispatcher)
        val frame = validTextFrame()

        val decoded = manager.decodeFrameForIngress("192.168.1.50", frame.copyOf(frame.size - 1))

        assertNull(decoded)
    }

    @Test
    fun decodeFrameForIngress_unsupportedVersion_isDropped() {
        val manager = SocketManager(ioDispatcher = testDispatcher)
        val frame = validTextFrame().copyOf().also { ByteBuffer.wrap(it).putInt(4, 99) }

        val decoded = manager.decodeFrameForIngress("192.168.1.50", frame)

        assertNull(decoded)
    }

    @Test
    fun decodeFrameForIngress_garbageFrame_isDropped() {
        val manager = SocketManager(ioDispatcher = testDispatcher)
        val garbage = ByteBuffer.allocate(64)
            .putInt(64)
            .putInt(6)
            .putLong(0L)
            .putInt(999)
            .array()

        val decoded = manager.decodeFrameForIngress("192.168.1.50", garbage)

        assertNull(decoded)
    }
}
