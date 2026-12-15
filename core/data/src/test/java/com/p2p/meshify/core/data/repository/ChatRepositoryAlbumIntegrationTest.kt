package com.p2p.meshify.core.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity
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
import org.junit.Test

/**
 * Album (grouped message) send path plus the receive-side dedup that protects
 * stored media: ChatRepositoryImpl.sendGroupedMessage and handleFilePayload.
 *
 * sendGroupedMessage builds ONE parent row whose groupId is its own UUID and
 * then calls MessageRepository.sendFileMessage once per attachment, so an
 * album of N items produces N child rows and N payloads on the wire. groupId
 * exists only in the local parent row — the wire Payload carries no groupId
 * field and handleFilePayload stores incoming files without one, so album
 * grouping does not cross the wire in this build. Attachments are written by
 * the real MessageAttachmentRepository against the mocked DAOs.
 *
 * Dedup runs by payload.id before dispatch (ChatRepositoryImpl.kt:554), the
 * same mechanism ChatRepositoryImplTest asserts for TEXT payloads; here it is
 * asserted for FILE payloads, where a second delivery would otherwise
 * re-write the media file and bump the unread count again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryAlbumIntegrationTest {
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

    private class AlbumHarness(
        val repo: ChatRepositoryImpl,
        val messageDao: MessageDao,
        val chatDao: ChatDao,
        val fileManager: IFileManager,
        val lan: FakeTransport,
    )

    // ChatRepositoryImpl launches an event collector on Dispatchers.IO in its
    // init block; close() cancels it. Track the last harness so tearDown can
    // shut it down instead of leaking one collector per test.
    private var openHarness: AlbumHarness? = null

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

    private fun setupAlbum(
        scheduler: TestCoroutineScheduler,
        onlinePeers: Set<String>,
    ): AlbumHarness {
        val lan = FakeTransport("lan")
        lan.onlinePeers.value = onlinePeers

        val messageDao = mockk<MessageDao>(relaxed = true)
        val chatDao = mockk<ChatDao>(relaxed = true)
        val fileManager = mockk<IFileManager>(relaxed = true)
        // One path for every stored file: album attachments, the sender's own
        // sent_* copies and received files all flow through saveMedia.
        coEvery { fileManager.saveMedia(any(), any()) } returns "/media/stored.bin"

        val manager =
            TransportManager(
                context = newContext(),
                settingsRepository = newSettings(),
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
                notificationHelper = mockk<NotificationHelper>(relaxed = true),
                settingsRepository = newSettings(),
                messageCipher = null,
                transactionRunner =
                    object : TransactionRunner {
                        override suspend fun <T> run(block: suspend () -> T): T = block()
                    },
            )
        val harness = AlbumHarness(repo, messageDao, chatDao, fileManager, lan)
        openHarness = harness
        return harness
    }

    private fun image(bytes: Byte = 1): Pair<ByteArray, MessageType> = ByteArray(32) { bytes } to MessageType.IMAGE

    private fun video(bytes: Byte = 2): Pair<ByteArray, MessageType> = ByteArray(32) { bytes } to MessageType.VIDEO

    /**
     * Three images: one parent row carries groupId == its own id and type
     * IMAGE, the attachments land as one batch keyed by the parent id, and
     * each attachment goes out as its own FILE payload with its exact bytes —
     * the album spans N payloads, not one.
     */
    @Test
    fun sendGroupedMessage_threeImages_parentGroupAttachmentsAndWirePayloads() =
        runTest {
            val images = listOf(image(1), image(2), image(3))
            val h = setupAlbum(testScheduler, onlinePeers = setOf("peerA"))

            val result =
                h.repo.sendGroupedMessage(
                    peerId = "peerA",
                    peerName = "Bob",
                    caption = "Trip",
                    attachments = images,
                    replyToId = null,
                )

            assertTrue("album send must succeed", result.isSuccess)

            val inserted = mutableListOf<MessageEntity>()
            coVerify(exactly = 4) { h.messageDao.insertMessage(capture(inserted)) }
            val parent = inserted.single { it.groupId != null }
            val children = inserted.filter { it.groupId == null }

            assertEquals("groupId is the parent's own id", parent.id, parent.groupId)
            assertEquals(MessageType.IMAGE, parent.type)
            assertEquals("Trip", parent.text)
            assertEquals("peerA", parent.chatId)
            assertEquals("self-id", parent.senderId)
            assertTrue("parent is created queued", parent.status == MessageStatus.QUEUED)
            assertEquals("one child row per attachment", 3, children.size)
            assertTrue("children are plain rows", children.all { it.groupId == null && it.isFromMe })

            // One batch insert, every attachment keyed to the parent message.
            val batches = mutableListOf<List<MessageAttachmentEntity>>()
            coVerify(exactly = 1) { h.messageDao.insertMessageAttachments(capture(batches)) }
            val attachments = batches.single()
            assertEquals(3, attachments.size)
            assertTrue(attachments.all { it.messageId == parent.id })
            assertEquals(listOf(MessageType.IMAGE, MessageType.IMAGE, MessageType.IMAGE), attachments.map { it.type })
            assertTrue(attachments.all { it.filePath == "/media/stored.bin" })

            // Exact names and exact bytes for each stored album copy.
            images.forEachIndexed { index, (bytes, _) ->
                coVerify {
                    h.fileManager.saveMedia(
                        eq("sent_album_${parent.id}_$index.jpg"),
                        match { it.contentEquals(bytes) },
                    )
                }
            }

            // N payloads on the wire, in attachment order, each with its own
            // bytes; the caption currently rides as every child's file name.
            val wire = h.lan.sentPayloads
            assertEquals(3, wire.size)
            assertTrue(wire.all { it.first == "peerA" })
            assertEquals(listOf("IMAGE", "IMAGE", "IMAGE"), wire.map { it.second.mediaType })
            assertTrue(wire.all { it.second.type == Payload.PayloadType.FILE })
            assertTrue(wire.all { it.second.fileName == "Trip" })
            wire.forEachIndexed { index, (_, payload) ->
                assertTrue("wire bytes must match attachment $index", payload.data.contentEquals(images[index].first))
            }

            // Parent marked SENT once; every child walked SENDING -> SENT.
            coVerify(exactly = 1) { h.messageDao.updateMessageStatus(parent.id, MessageStatus.SENT) }
            coVerify(exactly = 0) { h.messageDao.updateMessageStatus(parent.id, MessageStatus.FAILED) }
            coVerify(exactly = 3) { h.messageDao.updateMessageStatus(any(), MessageStatus.SENDING) }
            coVerify(exactly = 4) { h.messageDao.updateMessageStatus(any(), MessageStatus.SENT) }
        }

    /**
     * The parent type rule: any non-video attachment makes the album IMAGE,
     * only an all-video album is VIDEO. Two albums get distinct groupIds,
     * each equal to its own row id.
     */
    @Test
    fun sendGroupedMessage_mixedAlbumIsImage_allVideoAlbumIsVideo_groupIdsUnique() =
        runTest {
            val h = setupAlbum(testScheduler, onlinePeers = setOf("peerA"))

            val mixed =
                h.repo.sendGroupedMessage(
                    peerId = "peerA",
                    peerName = "Bob",
                    caption = "",
                    attachments = listOf(image(1), image(2), video(3)),
                    replyToId = null,
                )
            val allVideo =
                h.repo.sendGroupedMessage(
                    peerId = "peerA",
                    peerName = "Bob",
                    caption = "",
                    attachments = listOf(video(4)),
                    replyToId = null,
                )

            assertTrue("mixed album must succeed", mixed.isSuccess)
            assertTrue("all-video album must succeed", allVideo.isSuccess)

            val inserted = mutableListOf<MessageEntity>()
            coVerify(exactly = 6) { h.messageDao.insertMessage(capture(inserted)) }
            val parents = inserted.filter { it.groupId != null }
            assertEquals(2, parents.size)

            val mixedParent = parents[0]
            val videoParent = parents[1]
            assertEquals("mixed album resolves to IMAGE", MessageType.IMAGE, mixedParent.type)
            assertEquals("all-video album resolves to VIDEO", MessageType.VIDEO, videoParent.type)
            assertEquals(mixedParent.id, mixedParent.groupId)
            assertEquals(videoParent.id, videoParent.groupId)
            assertTrue(
                "albums must not share a groupId",
                mixedParent.groupId != videoParent.groupId,
            )
            assertEquals(4, inserted.count { it.groupId == null })

            // Wire types follow each attachment, not the parent row.
            val wireTypes = h.lan.sentPayloads.map { it.second.type }
            val wireMediaTypes = h.lan.sentPayloads.map { it.second.mediaType }
            assertEquals(
                listOf(
                    Payload.PayloadType.FILE,
                    Payload.PayloadType.FILE,
                    Payload.PayloadType.VIDEO,
                    Payload.PayloadType.VIDEO,
                ),
                wireTypes,
            )
            assertEquals(listOf("IMAGE", "IMAGE", "VIDEO", "VIDEO"), wireMediaTypes)
        }

    /**
     * An empty album fails at the guard before any row, attachment or payload
     * is produced — no half-created parent to clean up.
     */
    @Test
    fun sendGroupedMessage_emptyAttachments_failsBeforeAnyWrite() =
        runTest {
            val h = setupAlbum(testScheduler, onlinePeers = setOf("peerA"))

            val result =
                h.repo.sendGroupedMessage(
                    peerId = "peerA",
                    peerName = "Bob",
                    caption = "",
                    attachments = emptyList(),
                    replyToId = null,
                )

            assertTrue("empty album must fail", result.isFailure)
            assertTrue(
                result
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains("No attachments"),
            )
            coVerify(exactly = 0) { h.messageDao.insertMessage(any()) }
            coVerify(exactly = 0) { h.chatDao.insertChat(any()) }
            coVerify(exactly = 0) { h.messageDao.insertMessageAttachments(any()) }
            coVerify(exactly = 0) { h.fileManager.saveMedia(any(), any()) }
            assertTrue(h.lan.sentPayloads.isEmpty())
        }

    /**
     * An attachment that cannot be stored fails the album AFTER the parent
     * chat and message rows were already written: sendGroupedMessage returns
     * the save error without rolling back (ChatRepositoryImpl.kt:386 runs
     * before :388), so the parent row stays QUEUED with no attachments and no
     * payloads — current behavior, asserted as-is.
     */
    @Test
    fun sendGroupedMessage_attachmentSaveFailure_returnsAfterParentInsertWithoutRollback() =
        runTest {
            val h = setupAlbum(testScheduler, onlinePeers = setOf("peerA"))
            // The second attachment fails to store; MockK applies the newest
            // matching stub first.
            coEvery { h.fileManager.saveMedia(match { it.contains("_1.") }, any()) } returns null

            val result =
                h.repo.sendGroupedMessage(
                    peerId = "peerA",
                    peerName = "Bob",
                    caption = "",
                    attachments = listOf(image(1), image(2)),
                    replyToId = null,
                )

            assertTrue("save failure must surface", result.isFailure)
            assertTrue(
                result
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains("Failed to save attachment"),
            )
            // Only the parent exists: no children, no attachment batch, no wire.
            coVerify(exactly = 1) { h.messageDao.insertMessage(any()) }
            coVerify(exactly = 1) { h.chatDao.insertChat(any()) }
            coVerify(exactly = 0) { h.messageDao.insertMessageAttachments(any()) }
            coVerify(exactly = 0) { h.messageDao.updateMessageStatus(any(), any()) }
            assertTrue(h.lan.sentPayloads.isEmpty())
        }

    /**
     * The same FILE payload delivered twice is stored once: the second
     * delivery is dropped by payload-id dedup before handleFilePayload runs,
     * so the media file is written once, the unread count bumps once and a
     * single ACK goes back to the sender.
     */
    @Test
    fun handleFilePayload_redeliveredPayload_storesOnceAndAcksOnce() =
        runTest {
            val h = setupAlbum(testScheduler, onlinePeers = setOf("peerA"))
            val bytes = ByteArray(48) { (it * 5).toByte() }
            // senderId deliberately differs from the transport peer id: the ACK
            // must go back to the wire sender (ChatRepositoryImpl.kt:927 uses
            // payload.senderId), not to whoever delivered the payload.
            val payload =
                Payload(
                    id = "file-9",
                    senderId = "wire-sender-uuid",
                    timestamp = 1_700_000_000_000L,
                    type = Payload.PayloadType.FILE,
                    data = bytes,
                    mediaType = "FILE",
                    fileName = "photo.jpg",
                )

            h.repo.handleIncomingPayload("peerA", payload)
            h.repo.handleIncomingPayload("peerA", payload)

            val inserted = mutableListOf<MessageEntity>()
            coVerify(exactly = 1) { h.messageDao.insertMessage(capture(inserted)) }
            val stored = inserted.single()
            assertEquals("file-9", stored.id)
            assertEquals("peerA", stored.chatId)
            assertEquals("wire-sender-uuid", stored.senderId)
            assertEquals(MessageType.FILE, stored.type)
            assertEquals("/media/stored.bin", stored.mediaPath)
            assertTrue("incoming row belongs to the peer", !stored.isFromMe)
            assertEquals(MessageStatus.SENT, stored.status)

            coVerify(exactly = 1) {
                h.fileManager.saveMedia(
                    eq("received_file-9_photo.jpg"),
                    match { it.contentEquals(bytes) },
                )
            }
            coVerify(exactly = 1) { h.chatDao.incrementUnreadCount("peerA") }

            val acks = h.lan.sentPayloads.filter { it.second.type == Payload.PayloadType.SYSTEM_CONTROL }
            assertEquals("exactly one ACK for the payload", 1, acks.size)
            assertEquals("ACK goes to the wire sender, not the transport peer", "wire-sender-uuid", acks.single().first)
            assertEquals("ACK_file-9", String(acks.single().second.data))
        }
}
