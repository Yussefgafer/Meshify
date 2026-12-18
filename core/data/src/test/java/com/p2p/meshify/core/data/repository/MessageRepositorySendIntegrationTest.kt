package com.p2p.meshify.core.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.Payload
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
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Send-path integration with LAN and BLE registered on one TransportManager,
 * plus MULTI_PATH duplicate delivery through the merged event flow.
 *
 * MessageRepositoryTest covers the single-transport branches; this file covers
 * what only appears when both transports are registered together:
 *  - a peer online on both transports is reached exactly once (no double send);
 *  - a peer reachable only over BLE is routed to BLE while LAN stays silent;
 *  - a failing send produces one attempt, one FAILED status update and one queue row (the staging upsert then restores QUEUED — see MessageRepositoryMediaIntegrationTest);
 *  - the same payload.id arriving on LAN and BLE stores exactly one message row.
 *
 * A file send rides exactly ONE transport (MessageRepository.selectBestTransport
 * takes firstOrNull), unlike the text path in ChatRepositoryImpl which fans out to
 * every selected transport and succeeds on the first one that accepts. The single
 * send is asserted here as current behavior; making file sends fan out would
 * require updating these assertions.
 *
 * The send tests write through androidx.room.withTransaction, intercepted here
 * (mockkStatic of androidx.room.RoomDatabaseKt__RoomDatabase_androidKt in @Before);
 * the ingest test writes through an injected passthrough TransactionRunner. Either
 * way the real branching and DAO side effects execute without a live SQLite DB.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MessageRepositorySendIntegrationTest {
    private class FakeTransport(
        override val transportName: String,
        var sendResult: Result<Unit> = Result.success(Unit),
    ) : IMeshTransport {
        private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 64)
        override val events = _events.asSharedFlow()
        override val isAvailable = true
        override val capabilities: Set<TransportCapability> = emptySet()
        override val onlinePeers = MutableStateFlow<Set<String>>(emptySet())
        override val typingPeers = MutableStateFlow<Set<String>>(emptySet())
        override val runtimeActive = MutableStateFlow(false)
        val sentPayloads = mutableListOf<Pair<String, Payload>>()

        override suspend fun start() = Unit

        override suspend fun stop() = Unit

        override suspend fun startDiscovery() = Unit

        override suspend fun stopDiscovery() = Unit

        override suspend fun sendPayload(
            targetDeviceId: String,
            payload: Payload,
        ): Result<Unit> {
            sentPayloads += targetDeviceId to payload
            return sendResult
        }

        suspend fun emit(event: TransportEvent) {
            _events.emit(event)
        }
    }

    private class SendHarness(
        val repo: MessageRepository,
        val messageDao: MessageDao,
        val pendingDao: PendingMessageDao,
        val lan: FakeTransport,
        val ble: FakeTransport,
    )

    private class IngestHarness(
        val repo: ChatRepositoryImpl,
        val manager: TransportManager,
        val messageDao: MessageDao,
        val lan: FakeTransport,
        val ble: FakeTransport,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any(), any<String>()) } returns 0
        every { android.util.Log.e(any(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any(), any<String>()) } returns 0
        every { android.util.Log.i(any(), any<String>()) } returns 0
        // The public api stub androidx.room.RoomDatabaseKt has no bytecode in the
        // api jar; its body lives in the internal helper in the runtime jar.
        mockkStatic("androidx.room.RoomDatabaseKt__RoomDatabase_androidKt")
    }

    @After
    fun tearDown() {
        unmockkStatic(android.util.Log::class)
        unmockkStatic("androidx.room.RoomDatabaseKt__RoomDatabase_androidKt")
        Dispatchers.resetMain()
    }

    private fun newContext(): Context {
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        return context
    }

    private fun newSettings(): ISettingsRepository {
        val settings = mockk<ISettingsRepository>(relaxed = true)
        every { settings.notificationsEnabled } returns flowOf(false)
        every { settings.notificationSound } returns flowOf(false)
        every { settings.notificationVibrate } returns flowOf(false)
        coEvery { settings.getDeviceId() } returns "self-id"
        return settings
    }

    private fun newDatabase(): MeshifyDatabase {
        val database = mockk<MeshifyDatabase>(relaxed = true)
        // Run the caller's suspend block inline instead of opening a transaction.
        coEvery { database.withTransaction<Unit>(any()) } coAnswers {
            secondArg<suspend () -> Unit>().invoke()
        }
        return database
    }

    private fun newManager(
        scheduler: TestCoroutineScheduler,
        lan: FakeTransport,
        ble: FakeTransport,
    ): TransportManager {
        val manager =
            TransportManager(
                context = newContext(),
                settingsRepository = newSettings(),
                injectedManagerScope = TestScope(scheduler),
            )
        manager.registerTransport("lan", lan)
        manager.registerTransport("ble", ble)
        return manager
    }

    private fun setupSend(
        scheduler: TestCoroutineScheduler,
        lanOnline: Set<String>,
        bleOnline: Set<String>,
        lanResult: Result<Unit> = Result.success(Unit),
        bleResult: Result<Unit> = Result.success(Unit),
    ): SendHarness {
        val lan = FakeTransport("lan", lanResult)
        val ble = FakeTransport("ble", bleResult)
        lan.onlinePeers.value = lanOnline
        ble.onlinePeers.value = bleOnline

        val messageDao = mockk<MessageDao>(relaxed = true)
        val pendingDao = mockk<PendingMessageDao>(relaxed = true)
        val fileManager = mockk<IFileManager>(relaxed = true)
        // A non-null staged path makes queueForRetry upsert mediaPath onto the
        // message row, which is what the retry path reads to send real bytes.
        coEvery { fileManager.stageBytes(any(), any()) } returns "/tmp/staged.bin"
        val repo =
            MessageRepository(
                database = newDatabase(),
                messageDao = messageDao,
                chatDao = mockk<ChatDao>(relaxed = true),
                pendingMessageDao = pendingDao,
                transportManager = newManager(scheduler, lan, ble),
                fileManager = fileManager,
                settingsRepository = newSettings(),
            )
        return SendHarness(repo, messageDao, pendingDao, lan, ble)
    }

    private fun setupIngest(
        scheduler: TestCoroutineScheduler,
        messageCipher: com.p2p.meshify.core.crypto.MessageCipher? = null,
    ): IngestHarness {
        val lan = FakeTransport("lan")
        val ble = FakeTransport("ble")
        val messageDao = mockk<MessageDao>(relaxed = true)
        val manager = newManager(scheduler, lan, ble)
        val repo =
            ChatRepositoryImpl(
                context = newContext(),
                database = mockk<MeshifyDatabase>(relaxed = true),
                chatDao = mockk<ChatDao>(relaxed = true),
                messageDao = messageDao,
                pendingMessageDao = mockk<PendingMessageDao>(relaxed = true),
                transportManager = manager,
                fileManager = mockk<IFileManager>(relaxed = true),
                notificationHelper = mockk<NotificationHelper>(relaxed = true),
                settingsRepository = newSettings(),
                messageCipher = messageCipher,
                transactionRunner =
                    object : TransactionRunner {
                        override suspend fun <T> run(block: suspend () -> T): T = block()
                    },
            )
        return IngestHarness(repo, manager, messageDao, lan, ble)
    }

    private suspend fun sendFile(h: SendHarness): Result<Unit> =
        h.repo.sendFileMessage(
            peerId = "peerA",
            peerName = "Bob",
            fileBytes = "hello".toByteArray(),
            fileName = "x.bin",
            fileType = MessageType.FILE,
            replyToId = null,
        )

    /** Peer online on both transports: exactly one send, and it lands on a transport that carries the peer. */
    @Test
    fun sendFileMessage_peerOnlineOnBothTransports_sendsOnceAndMarksSent() =
        runTest(UnconfinedTestDispatcher()) {
            val h = setupSend(testScheduler, lanOnline = setOf("peerA"), bleOnline = setOf("peerA"))

            val result = sendFile(h)

            assertTrue("send must succeed", result.isSuccess)
            val allSends = h.lan.sentPayloads + h.ble.sentPayloads
            assertEquals("exactly one transport may carry the payload", 1, allSends.size)
            assertEquals("peerA", allSends.single().first)
            assertEquals(
                "hello".toByteArray().toList(),
                allSends
                    .single()
                    .second.data
                    .toList(),
            )
            coVerify(exactly = 1) { h.messageDao.updateMessageStatus(any(), MessageStatus.SENT) }
            coVerify(exactly = 0) { h.messageDao.updateMessageStatus(any(), MessageStatus.FAILED) }
            coVerify(exactly = 0) { h.pendingDao.insert(any()) }
        }

    /** The id on the wire is the id of the stored row, so ingestion can dedup by payload id. */
    @Test
    fun sendFileMessage_payloadIdMatchesStoredMessageRow() =
        runTest(UnconfinedTestDispatcher()) {
            val h = setupSend(testScheduler, lanOnline = setOf("peerA"), bleOnline = emptySet())

            val result = sendFile(h)

            assertTrue("send must succeed", result.isSuccess)
            val stored = slot<MessageEntity>()
            coVerify(exactly = 1) { h.messageDao.insertMessage(capture(stored)) }
            assertEquals(
                "payload must carry the stored message id",
                stored.captured.id,
                h.lan.sentPayloads
                    .single()
                    .second.id,
            )
            // The row is persisted first as QUEUED; SENT is reached through
            // updateMessageStatus, not through a second insert.
            assertEquals(MessageStatus.QUEUED, stored.captured.status)
            coVerify(exactly = 1) { h.messageDao.updateMessageStatus(stored.captured.id, MessageStatus.SENT) }
        }

    /** A peer reachable only over BLE is sent over BLE; the LAN transport must not see the payload. */
    @Test
    fun sendFileMessage_peerOnlineOnlyOnBle_routesToBleAndSkipsLan() =
        runTest(UnconfinedTestDispatcher()) {
            val h = setupSend(testScheduler, lanOnline = emptySet(), bleOnline = setOf("peerA"))

            val result = sendFile(h)

            assertTrue("send must succeed", result.isSuccess)
            assertEquals("LAN must not carry a peer it does not have", 0, h.lan.sentPayloads.size)
            assertEquals(1, h.ble.sentPayloads.size)
            assertEquals(
                "peerA",
                h.ble.sentPayloads
                    .single()
                    .first,
            )
            coVerify(exactly = 1) { h.messageDao.updateMessageStatus(any(), MessageStatus.SENT) }
            coVerify(exactly = 0) { h.pendingDao.insert(any()) }
        }

    /**
     * Both transports reject the payload: one attempt only (no silent fallback to
     * the second transport), status FAILED, and a single pending row for retry.
     * Both transports are configured to fail because selectBestTransport may pick
     * either one first.
     */
    @Test
    fun sendFileMessage_transportFails_attemptsOnce_marksFailedAndQueues() =
        runTest(UnconfinedTestDispatcher()) {
            val failure: Result<Unit> = Result.failure(Exception("nope"))
            val h =
                setupSend(
                    testScheduler,
                    lanOnline = setOf("peerA"),
                    bleOnline = setOf("peerA"),
                    lanResult = failure,
                    bleResult = failure,
                )

            val result = sendFile(h)

            assertTrue("transport failure must surface as error", result.isFailure)
            assertEquals(
                "exactly one send attempt regardless of which transport was chosen",
                1,
                h.lan.sentPayloads.size + h.ble.sentPayloads.size,
            )
            coVerify(exactly = 1) { h.messageDao.updateMessageStatus(any(), MessageStatus.FAILED) }
            coVerify(exactly = 0) { h.messageDao.updateMessageStatus(any(), MessageStatus.SENT) }
            coVerify(exactly = 1) { h.pendingDao.insert(any()) }
        }

    /** Peer offline on every registered transport: queued for retry without any wire traffic. */
    @Test
    fun sendFileMessage_peerOfflineOnAllTransports_queuesWithoutSending() =
        runTest(UnconfinedTestDispatcher()) {
            val h = setupSend(testScheduler, lanOnline = emptySet(), bleOnline = emptySet())

            val result = sendFile(h)

            assertTrue("offline send must succeed (queued)", result.isSuccess)
            assertEquals("no wire traffic while offline", 0, h.lan.sentPayloads.size + h.ble.sentPayloads.size)
            // First write persists the row as QUEUED, second upserts the staged
            // payload path so the retry path can send real bytes.
            val stored = mutableListOf<MessageEntity>()
            coVerify(exactly = 2) { h.messageDao.insertMessage(capture(stored)) }
            assertEquals(MessageStatus.QUEUED, stored[0].status)
            assertEquals("/tmp/staged.bin", stored[1].mediaPath)
            coVerify(exactly = 1) { h.pendingDao.insert(any()) }
            coVerify(exactly = 0) { h.messageDao.updateMessageStatus(any(), MessageStatus.FAILED) }
        }

    /**
     * MULTI_PATH: the same payload.id delivered once per transport travels the
     * merged flow into handleIncomingPayload and stores exactly one row.
     */
    @Test
    fun multiPath_duplicatePayloadOverLanAndBle_storesOneMessage() =
        runTest {
            val envelope = serializeEnvelope("peer-a", "self-id", "hello over mesh", 1_700_000_000_000L)
            val cipher = mockk<com.p2p.meshify.core.crypto.MessageCipher>(relaxed = true)
            every { cipher.decrypt(envelope, "peer-a", "self-id", "multi-path-1") } returns envelope
            val h = setupIngest(testScheduler, cipher)
            var forwarded = 0
            val forwarder =
                h.manager
                    .getAllEventsFlow()
                    .onEach { event ->
                        if (event is TransportEvent.PayloadReceived) {
                            forwarded++
                            h.repo.handleIncomingPayload(event.deviceId, event.payload)
                        }
                    }.launchIn(this)

            runCurrent()
            val payload =
                Payload(
                    id = "multi-path-1",
                    senderId = "peer-a",
                    type = Payload.PayloadType.TEXT,
                    data = envelope,
                )
            h.lan.emit(TransportEvent.PayloadReceived("peer-a", payload))
            h.ble.emit(TransportEvent.PayloadReceived("peer-a", payload))
            advanceUntilIdle()

            assertEquals("both transports' deliveries must reach the repository", 2, forwarded)
            // Assert the row identity too: a decode failure would insert a
            // processing_failed_<uuid> placeholder instead, and dedup would still
            // leave exactly one insert, hiding the broken wire format.
            val stored = slot<MessageEntity>()
            coVerify(exactly = 1) { h.messageDao.insertMessage(capture(stored)) }
            assertEquals("multi-path-1", stored.captured.id)
            assertEquals("hello over mesh", stored.captured.text)
            forwarder.cancel()
            h.repo.close()
        }

    /** Wire-valid TEXT envelope: [short senderLen][sender][short recLen][recipient][int textLen][text][long ts][short typeLen][type]. */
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
}
