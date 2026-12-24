package com.p2p.meshify.core.data.repository

import android.content.Context
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.data.local.entity.ChatEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.model.DeleteRequest
import com.p2p.meshify.domain.model.DeleteType
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.model.ReactionUpdate
import com.p2p.meshify.domain.model.TransportType
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Ingestion regression tests for [ChatRepositoryImpl.handleIncomingPayload]
 * and its handlers: dedupe-after-success, delete authorization, chat-key and
 * sender-identity invariants, and file-metadata restoration.
 *
 * - A payload whose processing FAILED must not be marked processed, so the
 *   peer's redelivery is actually retried instead of silently dropped.
 * - A remote DELETE_REQUEST must be rejected unless the target message belongs
 *   to the requesting peer's chat AND the sender in the request matches the
 *   message's original sender.
 * - The handshake must key the chat row on the transport peer id so the
 *   conversation matches the chat the save paths (and the UI) use.
 * - Incoming message rows must store the wire sender id (stable device UUID)
 *   instead of the transport-level peer id.
 *
 * Harness mirrors [ChatRepositoryImplTest]: mockk DAOs, an inline
 * TransactionRunner, and a static-mocked android.util.Log.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryImplIngestionTest {
    private lateinit var context: Context
    private lateinit var database: MeshifyDatabase
    private lateinit var chatDao: ChatDao
    private lateinit var messageDao: MessageDao
    private lateinit var pendingMessageDao: PendingMessageDao
    private lateinit var transportManager: TransportManager
    private lateinit var fileManager: IFileManager
    private lateinit var notificationHelper: NotificationHelper
    private lateinit var settingsRepository: ISettingsRepository
    private lateinit var transport: IMeshTransport
    private lateinit var events: MutableSharedFlow<TransportEvent>

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())

        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0
        every { android.util.Log.v(any<String>(), any<String>()) } returns 0

        val appContext = mockk<Context>(relaxed = true)
        every { appContext.applicationContext } returns appContext
        context = appContext

        database = mockk(relaxed = true)
        chatDao = mockk(relaxed = true)
        messageDao = mockk(relaxed = true)
        pendingMessageDao = mockk(relaxed = true)
        fileManager = mockk(relaxed = true)
        notificationHelper = mockk(relaxed = true)
        settingsRepository = mockk(relaxed = true)
        transportManager = mockk(relaxed = true)
        transport = mockk(relaxed = true)

        every { transportManager.getAllTransports() } returns listOf(transport)
        every { transport.onlinePeers } returns MutableStateFlow(emptySet())
        every { transport.typingPeers } returns MutableStateFlow(emptySet())
        every { transport.events } returns MutableSharedFlow()
        events = MutableSharedFlow()
        every { transportManager.getAllEventsFlow() } returns events
        every { transportManager.selectBestTransport(any()) } returns listOf(transport)
        coEvery { transport.sendPayload(any(), any()) } returns Result.success(Unit)
        every { transport.transportName } returns "test"

        every { settingsRepository.notificationsEnabled } returns flowOf(false)
        every { settingsRepository.notificationSound } returns flowOf(false)
        every { settingsRepository.notificationVibrate } returns flowOf(false)
        coEvery { settingsRepository.getDeviceId() } returns "self-id"
    }

    @After
    fun tearDown() {
        // The repo owns a SupervisorJob scope on Dispatchers.IO; cancel it so
        // background work from one test cannot bleed into the next.
        repoUnderTest?.close()
        repoUnderTest = null
        Dispatchers.resetMain()
        unmockkStatic(android.util.Log::class)
    }

    private var repoUnderTest: ChatRepositoryImpl? = null

    private fun newRepo(
        typingExpiryMs: Long = com.p2p.meshify.core.config.AppConfig.ChatUi.TYPING_EXPIRY_MS,
        messageCipher: com.p2p.meshify.core.crypto.MessageCipher? = null,
    ): ChatRepositoryImpl =
        ChatRepositoryImpl(
            context = context,
            database = database,
            chatDao = chatDao,
            messageDao = messageDao,
            pendingMessageDao = pendingMessageDao,
            transportManager = transportManager,
            fileManager = fileManager,
            notificationHelper = notificationHelper,
            settingsRepository = settingsRepository,
            messageCipher = messageCipher,
            transactionRunner =
                object : TransactionRunner {
                    override suspend fun <T> run(block: suspend () -> T): T = block()
                },
            typingExpiryMs = typingExpiryMs,
        ).also { repoUnderTest = it }

    // ==================== DELETE_REQUEST authorization ====================

    /**
     * A peer must not be able to delete a message that lives in a DIFFERENT
     * chat. The request names peer-b, but the target message belongs to
     * peer-a's chat — the mark must not run.
     */
    @Test
    fun `handleIncomingPayload — DELETE_REQUEST for a message of another chat is rejected`() =
        runTest {
            val repo = newRepo()
            coEvery { messageDao.getMessageById("msg-1") } returns
                message(
                    id = "msg-1",
                    chatId = "peer-a",
                    senderId = "peer-a",
                )

            val request =
                DeleteRequest(
                    messageId = "msg-1",
                    deleteType = DeleteType.DELETE_FOR_EVERYONE,
                    deletedBy = "peer-a",
                )
            val payload =
                Payload(
                    id = "del-1",
                    senderId = "peer-b",
                    type = Payload.PayloadType.DELETE_REQUEST,
                    data = Json.encodeToString(request).toByteArray(),
                )

            repo.handleIncomingPayload("peer-b", payload)

            coVerify(exactly = 0) { messageDao.markAsDeletedForEveryone(any(), any(), any()) }
            coVerify(exactly = 0) { messageDao.markAsDeletedForMe(any()) }
        }

    /**
     * Even inside the right chat, a delete request whose deletedBy does not
     * match the message's original sender must be rejected — otherwise any
     * peer who learns a message id could wipe it.
     */
    @Test
    fun `handleIncomingPayload — DELETE_REQUEST with mismatched deletedBy is rejected`() =
        runTest {
            val repo = newRepo()
            coEvery { messageDao.getMessageById("msg-1") } returns
                message(
                    id = "msg-1",
                    chatId = "peer-a",
                    senderId = "peer-a",
                )

            val request =
                DeleteRequest(
                    messageId = "msg-1",
                    deleteType = DeleteType.DELETE_FOR_EVERYONE,
                    deletedBy = "not-the-sender",
                )
            val payload =
                Payload(
                    id = "del-2",
                    senderId = "peer-a",
                    type = Payload.PayloadType.DELETE_REQUEST,
                    data = Json.encodeToString(request).toByteArray(),
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 0) { messageDao.markAsDeletedForEveryone(any(), any(), any()) }
        }

    /**
     * The happy path: the message belongs to the requesting peer's chat and the
     * request carries the message's original sender as deletedBy — the delete
     * is applied.
     */
    @Test
    fun `handleIncomingPayload — DELETE_REQUEST from the original sender is applied`() =
        runTest {
            val repo = newRepo()
            coEvery { messageDao.getMessageById("msg-1") } returns
                message(
                    id = "msg-1",
                    chatId = "peer-a",
                    senderId = "peer-a",
                )

            val request =
                DeleteRequest(
                    messageId = "msg-1",
                    deleteType = DeleteType.DELETE_FOR_EVERYONE,
                    deletedBy = "peer-a",
                )
            val payload =
                Payload(
                    id = "del-3",
                    senderId = "peer-a",
                    type = Payload.PayloadType.DELETE_REQUEST,
                    data = Json.encodeToString(request).toByteArray(),
                )

            repo.handleIncomingPayload("peer-a", payload)

            // The timestamp argument is a wall-clock default on the request and is
            // not the point of this test — assert the authorization-relevant parts.
            coVerify(exactly = 1) { messageDao.markAsDeletedForEveryone("msg-1", any(), "peer-a") }
        }

    /**
     * A delete request naming an unknown message id must not throw and must
     * not mark anything — it is simply not actionable.
     */
    @Test
    fun `handleIncomingPayload — DELETE_REQUEST for unknown message is a no-op`() =
        runTest {
            val repo = newRepo()
            coEvery { messageDao.getMessageById("msg-x") } returns null

            val request =
                DeleteRequest(
                    messageId = "msg-x",
                    deleteType = DeleteType.DELETE_FOR_EVERYONE,
                    deletedBy = "peer-a",
                )
            val payload =
                Payload(
                    id = "del-4",
                    senderId = "peer-a",
                    type = Payload.PayloadType.DELETE_REQUEST,
                    data = Json.encodeToString(request).toByteArray(),
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 0) { messageDao.markAsDeletedForEveryone(any(), any(), any()) }
        }

    // ==================== REACTION authorization ====================

    /**
     * The happy path: the target message belongs to the requesting peer's chat,
     * the claimed sender matches the wire sender, and the value is a supported
     * protocol reaction — the update is applied.
     */
    @Test
    fun `handleIncomingPayload — REACTION from the chat peer is applied`() =
        runTest {
            val repo = newRepo()
            coEvery { messageDao.getMessageById("msg-1") } returns
                message(
                    id = "msg-1",
                    chatId = "peer-a",
                    senderId = "self-id",
                )

            val payload =
                reactionPayload(
                    id = "react-1",
                    wireSenderId = "peer-a",
                    update = ReactionUpdate("msg-1", "\uD83D\uDC4D", "peer-a"),
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 1) { messageDao.updateReaction("msg-1", "\uD83D\uDC4D") }
        }

    /**
     * A peer must not be able to react to a message in a different chat. The
     * request names peer-b, but the target message belongs to peer-a's chat.
     */
    @Test
    fun `handleIncomingPayload — REACTION for a message of another chat is rejected`() =
        runTest {
            val repo = newRepo()
            coEvery { messageDao.getMessageById("msg-1") } returns
                message(
                    id = "msg-1",
                    chatId = "peer-a",
                    senderId = "self-id",
                )

            val payload =
                reactionPayload(
                    id = "react-2",
                    wireSenderId = "peer-b",
                    update = ReactionUpdate("msg-1", "\uD83D\uDC4D", "peer-b"),
                )

            repo.handleIncomingPayload("peer-b", payload)

            coVerify(exactly = 0) { messageDao.updateReaction(any(), any()) }
        }

    /**
     * The sender claimed inside the reaction JSON must match the payload's wire
     * sender; otherwise the reaction is attributed to someone it did not come
     * from.
     */
    @Test
    fun `handleIncomingPayload — REACTION with mismatched claimed sender is rejected`() =
        runTest {
            val repo = newRepo()
            coEvery { messageDao.getMessageById("msg-1") } returns
                message(
                    id = "msg-1",
                    chatId = "peer-a",
                    senderId = "self-id",
                )

            val payload =
                reactionPayload(
                    id = "react-3",
                    wireSenderId = "peer-a",
                    update = ReactionUpdate("msg-1", "\uD83D\uDC4D", "not-the-sender"),
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 0) { messageDao.updateReaction(any(), any()) }
        }

    /**
     * Only the protocol's reaction values may be stored; anything else is
     * rejected even from the right peer about the right message.
     */
    @Test
    fun `handleIncomingPayload — REACTION with unsupported value is rejected`() =
        runTest {
            val repo = newRepo()
            coEvery { messageDao.getMessageById("msg-1") } returns
                message(
                    id = "msg-1",
                    chatId = "peer-a",
                    senderId = "self-id",
                )

            val payload =
                reactionPayload(
                    id = "react-4",
                    wireSenderId = "peer-a",
                    update = ReactionUpdate("msg-1", "not-a-reaction", "peer-a"),
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 0) { messageDao.updateReaction(any(), any()) }
        }

    /**
     * A reaction naming an unknown message id must not throw and must not
     * update anything — it is simply not actionable.
     */
    @Test
    fun `handleIncomingPayload — REACTION for unknown message is a no-op`() =
        runTest {
            val repo = newRepo()
            coEvery { messageDao.getMessageById("msg-x") } returns null

            val payload =
                reactionPayload(
                    id = "react-5",
                    wireSenderId = "peer-a",
                    update = ReactionUpdate("msg-x", "\uD83D\uDC4D", "peer-a"),
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 0) { messageDao.updateReaction(any(), any()) }
        }

    /**
     * A null reaction means the peer removed theirs; it stays valid even
     * though it is not one of the supported values.
     */
    @Test
    fun `handleIncomingPayload — REACTION removal with null value is applied`() =
        runTest {
            val repo = newRepo()
            coEvery { messageDao.getMessageById("msg-1") } returns
                message(
                    id = "msg-1",
                    chatId = "peer-a",
                    senderId = "self-id",
                )

            val payload =
                reactionPayload(
                    id = "react-6",
                    wireSenderId = "peer-a",
                    update = ReactionUpdate("msg-1", null, "peer-a"),
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 1) { messageDao.updateReaction("msg-1", null) }
        }

    // ==================== failed processing must not burn the dedupe id ====================

    /**
     * When file saving fails, the payload must NOT be recorded as processed:
     * the sender's retry of the same payload id has to reach the save path
     * again. Before the fix the id was burned up-front and the redelivery was
     * dropped as a "duplicate", losing the file forever.
     */
    @Test
    fun `handleIncomingPayload — FILE save failure is not marked processed, redelivery retries the save`() =
        runTest {
            val repo = newRepo()
            coEvery { fileManager.saveMedia(any(), any()) } returns null

            val payload =
                Payload(
                    id = "file-1",
                    senderId = "peer-a",
                    type = Payload.PayloadType.FILE,
                    data = byteArrayOf(1, 2, 3),
                )

            repo.handleIncomingPayload("peer-a", payload)
            repo.handleIncomingPayload("peer-a", payload)

            // Two deliveries of the same id must both reach the save attempt.
            coVerify(exactly = 2) { fileManager.saveMedia(any(), any()) }
        }

    // ==================== handshake chat key ====================

    /**
     * The handshake must create/find the chat under the TRANSPORT peer id —
     * the same key the text/file save paths and the pending queue use. Keying
     * on the wire sender UUID instead splits one conversation into two rows.
     */
    @Test
    fun `handleIncomingPayload — HANDSHAKE keys the chat row on the transport peer id`() =
        runTest {
            val repo = newRepo()

            val handshake = """{"name":"Alice"}"""
            val payload =
                Payload(
                    id = "hs-1",
                    senderId = "uuid-alice",
                    type = Payload.PayloadType.HANDSHAKE,
                    data = handshake.toByteArray(),
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 1) {
                chatDao.insertChat(match<ChatEntity> { it.peerId == "peer-a" })
            }
        }

    // ==================== incoming senderId ====================

    /**
     * Incoming message rows must record the wire sender id (the sender's
     * stable device UUID, used later for delete/reaction authorization), not
     * the transport-level peer id — matching what handleFilePayload stores.
     */
    @Test
    fun `handleIncomingPayload — TEXT stores the wire senderId on the message row`() =
        runTest {
            val envelope = serializeEnvelope("uuid-alice", "self-id", "hello", 1_700_000_000_000L)
            val cipher = mockk<com.p2p.meshify.core.crypto.MessageCipher>(relaxed = true)
            every { cipher.decrypt(envelope, "uuid-alice", "self-id", "txt-1") } returns envelope
            val repo = newRepo(messageCipher = cipher)

            val payload =
                Payload(
                    id = "txt-1",
                    senderId = "uuid-alice",
                    type = Payload.PayloadType.TEXT,
                    data = envelope,
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 1) {
                messageDao.insertMessage(
                    match<MessageEntity> {
                        it.senderId == "uuid-alice" && it.chatId == "peer-a"
                    },
                )
            }
        }

    // ==================== media type + file name preservation ====================

