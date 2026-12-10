package com.p2p.meshify.core.util

import com.p2p.meshify.core.util.PayloadSerializer.DeserializeResult
import com.p2p.meshify.domain.model.Payload
import java.nio.ByteBuffer
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PayloadSerializerTest {

    @Test
    fun serialize_then_deserializeSafe_roundTrips() {
        val id = UUID.randomUUID().toString()
        val senderId = UUID.randomUUID().toString()
        val payload = Payload(
            id = id,
            senderId = senderId,
            timestamp = 123456L,
            type = Payload.PayloadType.VIDEO,
            data = byteArrayOf(1, 2, 3, 4)
        )

        val bytes = PayloadSerializer.serialize(payload)
        val result = PayloadSerializer.deserializeSafe(bytes)

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals(id, restored.id)
        assertEquals(senderId, restored.senderId)
        assertEquals(123456L, restored.timestamp)
        assertEquals(Payload.PayloadType.VIDEO, restored.type)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), restored.data)
    }

    @Test
    fun serialize_then_deserializeSafe_roundTrips_preservesIsEncryptedTrue() {
        val id = UUID.randomUUID().toString()
        val senderId = UUID.randomUUID().toString()
        val payload = Payload(
            id = id,
            senderId = senderId,
            timestamp = 777L,
            type = Payload.PayloadType.TEXT,
            data = byteArrayOf(9, 8, 7),
            isEncrypted = true
        )

        val bytes = PayloadSerializer.serialize(payload)
        val result = PayloadSerializer.deserializeSafe(bytes)

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals(id, restored.id)
        assertEquals(senderId, restored.senderId)
        assertEquals(777L, restored.timestamp)
        assertEquals(Payload.PayloadType.TEXT, restored.type)
        assertTrue(restored.isEncrypted)
        assertArrayEquals(byteArrayOf(9, 8, 7), restored.data)
    }

    @Test
    fun deserializeSafe_v3Payload_withoutFlag_defaultsToPlaintext() {
        val msg = UUID.randomUUID()
        val snd = UUID.randomUUID()
        val buffer = ByteBuffer.allocate(57)
        buffer.putInt(57)
        buffer.putInt(3) // V3 — no isEncrypted flag
        buffer.putLong(0L)
        buffer.putInt(4) // type length
        buffer.put("TEXT".toByteArray())
        buffer.putLong(msg.mostSignificantBits)
        buffer.putLong(msg.leastSignificantBits)
        buffer.putLong(snd.mostSignificantBits)
        buffer.putLong(snd.leastSignificantBits)
        buffer.put(42)

        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals(Payload.PayloadType.TEXT, restored.type)
        assertTrue(!restored.isEncrypted)
        assertArrayEquals(byteArrayOf(42), restored.data)
    }

    @Test
    fun deserializeSafe_emptyArray_isError() {
        val result = PayloadSerializer.deserializeSafe(byteArrayOf())
        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun deserializeSafe_belowMinPayloadSize_isError() {
        val result = PayloadSerializer.deserializeSafe(ByteArray(15))
        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun deserializeSafe_totalLengthExceedsBuffer_isError() {
        val buffer = ByteBuffer.allocate(20)
        buffer.putInt(999) // totalLength larger than buffer
        buffer.putInt(3) // version V3
        buffer.putLong(0L)
        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun deserializeSafe_unknownVersion_isError() {
        val buffer = ByteBuffer.allocate(20)
        buffer.putInt(20) // valid totalLength
        buffer.putInt(99) // unknown version
        buffer.putLong(0L)
        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun deserializeSafe_v2Ordinal_mapsToType() {
        val msg = UUID.randomUUID()
        val snd = UUID.randomUUID()
        val buffer = ByteBuffer.allocate(52)
        buffer.putInt(52)
        buffer.putInt(2) // V2
        buffer.putLong(123L)
        buffer.putInt(1) // ordinal 1 -> FILE
        buffer.putLong(msg.mostSignificantBits)
        buffer.putLong(msg.leastSignificantBits)
        buffer.putLong(snd.mostSignificantBits)
        buffer.putLong(snd.leastSignificantBits)

        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals(Payload.PayloadType.FILE, restored.type)
        assertEquals(msg.toString(), restored.id)
        assertEquals(snd.toString(), restored.senderId)
        assertEquals(123L, restored.timestamp)
        assertArrayEquals(byteArrayOf(), restored.data)
    }

    @Test
    fun deserializeSafe_v2OrdinalOutOfRange_mapsToSystemControl() {
        val msg = UUID.randomUUID()
        val snd = UUID.randomUUID()
        val buffer = ByteBuffer.allocate(52)
        buffer.putInt(52)
        buffer.putInt(2) // V2
        buffer.putLong(0L)
        buffer.putInt(100) // out of range ordinal
        buffer.putLong(msg.mostSignificantBits)
        buffer.putLong(msg.leastSignificantBits)
        buffer.putLong(snd.mostSignificantBits)
        buffer.putLong(snd.leastSignificantBits)

        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Success)
        assertEquals(Payload.PayloadType.SYSTEM_CONTROL, (result as DeserializeResult.Success).payload.type)
    }

    @Test
    fun deserializeSafe_v3TypeLengthExceedsMax_isError() {
        val buffer = ByteBuffer.allocate(40)
        buffer.putInt(40)
        buffer.putInt(3) // V3
        buffer.putLong(0L)
        buffer.putInt(65) // > MAX_TYPE_LENGTH (64)
        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun deserializeSafe_v3TypeLengthExceedsRemaining_isError() {
        val buffer = ByteBuffer.allocate(20)
        buffer.putInt(20)
        buffer.putInt(3) // V3
        buffer.putLong(0L)
        buffer.putInt(100) // larger than remaining bytes
        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun deserializeSafe_v3MissingUuidBytes_isError() {
        val buffer = ByteBuffer.allocate(40)
        buffer.putInt(40)
        buffer.putInt(3) // V3
        buffer.putLong(0L)
        buffer.putInt(4) // type length
        buffer.put("TEXT".toByteArray()) // only 4 bytes remain before we need 32 UUID bytes
        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun deserializeSafe_dataExceedsMax_isError() {
        val maxDataSize = 10 * 1024 * 1024
        val msg = UUID.randomUUID()
        val snd = UUID.randomUUID()
        val buffer = ByteBuffer.allocate(60 + maxDataSize + 1)
        buffer.putInt(60 + maxDataSize + 1)
        buffer.putInt(3) // V3
        buffer.putLong(0L)
        buffer.putInt(4) // type length
        buffer.put("TEXT".toByteArray())
        buffer.putLong(msg.mostSignificantBits)
        buffer.putLong(msg.leastSignificantBits)
        buffer.putLong(snd.mostSignificantBits)
        buffer.putLong(snd.leastSignificantBits)
        // remaining data exceeds MAX_DATA_SIZE
        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun serialize_then_deserializeSafe_roundTrips_fileMetadata() {
        val payload = Payload(
            id = UUID.randomUUID().toString(),
            senderId = UUID.randomUUID().toString(),
            timestamp = 4242L,
            type = Payload.PayloadType.FILE,
            data = byteArrayOf(7, 7),
            mediaType = "IMAGE",
            fileName = "photo.jpg"
        )

        val result = PayloadSerializer.deserializeSafe(PayloadSerializer.serialize(payload))

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals("IMAGE", restored.mediaType)
        assertEquals("photo.jpg", restored.fileName)
        assertArrayEquals(byteArrayOf(7, 7), restored.data)
    }

    @Test
    fun serialize_then_deserializeSafe_omitsMetadataBlockWhenAbsent() {
        val payload = Payload(
            id = UUID.randomUUID().toString(),
            senderId = UUID.randomUUID().toString(),
            timestamp = 1L,
            type = Payload.PayloadType.FILE,
            data = byteArrayOf(1)
        )

        val result = PayloadSerializer.deserializeSafe(PayloadSerializer.serialize(payload))

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals(null, restored.mediaType)
        assertEquals(null, restored.fileName)
    }

    /**
     * A V4 frame carries no metadata block; a V5 reader must still accept it
     * and leave the metadata fields null (older peers keep working).
     */
    @Test
    fun deserializeSafe_v4Payload_withoutMetadataBlock_defaultsToNull() {
        val msg = UUID.randomUUID()
        val snd = UUID.randomUUID()
        // layout: len | ver=4 | timestamp | typeLen | "FILE" | msgUUID | sndUUID | flag | data
        val buffer = ByteBuffer.allocate(58)
        buffer.putInt(58)
        buffer.putInt(4) // V4 — has isEncrypted, still no metadata block
        buffer.putLong(0L)
        buffer.putInt(4)
        buffer.put("FILE".toByteArray())
        buffer.putLong(msg.mostSignificantBits)
        buffer.putLong(msg.leastSignificantBits)
        buffer.putLong(snd.mostSignificantBits)
        buffer.putLong(snd.leastSignificantBits)
        buffer.put(0)
        buffer.put(42)

        val result = PayloadSerializer.deserializeSafe(buffer.array())

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals(Payload.PayloadType.FILE, restored.type)
        assertEquals(null, restored.mediaType)
        assertEquals(null, restored.fileName)
        assertArrayEquals(byteArrayOf(42), restored.data)
    }

    /**
     * A V5 frame whose metadata block is corrupt must NOT fail the payload:
     * the file bytes still matter more than the optional label.
     */
    @Test
    fun deserializeSafe_v5Payload_corruptMetadata_stillYieldsPayloadWithoutMetadata() {
        val msg = UUID.randomUUID()
        val snd = UUID.randomUUID()
        val meta = "not-json".toByteArray()
        // base frame 57 bytes + metaLen(4) + meta(8) + data(1)
        val total = 57 + 4 + meta.size + 1
        val buffer = ByteBuffer.allocate(total)
        buffer.putInt(total)
        buffer.putInt(5) // V5 — carries the metadata block
        buffer.putLong(0L)
        buffer.putInt(4)
        buffer.put("FILE".toByteArray())
        buffer.putLong(msg.mostSignificantBits)
        buffer.putLong(msg.leastSignificantBits)
        buffer.putLong(snd.mostSignificantBits)
        buffer.putLong(snd.leastSignificantBits)
        buffer.put(0)
        buffer.putInt(meta.size) // metaLen matches the bytes that follow…
        buffer.put(meta) // …but they are not JSON, so metadata must degrade to null
        buffer.put(42)

        val result = PayloadSerializer.deserializeSafe(buffer.array())

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals(null, restored.mediaType)
        assertEquals(null, restored.fileName)
        assertArrayEquals(byteArrayOf(42), restored.data)
    }
}
