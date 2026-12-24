package com.p2p.meshify.core.data.repository

import android.content.Context
import com.p2p.meshify.core.crypto.EncryptResult
import com.p2p.meshify.core.crypto.MessageCipher
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.util.ForegroundChatState
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.domain.security.model.MessageEnvelope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Reply metadata on the wire and in the stored rows, plus notification
 * suppression for the chat currently on screen. The harness mirrors
 * [ChatRepositoryEncryptedIngestionTest] and [ChatRepositorySendPathTest]:
 * mock DAOs, a stub cipher, and a captured transport.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryReplyMetadataTest {
    private lateinit var context: Context
    private lateinit var database: MeshifyDatabase
    private lateinit var chatDao: ChatDao
    private lateinit var messageDao: MessageDao
    private lateinit var pendingMessageDao: PendingMessageDao
    private lateinit var transportManager: TransportManager
    private lateinit var transport: IMeshTransport
    private lateinit var fileManager: IFileManager
    private lateinit var notificationHelper: NotificationHelper
    private lateinit var settingsRepository: ISettingsRepository
    private val foregroundChatState = ForegroundChatState()
    private var repoUnderTest: ChatRepositoryImpl? = null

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
        every { appContext.getString(any()) } returns "error"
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
        every { transportManager.selectBestTransport(any()) } returns listOf(transport)
        every { transport.onlinePeers } returns MutableStateFlow(setOf("peer-a"))
        every { transport.typingPeers } returns MutableStateFlow(emptySet())
        every { transport.events } returns MutableSharedFlow()
        every { transportManager.getAllEventsFlow() } returns MutableSharedFlow()
        every { transport.transportName } returns "test"
        coEvery { transport.sendPayload(any(), any()) } returns Result.success(Unit)

        every { settingsRepository.notificationsEnabled } returns flowOf(true)
        every { settingsRepository.notificationSound } returns flowOf(false)
        every { settingsRepository.notificationVibrate } returns flowOf(false)
        coEvery { settingsRepository.getDeviceId() } returns "self-id"
    }

    @After
    fun tearDown() {
        repoUnderTest?.close()
        repoUnderTest = null
        Dispatchers.resetMain()
        unmockkStatic(android.util.Log::class)
    }

    private fun newRepo(cipher: MessageCipher): ChatRepositoryImpl =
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
            messageCipher = cipher,
            transactionRunner =
                object : TransactionRunner {
                    override suspend fun <T> run(block: suspend () -> T): T = block()
                },
            foregroundChatState = foregroundChatState,
        ).also { repoUnderTest = it }

    private fun envelopeBytes(text: String): ByteArray =
        serializeMessageEnvelope(
            MessageEnvelope(
                senderId = "wire-sender",
                recipientId = "self-id",
                text = text,
                timestamp = 1_700_000_000_000L,
                messageType = "text",
            ),
        )

    private fun incomingTextPayload(
        id: String,
        replyToId: String? = null,
    ): Payload =
        Payload(
            id = id,
            senderId = "wire-sender",
            timestamp = 1_700_000_000_001L,
            type = Payload.PayloadType.TEXT,
            data = "cipher-$id".toByteArray(),
            replyToId = replyToId,
        )

    /**
     * A reply send stamps the quoted id (never quoted text) onto both the
     * local row and the wire payload metadata, so no encrypted TEXT content
     * travels in plaintext.
     */
    @Test
    fun sendMessage_withReply_carriesReplyMetadataOnWireAndRow() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            coEvery { cipher.encryptFor(any(), any(), any(), any()) } returns
                EncryptResult.Success("cipher".toByteArray())
            val sent = mutableListOf<Payload>()
            coEvery { transport.sendPayload(eq("peer-a"), capture(sent)) } returns Result.success(Unit)

            val repo = newRepo(cipher)
            val result = repo.sendMessage("peer-a", "Alice", "my reply", "orig-1")

            assertTrue(result.isSuccess)
            val wire = sent.single()
            assertEquals(Payload.PayloadType.TEXT, wire.type)
            assertEquals("orig-1", wire.replyToId)

            val inserted = slot<MessageEntity>()
            coVerify { messageDao.insertMessage(capture(inserted)) }
            assertEquals("orig-1", inserted.captured.replyToId)
        }

    /**
     * The receiver restores the quoted id from the wire onto its row, so the
     * quote renders from the recipient's own quoted row.
     */
    @Test
    fun incomingText_withReply_restoresReplyMetadataOnSavedRow() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            every { cipher.decrypt(any(), eq("wire-sender"), eq("self-id"), eq("in-reply")) } returns
                envelopeBytes("reply body")
            val repo = newRepo(cipher)

            repo.handleIncomingPayload(
                "peer-a",
                incomingTextPayload("in-reply", replyToId = "orig-9"),
            )

            val saved = slot<MessageEntity>()
            coVerify { messageDao.insertMessage(capture(saved)) }
            assertEquals("reply body", saved.captured.text)
            assertEquals("orig-9", saved.captured.replyToId)
        }

    /**
     * A message in the chat the user is looking at is saved without posting a
     * notification over the conversation.
     */
    @Test
    fun incomingText_inVisibleChat_postsNoNotification() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            every { cipher.decrypt(any(), eq("wire-sender"), eq("self-id"), eq("in-visible")) } returns
                envelopeBytes("seen live")
            foregroundChatState.onChatVisible("peer-a")
            val repo = newRepo(cipher)

            repo.handleIncomingPayload("peer-a", incomingTextPayload("in-visible"))

            coVerify(exactly = 1) { messageDao.insertMessage(any()) }
            verify(exactly = 0) {
                notificationHelper.showMessageNotification(any(), any(), any(), any())
            }
        }

    /**
     * While one chat is visible, a message in a different chat still notifies.
     */
    @Test
    fun incomingText_inOtherChat_whileOneIsVisible_stillNotifies() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            every { cipher.decrypt(any(), eq("wire-sender"), eq("self-id"), eq("in-other")) } returns
                envelopeBytes("elsewhere")
            foregroundChatState.onChatVisible("peer-a")
            val repo = newRepo(cipher)

            repo.handleIncomingPayload("peer-b", incomingTextPayload("in-other"))

            coVerify(exactly = 1) { messageDao.insertMessage(any()) }
            verify(exactly = 1) {
                notificationHelper.showMessageNotification(any(), any(), any(), any())
            }
        }
}
