package com.p2p.meshify.core.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.data.local.entity.PendingMessageEntity
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.Payload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Real-Room coverage for the cancellation, per-transport timeout and
 * vanished-pending-row send paths of [ChatRepositoryImpl.sendTextPayload] and
 * [ChatRepositoryImpl.retryFailedMessage]. The production transaction runner,
 * TransportManager routing and DAOs all run for real; only transport I/O and
 * crypto/settings/notification boundaries are faked. Assertions read persisted
 * message and pending rows, so broken wiring cannot pass through relaxed mocks.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ChatRepositorySendCancellationRealRoomTest {
    /** Delegates every operation to Room; removes the row on one chosen getById call. */
    private class VanishingPendingMessageDao(
        private val delegate: PendingMessageDao,
        private val vanishOnCall: Int,
    ) : PendingMessageDao {
        private var getByIdCalls = 0

        override suspend fun getByRecipient(recipientId: String): List<PendingMessageEntity> =
            delegate.getByRecipient(recipientId)

        override suspend fun getById(id: String): PendingMessageEntity? {
            if (++getByIdCalls == vanishOnCall) delegate.deleteById(id)
            return delegate.getById(id)
        }

        override suspend fun insert(message: PendingMessageEntity) = delegate.insert(message)

        override suspend fun update(message: PendingMessageEntity) = delegate.update(message)

        override suspend fun delete(message: PendingMessageEntity) = delegate.delete(message)

        override suspend fun deleteByStatus(status: MessageStatus) = delegate.deleteByStatus(status)

        override suspend fun deleteById(id: String) = delegate.deleteById(id)

        override suspend fun deleteAll() = delegate.deleteAll()

        override suspend fun getAll(): List<PendingMessageEntity> = delegate.getAll()
    }

    private lateinit var context: Context
    private lateinit var db: MeshifyDatabase
    private lateinit var managerScope: TestScope
    private lateinit var repo: ChatRepositoryImpl
    private lateinit var first: FakeMeshTransport
    private lateinit var second: FakeMeshTransport

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MeshifyDatabase::class.java).allowMainThreadQueries().build()
        first = FakeMeshTransport("lan", setOf("peer-a"))
        second = FakeMeshTransport("ble", setOf("peer-a"))
        managerScope = TestScope(UnconfinedTestDispatcher())
        val settings = FakeSettingsRepository()
        val manager = TransportManager(context, settings, managerScope)
        manager.registerTransport("lan", first)
        manager.registerTransport("ble", second)
        repo = newRepo(db.pendingMessageDao(), manager)
    }

    private fun newRepo(
        pendingDao: PendingMessageDao,
        manager: TransportManager,
    ): ChatRepositoryImpl =
        ChatRepositoryImpl(
            context = context,
            database = db,
            chatDao = db.chatDao(),
            messageDao = db.messageDao(),
            pendingMessageDao = pendingDao,
            transportManager = manager,
            fileManager = FakeFileManager(),
            notificationHelper = strictNotificationHelper(),
            settingsRepository = FakeSettingsRepository(),
            messageCipher = FakeMessageCipher(),
        )

    @After
    fun tearDown() {
        repo.close()
        managerScope.cancel()
        db.close()
    }

    private suspend fun storedMessage(): MessageEntity = db.messageDao().getMessagesByChatId("peer-a").single()

    /**
     * Cancelling the caller while a transport is sending must propagate out of
     * the send: no remaining transport is tried, the row stays SENDING with its
     * staged pending entry intact for a later retry instead of being marked
     * FAILED or SENT.
     */
    @Test
    fun `sendMessage — cancellation during transport send propagates without trying other transports or marking FAILED`() =
        runTest {
            val cancellation = CancellationException("send cancelled")
            var attempts = 0
            val behavior: suspend (String, Payload) -> Result<Unit> = { _, _ ->
                if (attempts++ == 0) throw cancellation
                Result.success(Unit)
            }
            first.sendBehavior = behavior
            second.sendBehavior = behavior

            val thrown = runCatching { repo.sendMessage("peer-a", "Alice", "hello", null) }.exceptionOrNull()

            // Crossing withTimeout copies the throwable, so assert the type:
            // the fabricated instance is not preserved by identity.
            assertTrue("cancellation must reach the caller, was $thrown", thrown is CancellationException)
            assertEquals("only the cancelled transport may be attempted", 1, attempts)
            val stored = storedMessage()
            assertEquals(MessageStatus.SENDING, stored.status)
            val pending = db.pendingMessageDao().getById(stored.id)
            assertNotNull("the staged pending entry must stay for retry", pending)
            assertTrue(pending!!.encryptedPayload!!.contentEquals("cipher".toByteArray()))
        }

    /**
     * A per-transport timeout is a send failure for that transport, not a
     * caller cancellation: the next transport is still tried and its success
     * lands the row on SENT with the pending entry cleared.
     */
    @Test
    fun `sendMessage — transport timeout tries the next transport and succeeds`() =
        runTest {
            var slowAttempts = 0
            var fastAttempts = 0
            first.sendBehavior = { _, _ ->
                slowAttempts++
                // Longer than the send path's 30s per-transport timeout.
                delay(60_000L)
                Result.success(Unit)
            }
            second.sendBehavior = { _, _ ->
                fastAttempts++
                Result.success(Unit)
            }

            val result = repo.sendMessage("peer-a", "Alice", "hello", null)

            assertTrue(result.isSuccess)
            assertEquals("both transports must have been tried", 2, slowAttempts + fastAttempts)
            assertEquals("the timed-out transport must have been tried", 1, slowAttempts)
            assertEquals("the remaining transport must have delivered", 1, fastAttempts)
            val stored = storedMessage()
            assertEquals(MessageStatus.SENT, stored.status)
            assertNull(db.pendingMessageDao().getById(stored.id))
        }

    /**
     * The pending row vanishes after [ChatRepositoryImpl.retryFailedMessage]
     * confirmed it and after the single retry claimed the id: nothing was
     * sent, so the retry must fail and leave the row FAILED for the next
     * Retry tap instead of reporting a delivery.
     */
    @Test
    fun `retry failed message — pending row vanishing after claim fails and keeps FAILED`() =
        runTest {
            val messageId = "m-vanished"
            val pending =
                PendingMessageEntity(
                    id = messageId,
                    recipientId = "peer-a",
                    recipientName = "Alice",
                    content = "hello",
                    type = MessageType.TEXT,
                    encryptedPayload = "cipher".toByteArray(),
                )
            db.messageDao().insertMessage(
                MessageEntity(
                    id = messageId,
                    chatId = "peer-a",
                    senderId = "self-id",
                    text = "hello",
                    mediaPath = null,
                    type = MessageType.TEXT,
                    timestamp = 1L,
                    isFromMe = true,
                    status = MessageStatus.FAILED,
                ),
            )
            db.pendingMessageDao().insert(pending)
            val manager = TransportManager(context, FakeSettingsRepository(), managerScope)
            manager.registerTransport("lan", first)
            // Reads: retryFailedMessage existence check, pending pre-claim
            // read, then the row vanishes before the post-claim read.
            repo.close()
            repo = newRepo(VanishingPendingMessageDao(db.pendingMessageDao(), vanishOnCall = 3), manager)

            val result = repo.retryFailedMessage(messageId, "Alice")

            assertTrue("a vanished pending row must not report success", result.isFailure)
            assertTrue(
                "the failure is a missing queue entry, not a concurrent send",
                result.exceptionOrNull() !is MessageSendInProgressException,
            )
            assertTrue("nothing may be sent for a vanished row", first.sentPayloads.isEmpty())
            assertEquals(MessageStatus.FAILED, storedMessage().status)
            assertNull(db.pendingMessageDao().getById(messageId))

            // The in-flight claim must be released so the next Retry tap can deliver.
            db.pendingMessageDao().insert(pending)
            val retryAfterRowReturns = repo.retryFailedMessage(messageId, "Alice")
            assertTrue("a later retry must succeed, was $retryAfterRowReturns", retryAfterRowReturns.isSuccess)
            assertEquals(MessageStatus.SENT, storedMessage().status)
            assertNull(db.pendingMessageDao().getById(messageId))
            assertEquals(1, first.sentPayloads.size)
        }
}
