package com.p2p.meshify.core.data.repository

import android.content.Context
import com.p2p.meshify.core.common.util.StringResourceProvider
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
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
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
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Tests for [ChatRepositoryImpl.deleteMessage]'s media cleanup (FM-01):
 * deleting a message must remove its media file from disk — but only when no
 * other message row still references the same file (forwarded and album
 * copies legitimately share one stored file).
 *
 * Harness mirrors [ChatRepositoryImplTest]: mockk DAOs, an inline
 * TransactionRunner, and a static-mocked android.util.Log.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryImplDeleteMessageTest {

    private lateinit var context: Context
    private lateinit var stringProvider: StringResourceProvider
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

        stringProvider = mockk(relaxed = true)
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

    private fun newRepo(): ChatRepositoryImpl = ChatRepositoryImpl(
        context = context,
        stringProvider = stringProvider,
        database = database,
        chatDao = chatDao,
        messageDao = messageDao,
        pendingMessageDao = pendingMessageDao,
        transportManager = transportManager,
        fileManager = fileManager,
        notificationHelper = notificationHelper,
        settingsRepository = settingsRepository,
        messageCipher = null,
        transactionRunner = object : TransactionRunner {
            override suspend fun <T> run(block: suspend () -> T): T = block()
        }
    ).also { repoUnderTest = it }

    @Test
    fun `deleteMessage — delete for me removes the media file when nothing else references it`() = runTest {
        val repo = newRepo()
        val media = File.createTempFile("media", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        try {
            coEvery { messageDao.getMessageById("m-1") } returns mediaMessage("m-1", media.absolutePath)
            coEvery { messageDao.countByMediaPath(media.absolutePath) } returns 0

            val result = repo.deleteMessage("m-1", DeleteType.DELETE_FOR_ME)

            assertTrue(result.isSuccess)
            assertFalse("deleted message's media file must be gone from disk", media.exists())
        } finally {
            media.delete()
        }
    }

    @Test
    fun `deleteMessage — delete for everyone removes the media file when nothing else references it`() = runTest {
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

    @Test
    fun `deleteMessage — media file kept while another active row still references it`() = runTest {
        val repo = newRepo()
        val media = File.createTempFile("shared", ".jpg").apply { writeBytes(byteArrayOf(6)) }
        try {
            coEvery { messageDao.getMessageById("m-3") } returns mediaMessage("m-3", media.absolutePath)
            coEvery { messageDao.countByMediaPath(media.absolutePath) } returns 1

            val result = repo.deleteMessage("m-3", DeleteType.DELETE_FOR_ME)

            assertTrue(result.isSuccess)
            assertTrue("shared media must survive while a live row references it", media.exists())
        } finally {
            media.delete()
        }
    }

    @Test
    fun `deleteMessage — text message without mediaPath deletes without touching disk`() = runTest {
        val repo = newRepo()
        coEvery { messageDao.getMessageById("m-4") } returns MessageEntity(
            id = "m-4",
            chatId = "peer-a",
            senderId = "peer-a",
            text = "just text",
            mediaPath = null,
            type = MessageType.TEXT,
            timestamp = 1_700_000_000_000L,
            isFromMe = true,
            status = MessageStatus.SENT
        )

        val result = repo.deleteMessage("m-4", DeleteType.DELETE_FOR_ME)

        assertTrue(result.isSuccess)
    }

    private fun mediaMessage(id: String, mediaPath: String) = MessageEntity(
        id = id,
        chatId = "peer-a",
        senderId = "peer-a",
        text = null,
        mediaPath = mediaPath,
        type = MessageType.IMAGE,
        timestamp = 1_700_000_000_000L,
        isFromMe = true,
        status = MessageStatus.SENT
    )
}