package com.p2p.meshify.core.data.repository

import android.content.Context
import app.cash.turbine.test
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.util.FileUtils
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.model.Handshake
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Peer avatar hashes are learned from handshakes/discovery and cleared by an avatar-less peer. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryPeerAvatarTest {
    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var transportManager: TransportManager
    private lateinit var events: MutableSharedFlow<TransportEvent>
    private var repoUnderTest: ChatRepositoryImpl? = null
    private val hashA = "a".repeat(64)
    private val hashB = "b".repeat(64)
    private val hashC = "c".repeat(64)
    private val hashD = "d".repeat(64)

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

        filesDir =
            File.createTempFile("meshify_avatars_", "_${System.nanoTime()}").apply {
                delete()
                mkdirs()
            }
        context = mockk(relaxed = true)
        every { context.applicationContext } returns context
        every { context.filesDir } returns filesDir
        transportManager = mockk(relaxed = true)
        events = MutableSharedFlow()
        every { transportManager.getAllEventsFlow() } returns events
        every { transportManager.getAllTransports() } returns emptyList()

        val settings = mockk<ISettingsRepository>(relaxed = true)
        every { settings.notificationsEnabled } returns kotlinx.coroutines.flow.flowOf(false)
        every { settings.notificationSound } returns kotlinx.coroutines.flow.flowOf(false)
        every { settings.notificationVibrate } returns kotlinx.coroutines.flow.flowOf(false)

        repoUnderTest =
            ChatRepositoryImpl(
                context = context,
                database = mockk<MeshifyDatabase>(relaxed = true),
                chatDao = mockk<ChatDao>(relaxed = true),
                messageDao = mockk<MessageDao>(relaxed = true),
                pendingMessageDao = mockk<PendingMessageDao>(relaxed = true),
                transportManager = transportManager,
                fileManager = mockk<IFileManager>(relaxed = true),
                notificationHelper = mockk<NotificationHelper>(relaxed = true),
                settingsRepository = settings,
                transactionRunner =
                    object : TransactionRunner {
                        override suspend fun <T> run(block: suspend () -> T): T = block()
                    },
            )
    }

    @After
    fun tearDown() {
        repoUnderTest?.close()
        repoUnderTest = null
        File(filesDir, "avatars").listFiles()?.forEach { it.delete() }
        File(filesDir, "avatars").delete()
        filesDir.delete()
        unmockkStatic(android.util.Log::class)
        Dispatchers.resetMain()
    }

    private fun handshakePayload(hash: String?): Payload =
        Payload(
            senderId = "peer-a",
            type = Payload.PayloadType.HANDSHAKE,
            data = Json.encodeToString(Handshake(name = "Alice", avatarHash = hash)).toByteArray(),
        )

    @Test
    fun `handshake with avatarHash stores it for the peer`() =
        runTest {
            repoUnderTest!!.handleIncomingPayload("peer-a", handshakePayload(hashA))

            assertEquals(hashA, repoUnderTest!!.peerAvatarHashes.value["peer-a"]?.hash)
        }

    @Test
    fun `avatar-less handshake clears the peer entry`() =
        runTest {
            val repo = repoUnderTest!!
            repo.handleIncomingPayload("peer-a", handshakePayload(hashA))
            assertEquals(hashA, repo.peerAvatarHashes.value["peer-a"]?.hash)

            repo.handleIncomingPayload("peer-a", handshakePayload(null))

            assertFalse(repo.peerAvatarHashes.value.containsKey("peer-a"))
        }

    /** The event collector runs on the repository's IO scope, not the test dispatcher. */
    private suspend fun waitForHash(
        peerId: String,
        expected: String,
    ) {
        // The repository now also clears typing state from this event stream;
        // give the IO collector enough room when suites run in parallel.
        withTimeout(3_000L) {
            while (repoUnderTest!!.peerAvatarHashes.value[peerId]?.hash != expected) {
                delay(10L)
            }
        }
    }

    @Test
    fun `discovery event fills only peers without a handshake-derived hash`() =
        runTest {
            val repo = repoUnderTest!!

            events.emit(TransportEvent.DeviceDiscovered("peer-b", "Bob", "addr", avatarHash = hashB))
            waitForHash("peer-b", hashB)

            repo.handleIncomingPayload("peer-b", handshakePayload(hashC))
            events.emit(TransportEvent.DeviceDiscovered("peer-b", "Bob", "addr", avatarHash = hashD))
            assertEquals(hashC, repo.peerAvatarHashes.value["peer-b"]?.hash)
        }

    @Test
    fun `avatar response stores the hash resolved from the received bytes`() =
        runTest {
            val repo = repoUnderTest!!
            val bytes = "avatar-bytes".toByteArray()
            val hash = FileUtils.calculateHash(bytes)

            repo.handleIncomingPayload(
                "peer-a",
                Payload(
                    senderId = "peer-a",
                    type = Payload.PayloadType.AVATAR_RESPONSE,
                    data = bytes,
                ),
            )

            assertEquals(hash, repo.peerAvatarHashes.value["peer-a"]?.hash)
            assertTrue(
                "AVATAR_RESPONSE must save the bytes so the avatar can resolve",
                File(File(filesDir, "avatars"), hash).exists(),
            )
        }

    @Test
    fun `avatar file arriving after its hash emits a new revision`() =
        runTest {
            val repo = repoUnderTest!!
            val bytes = "avatar-bytes".toByteArray()
            val hash = FileUtils.calculateHash(bytes)

            repo.peerAvatarHashes.test {
                awaitItem() // initial empty map

                repo.handleIncomingPayload("peer-a", handshakePayload(hash))
                val advertised = awaitItem()
                assertEquals(hash, advertised["peer-a"]?.hash)

                // Same hash, file now written: StateFlow must still emit so the
                // avatar components re-resolve and swap initials for the photo.
                repo.handleIncomingPayload(
                    "peer-a",
                    Payload(
                        senderId = "peer-a",
                        type = Payload.PayloadType.AVATAR_RESPONSE,
                        data = bytes,
                    ),
                )
                val downloaded = awaitItem()
                assertEquals(hash, downloaded["peer-a"]?.hash)
                assertTrue(downloaded["peer-a"]!!.revision > advertised["peer-a"]!!.revision)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `unsafe avatar hashes are not stored from handshakes or discovery`() =
        runTest {
            val repo = repoUnderTest!!

            repo.handleIncomingPayload("peer-a", handshakePayload(hashA))
            assertEquals(hashA, repo.peerAvatarHashes.value["peer-a"]?.hash)
            repo.handleIncomingPayload("peer-a", handshakePayload("../../outside"))
            assertFalse(repo.peerAvatarHashes.value.containsKey("peer-a"))

            // The collector processes events in order, so once the valid peer
            // appears the unsafe discovery event before it was handled.
            events.emit(TransportEvent.DeviceDiscovered("peer-b", "Bob", "addr", avatarHash = "../../outside"))
            events.emit(TransportEvent.DeviceDiscovered("peer-c", "Carol", "addr", avatarHash = hashC))
            waitForHash("peer-c", hashC)
            assertFalse(repo.peerAvatarHashes.value.containsKey("peer-b"))
        }

    @Test
    fun `text payload leaves avatar state untouched`() =
        runTest {
            val repo = repoUnderTest!!
            repo.handleIncomingPayload("peer-a", handshakePayload(hashA))

            repo.handleIncomingPayload(
                "peer-a",
                Payload(
                    senderId = "peer-a",
                    type = Payload.PayloadType.TEXT,
                    data = "not an envelope".toByteArray(),
                ),
            )

            assertEquals(hashA, repo.peerAvatarHashes.value["peer-a"]?.hash)
        }
}
