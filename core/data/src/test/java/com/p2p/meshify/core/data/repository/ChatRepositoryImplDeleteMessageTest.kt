package com.p2p.meshify.core.data.repository

import android.content.Context
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.model.DeleteType
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Tests for [ChatRepositoryImpl.deleteMessage]'s media cleanup (FM-01):
 * a reversible DELETE_FOR_ME hides the row but keeps its media file until
 * commitDeletedMedia runs after the undo window; DELETE_FOR_EVERYONE removes it
 * immediately. In both cases the file survives while another visible row still
 * references it (album rows legitimately share one stored file).
 *
 * Harness mirrors [ChatRepositoryImplTest]: mockk DAOs, an inline
 * TransactionRunner, and a static-mocked android.util.Log.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryImplDeleteMessageTest {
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
        every { transportManager.getAllEventsFlow() } returns MutableSharedFlow()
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

    private fun newRepo(windowMs: Long = 0L): ChatRepositoryImpl =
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
            messageCipher = null,
            transactionRunner =
                object : TransactionRunner {
                    override suspend fun <T> run(block: suspend () -> T): T = block()
                },
            // Zero window: tests wait for the file to disappear instead of sleeping 15s.
            deleteUndoWindowMs = windowMs,
        ).also { repoUnderTest = it }

    private suspend fun waitForFileGone(file: File) {
        withTimeout(2_000) {
            while (file.exists()) delay(10)
        }
    }

    @Test
    fun `delete for me keeps media while undo is pending`() =
        runTest {
            val repo = newRepo(windowMs = 60_000L)
            val media = File.createTempFile("media", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            try {
                coEvery { messageDao.getMessageById("m-1") } returns mediaMessage("m-1", media.absolutePath)

                assertTrue(repo.deleteMessage("m-1", DeleteType.DELETE_FOR_ME).isSuccess)
                assertTrue("media must survive while undo is still possible", media.exists())
            } finally {
                media.delete()
            }
        }

    @Test
    fun `delete for me removes media when the undo window closes`() =
        runTest {
            val repo = newRepo()
            val media = File.createTempFile("media", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            try {
                coEvery { messageDao.getMessageById("m-1") } returns
                    mediaMessage("m-1", media.absolutePath).copy(isDeletedForMe = true)
                coEvery { messageDao.countByMediaPath(media.absolutePath) } returns 0

                assertTrue(repo.deleteMessage("m-1", DeleteType.DELETE_FOR_ME).isSuccess)
                waitForFileGone(media)

                assertFalse("media must be gone after the undo window", media.exists())
            } finally {
                media.delete()
            }
        }

    @Test
    fun `undo cancels the pending media cleanup`() =
        runTest {
            val repo = newRepo(windowMs = 300L)
            val media = File.createTempFile("media", ".jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            try {
                coEvery { messageDao.getMessageById("m-5") } returns mediaMessage("m-5", media.absolutePath)
                coEvery { messageDao.restoreForMe(any()) } returns 1
                // After restore the row is visible again.
                coEvery { messageDao.getMessagesByIds(any()) } returns listOf(mediaMessage("m-5", media.absolutePath))

                assertTrue(repo.deleteMessage("m-5", DeleteType.DELETE_FOR_ME).isSuccess)
                val restored = repo.restoreMessages(setOf("m-5"))
                assertTrue(restored.isSuccess)
                assertEquals(1, restored.getOrNull())

                delay(600)
                assertTrue("restored message must keep its media", media.exists())
            } finally {
                media.delete()
            }
        }

    @Test
    fun `pending undo protects a shared file from delete for everyone`() =
        runTest {
            val repo = newRepo(windowMs = 60_000L)
            val shared = File.createTempFile("shared", ".jpg").apply { writeBytes(byteArrayOf(7, 8)) }
            try {
                coEvery { messageDao.getMessageById("m-a") } returns mediaMessage("m-a", shared.absolutePath)
                coEvery { messageDao.getMessageById("m-b") } returns mediaMessage("m-b", shared.absolutePath)
                coEvery { messageDao.countByMediaPath(shared.absolutePath) } returns 0

                assertTrue(repo.deleteMessage("m-a", DeleteType.DELETE_FOR_ME).isSuccess)
                assertTrue(repo.deleteMessage("m-b", DeleteType.DELETE_FOR_EVERYONE).isSuccess)

                assertTrue("shared file must survive while the first delete is undoable", shared.exists())
            } finally {
                shared.delete()
            }
        }

    @Test
    fun `restoreMessages — unknown ids return success with zero restored`() =
        runTest {
            val repo = newRepo()
            coEvery { messageDao.restoreForMe(any()) } returns 0
            coEvery { messageDao.getMessagesByIds(any()) } returns emptyList()

            val result = repo.restoreMessages(setOf("missing"))

            assertTrue(result.isSuccess)
            assertEquals(0, result.getOrNull())
        }

    @Test
    fun `deleteMessage — delete for everyone removes the media file when nothing else references it`() =
        runTest {
            val repo = newRepo()
            val media = File.createTempFile("media", ".mp4").apply { writeBytes(byteArrayOf(4, 5)) }
            try {
                coEvery { messageDao.getMessageById("m-2") } returns mediaMessage("m-2", media.absolutePath)
                coEvery { messageDao.countByMediaPath(media.absolutePath) } returns 0

                val result = repo.deleteMessage("m-2", DeleteType.DELETE_FOR_EVERYONE)

                assertTrue(result.isSuccess)
                assertFalse("deleted message's media file must be gone from disk", media.exists())
            } finally {
                media.delete()
            }
        }

    /**
     * A delete-for-everyone whose wire send fails must leave the local message
     * and its media untouched and report failure: marking the row deleted
     * would show the message gone here while the peer keeps it.
     */
    @Test
    fun `delete for everyone — failed send keeps the local message and its media`() =
        runTest {
            val repo = newRepo()
            val media = File.createTempFile("media", ".jpg").apply { writeBytes(byteArrayOf(9, 9, 9)) }
            try {
                coEvery { messageDao.getMessageById("m-6") } returns mediaMessage("m-6", media.absolutePath)
                coEvery { transport.sendPayload(any(), any()) } returns Result.failure(RuntimeException("offline"))

                val result = repo.deleteMessage("m-6", DeleteType.DELETE_FOR_EVERYONE)

                assertTrue("failed delete-for-everyone send must surface as failure", result.isFailure)
                assertTrue("media must survive a failed delete-for-everyone send", media.exists())
            } finally {
                media.delete()
            }
            coVerify(exactly = 0) { messageDao.markAsDeletedForEveryone(any(), any(), any()) }
            coVerify(exactly = 0) { messageDao.deleteAttachmentsForMessages(any()) }
        }

    /**
     * Cancellation during the wire send must reach the caller instead of being
     * turned into a failed delete result, and it must not mutate the local row
     * or its media.
     */
    @Test
    fun `delete for everyone — cancellation during send propagates without local mutation`() =
        runTest {
            val repo = newRepo()
            val media = File.createTempFile("media", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            try {
                coEvery { messageDao.getMessageById("m-7") } returns mediaMessage("m-7", media.absolutePath)
                coEvery { transport.sendPayload(any(), any()) } throws
                    CancellationException("delete cancelled")

                val thrown =
                    runCatching {
                        repo.deleteMessage("m-7", DeleteType.DELETE_FOR_EVERYONE)
                    }.exceptionOrNull()

                assertTrue(
                    "cancellation must reach the caller (thrown=$thrown)",
                    thrown is CancellationException && thrown.message == "delete cancelled",
                )
                assertTrue("media must survive cancellation during delete", media.exists())
            } finally {
                media.delete()
            }
            coVerify(exactly = 0) { messageDao.markAsDeletedForEveryone(any(), any(), any()) }
            coVerify(exactly = 0) { messageDao.deleteAttachmentsForMessages(any()) }
        }

    @Test
    fun `deleteMessage — media file kept while another active row still references it`() =
        runTest {
            val repo = newRepo()
            val media = File.createTempFile("shared", ".jpg").apply { writeBytes(byteArrayOf(6)) }
            try {
                coEvery { messageDao.getMessageById("m-3") } returns
                    mediaMessage("m-3", media.absolutePath).copy(isDeletedForMe = true)
                coEvery { messageDao.countByMediaPath(media.absolutePath) } returns 1

                val result = repo.deleteMessage("m-3", DeleteType.DELETE_FOR_ME)

                assertTrue(result.isSuccess)
                delay(100) // let the zero-window cleanup run; the shared-row guard must keep the file
                assertTrue("shared media must survive while a live row references it", media.exists())
            } finally {
                media.delete()
            }
        }

    @Test
    fun `deleteMessage — text message without mediaPath deletes without touching disk`() =
        runTest {
            val repo = newRepo()
            coEvery { messageDao.getMessageById("m-4") } returns
                MessageEntity(
                    id = "m-4",
                    chatId = "peer-a",
                    senderId = "peer-a",
                    text = "just text",
                    mediaPath = null,
                    type = MessageType.TEXT,
                    timestamp = 1_700_000_000_000L,
                    isFromMe = true,
                    status = MessageStatus.SENT,
                )

            val result = repo.deleteMessage("m-4", DeleteType.DELETE_FOR_ME)

            assertTrue(result.isSuccess)
        }

    private fun mediaMessage(
        id: String,
        mediaPath: String,
    ) = MessageEntity(
        id = id,
        chatId = "peer-a",
        senderId = "peer-a",
        text = null,
        mediaPath = mediaPath,
        type = MessageType.IMAGE,
        timestamp = 1_700_000_000_000L,
        isFromMe = true,
        status = MessageStatus.SENT,
    )
}
