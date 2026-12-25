package com.p2p.meshify.core.util

import com.p2p.meshify.core.util.PayloadSerializer.DeserializeResult
import com.p2p.meshify.domain.model.Payload
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.UUID

class PayloadSerializerTest {
    /**
     * Builds a wire frame with the V6 layout and a caller-selected version, so
     * version rejection can be tested without depending on the serializer.
     */
    private fun buildFrame(
        version: Int,
        type: String = "TEXT",
        metadata: ByteArray = ByteArray(0),
        data: ByteArray = byteArrayOf(),
        timestamp: Long = 0L,
        messageId: UUID = UUID.randomUUID(),
        senderId: UUID = UUID.randomUUID(),
    ): ByteArray {
        val typeBytes = type.toByteArray(StandardCharsets.UTF_8)
        val total = 4 + 4 + 8 + 4 + typeBytes.size + 16 + 16 + 4 + metadata.size + data.size
        val buffer = ByteBuffer.allocate(total)
        buffer.putInt(total)
        buffer.putInt(version)
        buffer.putLong(timestamp)
        buffer.putInt(typeBytes.size)
        buffer.put(typeBytes)
        buffer.putLong(messageId.mostSignificantBits)
        buffer.putLong(messageId.leastSignificantBits)
        buffer.putLong(senderId.mostSignificantBits)
        buffer.putLong(senderId.leastSignificantBits)
        buffer.putInt(metadata.size)
        buffer.put(metadata)
        buffer.put(data)
        return buffer.array()
    }

