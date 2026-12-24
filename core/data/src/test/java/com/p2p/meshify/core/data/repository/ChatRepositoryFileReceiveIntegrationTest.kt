package com.p2p.meshify.core.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.entity.ChatEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.util.ForegroundChatState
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
import io.mockk.unmockkStatic
import io.mockk.verify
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
import org.junit.Before
import org.junit.Test

/**
 * Incoming FILE/VIDEO receive path: ChatRepositoryImpl.handleFilePayload.
 *
 * Already covered elsewhere and deliberately not repeated here:
 *  - metadata type/name restoration, legacy no-metadata fallback, unknown
 *    mediaType fallback (ChatRepositoryImplIngestionTest);
 *  - save-failure leaving the payload id unprocessed so redelivery retries
 *    (ChatRepositoryImplIngestionTest);
 *  - successful redelivery stored once with one unread bump and one ACK
 *    (ChatRepositoryAlbumIntegrationTest);
 *  - end-to-end two-device media exchange (EncryptedMessageFlowIntegrationTest).
 *
 * The delta here is the branches those leave open:
 *  - the notification gate: with notifications enabled the helper receives
 *    the resolved sender name, the stored message and the exact sound/vibrate
 *    settings; with them disabled it is never called;
 *  - an existing chat row keeps its unread count across the INSERT OR REPLACE
 *    upsert and contributes the parsed display name;
 *  - a TEXT metadata label is excluded and falls back to the wire type, with
 *    the per-type default extension when the file name carries none;
 *  - unsafe characters in the sender's file name are sanitized in the stored
 *    name;
 *  - an ACK send failure does not fail handling: the message stays processed
 *    and a redelivery is still dropped.
 *
 * The notification entry point is NotificationHelper.showMessageNotification
 * (ChatRepositoryImpl.kt:923); there is no notifyMessageReceived in this build.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryFileReceiveIntegrationTest {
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

    private class ReceiveHarness(
        val repo: ChatRepositoryImpl,
        val messageDao: MessageDao,
        val chatDao: ChatDao,
        val fileManager: IFileManager,
        val notificationHelper: NotificationHelper,
        val lan: FakeTransport,
    )

    // ChatRepositoryImpl launches an event collector on Dispatchers.IO in its
    // init block; close() cancels it. Track the last harness so tearDown can
    // shut it down instead of leaking one collector per test.
    private var openHarness: ReceiveHarness? = null

    @Before
    fun setUp() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0
        // The public api stub androidx.room.RoomDatabaseKt has no bytecode in the
        // api jar; its body lives in the internal helper in the runtime jar.
        mockkStatic("androidx.room.RoomDatabaseKt__RoomDatabase_androidKt")
    }

    @After
    fun tearDown() {
        openHarness?.repo?.close()
        openHarness = null
        unmockkStatic(android.util.Log::class)
        unmockkStatic("androidx.room.RoomDatabaseKt__RoomDatabase_androidKt")
    }

    private fun newContext(): Context {
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        return context
    }

    private fun newDatabase(): MeshifyDatabase {
        val database = mockk<MeshifyDatabase>(relaxed = true)
        coEvery { database.withTransaction<Unit>(any()) } coAnswers {
            secondArg<suspend () -> Unit>().invoke()
        }
        return database
    }

    private fun setupReceive(
        scheduler: TestCoroutineScheduler,
        notificationsEnabled: Boolean = false,
        notificationSound: Boolean = false,
        notificationVibrate: Boolean = false,
        existingChat: ChatEntity? = null,
        sendResult: Result<Unit> = Result.success(Unit),
        visiblePeerId: String? = null,
    ): ReceiveHarness {
        val lan = FakeTransport("lan", sendResult)
        lan.onlinePeers.value = setOf("alice-device")

        val settings = mockk<ISettingsRepository>(relaxed = true)
        every { settings.notificationsEnabled } returns flowOf(notificationsEnabled)
        every { settings.notificationSound } returns flowOf(notificationSound)
        every { settings.notificationVibrate } returns flowOf(notificationVibrate)
        coEvery { settings.getDeviceId() } returns "self-id"

        val messageDao = mockk<MessageDao>(relaxed = true)
        val chatDao = mockk<ChatDao>(relaxed = true)
        coEvery { chatDao.getChatById(any()) } returns existingChat
        val fileManager = mockk<IFileManager>(relaxed = true)
        coEvery { fileManager.saveMedia(any(), any()) } returns "/media/stored.bin"
        val notificationHelper = mockk<NotificationHelper>(relaxed = true)

        val manager =
            TransportManager(
                context = newContext(),
                settingsRepository = settings,
                injectedManagerScope = TestScope(scheduler),
            )
        manager.registerTransport("lan", lan)

        val repo =
            ChatRepositoryImpl(
                context = newContext(),
                database = newDatabase(),
                chatDao = chatDao,
                messageDao = messageDao,
                pendingMessageDao = mockk(relaxed = true),
                transportManager = manager,
                fileManager = fileManager,
                notificationHelper = notificationHelper,
                settingsRepository = settings,
                messageCipher = null,
                transactionRunner =
                    object : TransactionRunner {
                        override suspend fun <T> run(block: suspend () -> T): T = block()
                    },
                foregroundChatState =
                    ForegroundChatState().also { state ->
                        visiblePeerId?.let(state::onChatVisible)
                    },
            )
        val harness = ReceiveHarness(repo, messageDao, chatDao, fileManager, notificationHelper, lan)
        openHarness = harness
        return harness
    }

    private fun imagePayload(
        id: String = "file-notify",
        bytes: ByteArray = ByteArray(48) { (it * 3).toByte() },
    ): Payload =
        Payload(
            id = id,
            senderId = "uuid-alice",
            timestamp = 1_700_000_000_000L,
            type = Payload.PayloadType.FILE,
            data = bytes,
            mediaType = "IMAGE",
            fileName = "photo.jpg",
        )

    /**
     * Notifications on: the helper is called once with the resolved sender
     * name (no existing chat, so the default "Peer_" + first four chars of the
     * transport peer id), the stored message row, and the exact sound/vibrate
     * settings. The payload is still stored and ACKed exactly once.
     */
    @Test
    fun handleFilePayload_notificationsEnabled_showsNotificationWithStoredMessageAndSettings() =
        runTest {
            val h =
                setupReceive(
                    testScheduler,
                    notificationsEnabled = true,
                    notificationSound = true,
                    notificationVibrate = false,
                )
            val payload = imagePayload()

            h.repo.handleIncomingPayload("alice-device", payload)

            val inserted = mutableListOf<MessageEntity>()
            coVerify(exactly = 1) { h.messageDao.insertMessage(capture(inserted)) }
            val stored = inserted.single()
            assertEquals("alice-device", stored.chatId)
            assertEquals("uuid-alice", stored.senderId)
            assertEquals(MessageType.IMAGE, stored.type)
            assertEquals("/media/stored.bin", stored.mediaPath)

            coVerify(exactly = 1) {
                h.fileManager.saveMedia(
                    eq("received_file-notify_photo.jpg"),
                    match { it.contentEquals(payload.data) },
                )
            }
            verify(exactly = 1) {
                h.notificationHelper.showMessageNotification(
                    eq("Peer_alic"),
                    match<MessageEntity> {
                        it.id == "file-notify" &&
                            it.chatId == "alice-device" &&
                            it.senderId == "uuid-alice" &&
                            it.type == MessageType.IMAGE &&
                            it.mediaPath == "/media/stored.bin" &&
                            it.timestamp == 1_700_000_000_000L &&
                            it.status == MessageStatus.SENT &&
                            !it.isFromMe
                    },
                    eq(true),
                    eq(false),
                )
            }

            val chats = mutableListOf<ChatEntity>()
            coVerify(exactly = 1) { h.chatDao.insertChat(capture(chats)) }
            assertEquals("Peer_alic", chats.single().peerName)
            assertEquals("[IMAGE]", chats.single().lastMessage)
            coVerify(exactly = 1) { h.chatDao.incrementUnreadCount("alice-device") }

            val acks = h.lan.sentPayloads.filter { it.second.type == Payload.PayloadType.SYSTEM_CONTROL }
            assertEquals(1, acks.size)
            assertEquals("uuid-alice", acks.single().first)
            assertEquals("ACK_file-notify", String(acks.single().second.data))
        }

    /**
     * The chat is on screen: the file is stored and ACKed but no notification
     * is posted over the open conversation.
     */
    @Test
    fun handleFilePayload_visibleChat_storesAndAcksWithoutNotifying() =
        runTest {
            val h =
                setupReceive(
                    testScheduler,
                    notificationsEnabled = true,
                    visiblePeerId = "alice-device",
                )

            h.repo.handleIncomingPayload("alice-device", imagePayload(id = "file-visible"))

            coVerify(exactly = 1) { h.messageDao.insertMessage(any()) }
            verify(exactly = 0) {
                h.notificationHelper.showMessageNotification(any(), any(), any(), any())
            }
            val acks = h.lan.sentPayloads.filter { it.second.type == Payload.PayloadType.SYSTEM_CONTROL }
            assertEquals(1, acks.size)
        }

    /**
     * A file reply carries the quoted id on the wire; the stored row restores
     * it so the quote renders on the recipient from its own quoted row.
     */
    @Test
    fun handleFilePayload_replyPayload_storesReplyMetadataOnRow() =
        runTest {
            val h = setupReceive(testScheduler)
            val payload = imagePayload(id = "file-reply").copy(replyToId = "orig-7")

            h.repo.handleIncomingPayload("alice-device", payload)

            val inserted = mutableListOf<MessageEntity>()
            coVerify(exactly = 1) { h.messageDao.insertMessage(capture(inserted)) }
            assertEquals("orig-7", inserted.single().replyToId)
        }

    /**
     * Notifications off: nothing is shown, but storage, the unread bump and
     * the ACK all still happen — the gate is the settings flow alone.
     */
    @Test
    fun handleFilePayload_notificationsDisabled_storesAndAcksWithoutNotifying() =
        runTest {
            val h =
                setupReceive(
                    testScheduler,
                    notificationsEnabled = false,
                    notificationSound = true,
                    notificationVibrate = true,
                )

            h.repo.handleIncomingPayload("alice-device", imagePayload(id = "file-quiet"))

            coVerify(exactly = 1) { h.messageDao.insertMessage(any()) }
            verify(exactly = 0) {
                h.notificationHelper.showMessageNotification(any(), any(), any(), any())
            }
            coVerify(exactly = 1) { h.chatDao.incrementUnreadCount("alice-device") }
            val acks = h.lan.sentPayloads.filter { it.second.type == Payload.PayloadType.SYSTEM_CONTROL }
            assertEquals(1, acks.size)
        }

    /**
     * An existing chat keeps its unread count across the upsert (INSERT OR
     * REPLACE would otherwise reset it) and supplies the parsed display name:
     * the raw "Bob (phone-xyz)" arrives with a device suffix, the stored and
     * notified name is "Bob".
     */
    @Test
    fun handleFilePayload_existingChat_preservesUnreadCountAndParsesName() =
        runTest {
            val existing =
                ChatEntity(
                    peerId = "alice-device",
                    peerName = "Bob (phone-xyz)",
                    lastMessage = "old",
                    lastTimestamp = 123L,
                    unreadCount = 5,
                )
            val h =
                setupReceive(
                    testScheduler,
                    notificationsEnabled = true,
                    notificationSound = false,
                    notificationVibrate = true,
                    existingChat = existing,
                )

            h.repo.handleIncomingPayload("alice-device", imagePayload(id = "file-existing"))

            val chats = mutableListOf<ChatEntity>()
            coVerify(exactly = 1) { h.chatDao.insertChat(capture(chats)) }
            val chat = chats.single()
            assertEquals("alice-device", chat.peerId)
            assertEquals("Bob", chat.peerName)
            assertEquals("[IMAGE]", chat.lastMessage)
            assertEquals(1_700_000_000_000L, chat.lastTimestamp)
            assertEquals("unread count must survive the REPLACE upsert", 5, chat.unreadCount)
            coVerify(exactly = 1) { h.chatDao.incrementUnreadCount("alice-device") }
            // The same parsed name is what the notification carries.
            verify(exactly = 1) {
                h.notificationHelper.showMessageNotification(eq("Bob"), any(), eq(false), eq(true))
            }
        }

    /**
     * A TEXT metadata label is never a media type: it is excluded and the wire
     * type wins (VIDEO here). The file name carries no extension, so the
     * per-type default (mp4 for videos) is appended to the sanitized name.
     */
    @Test
    fun handleFilePayload_textMetadata_fallsBackToWireVideoWithDefaultMp4Extension() =
        runTest {
            val h = setupReceive(testScheduler)
            val bytes = ByteArray(24) { it.toByte() }
            val payload =
                Payload(
                    id = "file-vid",
                    senderId = "uuid-alice",
                    timestamp = 1_700_000_000_000L,
                    type = Payload.PayloadType.VIDEO,
                    data = bytes,
                    mediaType = "TEXT",
                    fileName = "clip",
                )

            h.repo.handleIncomingPayload("alice-device", payload)

            val inserted = mutableListOf<MessageEntity>()
            coVerify(exactly = 1) { h.messageDao.insertMessage(capture(inserted)) }
            assertEquals(MessageType.VIDEO, inserted.single().type)
            coVerify(exactly = 1) {
                h.fileManager.saveMedia(
                    eq("received_file-vid_clip.mp4"),
                    match { it.contentEquals(bytes) },
                )
            }
        }

    /**
     * Unsafe characters in the sender's original name (spaces, parentheses)
     * are replaced with underscores in the stored name; the valid extension
     * is kept.
     */
    @Test
    fun handleFilePayload_unsafeFileName_sanitizedInStoredName() =
        runTest {
            val h = setupReceive(testScheduler)
            val bytes = ByteArray(16) { 7 }
            val payload =
                Payload(
                    id = "file-unsafe",
                    senderId = "uuid-alice",
                    timestamp = 1_700_000_000_000L,
                    type = Payload.PayloadType.FILE,
                    data = bytes,
                    mediaType = "IMAGE",
                    fileName = "my photo (1).jpeg",
                )

            h.repo.handleIncomingPayload("alice-device", payload)

            val inserted = mutableListOf<MessageEntity>()
            coVerify(exactly = 1) { h.messageDao.insertMessage(capture(inserted)) }
            assertEquals(MessageType.IMAGE, inserted.single().type)
            coVerify(exactly = 1) {
                h.fileManager.saveMedia(
                    eq("received_file-unsafe_my_photo__1_.jpeg"),
                    match { it.contentEquals(bytes) },
                )
            }
        }

    /**
     * The ACK send failing must not fail handling: the message is stored, the
     * payload id is recorded as processed, and a redelivery is dropped
     * without saving the file a second time.
     */
    @Test
    fun handleFilePayload_ackFailure_stillMarksProcessedAndDropsRedelivery() =
        runTest {
            val h =
                setupReceive(
                    testScheduler,
                    sendResult = Result.failure(Exception("transport down")),
                )
            val payload = imagePayload(id = "file-ackfail")

            h.repo.handleIncomingPayload("alice-device", payload)
            h.repo.handleIncomingPayload("alice-device", payload)

            coVerify(exactly = 1) { h.messageDao.insertMessage(any()) }
            coVerify(exactly = 1) {
                h.fileManager.saveMedia(
                    eq("received_file-ackfail_photo.jpg"),
                    match { it.contentEquals(payload.data) },
                )
            }
            // Exactly one ACK attempt: the second delivery never reaches the
            // ACK because the id was already recorded after the first handle.
            val acks = h.lan.sentPayloads.filter { it.second.type == Payload.PayloadType.SYSTEM_CONTROL }
            assertEquals(1, acks.size)
            assertEquals("uuid-alice", acks.single().first)
        }
}