/**
     * An image arrives as a FILE payload but must be stored as an IMAGE with
     * its original name. Before the fix every non-video file became a generic
     * ".bin" FILE row and the sender's file name was discarded.
     */
    @Test
    fun `handleIncomingPayload — FILE with IMAGE metadata stores IMAGE with original name`() =
        runTest {
            val repo = newRepo()
            val savedNames = mutableListOf<String>()
            coEvery { fileManager.saveMedia(capture(savedNames), any()) } returns "/media/received_file-8_photo.jpg"

            val payload =
                Payload(
                    id = "file-8",
                    senderId = "peer-a",
                    type = Payload.PayloadType.FILE,
                    data = byteArrayOf(9, 9),
                    mediaType = "IMAGE",
                    fileName = "photo.jpg",
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 1) { messageDao.insertMessage(match<MessageEntity> { it.type == MessageType.IMAGE }) }
            assertTrue(
                "stored file must keep the original name: ${savedNames.single()}",
                savedNames.single().contains("photo.jpg"),
            )
        }

    /**
     * A peer on an older build sends no metadata: the fallback chain (wire type
     * → generic FILE + .bin) must keep working exactly as before.
     */
    @Test
    fun `handleIncomingPayload — legacy FILE without metadata stays FILE with bin extension`() =
        runTest {
            val repo = newRepo()
            val savedNames = mutableListOf<String>()
            coEvery { fileManager.saveMedia(capture(savedNames), any()) } returns "/media/received_file-9.bin"

            val payload =
                Payload(
                    id = "file-9",
                    senderId = "peer-a",
                    type = Payload.PayloadType.FILE,
                    data = byteArrayOf(1, 2),
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 1) { messageDao.insertMessage(match<MessageEntity> { it.type == MessageType.FILE }) }
            assertTrue(
                "legacy file must keep the .bin fallback extension: ${savedNames.single()}",
                savedNames.single().endsWith(".bin"),
            )
        }

    /**
     * When both are present, the metadata media type wins over the wire
     * payload type: a VIDEO sent as FILE (the historical sender behaviour)
     * still restores as VIDEO with its mp4 name.
     */
    @Test
    fun `handleIncomingPayload — metadata mediaType wins over wire payload type`() =
        runTest {
            val repo = newRepo()
            val savedNames = mutableListOf<String>()
            coEvery { fileManager.saveMedia(capture(savedNames), any()) } returns "/media/received_file-a_clip.mp4"

            val payload =
                Payload(
                    id = "file-a",
                    senderId = "peer-a",
                    type = Payload.PayloadType.FILE,
                    data = byteArrayOf(3, 4),
                    mediaType = "VIDEO",
                    fileName = "clip.mp4",
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 1) { messageDao.insertMessage(match<MessageEntity> { it.type == MessageType.VIDEO }) }
            assertTrue(
                "stored file must keep the original name: ${savedNames.single()}",
                savedNames.single().contains("clip.mp4"),
            )
        }

    /**
     * A metadata mediaType that is not a valid MessageType (or is TEXT) must
     * degrade to the wire-type fallback instead of crashing the ingestion.
     */
    @Test
    fun `handleIncomingPayload — unknown metadata mediaType falls back to wire type`() =
        runTest {
            val repo = newRepo()
            val savedNames = mutableListOf<String>()
            coEvery { fileManager.saveMedia(capture(savedNames), any()) } returns "/media/received_file-b_thing.dat"

            val payload =
                Payload(
                    id = "file-b",
                    senderId = "peer-a",
                    type = Payload.PayloadType.FILE,
                    data = byteArrayOf(5, 6),
                    mediaType = "NOT_A_TYPE",
                    fileName = "thing.dat",
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 1) { messageDao.insertMessage(match<MessageEntity> { it.type == MessageType.FILE }) }
            assertTrue(
                "stored file must keep the original extension: ${savedNames.single()}",
                savedNames.single().endsWith(".dat"),
            )
        }

    // ==================== helpers ====================

    private fun reactionPayload(
        id: String,
        wireSenderId: String,
        update: ReactionUpdate,
    ) = Payload(
        id = id,
        senderId = wireSenderId,
        type = Payload.PayloadType.REACTION,
        data = Json.encodeToString(update).toByteArray(),
    )

    private fun message(
        id: String,
        chatId: String,
        senderId: String,
    ) = MessageEntity(
        id = id,
        chatId = chatId,
        senderId = senderId,
        text = "original text",
        mediaPath = null,
        type = MessageType.TEXT,
        timestamp = 1_700_000_000_000L,
        isFromMe = true,
        status = MessageStatus.SENT,
    )

    /**
     * Mirror of ChatRepositoryImpl's internal envelope layout:
     * [short senderLen][sender][short recipientLen][recipient]
     * [int textLen][text][long timestamp][short typeLen][type]
     */
    private fun serializeEnvelope(
        senderId: String,
        recipientId: String,
        text: String,
        timestamp: Long,
    ): ByteArray {
        val s = senderId.toByteArray(Charsets.UTF_8)
        val r = recipientId.toByteArray(Charsets.UTF_8)
        val t = text.toByteArray(Charsets.UTF_8)
        val ty = "text".toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(2 + s.size + 2 + r.size + 4 + t.size + 8 + 2 + ty.size)
        buf.putShort(s.size.toShort())
        buf.put(s)
        buf.putShort(r.size.toShort())
        buf.put(r)
        buf.putInt(t.size)
        buf.put(t)
        buf.putLong(timestamp)
        buf.putShort(ty.size.toShort())
        buf.put(ty)
        return buf.array()
    }

    @Test
    fun `typing commands update the shared typing peer state`() =
        runTest {
            val repo = newRepo()
            val on =
                Payload(
                    senderId = "typing-peer",
                    type = Payload.PayloadType.SYSTEM_CONTROL,
                    data = "TYPING_ON".toByteArray(),
                )
            // Distinct payload ids: handleIncomingPayload dedupes by payload.id.
            val off = on.copy(id = "typing-off-1", data = "TYPING_OFF".toByteArray())

            repo.handleIncomingPayload("typing-peer", on)
            assertTrue("typing-peer" in repo.typingPeers.value)

            repo.handleIncomingPayload("typing-peer", off)
            assertFalse("typing-peer" in repo.typingPeers.value)
        }

    @Test
    fun `sendTypingStatus emits a system control payload`() =
        runTest {
            val repo = newRepo()

            val sent = slot<Payload>()
            coEvery { transport.sendPayload("typing-peer", capture(sent)) } returns Result.success(Unit)

            val result = repo.sendTypingStatus("typing-peer", true)

            assertTrue(result.isSuccess)
            assertEquals(Payload.PayloadType.SYSTEM_CONTROL, sent.captured.type)
            assertEquals("TYPING_ON", String(sent.captured.data))
            // The receiver attributes typing to payload.senderId — it must be
            // the local device id, never the recipient's id.
            assertEquals("self-id", sent.captured.senderId)
        }

    @Test
    fun `sendTypingStatus — reports failure with no transport or a failed send`() =
        runTest {
            val noTransport = newRepo()
            every { transportManager.selectBestTransport("no-link") } returns emptyList()
            assertTrue(noTransport.sendTypingStatus("no-link", true).isFailure)

            val failing = newRepo()
            coEvery { transport.sendPayload("typing-peer", any()) } returns Result.failure(RuntimeException("offline"))
            assertTrue(failing.sendTypingStatus("typing-peer", false).isFailure)
        }

    @Test
    fun `typing payload from A is attributed to A by B`() =
        runTest {
            val sender = newRepo()
            val receiver = newRepo()
            val sent = slot<Payload>()
            coEvery { transport.sendPayload("typing-peer", capture(sent)) } returns Result.success(Unit)

            assertTrue(sender.sendTypingStatus("typing-peer", true).isSuccess)
            // Exactly what the transport does: deviceId comes from payload.senderId.
            receiver.handleIncomingPayload(sent.captured.senderId, sent.captured)

            assertTrue("B must see A as typing", "self-id" in receiver.typingPeers.value)
            sender.close()
        }

    @Test
    fun `typing state expires when no TYPING_OFF arrives`() =
        runTest {
            val repo = newRepo(typingExpiryMs = 100L)
            val on =
                Payload(
                    senderId = "typing-peer",
                    type = Payload.PayloadType.SYSTEM_CONTROL,
                    data = "TYPING_ON".toByteArray(),
                )

            repo.handleIncomingPayload("typing-peer", on)
            assertTrue("typing-peer" in repo.typingPeers.value)

            // The expiry job runs on the repository's real IO scope, so poll
            // from a real dispatcher instead of virtual test time.
            withContext(kotlinx.coroutines.Dispatchers.Default) {
                withTimeout(2_000L) {
                    while ("typing-peer" in repo.typingPeers.value) kotlinx.coroutines.delay(10L)
                }
            }
            assertFalse("stale typing must expire", "typing-peer" in repo.typingPeers.value)
        }

    @Test
    fun `lost connection clears typing immediately`() =
        runTest {
            val repo = newRepo()
            repo.handleIncomingPayload(
                "typing-peer",
                Payload(
                    senderId = "typing-peer",
                    type = Payload.PayloadType.SYSTEM_CONTROL,
                    data = "TYPING_ON".toByteArray(),
                ),
            )
            assertTrue("typing-peer" in repo.typingPeers.value)

            events.emit(TransportEvent.DeviceLost("typing-peer", TransportType.LAN))

            withContext(kotlinx.coroutines.Dispatchers.Default) {
                withTimeout(2_000L) {
                    while ("typing-peer" in repo.typingPeers.value) kotlinx.coroutines.delay(10L)
                }
            }
            assertFalse("offline peer must not show typing", "typing-peer" in repo.typingPeers.value)
        }
}
