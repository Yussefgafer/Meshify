package com.p2p.meshify.core.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.domain.model.AppConstants
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

/**
 * Media send-path integration for MessageRepository.sendFileWithProgress — the
 * streaming reader behind ChatRepositoryImpl.sendFileWithProgress.
 *
 * Wire coverage for the three media types (type/mediaType/fileName/bytes for
 * IMAGE, VIDEO and FILE) lives in EncryptedMessageFlowIntegrationTest;
 * payload metadata in MessageRepositoryTest and cross-transport routing of
 * sendFileMessage in MessageRepositorySendIntegrationTest. What is unique here:
 *  - the sender's own copy: fileManager.saveMedia receives the exact file name
 *    and exact bytes, and the row is re-inserted with that mediaPath;
 *  - the status call order SENDING -> SENT on success;
 *  - the offline and transport-rejection branches stage recoverable data for
 *    the retry queue: offline stages the source file, transport rejection
 *    stages the bytes already read. No compression step exists anywhere in
 *    this path — nothing in production code calls ImageCompressor;
 *  - progress reaches the caller's callback while reading, not just at the end;
 *  - an oversized file fails before anything is persisted;
 *  - a read failure after validation leaves the row QUEUED with no status
 *    update and no retry entry.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MessageRepositoryMediaIntegrationTest {
    @get:Rule
    val tmp = TemporaryFolder()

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
    }

    private class MediaHarness(
        val repo: MessageRepository,
        val messageDao: MessageDao,
        val chatDao: ChatDao,
        val pendingDao: PendingMessageDao,
        val fileManager: IFileManager,
        val lan: FakeTransport,
    )

    @Before
    fun setUp() {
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

    private fun setupMedia(
        scheduler: TestCoroutineScheduler,
        onlinePeers: Set<String>,
        sendResult: Result<Unit> = Result.success(Unit),
    ): MediaHarness {
        val lan = FakeTransport("lan", sendResult)
        lan.onlinePeers.value = onlinePeers

        val messageDao = mockk<MessageDao>(relaxed = true)
        val chatDao = mockk<ChatDao>(relaxed = true)
        val pendingDao = mockk<PendingMessageDao>(relaxed = true)
        val fileManager = mockk<IFileManager>(relaxed = true)
        // Non-null staging paths make queueForRetry upsert mediaPath onto the
        // message row, which is what the retry path reads to send real bytes.
        coEvery { fileManager.saveMedia(any(), any()) } returns "/media/sent_local.bin"
        coEvery { fileManager.stageFile(any(), any()) } returns "/staging/staged.bin"
        coEvery { fileManager.stageBytes(any(), any()) } returns "/staging/staged.bin"

        val manager =
            TransportManager(
                context = newContext(),
                settingsRepository = newSettings(),
                injectedManagerScope = TestScope(scheduler),
            )
        manager.registerTransport("lan", lan)

        val repo =
            MessageRepository(
                database = newDatabase(),
                messageDao = messageDao,
                chatDao = chatDao,
                pendingMessageDao = pendingDao,
                transportManager = manager,
                fileManager = fileManager,
                settingsRepository = newSettings(),
            )
        return MediaHarness(repo, messageDao, chatDao, pendingDao, fileManager, lan)
    }

    private fun newFile(
        name: String,
        bytes: ByteArray,
    ): File = tmp.newFile(name).apply { writeBytes(bytes) }

    /**
     * Success path: the bytes read from disk are the bytes on the wire and the
     * bytes saved for the sender's own copy, the row moves SENDING -> SENT, and
     * nothing is queued.
     */
    @Test
    fun sendFileWithProgress_fileSuccess_sendsExactBytesAndSavesLocalCopy() =
        runTest {
            val bytes = ByteArray(64) { (it * 3).toByte() }
            val file = newFile("report.pdf", bytes)
            val h = setupMedia(testScheduler, onlinePeers = setOf("peerA"))

            val result =
                h.repo.sendFileWithProgress(
                    messageId = "msg-file-1",
                    peerId = "peerA",
                    peerName = "Bob",
                    file = file,
                    fileType = MessageType.FILE,
                    caption = "",
                    replyToId = null,
                )

            assertTrue("online send must succeed", result.isSuccess)
            val payload =
                h.lan.sentPayloads
                    .single()
                    .second
            assertEquals("msg-file-1", payload.id)
            assertEquals("self-id", payload.senderId)
            assertEquals(Payload.PayloadType.FILE, payload.type)
            assertEquals("FILE", payload.mediaType)
            assertEquals("report.pdf", payload.fileName)
            assertTrue("wire bytes must equal the file contents", payload.data.contentEquals(bytes))

            coVerifyOrder {
                h.messageDao.updateMessageStatus("msg-file-1", MessageStatus.SENDING)
                h.messageDao.updateMessageStatus("msg-file-1", MessageStatus.SENT)
            }

            // The sender keeps a local copy: exact name and exact bytes.
            coVerify { h.fileManager.saveMedia(eq("sent_msg-file-1.pdf"), match { it.contentEquals(bytes) }) }
            coVerify {
                h.messageDao.insertMessage(
                    match { it.mediaPath == "/media/sent_local.bin" && it.status == MessageStatus.SENT },
                )
            }

            coVerify {
                h.chatDao.insertChat(
                    match { it.peerId == "peerA" && it.peerName == "Bob" && it.lastMessage == "[File: report.pdf]" },
                )
            }
            coVerify(exactly = 0) { h.pendingDao.insert(any()) }
        }

    /**
     * Transport rejection after a full read: FAILED is written, then
     * queueForRetry stages the bytes and upserts the row from the in-memory
     * entity whose status is still QUEUED — insertMessage is REPLACE
     * (Daos.kt:83), so the final row status is QUEUED rather than FAILED and
     * the pending row is what makes the message retryable. No local copy is
     * written for a message that never went out.
     */
    @Test
    fun sendFileWithProgress_transportFails_stagesExactBytesAndQueues() =
        runTest {
            val bytes = ByteArray(48) { (it * 7).toByte() }
            val file = newFile("report.pdf", bytes)
            val h =
                setupMedia(
                    testScheduler,
                    onlinePeers = setOf("peerA"),
                    sendResult = Result.failure(Exception("peer unreachable")),
                )

            val result =
                h.repo.sendFileWithProgress(
                    messageId = "msg-file-fail",
                    peerId = "peerA",
                    peerName = "Bob",
                    file = file,
                    fileType = MessageType.FILE,
                    caption = "",
                    replyToId = null,
                )

            assertTrue("rejected send must surface as an error", result.isFailure)
            coVerifyOrder {
                h.messageDao.updateMessageStatus("msg-file-fail", MessageStatus.SENDING)
                h.messageDao.updateMessageStatus("msg-file-fail", MessageStatus.FAILED)
            }
            coVerify(exactly = 0) { h.messageDao.updateMessageStatus("msg-file-fail", MessageStatus.SENT) }

            // The read bytes are persisted under "<messageId>.<extension>" so
            // PendingMessageRepository sends real data instead of an empty payload.
            coVerify { h.fileManager.stageBytes(eq("msg-file-fail.pdf"), match { it.contentEquals(bytes) }) }
            // REPLACE upsert (Daos.kt:83): carries mediaPath and restores
            // QUEUED — the FAILED write above is not the row's final state.
            coVerify {
                h.messageDao.insertMessage(
                    match { it.mediaPath == "/staging/staged.bin" && it.status == MessageStatus.QUEUED },
                )
            }
            coVerify {
                h.pendingDao.insert(
                    match {
                        it.id == "msg-file-fail" &&
                            it.recipientId == "peerA" &&
                            it.recipientName == "Bob" &&
                            it.type == MessageType.FILE &&
                            it.content == "[File: report.pdf]"
                    },
                )
            }
            coVerify(exactly = 0) { h.fileManager.saveMedia(any(), any()) }
        }

    /**
     * Peer offline: the source file itself is staged (not its bytes — the file
     * is still on disk), a queue row is written, and the message stays QUEUED
     * with no status churn and no wire traffic. The caller sees success because
     * "queued for later" is the expected outcome, not an error.
     */
    @Test
    fun sendFileWithProgress_peerOffline_stagesSourceFileAndQueuesWithoutSending() =
        runTest {
            val bytes = ByteArray(16) { it.toByte() }
            val file = newFile("holiday.jpg", bytes)
            val h = setupMedia(testScheduler, onlinePeers = emptySet())

            val result =
                h.repo.sendFileWithProgress(
                    messageId = "msg-offline-1",
                    peerId = "peerA",
                    peerName = "Bob",
                    file = file,
                    fileType = MessageType.IMAGE,
                    caption = "",
                    replyToId = null,
                )

            assertTrue("an offline send queues and reports success", result.isSuccess)
            assertTrue("nothing may go on the wire while offline", h.lan.sentPayloads.isEmpty())

            coVerify { h.fileManager.stageFile(eq("msg-offline-1.jpg"), eq(file)) }
            coVerify {
                h.pendingDao.insert(
                    match {
                        it.id == "msg-offline-1" &&
                            it.recipientId == "peerA" &&
                            it.type == MessageType.IMAGE
                    },
                )
            }
            // The staging upsert re-inserts the row with mediaPath while
            // keeping the QUEUED status it was created with.
            coVerify {
                h.messageDao.insertMessage(
                    match {
                        it.id == "msg-offline-1" &&
                            it.mediaPath == "/staging/staged.bin" &&
                            it.status == MessageStatus.QUEUED
                    },
                )
            }
            // No transport was attempted, so the row never leaves QUEUED.
            coVerify(exactly = 0) { h.messageDao.updateMessageStatus(any(), any()) }
            coVerify(exactly = 0) { h.fileManager.saveMedia(any(), any()) }
        }

    /**
     * Progress is wired end to end: ProgressFileReader emits while reading
     * (intermediate values from chunk boundaries, 32KB buffer) and the final
     * guaranteed 100 reaches the caller's callback. A single trailing 100 with
     * no earlier value would mean the callback is only invoked after the read.
     */
    @Test
    fun sendFileWithProgress_reportsProgressWhileReading() =
        runTest {
            val bytes = ByteArray(100_000) { (it % 251).toByte() }
            val file = newFile("archive.bin", bytes)
            val h = setupMedia(testScheduler, onlinePeers = setOf("peerA"))
            val progresses = mutableListOf<Int>()

            val result =
                h.repo.sendFileWithProgress(
                    messageId = "msg-progress-1",
                    peerId = "peerA",
                    peerName = "Bob",
                    file = file,
                    fileType = MessageType.FILE,
                    caption = "",
                    replyToId = null,
                    progressCallback = { progresses += it },
                )

            assertTrue("send must succeed", result.isSuccess)
            assertTrue("expected at least one intermediate step plus the final 100", progresses.size >= 2)
            assertTrue("progress must never decrease", progresses.zipWithNext().all { (a, b) -> a <= b })
            assertTrue("must report progress below 100 while reading", progresses.any { it < 100 })
            assertEquals("must end at 100", 100, progresses.last())
        }

    /**
     * Oversized files fail the size check before the chat/message transaction,
     * so a rejected upload leaves no orphan row behind to render as a phantom
     * message.
     */
    @Test
    fun sendFileWithProgress_tooLargeFile_failsBeforePersistingAnything() =
        runTest {
            val file =
                tmp.newFile("huge.bin").apply {
                    // Sparse: claims the size without allocating disk blocks.
                    RandomAccessFile(this, "rw").use { it.setLength(AppConstants.MAX_FILE_SIZE_BYTES + 1) }
                }
            val h = setupMedia(testScheduler, onlinePeers = setOf("peerA"))

            val result =
                h.repo.sendFileWithProgress(
                    messageId = "msg-huge-1",
                    peerId = "peerA",
                    peerName = "Bob",
                    file = file,
                    fileType = MessageType.FILE,
                    caption = "",
                    replyToId = null,
                )

            assertTrue("oversized file must be rejected", result.isFailure)
            assertTrue(
                "rejection reason must mention the size limit",
                result
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains("too large"),
            )
            coVerify(exactly = 0) { h.messageDao.insertMessage(any()) }
            coVerify(exactly = 0) { h.chatDao.insertChat(any()) }
            coVerify(exactly = 0) { h.pendingDao.insert(any()) }
            assertTrue(h.lan.sentPayloads.isEmpty())
        }

    /**
     * A read failure after the exists()/size validation — a path that passes
     * both checks but cannot be opened — returns failure while the row keeps
     * the QUEUED status from the initial insert: the catch at
     * MessageRepository.kt:280 writes no status and queues no retry entry, so
     * nothing ever re-attempts this message.
     */
    @Test
    fun sendFileWithProgress_readFailureAfterValidation_leavesQueuedRowWithoutRetry() =
        runTest {
            // File.exists()/length() are non-final: validation sees a readable
            // 1KB file while FileInputStream meets the real path, which does
            // not exist inside this test's fresh folder, and fails to open it.
            val file =
                object : File(tmp.root, "meshify_missing.bin") {
                    override fun exists(): Boolean = true

                    override fun length(): Long = 1024L
                }
            val h = setupMedia(testScheduler, onlinePeers = setOf("peerA"))

            val result =
                h.repo.sendFileWithProgress(
                    messageId = "msg-readfail-1",
                    peerId = "peerA",
                    peerName = "Bob",
                    file = file,
                    fileType = MessageType.FILE,
                    caption = "",
                    replyToId = null,
                )

            assertTrue("read failure must surface as an error", result.isFailure)
            // Only the initial QUEUED insert happened: no status transition,
            // no retry entry, nothing on the wire.
            coVerify(exactly = 1) { h.messageDao.insertMessage(any()) }
            coVerify(exactly = 0) { h.messageDao.updateMessageStatus(any(), any()) }
            coVerify(exactly = 0) { h.pendingDao.insert(any()) }
            assertTrue(h.lan.sentPayloads.isEmpty())
        }
}
