package com.p2p.meshify.core.util

import com.p2p.meshify.domain.model.Payload
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.UUID

private const val TAG = "PayloadSerializer"

/**
 * Utility for serializing and deserializing Payload objects.
 *
 * Wire Format V6: [Int: TotalLength] [Int: Version] [Long: Timestamp]
 *   [Int: TypeLength] [String: TypeName] [UUID: MessageID (16 bytes)]
 *   [UUID: SenderID (16 bytes)] [Int: MetaLength] [UTF-8 JSON metadata] [data]
 *
 * V6 removes the isEncrypted flag because TEXT payloads are always encrypted;
 * a flag can no longer describe the data. There are no released users, so no
 * decode compatibility branch is kept and every other version is rejected.
 * The metadata block carries the real media type and the original file name so
 * receivers restore IMAGE/VIDEO rows with proper extensions instead of a
 * generic ".bin" FILE. It is omitted (length 0) when no metadata is set. Album
 * attachments also carry the group id, caption and attachment index there, and
 * replies carry only the quoted message id there (never quoted text, which
 * would leak encrypted TEXT content in plaintext); older builds decode
 * unknown metadata keys tolerantly only when they already ignore unknown
 * keys, otherwise they drop the metadata block and deliver the attachment as
 * a single file, which is the previous behavior.
 */
object PayloadSerializer {
    private const val CURRENT_VERSION = 6
    private const val MAX_TYPE_LENGTH = 64 // Safety bound for type string
    private const val MIN_PAYLOAD_SIZE = 4 + 4 + 8 // Minimum: length + version + timestamp
    private const val MAX_DATA_SIZE = 10 * 1024 * 1024 // 10MB max data size safety bound

    /**
     * Result wrapper for deserialization to handle failures safely.
     */
    sealed class DeserializeResult {
        data class Success(
            val payload: Payload,
        ) : DeserializeResult()

        data class Error(
            val reason: String,
            val bytes: ByteArray,
        ) : DeserializeResult()
    }

    fun serialize(payload: Payload): ByteArray {
        val typeBytes = payload.type.name.toByteArray()
        val dataSize = payload.data.size
        val metaBytes = encodeFileMetadata(payload)
        // Length + Version + Timestamp + TypeLength + TypeName + MsgID + SenderID
        // + MetaLength + Metadata
        val headerSize = 4 + 4 + 8 + 4 + typeBytes.size + 16 + 16 + 4 + metaBytes.size
        val buffer = ByteBuffer.allocate(headerSize + dataSize)

        buffer.putInt(headerSize + dataSize)
        buffer.putInt(CURRENT_VERSION)
        buffer.putLong(payload.timestamp)
        buffer.putInt(typeBytes.size)
        buffer.put(typeBytes)

        // Message ID - Safety first
        val msgUuid =
            try {
                UUID.fromString(payload.id)
            } catch (e: Exception) {
                UUID.randomUUID()
            }
        buffer.putLong(msgUuid.mostSignificantBits)
        buffer.putLong(msgUuid.leastSignificantBits)

        // Sender ID - Safety first
        val senderUuid =
            try {
                UUID.fromString(payload.senderId)
            } catch (e: Exception) {
                UUID.randomUUID()
            }
        buffer.putLong(senderUuid.mostSignificantBits)
        buffer.putLong(senderUuid.leastSignificantBits)

        // File metadata block: length-prefixed JSON, omitted when absent
        buffer.putInt(metaBytes.size)
        buffer.put(metaBytes)

        buffer.put(payload.data)

        return buffer.array()
    }

    /**
     * JSON-encodes the optional file metadata. Returns an empty array when both
     * fields are absent so V6 frames stay exact-length for metadata-free payloads.
     */
    private fun encodeFileMetadata(payload: Payload): ByteArray {
        if (payload.mediaType == null && payload.fileName == null && payload.groupId == null &&
            payload.caption == null && payload.attachmentIndex == null && payload.attachmentCount == null &&
            payload.replyToId == null
        ) {
            return ByteArray(0)
        }
        return Json
            .encodeToString(
                FileMetadataWire(
                    mediaType = payload.mediaType,
                    fileName = payload.fileName,
                    groupId = payload.groupId,
                    caption = payload.caption,
                    attachmentIndex = payload.attachmentIndex,
                    attachmentCount = payload.attachmentCount,
                    replyToId = payload.replyToId,
                ),
            ).toByteArray(StandardCharsets.UTF_8)
    }

    private data class DecodedFileMetadata(
        val mediaType: String?,
        val fileName: String?,
        val groupId: String?,
        val caption: String?,
        val attachmentIndex: Int?,
        val attachmentCount: Int?,
        val replyToId: String?,
    )

    private fun decodeFileMetadata(bytes: ByteArray): DecodedFileMetadata =
        try {
            // Unknown keys are ignored so a metadata block written by a newer
            // build still yields the fields this build understands.
            val parsed =
                Json { ignoreUnknownKeys = true }
                    .decodeFromString<FileMetadataWire>(String(bytes, StandardCharsets.UTF_8))
            DecodedFileMetadata(
                parsed.mediaType,
                parsed.fileName,
                parsed.groupId,
                parsed.caption,
                parsed.attachmentIndex,
                parsed.attachmentCount,
                parsed.replyToId,
            )
        } catch (e: Exception) {
            Logger.w("Unreadable file metadata block; continuing without it", tag = TAG)
            DecodedFileMetadata(null, null, null, null, null, null, null)
        }

