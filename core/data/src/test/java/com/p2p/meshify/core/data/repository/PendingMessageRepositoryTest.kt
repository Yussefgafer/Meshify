package com.p2p.meshify.core.data.repository

import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.data.local.entity.PendingMessageEntity
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.model.TransportMode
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
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * PendingMessageRepositoryTest — Mocks PendingMessageDao, MessageDao,
 * TransportManager, and IFileManager. Limitations: this verifies the
 * repository's own queue/refresh/cleanup logic. Actual transport-level
 * retry/backoff behavior under partial failure requires real hardware.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PendingMessageRepositoryTest {
    @Before
    fun mockAndroidLog() {
        // PendingMessageRepository calls Logger.e on retry failures, which
        // delegates to android.util.Log — not mocked on plain JVM by default.
        // mockkStatic alone declares intent; we must stub the overloads we hit
        // or the real Log.e throws "not mocked" on the first failure path.
        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any(), any<String>()) } returns 0
        every { android.util.Log.e(any(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any(), any<String>()) } returns 0
        every { android.util.Log.i(any(), any<String>()) } returns 0
    }

    @After
    fun unmockAndroidLog() {
        unmockkStatic(android.util.Log::class)
    }

    private class FakeTransport(
        override val transportName: String,
        override val isAvailable: Boolean = true,
        override val capabilities: Set<TransportCapability> = emptySet(),
        val sendResult: Result<Unit> = Result.success(Unit),
    ) : IMeshTransport {
        val eventsFlow = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 64)
        private val onlineState = MutableStateFlow<Set<String>>(emptySet())
        private val typingState = MutableStateFlow<Set<String>>(emptySet())
        private val runtimeState = MutableStateFlow(false)
        override val events = eventsFlow
        override val onlinePeers = onlineState
        override val typingPeers = typingState
        override val runtimeActive = runtimeState
        val sentPayloads = mutableListOf<Payload>()

        override suspend fun start() {}

        override suspend fun stop() {}

        override suspend fun startDiscovery() {}

        override suspend fun stopDiscovery() {}

        override suspend fun sendPayload(
            targetDeviceId: String,
            payload: Payload,
        ): Result<Unit> {
            sentPayloads += payload
            return sendResult
        }
    }

    private class TestSetup(
        val repo: PendingMessageRepository,
        val pendingDao: PendingMessageDao,
        val messageDao: MessageDao,
        val transport: FakeTransport?,
    )

    private fun setup(
        scheduler: TestCoroutineScheduler,
        transport: FakeTransport?,
        pendingList: List<PendingMessageEntity> = emptyList(),
        messagesById: Map<String, MessageEntity> = emptyMap(),
        textReencryptor: (
            suspend (
                senderId: String,
                recipientId: String,
                messageId: String,
                envelope: ByteArray,
            ) -> ByteArray?
        )? = null,
        inFlightIds: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    ): TestSetup {
        val pendingDao = mockk<PendingMessageDao>(relaxed = true)
        coEvery { pendingDao.getAll() } returns pendingList
        coEvery { pendingDao.getByRecipient(any()) } returns pendingList
        coEvery { pendingDao.getById(any()) } returns pendingList.firstOrNull()
        coEvery { pendingDao.deleteById(any()) } returns Unit

        val messageDao = mockk<MessageDao>(relaxed = true)
        coEvery { messageDao.getMessagesByIds(any()) } returns messagesById.values.toList()
        coEvery { messageDao.getMessageById(any()) } answers {
            messagesById[firstArg()]
        }
        coEvery { messageDao.updateMessageStatus(any(), any()) } returns Unit

        val fileManager = mockk<IFileManager>(relaxed = true)

        val settings = mockk<ISettingsRepository>(relaxed = true)
        every { settings.transportMode } returns MutableStateFlow(TransportMode.MULTI_PATH)

        val context = mockk<android.content.Context>(relaxed = true)
        val manager =
            TransportManager(
                context = context,
                settingsRepository = settings,
                injectedManagerScope = TestScope(scheduler),
            )
        if (transport != null) {
            manager.registerTransport("lan", transport)
        }

        val repo =
            PendingMessageRepository(
                pendingMessageDao = pendingDao,
                messageDao = messageDao,
                transportManager = manager,
                fileManager = fileManager,
                textReencryptor = textReencryptor,
                inFlightIds = inFlightIds,
            )
        return TestSetup(repo, pendingDao, messageDao, transport)
    }

    private fun encryptedTextPending(
        id: String = "msg1",
        recipientId: String = "peerA",
        text: String = "hello",
    ): Pair<PendingMessageEntity, MessageEntity> {
        val pm =
            PendingMessageEntity(
                id = id,
                recipientId = recipientId,
                recipientName = "Bob",
                content = text,
                type = MessageType.TEXT,
                timestamp = 1_700_000_000_000L,
                status = MessageStatus.QUEUED,
                encryptedPayload = "STALE-CIPHERTEXT".toByteArray(),
            )
        val msg =
            MessageEntity(
                id = id,
                chatId = recipientId,
                senderId = "me",
                text = text,
                type = MessageType.TEXT,
                timestamp = 1_700_000_000_000L,
                isFromMe = true,
                status = MessageStatus.FAILED,
            )
        return pm to msg
    }

    private fun textPending(
        id: String = "msg1",
        recipientId: String = "peerA",
        text: String = "hello",
    ): Pair<PendingMessageEntity, MessageEntity> {
        val pm =
            PendingMessageEntity(
                id = id,
                recipientId = recipientId,
                recipientName = "Bob",
                content = text,
                type = MessageType.TEXT,
                timestamp = 1_700_000_000_000L,
                status = MessageStatus.QUEUED,
            )
        val msg =
            MessageEntity(
                id = id,
                chatId = recipientId,
                senderId = "me",
                text = text,
                type = MessageType.TEXT,
                timestamp = 1_700_000_000_000L,
                isFromMe = true,
                status = MessageStatus.QUEUED,
            )
        return pm to msg
    }

    @Test
    fun retryPendingMessages_noPending_returnsSuccess() =
        runTest {
            val scheduler = testScheduler
            val s = setup(scheduler, FakeTransport("lan"), pendingList = emptyList())
            val result = s.repo.retryPendingMessages("peerA")
            assertTrue(result.isSuccess)
        }

    @Test
    fun retryPendingMessages_idOwnedByActiveSend_skipsWithoutReleasingClaim() =
        runTest {
            val lan = FakeTransport("lan")
            val (pm, msg) = textPending()
            val inFlight = ConcurrentHashMap.newKeySet<String>().apply { add(pm.id) }
            val s =
                setup(
                    testScheduler,
                    lan,
                    pendingList = listOf(pm),
                    messagesById = mapOf(msg.id to msg),
                    textReencryptor = { _, _, _, _ -> "FRESH-CIPHERTEXT".toByteArray() },
                    inFlightIds = inFlight,
                )

            val result = s.repo.retryPendingMessages("peerA")

            assertTrue(result.isSuccess)
            assertTrue("active send owns the id, retry must not send", lan.sentPayloads.isEmpty())
            assertTrue("retry must leave the other owner's claim intact", pm.id in inFlight)
            coVerify(exactly = 0) { s.messageDao.updateMessageStatus(any(), any()) }
            coVerify(exactly = 0) { s.pendingDao.deleteById(any()) }
        }

    @Test
    fun retrySingleMessage_idOwnedByActiveSend_failsInProgressAndKeepsClaim() =
        runTest {
            val lan = FakeTransport("lan")
            val (pm, msg) = textPending()
            val inFlight = ConcurrentHashMap.newKeySet<String>().apply { add(pm.id) }
            val s =
                setup(
                    testScheduler,
                    lan,
                    pendingList = listOf(pm),
                    messagesById = mapOf(msg.id to msg),
                    inFlightIds = inFlight,
                )

            val result = s.repo.retrySingleMessage(pm.id)

            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is MessageSendInProgressException)
            assertTrue(lan.sentPayloads.isEmpty())
            assertTrue(pm.id in inFlight)
            coVerify(exactly = 0) { s.messageDao.updateMessageStatus(any(), any()) }
            coVerify(exactly = 0) { s.pendingDao.deleteById(any()) }
        }

    @Test
    fun retryPendingMessages_groupedIdOwnedByActiveSend_skipsWithoutReleasingClaim() =
        runTest {
            val lan = FakeTransport("lan")
            val pm =
                PendingMessageEntity(
                    id = "payload-owned",
                    recipientId = "peerA",
                    recipientName = "Bob",
                    content = "Docs",
                    type = MessageType.FILE,
                    timestamp = 1_700_000_000_000L,
                    status = MessageStatus.QUEUED,
                    groupId = "album-owned",
                )
            val inFlight = ConcurrentHashMap.newKeySet<String>().apply { add(pm.id) }
            val s =
                setup(
                    testScheduler,
                    lan,
                    pendingList = listOf(pm),
                    inFlightIds = inFlight,
                )

            val result = s.repo.retryPendingMessages("peerA")

            assertTrue(result.isSuccess)
            assertTrue(lan.sentPayloads.isEmpty())
            assertTrue(pm.id in inFlight)
            coVerify(exactly = 0) { s.messageDao.updateMessageStatus(any(), any()) }
            coVerify(exactly = 0) { s.pendingDao.deleteById(any()) }
        }

    @Test
    fun retrySingleMessage_groupedIdOwnedByActiveSend_failsInProgress() =
        runTest {
            val lan = FakeTransport("lan")
            val pm =
                PendingMessageEntity(
                    id = "payload-owned",
                    recipientId = "peerA",
                    recipientName = "Bob",
                    content = "Docs",
                    type = MessageType.FILE,
                    timestamp = 1_700_000_000_000L,
                    status = MessageStatus.QUEUED,
                    groupId = "album-owned",
                )
            val inFlight = ConcurrentHashMap.newKeySet<String>().apply { add(pm.id) }
            val s =
                setup(
                    testScheduler,
                    lan,
                    pendingList = listOf(pm),
                    inFlightIds = inFlight,
                )

            val result = s.repo.retrySingleMessage(pm.id)

            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is MessageSendInProgressException)
            assertTrue(lan.sentPayloads.isEmpty())
            assertTrue(pm.id in inFlight)
            coVerify(exactly = 0) { s.messageDao.updateMessageStatus(any(), any()) }
            coVerify(exactly = 0) { s.pendingDao.deleteById(any()) }
        }

    @Test
    fun retryPendingMessages_textSent_updatesStateToSent() =
        runTest {
            val scheduler = testScheduler
            val lan = FakeTransport("lan")
            val (pm, msg) = textPending()
            val s =
                setup(
                    scheduler,
                    lan,
                    pendingList = listOf(pm),
                    messagesById = mapOf(msg.id to msg),
                    textReencryptor = { _, _, _, _ -> "FRESH-CIPHERTEXT".toByteArray() },
                )

            val result = s.repo.retryPendingMessages("peerA")
            assertTrue(result.isSuccess)
            coVerify { s.messageDao.updateMessageStatus("msg1", MessageStatus.SENT) }
            coVerify { s.pendingDao.deleteById("msg1") }
            assertEquals(1, lan.sentPayloads.size)
            val payload = lan.sentPayloads.first()
            assertEquals(Payload.PayloadType.TEXT, payload.type)
            // The wire payload is the fresh ciphertext, never the message text.
            assertArrayEquals("FRESH-CIPHERTEXT".toByteArray(), payload.data)
        }

    @Test
    fun retryPendingMessages_pendingRowMissingMessage_removesOrphan() =
        runTest {
            val scheduler = testScheduler
            val lan = FakeTransport("lan")
            val (pm, _) = textPending(id = "ghost")
            val s =
                setup(
                    scheduler,
                    lan,
                    pendingList = listOf(pm),
                    messagesById = emptyMap(),
                )

            val result = s.repo.retryPendingMessages("peerA")
            assertTrue(result.isFailure) // failureCount > 0
            coVerify { s.pendingDao.deleteById("ghost") }
            assertEquals(0, lan.sentPayloads.size)
        }

    @Test
    fun retrySingleMessage_unknownId_returnsFailure() =
        runTest {
            val scheduler = testScheduler
            val lan = FakeTransport("lan")
            val s = setup(scheduler, lan, pendingList = emptyList())

            val result = s.repo.retrySingleMessage("ghost")
            assertTrue(result.isFailure)
        }

    @Test
    fun retrySingleMessage_transportFailure_doesNotDeletePendingRow() =
        runTest {
            // Documented contract: retrySingleMessage uses cleanupOnGiveUp=false so
            // a failed attempt must keep the queued row (and any staged media)
            // intact for the next Retry tap.
            val scheduler = testScheduler
            val lan = FakeTransport("lan", sendResult = Result.failure(Exception("nope")))
            val (pm, msg) = textPending()
            val s =
                setup(
                    scheduler,
                    lan,
                    pendingList = listOf(pm),
                    messagesById = mapOf(msg.id to msg),
                    textReencryptor = { _, _, _, _ -> "CIPHERTEXT".toByteArray() },
                )

            val result = s.repo.retrySingleMessage("msg1")
            assertTrue(result.isFailure)
            // Pending row should NOT be deleted on a retry-attempt failure.
            coVerify(exactly = 0) { s.pendingDao.deleteById("msg1") }
        }

    /**
     * A queued TEXT row without stored ciphertext and with no encryption
     * available must fail closed: the attempt reports an error and nothing
     * reaches the transport, instead of falling back to a plaintext envelope.
     */
    @Test
    fun retrySingleMessage_textWithoutStoredCipherAndNoReencryptor_failsWithoutSending() =
        runTest {
            val lan = FakeTransport("lan")
            val (pm, msg) = textPending()
            val s =
                setup(
                    testScheduler,
                    lan,
                    pendingList = listOf(pm),
                    messagesById = mapOf(msg.id to msg),
                )

            val result = s.repo.retrySingleMessage("msg1")

            assertTrue("retry must fail closed", result.isFailure)
            assertTrue(
                "the typed key-unavailable error must reach the caller",
                result.exceptionOrNull() is PeerPublicKeyUnavailableException,
            )
            assertEquals(0, lan.sentPayloads.size)
        }

    /**
     * A re-encryptor that reports an unsupported peer must surface its typed
     * exception through the retry Result, so the UI can show the localized
     * refusal instead of a generic internal error.
     */
    @Test
    fun retrySingleMessage_unsupportedPeer_propagatesTypedExceptionWithoutSending() =
        runTest {
            val lan = FakeTransport("lan")
            val (pm, msg) = textPending()
            val s =
                setup(
                    testScheduler,
                    lan,
                    pendingList = listOf(pm),
                    messagesById = mapOf(msg.id to msg),
                    textReencryptor = { _, _, _, _ ->
                        throw PeerUnsupportedEncryptionException("peerA")
                    },
                )

            val result = s.repo.retrySingleMessage("msg1")

            assertTrue("retry must fail closed", result.isFailure)
            assertTrue(
                "the unsupported-peer error must reach the caller",
                result.exceptionOrNull() is PeerUnsupportedEncryptionException,
            )
            assertEquals(0, lan.sentPayloads.size)
        }

    /**
     * A queued text message whose ciphertext may be stale (peer key rotated
     * since enqueue) must be re-encrypted with the CURRENT key on retry — the
     * wire payload must carry the fresh ciphertext, never the stored one.
     */
    @Test
    fun retryPendingMessages_staleCiphertext_reEncryptsWithCurrentKey() =
        runTest {
            val (pm, msg) = encryptedTextPending()
            val lan = FakeTransport("lan")
            val s =
                setup(
                    testScheduler,
                    lan,
                    pendingList = listOf(pm),
                    messagesById = mapOf(msg.id to msg),
                    textReencryptor = { senderId, recipientId, messageId, _ ->
                        assertEquals("me", senderId)
                        assertEquals("peerA", recipientId)
                        assertEquals("msg1", messageId)
                        "FRESH-CIPHERTEXT".toByteArray()
                    },
                )

            val result = s.repo.retryPendingMessages("peerA")

            assertTrue("retry must succeed", result.isSuccess)
            assertEquals(1, lan.sentPayloads.size)
            val payload = lan.sentPayloads.first()
            assertArrayEquals("FRESH-CIPHERTEXT".toByteArray(), payload.data)
        }

    /**
     * When the current peer key is unavailable, the retry attempt must fail
     * instead of replaying stale ciphertext the recipient can no longer
     * decrypt (which would lose the message silently).
     */
    @Test
    fun retryPendingMessages_peerKeyUnavailable_failsWithoutSendingStaleCiphertext() =
        runTest {
            val (pm, msg) = encryptedTextPending()
            val lan = FakeTransport("lan")
            val s =
                setup(
                    testScheduler,
                    lan,
                    pendingList = listOf(pm),
                    messagesById = mapOf(msg.id to msg),
                    textReencryptor = { _, _, _, _ -> null },
                )

            val result = s.repo.retryPendingMessages("peerA")

            assertTrue("retry must report failure", result.isFailure)
            assertEquals(0, lan.sentPayloads.size)
            coVerify { s.messageDao.updateMessageStatus("msg1", MessageStatus.FAILED) }
        }

    /**
     * With no re-encryptor wired (encryption not available in this repo), a
     * queued ciphertext must be replayed verbatim — never re-parsed as a
     * plaintext envelope.
     */
    @Test
    fun retryPendingMessages_noReencryptor_replaysStoredCiphertextVerbatim() =
        runTest {
            val (pm, msg) = encryptedTextPending()
            val lan = FakeTransport("lan")
            val s = setup(testScheduler, lan, pendingList = listOf(pm), messagesById = mapOf(msg.id to msg))

            val result = s.repo.retryPendingMessages("peerA")

            assertTrue("retry must succeed", result.isSuccess)
            assertEquals(1, lan.sentPayloads.size)
            val payload = lan.sentPayloads.first()
            assertArrayEquals("STALE-CIPHERTEXT".toByteArray(), payload.data)
        }

    @Test
    fun pendingCount_initiallyZero() =
        runTest {
            val scheduler = testScheduler
            val s = setup(scheduler, FakeTransport("lan"))
            assertEquals(0, s.repo.pendingCount.value)
            assertTrue(
                s.repo.pendingMessages.value
                    .isEmpty(),
            )
        }

    /**
     * A queued media message must ride the wire with its real media type in
     * the metadata so the receiver restores IMAGE/VIDEO instead of a generic
     * FILE — a bare FILE payload would lose the type on retry.
     */
    @Test
    fun retryPendingMessages_mediaRetry_carriesMediaTypeMetadata() =
        runTest {
            val temp =
                java.io.File
                    .createTempFile("staged", ".jpg")
                    .apply { writeBytes(byteArrayOf(1, 2)) }
            try {
                val pm =
                    PendingMessageEntity(
                        id = "m-2",
                        recipientId = "peerA",
                        recipientName = "Bob",
                        content = "[Media]",
                        type = MessageType.IMAGE,
                        timestamp = 1_700_000_000_000L,
                        status = MessageStatus.QUEUED,
                    )
                val msg =
                    MessageEntity(
                        id = "m-2",
                        chatId = "peerA",
                        senderId = "me",
                        text = "photo.jpg",
                        mediaPath = temp.absolutePath,
                        type = MessageType.IMAGE,
                        timestamp = 1_700_000_000_000L,
                        isFromMe = true,
                        status = MessageStatus.FAILED,
                    )
                val lan = FakeTransport("lan")
                val s =
                    setup(
                        testScheduler,
                        lan,
                        pendingList = listOf(pm),
                        messagesById = mapOf(msg.id to msg),
                    )

                val result = s.repo.retryPendingMessages("peerA")

                assertTrue("media retry must succeed", result.isSuccess)
                assertEquals(1, lan.sentPayloads.size)
                val payload = lan.sentPayloads.first()
                assertEquals("IMAGE", payload.mediaType)
                assertEquals(Payload.PayloadType.FILE, payload.type)
            } finally {
                temp.delete()
            }
        }

    /**
     * A queued generic file retry must restore the original file name on the
     * wire instead of sending a null name that forces a ".bin" fallback.
     */
    @Test
    fun retryPendingMessages_fileRetry_restoresOriginalFileName() =
        runTest {
            val temp =
                java.io.File
                    .createTempFile("staged", ".txt")
                    .apply { writeBytes("hello".toByteArray()) }
            try {
                val pm =
                    PendingMessageEntity(
                        id = "m-file",
                        recipientId = "peerA",
                        recipientName = "Bob",
                        content = "meshify-test-doc.txt",
                        type = MessageType.FILE,
                        timestamp = 1_700_000_000_000L,
                        status = MessageStatus.QUEUED,
                        fileName = "meshify-test-doc.txt",
                        mediaPath = temp.absolutePath,
                    )
                val msg =
                    MessageEntity(
                        id = "m-file",
                        chatId = "peerA",
                        senderId = "me",
                        text = "meshify-test-doc.txt",
                        mediaPath = temp.absolutePath,
                        type = MessageType.FILE,
                        timestamp = 1_700_000_000_000L,
                        isFromMe = true,
                        status = MessageStatus.FAILED,
                        fileName = "meshify-test-doc.txt",
                        fileSizeBytes = 5L,
                    )
                val lan = FakeTransport("lan")
                val s =
                    setup(testScheduler, lan, pendingList = listOf(pm), messagesById = mapOf(msg.id to msg))

                val result = s.repo.retryPendingMessages("peerA")

                assertTrue(result.isSuccess)
                val payload = lan.sentPayloads.single()
                assertEquals("meshify-test-doc.txt", payload.fileName)
                assertEquals("FILE", payload.mediaType)
            } finally {
                temp.delete()
            }
        }

    /**
     * A queued album attachment retries as its own payload (id = pending id)
     * carrying the group id, caption, index and original name, reading bytes
     * from the stored album file. Delivering the last queued attachment of
     * the group marks the parent SENT.
     */
    @Test
    fun retryPendingMessages_groupedAttachment_retriesWithGroupMetadataAndMarksParentSent() =
        runTest {
            val temp =
                java.io.File
                    .createTempFile("album", ".txt")
                    .apply { writeBytes("notes".toByteArray()) }
            try {
                val parent =
                    MessageEntity(
                        id = "album-1",
                        chatId = "peerA",
                        senderId = "me",
                        text = "Docs",
                        mediaPath = null,
                        type = MessageType.FILE,
                        timestamp = 1_700_000_000_000L,
                        isFromMe = true,
                        status = MessageStatus.QUEUED,
                        groupId = "album-1",
                    )
                val pm =
                    PendingMessageEntity(
                        id = "payload-7",
                        recipientId = "peerA",
                        recipientName = "Bob",
                        content = "Docs",
                        type = MessageType.FILE,
                        timestamp = 1_700_000_000_001L,
                        status = MessageStatus.QUEUED,
                        groupId = "album-1",
                        fileName = "notes.txt",
                        caption = "Docs",
                        attachmentIndex = 1,
                        mediaPath = temp.absolutePath,
                        expectedAttachmentCount = 2,
                    )
                val lan = FakeTransport("lan")
                val s =
                    setup(testScheduler, lan, pendingList = listOf(pm), messagesById = mapOf(parent.id to parent))

                val result = s.repo.retryPendingMessages("peerA")

                assertTrue(result.isSuccess)
                val payload = lan.sentPayloads.single()
                assertEquals("payload-7", payload.id)
                assertEquals("album-1", payload.groupId)
                assertEquals("Docs", payload.caption)
                assertEquals(1, payload.attachmentIndex)
                assertEquals(2, payload.attachmentCount)
                assertEquals("notes.txt", payload.fileName)
                assertEquals("FILE", payload.mediaType)
                assertEquals(parent.timestamp, payload.timestamp)
                assertEquals("me", payload.senderId)
                coVerify(exactly = 1) { s.messageDao.updateMessageStatus("album-1", MessageStatus.SENT) }
                coVerify(exactly = 1) { s.pendingDao.deleteById("payload-7") }
            } finally {
                temp.delete()
            }
        }

    /**
     * When a sibling attachment already failed permanently (parent FAILED,
     * its pending row gone), draining the queue with a later success must
     * not flip the partial album to SENT.
     */
    @Test
    fun retryPendingMessages_groupedAttachment_parentFailedStaysFailedWhenQueueDrains() =
        runTest {
            val temp =
                java.io.File
                    .createTempFile("album", ".txt")
                    .apply { writeBytes("notes".toByteArray()) }
            try {
                val parent =
                    MessageEntity(
                        id = "album-2",
                        chatId = "peerA",
                        senderId = "me",
                        text = "Docs",
                        mediaPath = null,
                        type = MessageType.FILE,
                        timestamp = 1_700_000_000_000L,
                        isFromMe = true,
                        status = MessageStatus.FAILED,
                        groupId = "album-2",
                        expectedAttachmentCount = 2,
                    )
                val pm =
                    PendingMessageEntity(
                        id = "payload-8",
                        recipientId = "peerA",
                        recipientName = "Bob",
                        content = "Docs",
                        type = MessageType.FILE,
                        timestamp = 1_700_000_000_001L,
                        status = MessageStatus.QUEUED,
                        groupId = "album-2",
                        fileName = "notes.txt",
                        caption = "Docs",
                        attachmentIndex = 1,
                        mediaPath = temp.absolutePath,
                        expectedAttachmentCount = 2,
                    )
                val lan = FakeTransport("lan")
                val s =
                    setup(testScheduler, lan, pendingList = listOf(pm), messagesById = mapOf(parent.id to parent))

                val result = s.repo.retryPendingMessages("peerA")

                assertTrue(result.isSuccess)
                assertEquals(1, lan.sentPayloads.size)
                coVerify(exactly = 0) { s.messageDao.updateMessageStatus("album-2", MessageStatus.SENT) }
            } finally {
                temp.delete()
            }
        }

    /**
     * A user-driven single retry (cleanupOnGiveUp=false) whose album file is
     * missing must keep its pending row and leave the parent status alone,
     * so a later retry can still deliver it.
     */
    @Test
    fun retrySingleMessage_groupedMissingFile_keepsPendingRowAndParentStatus() =
        runTest {
            val parent =
                MessageEntity(
                    id = "album-3",
                    chatId = "peerA",
                    senderId = "me",
                    text = null,
                    mediaPath = null,
                    type = MessageType.IMAGE,
                    timestamp = 1_700_000_000_000L,
                    isFromMe = true,
                    status = MessageStatus.FAILED,
                    groupId = "album-3",
                    expectedAttachmentCount = 1,
                )
            val pm =
                PendingMessageEntity(
                    id = "payload-9",
                    recipientId = "peerA",
                    recipientName = "Bob",
                    content = "[Album]",
                    type = MessageType.IMAGE,
                    timestamp = 1_700_000_000_000L,
                    status = MessageStatus.QUEUED,
                    groupId = "album-3",
                    fileName = "gone.jpg",
                    attachmentIndex = 0,
                    mediaPath = "/nonexistent/gone.jpg",
                    expectedAttachmentCount = 1,
                )
            val s =
                setup(
                    testScheduler,
                    FakeTransport("lan"),
                    pendingList = listOf(pm),
                    messagesById = mapOf(parent.id to parent),
                )

            val result = s.repo.retrySingleMessage("payload-9")

            assertTrue(result.isFailure)
            coVerify(exactly = 0) { s.pendingDao.deleteById(any()) }
            coVerify(exactly = 0) { s.messageDao.updateMessageStatus(any(), any()) }
        }

    /**
     * A user-driven single retry keeps its queue entry and FAILED row when
     * the message has no recoverable media path, matching the grouped path:
     * the bounded auto-retry cleanup must not run under cleanupOnGiveUp=false.
     */
    @Test
    fun retrySingleMessage_genericNoMediaPath_keepsPendingRowAndParentStatus() =
        runTest {
            val pm =
                PendingMessageEntity(
                    id = "m-nopath",
                    recipientId = "peerA",
                    recipientName = "Bob",
                    content = "photo.jpg",
                    type = MessageType.IMAGE,
                    timestamp = 1_700_000_000_000L,
                    status = MessageStatus.QUEUED,
                    fileName = "photo.jpg",
                )
            val msg =
                MessageEntity(
                    id = "m-nopath",
                    chatId = "peerA",
                    senderId = "me",
                    text = "photo.jpg",
                    mediaPath = null,
                    type = MessageType.IMAGE,
                    timestamp = 1_700_000_000_000L,
                    isFromMe = true,
                    status = MessageStatus.FAILED,
                )
            val s =
                setup(testScheduler, FakeTransport("lan"), pendingList = listOf(pm), messagesById = mapOf(msg.id to msg))

            val result = s.repo.retrySingleMessage("m-nopath")

            assertTrue(result.isFailure)
            coVerify(exactly = 0) { s.pendingDao.deleteById(any()) }
            coVerify(exactly = 0) { s.messageDao.updateMessageStatus(any(), any()) }
        }

    /**
     * Same contract for an empty staged file: a manual retry refuses the
     * empty payload but keeps the pending row, the parent status and the
     * staged file intact for a later retry.
     */
    @Test
    fun retrySingleMessage_genericEmptyFile_keepsPendingRowAndParentStatus() =
        runTest {
            val temp = java.io.File.createTempFile("empty", ".jpg")
            try {
                val pm =
                    PendingMessageEntity(
                        id = "m-empty",
                        recipientId = "peerA",
                        recipientName = "Bob",
                        content = "photo.jpg",
                        type = MessageType.IMAGE,
                        timestamp = 1_700_000_000_000L,
                        status = MessageStatus.QUEUED,
                        fileName = "photo.jpg",
                        mediaPath = temp.absolutePath,
                    )
                val msg =
                    MessageEntity(
                        id = "m-empty",
                        chatId = "peerA",
                        senderId = "me",
                        text = "photo.jpg",
                        mediaPath = temp.absolutePath,
                        type = MessageType.IMAGE,
                        timestamp = 1_700_000_000_000L,
                        isFromMe = true,
                        status = MessageStatus.FAILED,
                    )
                val s =
                    setup(testScheduler, FakeTransport("lan"), pendingList = listOf(pm), messagesById = mapOf(msg.id to msg))

                val result = s.repo.retrySingleMessage("m-empty")

                assertTrue(result.isFailure)
                coVerify(exactly = 0) { s.pendingDao.deleteById(any()) }
                coVerify(exactly = 0) { s.messageDao.updateMessageStatus(any(), any()) }
            } finally {
                temp.delete()
            }
        }
}