    @Test
    fun serialize_then_deserializeSafe_roundTrips() {
        val id = UUID.randomUUID().toString()
        val senderId = UUID.randomUUID().toString()
        val payload =
            Payload(
                id = id,
                senderId = senderId,
                timestamp = 123456L,
                type = Payload.PayloadType.VIDEO,
                data = byteArrayOf(1, 2, 3, 4),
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
    fun serialize_then_deserializeSafe_roundTripsEncryptedTextBytes() {
        val ciphertext = byteArrayOf(9, 8, 7)
        val payload =
            Payload(
                id = UUID.randomUUID().toString(),
                senderId = UUID.randomUUID().toString(),
                timestamp = 777L,
                type = Payload.PayloadType.TEXT,
                data = ciphertext,
            )

        val result = PayloadSerializer.deserializeSafe(PayloadSerializer.serialize(payload))

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals(777L, restored.timestamp)
        assertEquals(Payload.PayloadType.TEXT, restored.type)
        assertArrayEquals(ciphertext, restored.data)
    }

    @Test
    fun deserializeSafe_legacyV2Frame_isRejectedAsUnknownVersion() {
        val result = PayloadSerializer.deserializeSafe(buildFrame(version = 2))

        assertTrue(result is DeserializeResult.Error)
        assertTrue((result as DeserializeResult.Error).reason.contains("Unknown payload version: 2"))
    }

    @Test
    fun deserializeSafe_legacyV3Frame_isRejectedAsUnknownVersion() {
        val result = PayloadSerializer.deserializeSafe(buildFrame(version = 3))

        assertTrue(result is DeserializeResult.Error)
        assertTrue((result as DeserializeResult.Error).reason.contains("Unknown payload version: 3"))
    }

    @Test
    fun deserializeSafe_legacyV4Frame_isRejectedAsUnknownVersion() {
        val result = PayloadSerializer.deserializeSafe(buildFrame(version = 4))

        assertTrue(result is DeserializeResult.Error)
        assertTrue((result as DeserializeResult.Error).reason.contains("Unknown payload version: 4"))
    }

    @Test
    fun deserializeSafe_legacyV5Frame_isRejectedAsUnknownVersion() {
        val result = PayloadSerializer.deserializeSafe(buildFrame(version = 5))

        assertTrue(result is DeserializeResult.Error)
        assertTrue((result as DeserializeResult.Error).reason.contains("Unknown payload version: 5"))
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
        buffer.putInt(6) // V6
        buffer.putLong(0L)
        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun deserializeSafe_unknownTypeName_isError() {
        val result = PayloadSerializer.deserializeSafe(buildFrame(version = 6, type = "FUTURE_TYPE"))

        assertTrue(result is DeserializeResult.Error)
        assertTrue((result as DeserializeResult.Error).reason.contains("Unknown payload type: FUTURE_TYPE"))
    }

    @Test
    fun deserializeSafe_totalLengthShorterThanBuffer_isError() {
        val frame = buildFrame(version = 6, type = "TEXT", data = byteArrayOf(1, 2, 3))
        val mismatched = frame.copyOf().also { ByteBuffer.wrap(it).putInt(frame.size - 1) }

        val result = PayloadSerializer.deserializeSafe(mismatched)

        assertTrue(result is DeserializeResult.Error)
        assertTrue((result as DeserializeResult.Error).reason.contains("Invalid payload length"))
    }

    @Test
    fun deserializeSafe_totalLengthLongerThanBuffer_isError() {
        val frame = buildFrame(version = 6, type = "TEXT", data = byteArrayOf(1, 2, 3))
        val mismatched = frame.copyOf().also { ByteBuffer.wrap(it).putInt(frame.size + 1) }

        val result = PayloadSerializer.deserializeSafe(mismatched)

        assertTrue(result is DeserializeResult.Error)
        assertTrue((result as DeserializeResult.Error).reason.contains("Invalid payload length"))
    }

    @Test
    fun deserializeSafe_trailingBytesBeyondDeclaredLength_isError() {
        val payload =
            Payload(
                id = UUID.randomUUID().toString(),
                senderId = UUID.randomUUID().toString(),
                timestamp = 10L,
                type = Payload.PayloadType.TEXT,
                data = byteArrayOf(1, 2),
            )
        val framed = PayloadSerializer.serialize(payload) + byteArrayOf(99)

        val result = PayloadSerializer.deserializeSafe(framed)

        assertTrue(result is DeserializeResult.Error)
        assertTrue((result as DeserializeResult.Error).reason.contains("Invalid payload length"))
    }

    @Test
    fun deserializeSafe_truncatedFrame_isError() {
        val payload =
            Payload(
                id = UUID.randomUUID().toString(),
                senderId = UUID.randomUUID().toString(),
                timestamp = 10L,
                type = Payload.PayloadType.TEXT,
                data = byteArrayOf(1, 2),
            )
        val valid = PayloadSerializer.serialize(payload)
        val truncated = valid.copyOf(valid.size - 1)

        val result = PayloadSerializer.deserializeSafe(truncated)

        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun deserializeSafe_unknownVersion_isError() {
        val result = PayloadSerializer.deserializeSafe(buildFrame(version = 99))

        assertTrue(result is DeserializeResult.Error)
        assertTrue((result as DeserializeResult.Error).reason.contains("Unknown payload version: 99"))
    }

    @Test
    fun deserializeSafe_typeLengthExceedsMax_isError() {
        val buffer = ByteBuffer.allocate(40)
        buffer.putInt(40)
        buffer.putInt(6) // V6
        buffer.putLong(0L)
        buffer.putInt(65) // > MAX_TYPE_LENGTH (64)
        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun deserializeSafe_typeLengthExceedsRemaining_isError() {
        val buffer = ByteBuffer.allocate(20)
        buffer.putInt(20)
        buffer.putInt(6) // V6
        buffer.putLong(0L)
        buffer.putInt(100) // larger than remaining bytes
        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun deserializeSafe_missingUuidBytes_isError() {
        val buffer = ByteBuffer.allocate(40)
        buffer.putInt(40)
        buffer.putInt(6) // V6
        buffer.putLong(0L)
        buffer.putInt(4) // type length
        buffer.put("TEXT".toByteArray()) // only 4 bytes remain before we need 32 UUID bytes
        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun deserializeSafe_dataExceedsMax_isError() {
        val maxDataSize = 10 * 1024 * 1024
        val total = 60 + maxDataSize + 1
        val buffer = ByteBuffer.allocate(total)
        buffer.putInt(total)
        buffer.putInt(6) // V6
        buffer.putLong(0L)
        buffer.putInt(4) // type length
        buffer.put("TEXT".toByteArray())
        buffer.putLong(UUID.randomUUID().mostSignificantBits)
        buffer.putLong(UUID.randomUUID().leastSignificantBits)
        buffer.putLong(UUID.randomUUID().mostSignificantBits)
        buffer.putLong(UUID.randomUUID().leastSignificantBits)
        buffer.putInt(0) // no metadata; the rest is data above the size limit
        val result = PayloadSerializer.deserializeSafe(buffer.array())
        assertTrue(result is DeserializeResult.Error)
    }

    @Test
    fun serialize_then_deserializeSafe_roundTripsFileMetadata() {
        val payload =
            Payload(
                id = UUID.randomUUID().toString(),
                senderId = UUID.randomUUID().toString(),
                timestamp = 4242L,
                type = Payload.PayloadType.FILE,
                data = byteArrayOf(7, 7),
                mediaType = "IMAGE",
                fileName = "photo.jpg",
            )

        val result = PayloadSerializer.deserializeSafe(PayloadSerializer.serialize(payload))

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals("IMAGE", restored.mediaType)
        assertEquals("photo.jpg", restored.fileName)
        assertArrayEquals(byteArrayOf(7, 7), restored.data)
    }

    @Test
    fun serialize_then_deserializeSafe_roundTripsAlbumMetadata() {
        val payload =
            Payload(
                id = UUID.randomUUID().toString(),
                senderId = UUID.randomUUID().toString(),
                timestamp = 99L,
                type = Payload.PayloadType.FILE,
                data = byteArrayOf(3, 4),
                mediaType = "IMAGE",
                fileName = "trip.png",
                groupId = UUID.randomUUID().toString(),
                caption = "Trip",
                attachmentIndex = 2,
                attachmentCount = 3,
            )

        val result = PayloadSerializer.deserializeSafe(PayloadSerializer.serialize(payload))

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals(payload.groupId, restored.groupId)
        assertEquals("Trip", restored.caption)
        assertEquals(2, restored.attachmentIndex)
        assertEquals(3, restored.attachmentCount)
        assertEquals("trip.png", restored.fileName)
        assertEquals("IMAGE", restored.mediaType)
    }

    @Test
    fun serialize_then_deserializeSafe_roundTripsReplyMetadata() {
        val payload =
            Payload(
                id = UUID.randomUUID().toString(),
                senderId = UUID.randomUUID().toString(),
                timestamp = 55L,
                type = Payload.PayloadType.TEXT,
                data = byteArrayOf(5, 6),
                replyToId = "orig-message-id",
            )

        val result = PayloadSerializer.deserializeSafe(PayloadSerializer.serialize(payload))

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals("orig-message-id", restored.replyToId)
        assertArrayEquals(byteArrayOf(5, 6), restored.data)
    }

    @Test
    fun deserializeSafe_legacyMetadataWithoutReplyFields_yieldsNullReply() {
        val metadata =
            """{"mediaType":"IMAGE","fileName":"photo.jpg"}"""
                .toByteArray(StandardCharsets.UTF_8)
        val bytes = buildFrame(version = 6, type = "FILE", metadata = metadata, data = byteArrayOf(1))

        val result = PayloadSerializer.deserializeSafe(bytes)

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals("IMAGE", restored.mediaType)
        assertEquals(null, restored.replyToId)
    }

    @Test
    fun deserializeSafe_metadataWithUnknownKeys_stillYieldsKnownFields() {
        val metadata =
            """{"mediaType":"FILE","fileName":"notes.txt","futureField":42}"""
                .toByteArray(StandardCharsets.UTF_8)
        val bytes = buildFrame(version = 6, type = "FILE", metadata = metadata, data = byteArrayOf(1))

        val result = PayloadSerializer.deserializeSafe(bytes)

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals("FILE", restored.mediaType)
        assertEquals("notes.txt", restored.fileName)
    }

    @Test
    fun serialize_then_deserializeSafe_omitsMetadataBlockWhenAbsent() {
        val payload =
            Payload(
                id = UUID.randomUUID().toString(),
                senderId = UUID.randomUUID().toString(),
                timestamp = 1L,
                type = Payload.PayloadType.FILE,
                data = byteArrayOf(1),
            )

        val result = PayloadSerializer.deserializeSafe(PayloadSerializer.serialize(payload))

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals(null, restored.mediaType)
        assertEquals(null, restored.fileName)
    }

    /**
     * A corrupt metadata block must NOT fail the payload: the file bytes still
     * matter more than the optional label.
     */
    @Test
    fun deserializeSafe_corruptMetadata_stillYieldsPayloadWithoutMetadata() {
        val bytes = buildFrame(version = 6, type = "FILE", metadata = "not-json".toByteArray(), data = byteArrayOf(42))

        val result = PayloadSerializer.deserializeSafe(bytes)

        assertTrue(result is DeserializeResult.Success)
        val restored = (result as DeserializeResult.Success).payload
        assertEquals(Payload.PayloadType.FILE, restored.type)
        assertEquals(null, restored.mediaType)
        assertEquals(null, restored.fileName)
        assertArrayEquals(byteArrayOf(42), restored.data)
    }
}
