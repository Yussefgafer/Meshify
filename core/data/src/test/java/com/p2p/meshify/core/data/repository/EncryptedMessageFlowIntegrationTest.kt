package com.p2p.meshify.core.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.p2p.meshify.core.crypto.DeviceKeysetManager
import com.p2p.meshify.core.crypto.KeysetSource
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.crypto.TinkMessageCipher
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.network.HandshakeProtocol
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.util.NotificationHelper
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
import io.mockk.slot
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * Tests that walk the encrypted text path and the plaintext media path across
 * three modules: core:crypto (real Tink keysets, real peer-key store, real
 * cipher), core:network (real HandshakeProtocol parse/absorb/buildPayload) and
 * core:data (real ChatRepositoryImpl send and ingest). Only the OS edges —
 * DAOs, Context and the wire transport — are faked; the cipher is never mocked.
 * Attachments are intentionally unencrypted in this build, so the media test
 * pins the metadata/byte contract instead of an encryption claim.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EncryptedMessageFlowIntegrationTest {
    private class RecordingTransport(
        override val transportName: String,
        online: Set<String>,
    ) : IMeshTransport {
        val sent = mutableListOf<Pair<String, Payload>>()
        override val isAvailable = true
        override val capabilities =
            setOf(
                TransportCapability.FILE_TRANSFER,
                TransportCapability.HIGH_BANDWIDTH,
                TransportCapability.OFFLINE,
                TransportCapability.LOW_LATENCY,
            )
        override val events: Flow<TransportEvent> = MutableSharedFlow()
        override val onlinePeers = MutableStateFlow(online)
        override val typingPeers = MutableStateFlow(emptySet<String>())
        override val runtimeActive = MutableStateFlow(false)

        override suspend fun start() = Unit

        override suspend fun stop() = Unit

        override suspend fun startDiscovery() = Unit

        override suspend fun stopDiscovery() = Unit

        override suspend fun sendPayload(
            targetDeviceId: String,
            payload: Payload,
        ): Result<Unit> {
            sent += targetDeviceId to payload
            return Result.success(Unit)
        }
    }

    private class TestDevice(
        val id: String,
    ) {
        lateinit var context: Context
        lateinit var keysetManager: DeviceKeysetManager
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 200L)
        lateinit var cipher: TinkMessageCipher
        val database = mockk<MeshifyDatabase>(relaxed = true)
        val chatDao = mockk<ChatDao>(relaxed = true)
        val messageDao = mockk<MessageDao>(relaxed = true)
        val pendingDao = mockk<PendingMessageDao>(relaxed = true)
        val fileManager = mockk<IFileManager>(relaxed = true)
        val notificationHelper = mockk<NotificationHelper>(relaxed = true)
        val settings = mockk<ISettingsRepository>(relaxed = true)
        val transport = RecordingTransport("lan", setOf(ALICE_ID, BOB_ID))
        lateinit var transportManager: TransportManager
        lateinit var repo: ChatRepositoryImpl

        fun init(scope: CoroutineScope): TestDevice {
            context = mockk(relaxed = true)
            every { context.applicationContext } returns context
            every { context.getFilesDir() } returns
                File.createTempFile("meshify_flow_${id}_", "_${UUID.randomUUID()}").apply { delete() }

            keysetManager = DeviceKeysetManager(context, KeysetSource.IN_MEMORY)
            cipher = TinkMessageCipher(keysetManager, store)

            every { settings.notificationsEnabled } returns flowOf(false)
            every { settings.notificationSound } returns flowOf(false)
            every { settings.notificationVibrate } returns flowOf(false)
            coEvery { settings.getDeviceId() } returns id
            // MessageRepository owns its own Room transactions; run them inline
            // so real DAO side effects execute without a live SQLite database.
            coEvery { database.withTransaction<Unit>(any()) } coAnswers {
                secondArg<suspend () -> Unit>().invoke()
            }

            transportManager = TransportManager(context, settings, injectedManagerScope = scope)
            transportManager.registerTransport("lan", transport)
            transportManager.setTransportMode(TransportMode.MULTI_PATH)

            repo =
                ChatRepositoryImpl(
                    context = context,
                    database = database,
                    chatDao = chatDao,
                    messageDao = messageDao,
                    pendingMessageDao = pendingDao,
                    transportManager = transportManager,
                    fileManager = fileManager,
                    notificationHelper = notificationHelper,
                    settingsRepository = settings,
                    messageCipher = cipher,
                    transactionRunner =
                        object : TransactionRunner {
                            override suspend fun <T> run(block: suspend () -> T): T = block()
                        },
                )
            return this
        }

        fun absorbHandshake(payload: Payload) {
            val parsed = HandshakeProtocol.parse(String(payload.data))
            check(parsed is HandshakeProtocol.ParsedHandshake.Valid) { "Handshake must survive the wire" }
            HandshakeProtocol.absorb(store, payload.senderId, parsed.handshake)
        }

        fun close() = repo.close()
    }

    companion object {
        private const val ALICE_ID = "alice-device"
        private const val BOB_ID = "bob-device"
    }

    private lateinit var devices: MutableList<TestDevice>
    private val tempFiles = mutableListOf<File>()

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
        mockkStatic("androidx.room.RoomDatabaseKt__RoomDatabase_androidKt")
        devices = mutableListOf()
    }

    @After
    fun tearDown() {
        devices.forEach { it.close() }
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
        unmockkStatic(android.util.Log::class)
        unmockkStatic("androidx.room.RoomDatabaseKt__RoomDatabase_androidKt")
        Dispatchers.resetMain()
    }

    @Test
    fun `two devices exchange real keys then encrypt send and decrypt in both directions`() =
        runTest {
            val alice = TestDevice(ALICE_ID).init(backgroundScope).also { devices += it }
            val bob = TestDevice(BOB_ID).init(backgroundScope).also { devices += it }

            assertNotEquals(
                "Two devices must not share a keyset",
                alice.cipher.getPublicKeyBase64(),
                bob.cipher.getPublicKeyBase64(),
            )

            // The real handshake wire format is the only thing carrying keys.
            alice.absorbHandshake(checkNotNull(HandshakeProtocol.buildPayload(BOB_ID, "Bob", null, bob.cipher, false)))
            bob.absorbHandshake(checkNotNull(HandshakeProtocol.buildPayload(ALICE_ID, "Alice", null, alice.cipher, false)))
            assertTrue(alice.store.hasKnownKey(BOB_ID))
            assertTrue(bob.store.hasKnownKey(ALICE_ID))

            // Alice -> Bob: repository serializes the envelope, cipher encrypts it.
            val firstText = "secret from alice"
            assertTrue(alice.repo.sendMessage(BOB_ID, "Bob", firstText, null).isSuccess)
            val firstWire =
                alice.transport.sent
                    .single { it.second.type == Payload.PayloadType.TEXT }
                    .second
            assertTrue("wire payload must be flagged encrypted", firstWire.isEncrypted)
            assertFalse("ciphertext must not equal the plaintext", firstWire.data.contentEquals(firstText.toByteArray()))

            bob.repo.handleIncomingPayload(ALICE_ID, firstWire)
            val bobSaved = slot<MessageEntity>()
            coVerify { bob.messageDao.insertMessage(capture(bobSaved)) }
            assertEquals(firstText, bobSaved.captured.text)
            assertEquals(ALICE_ID, bobSaved.captured.senderId)
            assertFalse(bobSaved.captured.isFromMe)

            // The receiver ACKs the wire sender, not the transport peer id.
            val ack =
                bob.transport.sent
                    .single { it.second.type == Payload.PayloadType.SYSTEM_CONTROL }
            assertEquals(ALICE_ID, ack.first)
            assertEquals("ACK_${firstWire.id}", String(ack.second.data))

            // Bob -> Alice over the same keys, proving the reverse direction too.
            val replyText = "reply from bob"
            assertTrue(bob.repo.sendMessage(ALICE_ID, "Alice", replyText, null).isSuccess)
            val replyWire =
                bob.transport.sent
                    .single { it.second.type == Payload.PayloadType.TEXT }
                    .second
            assertTrue(replyWire.isEncrypted)

            alice.repo.handleIncomingPayload(BOB_ID, replyWire)
            // Alice's DAO also holds her own outgoing placeholder; the last
            // insert is the decrypted reply from Bob.
            val aliceInserted = mutableListOf<MessageEntity>()
            coVerify { alice.messageDao.insertMessage(capture(aliceInserted)) }
            val aliceSaved = aliceInserted.last()
            assertArrayEquals(replyText.toByteArray(), aliceSaved.text!!.toByteArray())
            assertEquals(BOB_ID, aliceSaved.senderId)

            assertTrue(bob.store.hasKnownKey(ALICE_ID))
        }

    /**
     * Media rides the wire as plaintext FILE/VIDEO payloads with metadata —
     * this build does not encrypt attachments — but the full send/receive
     * pipeline still has to preserve the type label, original name and bytes.
     * The bytes are generated here; no demo assets are needed.
     */
    @Test
    fun `images videos and files travel end to end with type metadata and bytes`() =
        runTest {
            val alice = TestDevice(ALICE_ID).init(backgroundScope).also { devices += it }
            val bob = TestDevice(BOB_ID).init(backgroundScope).also { devices += it }
            val savedNames = mutableListOf<String>()
            val savedBytes = mutableListOf<ByteArray>()
            coEvery { bob.fileManager.saveMedia(capture(savedNames), capture(savedBytes)) } coAnswers {
                "saved/${savedNames.last()}"
            }

            data class MediaCase(
                val type: MessageType,
                val extension: String,
                val bytes: ByteArray,
                val wireType: Payload.PayloadType,
            )

            val cases =
                listOf(
                    MediaCase(MessageType.IMAGE, "jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3), Payload.PayloadType.FILE),
                    MediaCase(MessageType.VIDEO, "mp4", byteArrayOf(0, 0, 0, 24, 0x66, 0x74, 0x79, 0x70), Payload.PayloadType.VIDEO),
                    MediaCase(MessageType.FILE, "pdf", "%PDF-1.7\nmeshify".toByteArray(), Payload.PayloadType.FILE),
                )

            cases.forEachIndexed { index, media ->
                val file =
                    File.createTempFile("meshify_media_${index}_", ".${media.extension}").apply {
                        writeBytes(media.bytes)
                    }
                tempFiles += file
                val messageId = "media-$index"

                assertTrue(
                    alice.repo
                        .sendFileWithProgress(messageId, BOB_ID, "Bob", file, media.type, "", null, null)
                        .isSuccess,
                )

                val wire =
                    alice.transport.sent
                        .single { it.second.id == messageId }
                        .second
                assertEquals(media.wireType, wire.type)
                assertEquals(media.type.name, wire.mediaType)
                assertEquals(file.name, wire.fileName)
                assertArrayEquals(media.bytes, wire.data)
                assertFalse("attachments are not encrypted in this build", wire.isEncrypted)

                bob.repo.handleIncomingPayload(ALICE_ID, wire)
                val inserted = mutableListOf<MessageEntity>()
                coVerify { bob.messageDao.insertMessage(capture(inserted)) }
                val saved = inserted.last()
                assertEquals(media.type, saved.type)
                assertEquals(ALICE_ID, saved.senderId)
                assertTrue("receiver must persist the file", saved.mediaPath?.startsWith("saved/") == true)
                assertArrayEquals("receiver must write the exact bytes", media.bytes, savedBytes.last())
                assertTrue("receiver must keep the original name", savedNames.last().contains(file.name))
            }
        }
}
