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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

/**
 * Real-Room proof for the vanished-pending-row and cancellation paths of
 * [PendingMessageRepository.retrySingleMessage]. Real DAOs, real
 * [TransportManager] routing and real production persistence run here; only
 * the transport I/O and crypto/settings/file boundaries are strict fakes.
 * Assertions read the persisted message and pending rows.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class PendingMessageRetryRealRoomTest {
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
    private lateinit var transport: FakeMeshTransport
    private lateinit var inFlightIds: MutableSet<String>
    private lateinit var repo: PendingMessageRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MeshifyDatabase::class.java).allowMainThreadQueries().build()
        managerScope = TestScope(UnconfinedTestDispatcher())
        transport = FakeMeshTransport("lan", setOf("peerA"))
        inFlightIds = ConcurrentHashMap.newKeySet()
        repo = newRepo(db.pendingMessageDao())
    }

    private fun newRepo(pendingDao: PendingMessageDao): PendingMessageRepository {
        val manager = TransportManager(context, FakeSettingsRepository(), managerScope)
        manager.registerTransport("lan", transport)
        return PendingMessageRepository(
            pendingMessageDao = pendingDao,
            messageDao = db.messageDao(),
            transportManager = manager,
            fileManager = FakeFileManager(),
            inFlightIds = inFlightIds,
        )
    }

    @After
    fun tearDown() {
        managerScope.cancel()
        db.close()
    }

    private suspend fun pendingAndMessage(
        id: String = "msg1",
        recipientId: String = "peerA",
    ): Pair<PendingMessageEntity, MessageEntity> {
        val pm =
            PendingMessageEntity(
                id = id,
                recipientId = recipientId,
                recipientName = "Bob",
                content = "hello",
                type = MessageType.TEXT,
                timestamp = 1_700_000_000_000L,
                status = MessageStatus.QUEUED,
                encryptedPayload = "CIPHERTEXT".toByteArray(),
            )
        val msg =
            MessageEntity(
                id = id,
                chatId = recipientId,
                senderId = "me",
                text = "hello",
                type = MessageType.TEXT,
                timestamp = 1_700_000_000_000L,
                isFromMe = true,
                status = MessageStatus.FAILED,
            )
        db.pendingMessageDao().insert(pm)
        db.messageDao().insertMessage(msg)
        return pm to msg
    }

    /**
     * The pending row can vanish between the pre-claim read and the claim
     * (another send delivered it and cleared the queue entry). This attempt
     * sent nothing, so it must report failure: success would clear the
     * caller's failed-message state and claim a delivery that never happened.
     */
    @Test
    fun retrySingleMessage_pendingRowVanishesAfterClaim_returnsFailureWithoutSending() =
        runTest {
            val (pm, _) = pendingAndMessage()
            repo = newRepo(VanishingPendingMessageDao(db.pendingMessageDao(), vanishOnCall = 2))

            val result = repo.retrySingleMessage(pm.id)

            assertTrue("a vanished pending row must not report success", result.isFailure)
            assertFalse(
                "the failure is a missing queue entry, not a concurrent send",
                result.exceptionOrNull() is MessageSendInProgressException,
            )
            assertTrue("nothing may be sent for a vanished row", transport.sentPayloads.isEmpty())
            assertTrue("the in-flight claim must be released", pm.id !in inFlightIds)
            assertEquals(MessageStatus.FAILED, db.messageDao().getMessageById(pm.id)!!.status)
            assertNull(db.pendingMessageDao().getById(pm.id))

            // A later Retry tap must not be blocked by a leaked in-flight claim.
            db.pendingMessageDao().insert(pm)
            val nextAttempt = repo.retrySingleMessage(pm.id)
            assertTrue("a later retry must succeed, was $nextAttempt", nextAttempt.isSuccess)
            assertEquals(MessageStatus.SENT, db.messageDao().getMessageById(pm.id)!!.status)
            assertNull(db.pendingMessageDao().getById(pm.id))
            assertEquals(1, transport.sentPayloads.size)
            assertArrayEquals("CIPHERTEXT".toByteArray(), transport.sentPayloads.single().data)
        }

    /**
     * Cancelling the caller during the transport send must propagate out of
     * the single retry instead of being returned as a send failure, and must
     * not mark the message FAILED or drop its pending row.
     */
    @Test
    fun retrySingleMessage_transportCancellation_propagatesWithoutMarkingFailed() =
        runTest {
            val cancellation = CancellationException("retry cancelled")
            transport.sendBehavior = { _, _ -> throw cancellation }
            val (pm, _) = pendingAndMessage()

            val thrown = runCatching { repo.retrySingleMessage(pm.id) }.exceptionOrNull()

            // Crossing withContext copies the throwable, so assert the type:
            // the fabricated instance is not preserved by identity.
            assertTrue("cancellation must reach the caller, was $thrown", thrown is CancellationException)
            assertEquals(1, transport.sentPayloads.size)
            assertEquals(MessageStatus.FAILED, db.messageDao().getMessageById(pm.id)!!.status)
            val pending = db.pendingMessageDao().getById(pm.id)
            assertNotNull("the queued entry must stay for a later retry", pending)
            assertEquals(MessageStatus.QUEUED, pending!!.status)
            assertTrue("the in-flight claim must be released", pm.id !in inFlightIds)
        }
}