    @Serializable
    private data class FileMetadataWire(
        val mediaType: String? = null,
        val fileName: String? = null,
        val groupId: String? = null,
        val caption: String? = null,
        val attachmentIndex: Int? = null,
        val attachmentCount: Int? = null,
        val replyToId: String? = null,
    )

    fun deserialize(bytes: ByteArray): Payload =
        when (val result = deserializeSafe(bytes)) {
            is DeserializeResult.Success -> {
                result.payload
            }

            is DeserializeResult.Error -> {
                // Log corrupted payload for debugging
                Logger.e("Corrupted payload received: ${result.reason}", tag = TAG)
                // Return a safe empty payload instead of preserving corrupted data
                Payload(
                    id = UUID.randomUUID().toString(),
                    senderId = "unknown",
                    timestamp = System.currentTimeMillis(),
                    type = Payload.PayloadType.SYSTEM_CONTROL,
                    data = ByteArray(0), // Empty data instead of corrupted bytes
                )
            }
        }

    /**
     * Safe deserialization with bounds checking and version validation.
     * Returns a Result wrapper instead of throwing exceptions.
     */
    fun deserializeSafe(bytes: ByteArray): DeserializeResult {
        // Minimum size check
        if (bytes.size < MIN_PAYLOAD_SIZE) {
            return DeserializeResult.Error("Payload too small: ${bytes.size} bytes", bytes)
        }

        val buffer = ByteBuffer.wrap(bytes)

        try {
            val totalLength = buffer.getInt()

            // Validate total length
            if (totalLength <= 0 || totalLength > bytes.size) {
                return DeserializeResult.Error("Invalid payload length: $totalLength (actual: ${bytes.size})", bytes)
            }

            val version = buffer.getInt()
            if (version != CURRENT_VERSION) {
                return DeserializeResult.Error("Unknown payload version: $version", bytes)
            }

            // Check remaining bytes before reading timestamp
            if (buffer.remaining() < 8) {
                return DeserializeResult.Error("Insufficient bytes for timestamp", bytes)
            }
            val timestamp = buffer.long

            // Type encoded as String with a length prefix
            if (buffer.remaining() < 4) {
                return DeserializeResult.Error("Insufficient bytes for type length", bytes)
            }
            val typeLength = buffer.int
            if (typeLength < 0 || typeLength > MAX_TYPE_LENGTH || typeLength > buffer.remaining()) {
                return DeserializeResult.Error("Invalid type length: $typeLength", bytes)
            }
            val typeBytes = ByteArray(typeLength)
            buffer.get(typeBytes)
            // Use explicit UTF-8 charset to avoid platform-dependent decoding
            val typeName = String(typeBytes, StandardCharsets.UTF_8)
            val type =
                try {
                    Payload.PayloadType.valueOf(typeName)
                } catch (e: IllegalArgumentException) {
                    Payload.PayloadType.SYSTEM_CONTROL
                }

            // Validate remaining bytes for UUIDs (32 bytes)
            if (buffer.remaining() < 32) {
                return DeserializeResult.Error("Insufficient bytes for UUIDs", bytes)
            }

            // Message ID
            val msgMsb = buffer.long
            val msgLsb = buffer.long
            val msgId = UUID(msgMsb, msgLsb).toString()

            // Sender ID
            val senderMsb = buffer.long
            val senderLsb = buffer.long
            val senderId = UUID(senderMsb, senderLsb).toString()

            // File metadata block: [Int MetaLength][UTF-8 JSON]
            var metadata = DecodedFileMetadata(null, null, null, null, null, null, null)
            if (buffer.remaining() < 4) {
                return DeserializeResult.Error("Insufficient bytes for metadata length", bytes)
            }
            val metaLength = buffer.int
            if (metaLength < 0 || metaLength > buffer.remaining()) {
                return DeserializeResult.Error("Invalid metadata length: $metaLength", bytes)
            }
            if (metaLength > 0) {
                val metaBytes = ByteArray(metaLength)
                buffer.get(metaBytes)
                metadata = decodeFileMetadata(metaBytes)
            }

            // Data (remaining bytes) with max size check
            val remainingBytes = buffer.remaining()
            if (remainingBytes > MAX_DATA_SIZE) {
                return DeserializeResult.Error(
                    "Payload data too large: $remainingBytes bytes (max: $MAX_DATA_SIZE)",
                    bytes,
                )
            }
            val data = ByteArray(remainingBytes)
            buffer.get(data)

            return DeserializeResult.Success(
                Payload(
                    id = msgId,
                    senderId = senderId,
                    timestamp = timestamp,
                    type = type,
                    data = data,
                    mediaType = metadata.mediaType,
                    fileName = metadata.fileName,
                    groupId = metadata.groupId,
                    caption = metadata.caption,
                    attachmentIndex = metadata.attachmentIndex,
                    attachmentCount = metadata.attachmentCount,
                    replyToId = metadata.replyToId,
                ),
            )
        } catch (e: BufferUnderflowException) {
            return DeserializeResult.Error("Buffer underflow: ${e.message}", bytes)
        } catch (e: Exception) {
            return DeserializeResult.Error("Deserialization failed: ${e.message}", bytes)
        }
    }
}
