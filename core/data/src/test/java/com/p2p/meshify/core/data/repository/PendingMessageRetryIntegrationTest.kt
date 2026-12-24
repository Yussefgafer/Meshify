package com.p2p.meshify.core.data.repository

import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.data.local.entity.PendingMessageEntity
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Retry integration across a transport-state change: the queue entry exists,
 * the first attempt is rejected by the transport, and a later attempt succeeds
 * once the transport recovers. PendingMessageRepositoryTest covers each static
 * branch (send success, send rejection, missing rows); this file covers the
 * transition between them, which is what a peer coming back online looks like.
 *
 * The recovery path runs through retrySingleMessage (maxAttempts = 1, so no
 * backoff wait), the same entry point ChatRepositoryImpl uses for the manual
 * Retry action. The still-offline path runs through retryPendingMessages with
 * no transport registered: give-up must keep the queued row so the next
 * handshake's auto-retry can still deliver it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PendingMessageRetryIntegrationTest {
    @Before
    fun mockAndroidLog() {
        // Logger.e/w delegate to android.util.Log, which is not mocked on a
        // plain JVM and throws "not mocked" on the first failure path.
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any(), any<String>()) } returns 0
        every { android.util.Log.e(any(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any(), any<String>()) } returns 0
        every { android.util.Log.i(any(), any<String>()) } returns 0
    }

    @After
    fun unmockAndroidLog() {
        unmockkStatic(android.util.Log::class)
    }

    private class FakeTransport(
        override val transportName: String,
        override val isAvailable: Boolean = true,
        override val capabilities: Set<TransportCapability> = emptySet(),
        var sendResult: Result<Unit> = Result.success(Unit),
    ) : IMeshTransport {
        val eventsFlow = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 64)
        private val _online = MutableStateFlow<Set<String>>(emptySet())
        private val _typing = MutableStateFlow<Set<String>>(emptySet())
        private val _runtime = MutableStateFlow(false)
        override val events = eventsFlow
        override val onlinePeers = _online
        override val typingPeers = _typing
        override val runtimeActive = _runtime
        val sentPayloads = mutableListOf<Payload>()

        override suspend fun start() {}

        override suspend fun stop() {}

        override suspend fun startDiscovery() {}

        override suspend fun stopDiscovery() {}

        override suspend fun sendPayload(
            targetDeviceId: String,
            payload: Payload,
        ): Result<Unit> {
            sentPayloads += payload
            return sendResult
        }
    }

    private class TestSetup(
        val repo: PendingMessageRepository,
        val pendingDao: PendingMessageDao,
        val messageDao: MessageDao,
    )

    private fun setup(
        scheduler: TestCoroutineScheduler,
        transport: FakeTransport?,
        pendingList: List<PendingMessageEntity> = emptyList(),
        messagesById: Map<String, MessageEntity> = emptyMap(),
    ): TestSetup {
        // Model the pending table as a mutable queue so deleteById really
        // removes the row that refreshPendingState() reads back — a static
        // list would keep pendingCount stale after a successful delivery.
        val queue = pendingList.toMutableList()

        val pendingDao = mockk<PendingMessageDao>(relaxed = true)
        coEvery { pendingDao.getAll() } answers { queue.toList() }
        coEvery { pendingDao.getByRecipient(any()) } answers {
            val recipientId = firstArg<String>()
            queue.filter { it.recipientId == recipientId }
        }
        coEvery { pendingDao.getById(any()) } answers { queue.firstOrNull { it.id == firstArg<String>() } }
        coEvery { pendingDao.deleteById(any()) } answers {
            val id = firstArg<String>()
            queue.removeAll { it.id == id }
        }

        val messageDao = mockk<MessageDao>(relaxed = true)
        coEvery { messageDao.getMessagesByIds(any()) } answers {
            firstArg<List<String>>().mapNotNull(messagesById::get)
        }
        coEvery { messageDao.getMessageById(any()) } answers { messagesById[firstArg()] }
        coEvery { messageDao.updateMessageStatus(any(), any()) } returns Unit

        val settings = mockk<ISettingsRepository>(relaxed = true)
        val manager =
            TransportManager(
                context = mockk(relaxed = true),
                settingsRepository = settings,
                injectedManagerScope = TestScope(scheduler),
            )
        if (transport != null) {
            manager.registerTransport("lan", transport)
        }

        val repo =
            PendingMessageRepository(
                pendingMessageDao = pendingDao,
                messageDao = messageDao,
                transportManager = manager,
                fileManager = mockk<IFileManager>(relaxed = true),
                // Queued TEXT rows carry no stored ciphertext in these tests, so
                // the retry must encrypt here: the transport tests then exercise
                // the real encrypted payload path instead of a plaintext envelope.
                textReencryptor = { _, _, _, _ -> "CIPHERTEXT".toByteArray() },
            )
        return TestSetup(repo, pendingDao, messageDao)
    }

    private fun textPending(): Pair<PendingMessageEntity, MessageEntity> {
        val pm =
            PendingMessageEntity(
                id = "msg1",
                recipientId = "peerA",
                recipientName = "Bob",
                content = "hello",
                type = MessageType.TEXT,
                timestamp = 1_700_000_000_000L,
                status = MessageStatus.QUEUED,
            )
        val msg =
            MessageEntity(
                id = "msg1",
                chatId = "peerA",
                senderId = "me",
                text = "hello",
                type = MessageType.TEXT,
                timestamp = 1_700_000_000_000L,
                isFromMe = true,
                status = MessageStatus.FAILED,
            )
        return pm to msg
    }

    /**
     * The transport rejects the first attempt and accepts the next one — the
     * shape of a peer that was unreachable when the message was queued and came
     * back before the user tapped Retry. The queue entry must survive the
     * failed attempt and be cleared only by the successful one.
     */
    @Test
    fun retrySingleMessage_transportRecoversAfterFailure_deliversAndClearsQueue() =
        runTest {
            val lan = FakeTransport("lan", sendResult = Result.failure(Exception("peer unreachable")))
            val (pm, msg) = textPending()
            val s = setup(testScheduler, lan, pendingList = listOf(pm), messagesById = mapOf(msg.id to msg))

            val firstAttempt = s.repo.retrySingleMessage("msg1")

            assertTrue("the rejected attempt must surface as an error", firstAttempt.isFailure)
            assertEquals(1, lan.sentPayloads.size)
            // A rejected attempt keeps everything needed for the next try: the
            // queue entry, the FAILED row and the staged media. The FAILED
            // status itself is written by ChatRepositoryImpl.retryFailedMessage,
            // not by PendingMessageRepository (cleanupOnGiveUp = false here).
            coVerify(exactly = 0) { s.pendingDao.deleteById("msg1") }
            coVerify(exactly = 0) { s.messageDao.updateMessageStatus("msg1", MessageStatus.FAILED) }
            coVerify(exactly = 0) { s.messageDao.updateMessageStatus("msg1", MessageStatus.SENT) }
            assertEquals(1, s.repo.pendingCount.value)

            lan.sendResult = Result.success(Unit)
            val secondAttempt = s.repo.retrySingleMessage("msg1")

            assertTrue("the recovered attempt must succeed", secondAttempt.isSuccess)
            assertEquals(2, lan.sentPayloads.size)
            assertEquals(Payload.PayloadType.TEXT, lan.sentPayloads.last().type)
            // The wire payload is the re-encrypted ciphertext, never the text.
            assertArrayEquals("CIPHERTEXT".toByteArray(), lan.sentPayloads.last().data)
            coVerify(exactly = 1) { s.messageDao.updateMessageStatus("msg1", MessageStatus.SENT) }
            coVerify(exactly = 0) { s.messageDao.updateMessageStatus("msg1", MessageStatus.FAILED) }
            coVerify(exactly = 1) { s.pendingDao.deleteById("msg1") }
            assertEquals(0, s.repo.pendingCount.value)
        }

    /**
     * A queued reply keeps the quoted id across the retry: the stored row
     * carries replyToId, so the redelivered payload renders the quote on the
     * recipient exactly like the first attempt would have.
     */
    @Test
    fun retrySingleMessage_replyQueued_redeliversWithReplyMetadata() =
        runTest {
            val lan = FakeTransport("lan", sendResult = Result.success(Unit))
            val (pm, msg) = textPending()
            val replyMsg = msg.copy(replyToId = "orig-3")
            val s =
                setup(
                    testScheduler,
                    lan,
                    pendingList = listOf(pm),
                    messagesById = mapOf(replyMsg.id to replyMsg),
                )

            val result = s.repo.retrySingleMessage("msg1")

            assertTrue(result.isSuccess)
            val wire = lan.sentPayloads.single()
            assertEquals("orig-3", wire.replyToId)
        }

    /**
     * No transport can carry the peer: the batch gives up, the row lands on
     * FAILED, and the queue entry stays so the next handshake's auto-retry can
     * still deliver it. The give-up path waits out the real exponential backoff
     * (5 attempts, 1s base, ±25% jitter — roughly 12 to 19 seconds wall clock
     * against runTest's 60s watchdog), which is why this test is slower than
     * the others; raising PENDING_RETRY_MAX_ATTEMPTS or
     * PENDING_RETRY_BASE_DELAY_MS in AppConfig would push it toward that ceiling.
     */
    @Test
    fun retryPendingMessages_noTransport_givesUpKeepsQueueAndMarksFailed() =
        runTest {
            val (pm, msg) = textPending()
            val s = setup(testScheduler, transport = null, pendingList = listOf(pm), messagesById = mapOf(msg.id to msg))

            val result = s.repo.retryPendingMessages("peerA")

            assertTrue("the batch must report failure", result.isFailure)
            coVerify(exactly = 1) { s.messageDao.updateMessageStatus("msg1", MessageStatus.FAILED) }
            coVerify(exactly = 0) { s.messageDao.updateMessageStatus("msg1", MessageStatus.SENT) }
            // The queue entry is deliberately NOT dropped: a later handshake
            // re-runs this batch once the peer reappears.
            coVerify(exactly = 0) { s.pendingDao.deleteById("msg1") }
            assertEquals("the queued message must still be visible to the UI", 1, s.repo.pendingCount.value)
        }
}
