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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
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
 * Real-Room rollback proof for the two send transactions in
 * [ChatRepositoryImpl.sendTextPayload], which [ChatRepositorySendPathTest]
 * can only assert through call order because it injects a passthrough
 * transaction runner over mocked DAOs:
 *
 * - SENDING-plus-pending: the status update and the pending insert commit
 *   together or not at all.
 * - SENT-plus-delete: the status update and the pending delete commit
 *   together or not at all.
 *
 * The repository runs here against a real in-memory Room database with its
 * production transaction runner. Only the pending insert/delete is
 * sabotaged (through a delegating DAO wrapper); every other read and write
 * hits SQLite. Cancelling the insert or delete is what makes rollback
 * observable in the stored row: cancellation still reaches the caller and
 * the FAILED fallback write inside the transport loop never runs, so a
 * rolled-back SENDING update leaves the row at its pre-transaction status —
 * QUEUED, which the send path repairs to FAILED so the message stays
 * retryable — where an untransacted update would have left it SENDING.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ChatRepositorySendTransactionTest {
    /** Delegates to the real Room DAO; only the sabotaged operation fails. */
    private class FailingPendingMessageDao(
        private val delegate: PendingMessageDao,
    ) : PendingMessageDao {
        var insertFailure: Throwable? = null
        var deleteFailure: Throwable? = null
        val insertedIds = mutableListOf<String>()

        override suspend fun getByRecipient(recipientId: String): List<PendingMessageEntity> =
            delegate.getByRecipient(recipientId)

        override suspend fun getById(id: String): PendingMessageEntity? = delegate.getById(id)

        override suspend fun insert(message: PendingMessageEntity) {
            insertFailure?.let { throw it }
            delegate.insert(message)
            insertedIds += message.id
        }

        override suspend fun update(message: PendingMessageEntity) = delegate.update(message)

        override suspend fun delete(message: PendingMessageEntity) = delegate.delete(message)

        override suspend fun deleteByStatus(status: MessageStatus) = delegate.deleteByStatus(status)

        override suspend fun deleteById(id: String) {
            deleteFailure?.let { throw it }
            delegate.deleteById(id)
        }

        override suspend fun deleteAll() = delegate.deleteAll()

        override suspend fun getAll(): List<PendingMessageEntity> = delegate.getAll()
    }

    private lateinit var db: MeshifyDatabase
    private lateinit var pendingDao: FailingPendingMessageDao
    private lateinit var transport: FakeMeshTransport
    private lateinit var managerScope: TestScope
    private lateinit var repo: ChatRepositoryImpl

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db =
            Room
                .inMemoryDatabaseBuilder(context, MeshifyDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        pendingDao = FailingPendingMessageDao(db.pendingMessageDao())
        transport = FakeMeshTransport(onlinePeers = setOf("peer-a"))
        managerScope = TestScope(UnconfinedTestDispatcher())
        val transportManager = TransportManager(context, FakeSettingsRepository(), managerScope)
        transportManager.registerTransport("lan", transport)

        repo =
            ChatRepositoryImpl(
                context = context,
                database = db,
                chatDao = db.chatDao(),
                messageDao = db.messageDao(),
                pendingMessageDao = pendingDao,
                transportManager = transportManager,
                fileManager = FakeFileManager(),
                notificationHelper = strictNotificationHelper(),
                settingsRepository = FakeSettingsRepository(),
                messageCipher = FakeMessageCipher(),
                // No transactionRunner: the production default runs
                // database.withTransaction against the real database above.
            )
    }

    @After
    fun tearDown() {
        repo.close()
        managerScope.cancel()
        db.close()
    }

    private suspend fun storedMessage(): MessageEntity =
        db.messageDao().getMessagesByChatId("peer-a").single()

    /**
     * The pending insert fails with a regular error: the SENDING-plus-pending
     * transaction rolls back (no pending row survives, nothing reaches the
     * transport) and the send failure lands the row on FAILED instead of
     * leaving it stuck in SENDING.
     */
    @Test
    fun `pending insert failure rolls back and marks FAILED without sending`() =
        runTest {
            pendingDao.insertFailure = IllegalStateException("pending insert failed")

            val result = repo.sendMessage("peer-a", "Alice", "hello", null)

            assertTrue(result.isFailure)
            assertTrue(
                "the insert failure must surface to the caller",
                result.exceptionOrNull()?.message?.contains("pending insert failed") == true,
            )
            val stored = storedMessage()
            assertEquals(MessageStatus.FAILED, stored.status)
            assertNull(db.pendingMessageDao().getById(stored.id))
            assertTrue("nothing may reach the transport", transport.sentPayloads.isEmpty())
        }

    /**
     * Cancelling the pending insert rolls back the SENDING update in the
     * same transaction: cancellation propagates to the caller and the
     * rolled-back row, left with no pending entry, is marked FAILED so a
     * later Retry rebuilds the queue entry and delivers instead of
     * stranding an unretryable QUEUED row. Without the transaction wrapper
     * the SENDING update would have committed before the insert failed.
     */
    @Test
    fun `pending insert cancellation rolls back the SENDING update and leaves the message retryable`() =
        runTest {
            pendingDao.insertFailure = CancellationException("pending insert cancelled")

            val thrown = runCatching { repo.sendMessage("peer-a", "Alice", "hello", null) }.exceptionOrNull()

            assertTrue(
                "cancellation must propagate to the caller",
                thrown is CancellationException && thrown.message?.contains("pending insert cancelled") == true,
            )
            val stored = storedMessage()
            assertEquals(
                "the rolled-back row must be repaired to FAILED so Retry accepts it",
                MessageStatus.FAILED,
                stored.status,
            )
            assertNull(db.pendingMessageDao().getById(stored.id))
            assertTrue("nothing may reach the transport", transport.sentPayloads.isEmpty())

            // The rollback left no queue entry, so the retry path must
            // recreate it from the message row before delivering.
            pendingDao.insertFailure = null
            val retry = repo.retryFailedMessage(stored.id, "Alice")

            assertTrue("the cancelled send must stay retryable, was $retry", retry.isSuccess)
            assertEquals(
                "the retry must rebuild the pending row before sending",
                listOf(stored.id),
                pendingDao.insertedIds,
            )
            assertEquals("the retry must deliver the message", MessageStatus.SENT, storedMessage().status)
            assertNull(db.pendingMessageDao().getById(stored.id))
            assertEquals(1, transport.sentPayloads.size)
        }

    /**
     * Cancelling the pending delete on the success path rolls back the SENT
     * update in the same transaction: the row stays SENDING with its
     * pending entry intact for a later retry, instead of claiming SENT
     * while the queue entry survives.
     */
    @Test
    fun `pending delete cancellation rolls back the SENT update`() =
        runTest {
            pendingDao.deleteFailure = CancellationException("pending delete cancelled")

            val thrown = runCatching { repo.sendMessage("peer-a", "Alice", "hello", null) }.exceptionOrNull()

            assertTrue(
                "cancellation must propagate to the caller",
                thrown is CancellationException && thrown.message?.contains("pending delete cancelled") == true,
            )
            assertEquals(1, transport.sentPayloads.size)
            val stored = storedMessage()
            assertEquals(
                "the SENT update must roll back with the failed delete",
                MessageStatus.SENDING,
                stored.status,
            )
            assertNotNull(
                "the pending entry must survive the rolled-back delete",
                db.pendingMessageDao().getById(stored.id),
            )
        }
}
