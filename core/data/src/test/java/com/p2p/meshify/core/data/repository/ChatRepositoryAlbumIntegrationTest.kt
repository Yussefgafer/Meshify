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
import com.p2p.meshify.domain.model.DeleteRequest
import com.p2p.meshify.domain.model.DeleteType
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.OutgoingAttachment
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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
 * sends one payload per attachment with a distinct payload id, the shared
 * groupId, the caption, the attachment index and the original file name in
 * the metadata block. No per-attachment message rows are created, so the
 * sender sees exactly one album row. handleFilePayload rebuilds the same
 * shape on the receiver: one parent row plus one attachment row per payload.
 * Attachments are written by the real MessageAttachmentRepository against
 * the mocked DAOs.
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
        val pendingMessageDao: com.p2p.meshify.core.data.local.dao.PendingMessageDao,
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

        val pendingMessageDao = mockk<com.p2p.meshify.core.data.local.dao.PendingMessageDao>(relaxed = true)
        val repo =
            ChatRepositoryImpl(
                context = newContext(),
                database = newDatabase(),
                chatDao = chatDao,
                messageDao = messageDao,
                pendingMessageDao = pendingMessageDao,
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
        val harness = AlbumHarness(repo, messageDao, chatDao, fileManager, lan, pendingMessageDao)
        openHarness = harness
        return harness
    }

    private fun image(
        bytes: Byte = 1,
        name: String? = null,
    ): OutgoingAttachment =
        OutgoingAttachment(ByteArray(32) { bytes }, MessageType.IMAGE, fileName = name)

    private fun video(
        bytes: Byte = 2,
        name: String? = null,
    ): OutgoingAttachment =
        OutgoingAttachment(ByteArray(32) { bytes }, MessageType.VIDEO, fileName = name)

    /**
     * Three images: exactly one parent row (no duplicate per-attachment rows),
     * the attachments land as one batch keyed by the parent id with their
     * original names, and each attachment goes out as its own FILE payload
     * with a distinct id sharing the group id, caption and index.
     */
    @Test
    fun sendGroupedMessage_threeImages_parentGroupAttachmentsAndWirePayloads() =
        runTest {
            val images = listOf(image(1, "one.jpg"), image(2, "two.jpg"), image(3, "three.jpg"))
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
            coVerify(exactly = 1) { h.messageDao.insertMessage(capture(inserted)) }
            val parent = inserted.single()

            assertEquals("groupId is the parent's own id", parent.id, parent.groupId)
            assertEquals(MessageType.IMAGE, parent.type)
            assertEquals("Trip", parent.text)
            assertEquals("peerA", parent.chatId)
            assertEquals("self-id", parent.senderId)
            assertTrue("parent is created queued", parent.status == MessageStatus.QUEUED)
            assertEquals("no duplicate per-attachment rows", 1, inserted.size)

            // One batch insert, every attachment keyed to the parent message.
            val batches = mutableListOf<List<MessageAttachmentEntity>>()
            coVerify(exactly = 1) { h.messageDao.insertMessageAttachments(capture(batches)) }
            val attachments = batches.single()
            assertEquals(3, attachments.size)
            assertTrue(attachments.all { it.messageId == parent.id })
            assertEquals(listOf(MessageType.IMAGE, MessageType.IMAGE, MessageType.IMAGE), attachments.map { it.type })
            assertTrue(attachments.all { it.filePath == "/media/stored.bin" })
            assertEquals(listOf("one.jpg", "two.jpg", "three.jpg"), attachments.map { it.fileName })
            assertEquals(listOf(0, 1, 2), attachments.map { it.sortOrder })
            assertTrue(attachments.all { it.fileSizeBytes == 32L })

            // Exact names and exact bytes for each stored album copy.
            images.forEachIndexed { index, outgoing ->
                coVerify {
                    h.fileManager.saveMedia(
                        eq("sent_album_${parent.id}_$index.jpg"),
                        match { it.contentEquals(outgoing.bytes) },
                    )
                }
            }

            // N payloads on the wire, in attachment order, each with its own
            // bytes, distinct payload id, shared group id and caption, and
            // the ORIGINAL file name (never the caption, never "Media").
            val wire = h.lan.sentPayloads
            assertEquals(3, wire.size)
            assertTrue(wire.all { it.first == "peerA" })
            assertEquals(listOf("IMAGE", "IMAGE", "IMAGE"), wire.map { it.second.mediaType })
            assertTrue(wire.all { it.second.type == Payload.PayloadType.FILE })
            assertEquals(listOf("one.jpg", "two.jpg", "three.jpg"), wire.map { it.second.fileName })
            assertTrue(wire.all { it.second.groupId == parent.id })
            assertTrue(wire.all { it.second.caption == "Trip" })
            assertEquals(listOf(0, 1, 2), wire.map { it.second.attachmentIndex })
            assertTrue(wire.all { it.second.attachmentCount == 3 })
            assertEquals("payload ids are distinct", 3, wire.map { it.second.id }.toSet().size)
            assertTrue("payload ids differ from the parent id", wire.all { it.second.id != parent.id })
            wire.forEachIndexed { index, (_, payload) ->
                assertTrue("wire bytes must match attachment $index", payload.data.contentEquals(images[index].bytes))
            }

            // Parent marked SENT exactly once; nothing else changes status.
            coVerify(exactly = 1) { h.messageDao.updateMessageStatus(parent.id, MessageStatus.SENT) }
            coVerify(exactly = 0) { h.messageDao.updateMessageStatus(parent.id, MessageStatus.FAILED) }
            coVerify(exactly = 0) { h.messageDao.updateMessageStatus(any(), MessageStatus.SENDING) }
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

            // One parent row per album and no per-attachment rows at all. The
            // single-video album inserts its parent twice under the same id
            // (REPLACE): once queued, once with the resolved fallback name.
            val inserted = mutableListOf<MessageEntity>()
            coVerify(exactly = 3) { h.messageDao.insertMessage(capture(inserted)) }
            val parents = inserted.distinctBy { it.id }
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
            assertEquals(0, inserted.count { it.groupId == null })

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
     * An attachment that cannot be stored fails the album and rolls back:
     * the parent row written before the save is deleted again and, with no
     * prior chat row, the chat row is deleted too, so no blank QUEUED zombie
     * bubble remains. Nothing goes on the wire.
     */
    @Test
    fun sendGroupedMessage_attachmentSaveFailure_rollsBackParentAndChatRows() =
        runTest {
            val h = setupAlbum(testScheduler, onlinePeers = setOf("peerA"))
            // No prior chat row exists (a relaxed mock would invent one).
            coEvery { h.chatDao.getChatById("peerA") } returns null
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
            val inserted = mutableListOf<MessageEntity>()
            coVerify(exactly = 1) { h.messageDao.insertMessage(capture(inserted)) }
            val parent = inserted.single()
            // The parent is deleted again (no zombie row) and the new chat
            // row is removed; no attachment batch and no wire traffic.
            coVerify(exactly = 1) { h.messageDao.deleteMessages(listOf(parent.id)) }
            coVerify(exactly = 1) { h.chatDao.deleteChatById("peerA") }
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
            assertEquals("photo.jpg", stored.fileName)
            assertEquals(48L, stored.fileSizeBytes)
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

    /**
     * Two grouped payloads sharing a group id rebuild ONE parent row with two
     * attachment rows. The unread bump and the per-payload ACK happen exactly
     * once per payload (ACK) and once per parent (unread).
     */
    @Test
    fun handleGroupedPayloads_twoAttachments_oneParentWithTwoAttachments() =
        runTest {
            val h = setupAlbum(testScheduler, onlinePeers = setOf("peerA"))
            val groupId = java.util.UUID.randomUUID().toString()
            // The mocked DAO acts as the store: after the first arrival the
            // parent and its attachment are visible to the second.
            var storedParent: MessageEntity? = null
            val storedAttachments = mutableListOf<MessageAttachmentEntity>()
            val insertedParents = mutableListOf<MessageEntity>()
            coEvery { h.messageDao.getMessageById(groupId) } answers { storedParent }
            coEvery { h.messageDao.getAttachmentsForMessage(groupId) } answers { storedAttachments.toList() }
            coEvery { h.messageDao.insertMessage(any()) } answers {
                storedParent = firstArg()
                insertedParents.add(firstArg())
            }
            coEvery { h.messageDao.insertMessageAttachment(any()) } answers {
                storedAttachments.add(firstArg())
            }

            fun groupedPayload(
                payloadId: String,
                index: Int,
                name: String,
            ) = Payload(
                id = payloadId,
                senderId = "wire-sender-uuid",
                timestamp = 1_700_000_000_000L,
                type = Payload.PayloadType.FILE,
                data = ByteArray(16) { index.toByte() },
                mediaType = "IMAGE",
                fileName = name,
                groupId = groupId,
                caption = "Trip",
                attachmentIndex = index,
                attachmentCount = 2,
            )

            h.repo.handleIncomingPayload("peerA", groupedPayload("att-0", 0, "a.jpg"))
            h.repo.handleIncomingPayload("peerA", groupedPayload("att-1", 1, "b.jpg"))

            val parent = storedParent
            assertTrue("parent row exists", parent != null)
            assertEquals(groupId, parent!!.id)
            assertEquals(groupId, parent.groupId)
            assertEquals("Trip", parent.text)
            assertEquals("peerA", parent.chatId)
            // Partial delivery stays QUEUED; the completing arrival flips SENT.
            assertEquals(2, insertedParents.size)
            assertEquals(MessageStatus.QUEUED, insertedParents[0].status)
            assertEquals(2, insertedParents[0].expectedAttachmentCount)
            assertEquals(MessageStatus.SENT, insertedParents[1].status)

            val attachmentInserts = mutableListOf<MessageAttachmentEntity>()
            // insertMessageAttachment is the single-row variant used on receive.
            coVerify(exactly = 2) { h.messageDao.insertMessageAttachment(capture(attachmentInserts)) }
            assertEquals(listOf("att-0", "att-1"), attachmentInserts.map { it.id })
            assertEquals(listOf("a.jpg", "b.jpg"), attachmentInserts.map { it.fileName })
            assertEquals(listOf(0, 1), attachmentInserts.map { it.sortOrder })
            assertTrue(attachmentInserts.all { it.messageId == groupId })

            // One unread bump for the whole album, one ACK per attachment payload.
            coVerify(exactly = 1) { h.chatDao.incrementUnreadCount("peerA") }
            val acks = h.lan.sentPayloads.filter { it.second.type == Payload.PayloadType.SYSTEM_CONTROL }
            assertEquals(2, acks.size)
            assertEquals(setOf("ACK_att-0", "ACK_att-1"), acks.map { String(it.second.data) }.toSet())
        }

    /**
     * Offline album: nothing goes on the wire, the parent stays QUEUED, and
     * each attachment queues a pending row carrying its payload id, group id,
     * original name, caption, index and local album file.
     */
    @Test
    fun sendGroupedMessage_peerOffline_queuesGroupedPendingRowsWithoutDuplicateMessages() =
        runTest {
            val h = setupAlbum(testScheduler, onlinePeers = emptySet())
            val result =
                h.repo.sendGroupedMessage(
                    peerId = "peerA",
                    peerName = "Bob",
                    caption = "Docs",
                    attachments = listOf(
                        OutgoingAttachment(ByteArray(10) { 1 }, MessageType.FILE, fileName = "notes.txt"),
                        OutgoingAttachment(ByteArray(12) { 2 }, MessageType.FILE, fileName = "todo.txt"),
                    ),
                    replyToId = null,
                )

            assertTrue("queued album send reports success", result.isSuccess)
            assertTrue("nothing on the wire while offline", h.lan.sentPayloads.isEmpty())

            val inserted = mutableListOf<MessageEntity>()
            coVerify(exactly = 1) { h.messageDao.insertMessage(capture(inserted)) }
            val parent = inserted.single()
            assertEquals(MessageType.FILE, parent.type)
            coVerify(exactly = 0) { h.messageDao.updateMessageStatus(parent.id, MessageStatus.SENT) }

            val queued = mutableListOf<com.p2p.meshify.core.data.local.entity.PendingMessageEntity>()
            coVerify(exactly = 2) { h.pendingMessageDao.insert(capture(queued)) }
            assertEquals(listOf("notes.txt", "todo.txt"), queued.map { it.fileName })
            assertTrue(queued.all { it.groupId == parent.id })
            assertTrue(queued.all { it.caption == "Docs" })
            assertEquals(listOf(0, 1), queued.map { it.attachmentIndex })
            assertTrue(queued.all { it.mediaPath == "/media/stored.bin" })
            assertEquals("pending ids are the payload ids", 2, queued.map { it.id }.toSet().size)
            assertTrue(queued.all { it.expectedAttachmentCount == 2 })
            assertEquals(2, parent.expectedAttachmentCount)
        }

    /**
     * Deleting a grouped parent for everyone removes its album files from
     * disk and deletes its attachment rows, even though the parent row
     * itself has no mediaPath.
     */
    @Test
    fun deleteGroupedMessageForEveryone_removesAlbumFilesAndAttachmentRows() =
        runTest {
            val h = setupAlbum(testScheduler, onlinePeers = setOf("peerA"))
            val first =
                java.io.File.createTempFile("album-a", ".jpg").apply { writeBytes(byteArrayOf(1)) }
            val second =
                java.io.File.createTempFile("album-b", ".jpg").apply { writeBytes(byteArrayOf(2)) }
            try {
                val parentId = java.util.UUID.randomUUID().toString()
                val parent =
                    MessageEntity(
                        id = parentId,
                        chatId = "peerA",
                        senderId = "self-id",
                        text = null,
                        mediaPath = null,
                        type = MessageType.IMAGE,
                        timestamp = 1_700_000_000_000L,
                        isFromMe = true,
                        status = MessageStatus.SENT,
                        groupId = parentId,
                        expectedAttachmentCount = 2,
                    )
                coEvery { h.messageDao.getMessageById(parentId) } returns parent
                coEvery { h.messageDao.getAttachmentsForMessage(parentId) } returns
                    listOf(
                        MessageAttachmentEntity(
                            id = "att-a",
                            type = MessageType.IMAGE,
                            messageId = parentId,
                            filePath = first.absolutePath,
                            fileName = "a.jpg",
                            fileSizeBytes = 1L,
                            sortOrder = 0,
                        ),
                        MessageAttachmentEntity(
                            id = "att-b",
                            type = MessageType.IMAGE,
                            messageId = parentId,
                            filePath = second.absolutePath,
                            fileName = "b.jpg",
                            fileSizeBytes = 1L,
                            sortOrder = 1,
                        ),
                    )

                val result = h.repo.deleteMessage(parentId, com.p2p.meshify.domain.model.DeleteType.DELETE_FOR_EVERYONE)

                assertTrue(result.isSuccess)
                assertTrue("first album file deleted", !first.exists())
                assertTrue("second album file deleted", !second.exists())
                coVerify(exactly = 1) { h.messageDao.deleteAttachmentsForMessages(listOf(parentId)) }
            } finally {
                first.delete()
                second.delete()
            }
        }

    /**
     * Wire metadata claiming an out-of-range album position (or a total past
     * the staged limit) degrades to a single message: no group parent, no
     * attachment row.
     */
    @Test
    fun handleGroupedPayload_outOfRangeIndex_degradesToSingleMessage() =
        runTest {
            val h = setupAlbum(testScheduler, onlinePeers = setOf("peerA"))
            val payload =
                Payload(
                    id = "att-bad",
                    senderId = "wire-sender-uuid",
                    timestamp = 1_700_000_000_000L,
                    type = Payload.PayloadType.FILE,
                    data = ByteArray(8),
                    mediaType = "IMAGE",
                    fileName = "a.jpg",
                    groupId = java.util.UUID.randomUUID().toString(),
                    caption = null,
                    attachmentIndex = 99,
                    attachmentCount = 2,
                )

            h.repo.handleIncomingPayload("peerA", payload)

            val inserted = mutableListOf<MessageEntity>()
            coVerify(exactly = 1) { h.messageDao.insertMessage(capture(inserted)) }
            val stored = inserted.single()
            assertEquals("att-bad", stored.id)
            assertEquals(null, stored.groupId)
            assertEquals("/media/stored.bin", stored.mediaPath)
            coVerify(exactly = 0) { h.messageDao.insertMessageAttachment(any()) }
        }

    /**
     * A group id that already names a TEXT row must not rewrite that row as
     * media: the payload degrades to a single message under its own id.
     */
    @Test
    fun handleGroupedPayload_groupIdOfTextRow_degradesToSingleMessage() =
        runTest {
            val h = setupAlbum(testScheduler, onlinePeers = setOf("peerA"))
            val groupId = java.util.UUID.randomUUID().toString()
            val textRow =
                MessageEntity(
                    id = groupId,
                    chatId = "peerA",
                    senderId = "wire-sender-uuid",
                    text = "hello",
                    mediaPath = null,
                    type = MessageType.TEXT,
                    timestamp = 1_700_000_000_000L,
                    isFromMe = false,
                    status = MessageStatus.SENT,
                )
            coEvery { h.messageDao.getMessageById(groupId) } returns textRow
            val payload =
                Payload(
                    id = "att-0",
                    senderId = "wire-sender-uuid",
                    timestamp = 1_700_000_000_100L,
                    type = Payload.PayloadType.FILE,
                    data = ByteArray(8),
                    mediaType = "IMAGE",
                    fileName = "a.jpg",
                    groupId = groupId,
                    caption = null,
                    attachmentIndex = 0,
                    attachmentCount = 2,
                )

            h.repo.handleIncomingPayload("peerA", payload)

            val inserted = mutableListOf<MessageEntity>()
            coVerify(exactly = 1) { h.messageDao.insertMessage(capture(inserted)) }
            val stored = inserted.single()
            assertEquals("att-0", stored.id)
            assertEquals(null, stored.groupId)
        }

    /**
     * Two payloads claiming the same album position replace the earlier
     * attachment row for that position instead of stacking duplicates.
     */
    @Test
    fun handleGroupedPayload_duplicateIndex_replacesSamePositionRow() =
        runTest {
            val h = setupAlbum(testScheduler, onlinePeers = setOf("peerA"))
            val groupId = java.util.UUID.randomUUID().toString()
            var storedParent: MessageEntity? = null
            val storedAttachments = mutableListOf<MessageAttachmentEntity>()
            coEvery { h.messageDao.getMessageById(groupId) } answers { storedParent }
            coEvery { h.messageDao.getAttachmentsForMessage(groupId) } answers { storedAttachments.toList() }
            coEvery { h.messageDao.insertMessage(any()) } answers { storedParent = firstArg() }
            coEvery { h.messageDao.insertMessageAttachment(any()) } answers {
                val incoming: MessageAttachmentEntity = firstArg()
                storedAttachments.removeAll { it.sortOrder == incoming.sortOrder }
                storedAttachments.add(incoming)
            }

            fun payloadAt(payloadId: String) =
                Payload(
                    id = payloadId,
                    senderId = "wire-sender-uuid",
                    timestamp = 1_700_000_000_000L,
                    type = Payload.PayloadType.FILE,
                    data = ByteArray(8),
                    mediaType = "IMAGE",
                    fileName = "a.jpg",
                    groupId = groupId,
                    caption = null,
                    attachmentIndex = 0,
                    attachmentCount = 1,
                )

            h.repo.handleIncomingPayload("peerA", payloadAt("att-first"))
            h.repo.handleIncomingPayload("peerA", payloadAt("att-second"))

            coVerify(exactly = 2) {
                h.messageDao.deleteAttachmentByGroupAndSortOrder(groupId, 0)
            }
            assertEquals(1, storedAttachments.size)
            assertEquals("att-second", storedAttachments.single().id)
        }

    /**
     * An attachment arriving for a parent that was already deleted (for
     * example a payload id minted by a sender retry) is dropped before any
     * file is written: saveMedia is never called, a pre-existing file at the
     * deterministic storage path keeps its original bytes, and no row is
     * written, so the tombstone is never resurrected and a visible or
     * undo-protected copy at that path is never clobbered or deleted.
     */
    @Test
    fun handleGroupedPayload_parentDeleted_writesAndDeletesNoFile() =
        runTest {
            val h = setupAlbum(testScheduler, onlinePeers = setOf("peerA"))
            val existing =
                java.io.File.createTempFile("dropped", ".jpg").apply { writeBytes(byteArrayOf(9, 9, 9)) }
            try {
                // Even though saveMedia would overwrite this exact path, the
                // tombstone check must run first and never reach it.
                coEvery { h.fileManager.saveMedia(any(), any()) } returns existing.absolutePath
                val groupId = java.util.UUID.randomUUID().toString()
                val tombstone =
                    MessageEntity(
                        id = groupId,
                        chatId = "peerA",
                        senderId = "wire-sender-uuid",
                        text = null,
                        mediaPath = null,
                        type = MessageType.IMAGE,
                        timestamp = 1_700_000_000_000L,
                        isFromMe = false,
                        status = MessageStatus.SENT,
                        isDeletedForEveryone = true,
                        groupId = groupId,
                        expectedAttachmentCount = 2,
                    )
                coEvery { h.messageDao.getMessageById(groupId) } returns tombstone

                h.repo.handleIncomingPayload(
                    "peerA",
                    Payload(
                        id = "att-late",
                        senderId = "wire-sender-uuid",
                        timestamp = 1_700_000_000_100L,
                        type = Payload.PayloadType.FILE,
                        data = ByteArray(8),
                        mediaType = "IMAGE",
                        fileName = "late.jpg",
                        groupId = groupId,
                        caption = null,
                        attachmentIndex = 1,
                        attachmentCount = 2,
                    ),
                )

                assertTrue("pre-existing file still present", existing.exists())
                assertTrue(
                    "pre-existing file bytes untouched",
                    existing.readBytes().contentEquals(byteArrayOf(9, 9, 9)),
                )
                coVerify(exactly = 0) { h.fileManager.saveMedia(any(), any()) }
                coVerify(exactly = 0) { h.messageDao.insertMessage(any()) }
                coVerify(exactly = 0) { h.messageDao.insertMessageAttachment(any()) }
            } finally {
                existing.delete()
            }
        }

    /**
     * A remote delete-for-everyone for an album removes its files and
     * attachment rows, exactly like the local delete path.
     */
    @Test
    fun handleDeleteRequest_groupedParent_removesAlbumFilesAndAttachmentRows() =
        runTest {
            val h = setupAlbum(testScheduler, onlinePeers = setOf("peerA"))
            val file =
                java.io.File.createTempFile("remote-del", ".jpg").apply { writeBytes(byteArrayOf(1)) }
            try {
                val parentId = java.util.UUID.randomUUID().toString()
                val parent =
                    MessageEntity(
                        id = parentId,
                        chatId = "peerA",
                        senderId = "wire-sender-uuid",
                        text = null,
                        mediaPath = null,
                        type = MessageType.IMAGE,
                        timestamp = 1_700_000_000_000L,
                        isFromMe = false,
                        status = MessageStatus.SENT,
                        groupId = parentId,
                        expectedAttachmentCount = 1,
                    )
                coEvery { h.messageDao.getMessageById(parentId) } returns parent
                coEvery { h.messageDao.getAttachmentsForMessage(parentId) } returns
                    listOf(
                        MessageAttachmentEntity(
                            id = "att-r",
                            type = MessageType.IMAGE,
                            messageId = parentId,
                            filePath = file.absolutePath,
                            fileName = "a.jpg",
                            fileSizeBytes = 1L,
                            sortOrder = 0,
                        ),
                    )
                val request =
                    DeleteRequest(
                        messageId = parentId,
                        deleteType = DeleteType.DELETE_FOR_EVERYONE,
                        deletedBy = "wire-sender-uuid",
                        deletedAt = 1_700_000_000_500L,
                    )

                h.repo.handleIncomingPayload(
                    "peerA",
                    Payload(
                        id = "delete-1",
                        senderId = "wire-sender-uuid",
                        timestamp = 1_700_000_000_500L,
                        type = Payload.PayloadType.DELETE_REQUEST,
                        data = Json.encodeToString(request).toByteArray(),
                    ),
                )

                coVerify(exactly = 1) {
                    h.messageDao.markAsDeletedForEveryone(parentId, 1_700_000_000_500L, "wire-sender-uuid")
                }
                assertTrue("album file removed by remote delete", !file.exists())
                coVerify(exactly = 1) { h.messageDao.deleteAttachmentsForMessages(listOf(parentId)) }
            } finally {
                file.delete()
            }
        }
}
