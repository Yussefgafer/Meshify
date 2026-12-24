package com.p2p.meshify.core.data.repository

import android.content.Context
import app.cash.turbine.test
import com.google.crypto.tink.KeysetHandle
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.crypto.CryptoDecryptionException
import com.p2p.meshify.core.crypto.CryptoVerificationException
import com.p2p.meshify.core.crypto.DeviceIdentity
import com.p2p.meshify.core.crypto.KeysetProvider
import com.p2p.meshify.core.crypto.KeystoreUnavailableException
import com.p2p.meshify.core.crypto.MessageCipher
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.data.local.entity.ChatEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageFailureState
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.domain.security.model.MessageEnvelope
import com.p2p.meshify.domain.security.model.SecurityEvent
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Inbound encryption path of [ChatRepositoryImpl.handleIncomingPayload].
 * The decrypt, verification and failure branches need a wired cipher; one test
 * also pins that a TEXT frame is dropped when no cipher is available.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryEncryptedIngestionTest {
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
        every { appContext.getString(R.string.error_decryption_failed) } returns "Decryption failed"
        every { appContext.getString(R.string.error_message_processing_failed) } returns "Processing failed"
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
        every { transport.onlinePeers } returns MutableStateFlow(emptySet())
        every { transport.typingPeers } returns MutableStateFlow(emptySet())
        every { transport.events } returns MutableSharedFlow()
        every { transportManager.getAllEventsFlow() } returns MutableSharedFlow()
        every { transport.transportName } returns "test"
        coEvery { transport.sendPayload(any(), any()) } returns Result.success(Unit)

        every { settingsRepository.notificationsEnabled } returns flowOf(false)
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

    private fun newRepo(
        cipher: MessageCipher,
        deviceIdentity: DeviceIdentity? = null,
    ): ChatRepositoryImpl =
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
            deviceIdentity = deviceIdentity,
        ).also { repoUnderTest = it }

    private class FailingKeysetProvider : KeysetProvider {
        override fun encryptionKeyset(): KeysetHandle = throw KeystoreUnavailableException("keystore unavailable")

        override fun signingKeyset(): KeysetHandle = throw KeystoreUnavailableException("keystore unavailable")
    }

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

    @Test
    fun encryptedPayload_decryptsToPlaintext_savesMessageAndAcks() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            val ciphertext = "cipher-bytes".toByteArray()
            every { cipher.decrypt(ciphertext, "wire-sender", "self-id", "enc-ok") } returns envelopeBytes("decrypted hello")
            val repo = newRepo(cipher)
            val payload =
                Payload(
                    id = "enc-ok",
                    senderId = "wire-sender",
                    type = Payload.PayloadType.TEXT,
                    data = ciphertext,
                )

            repo.handleIncomingPayload("peer-a", payload)

            verify(exactly = 1) { cipher.decrypt(ciphertext, "wire-sender", "self-id", "enc-ok") }
            val saved = slot<MessageEntity>()
            coVerify { messageDao.insertMessage(capture(saved)) }
            assertEquals("decrypted hello", saved.captured.text)
            val savedChat = slot<ChatEntity>()
            coVerify { chatDao.insertChat(capture(savedChat)) }
            assertFalse(savedChat.captured.lastMessageFailed)
            coVerify {
                transport.sendPayload(
                    "wire-sender",
                    match<Payload> {
                        it.type == Payload.PayloadType.SYSTEM_CONTROL &&
                            String(it.data).startsWith("ACK_enc-ok")
                    },
                )
            }
        }

    @Test
    fun encryptedPayload_decryptionFails_savesMarkedFailureMessageWithoutAck() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            val ciphertext = "bad-cipher".toByteArray()
            every { cipher.decrypt(ciphertext, "wire-sender", "self-id", "enc-fail") } throws CryptoDecryptionException("bad key")
            val repo = newRepo(cipher)
            val payload =
                Payload(
                    id = "enc-fail",
                    senderId = "wire-sender",
                    type = Payload.PayloadType.TEXT,
                    data = ciphertext,
                )

            repo.securityEvents.test {
                repo.handleIncomingPayload("peer-a", payload)
                val event = awaitItem()
                assertEquals(SecurityEvent.EventType.DECRYPTION_FAILED, event.type)
                assertEquals("enc-fail", event.messageId)
                assertEquals("peer-a", event.peerId)
                assertEquals("decryption failed", event.reason)
                cancelAndIgnoreRemainingEvents()
            }

            val saved = slot<MessageEntity>()
            coVerify { messageDao.insertMessage(capture(saved)) }
            assertEquals("Decryption failed", saved.captured.text)
            assertEquals(MessageFailureState.DECRYPTION_FAILED, saved.captured.failureState)
            val savedChat = slot<ChatEntity>()
            coVerify { chatDao.insertChat(capture(savedChat)) }
            assertTrue(savedChat.captured.lastMessageFailed)
            coVerify(exactly = 0) { transport.sendPayload(any(), any()) }
        }

    @Test
    fun encryptedPayload_failsSignatureVerification_emitsSecurityEventAndStoresNothing() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            val ciphertext = "forged-cipher".toByteArray()
            every { cipher.decrypt(ciphertext, "wire-sender", "self-id", "enc-forged") } throws CryptoVerificationException("bad signature")
            val repo = newRepo(cipher)
            val payload =
                Payload(
                    id = "enc-forged",
                    senderId = "wire-sender",
                    type = Payload.PayloadType.TEXT,
                    data = ciphertext,
                )

            repo.securityEvents.test {
                repo.handleIncomingPayload("peer-a", payload)
                val event = awaitItem()
                assertEquals(SecurityEvent.EventType.SIGNATURE_VERIFICATION_FAILED, event.type)
                assertEquals("peer-a", event.peerId)
                assertEquals("enc-forged", event.messageId)
                assertEquals("signature verification failed", event.reason)
                cancelAndIgnoreRemainingEvents()
            }

            coVerify(exactly = 0) { messageDao.insertMessage(any()) }
            coVerify(exactly = 0) { transport.sendPayload(any(), any()) }
        }

    @Test
    fun encryptedPayload_redeliveredForgedFrame_emitsVerificationEventOnce() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            val ciphertext = "forged-cipher".toByteArray()
            every { cipher.decrypt(ciphertext, "wire-sender", "self-id", "enc-forged-repeat") } throws
                CryptoVerificationException("bad signature")
            val repo = newRepo(cipher)
            val payload =
                Payload(
                    id = "enc-forged-repeat",
                    senderId = "wire-sender",
                    type = Payload.PayloadType.TEXT,
                    data = ciphertext,
                )

            repo.securityEvents.test {
                repo.handleIncomingPayload("peer-a", payload)
                assertEquals(SecurityEvent.EventType.SIGNATURE_VERIFICATION_FAILED, awaitItem().type)
                repo.handleIncomingPayload("peer-a", payload)
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun plaintextPayload_withCipherWired_isDecryptedNeverStoredAsRawText() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            val rawEnvelope = envelopeBytes("plaintext hello")
            every { cipher.decrypt(rawEnvelope, "wire-sender", "self-id", "plain-ok") } throws CryptoDecryptionException("not ciphertext")
            val repo = newRepo(cipher)
            val payload =
                Payload(
                    id = "plain-ok",
                    senderId = "wire-sender",
                    type = Payload.PayloadType.TEXT,
                    data = rawEnvelope,
                )

            repo.handleIncomingPayload("peer-a", payload)

            // No bypass: the cipher is always asked to authenticate/decrypt TEXT.
            verify(exactly = 1) { cipher.decrypt(rawEnvelope, "wire-sender", "self-id", "plain-ok") }
            val saved = slot<MessageEntity>()
            coVerify { messageDao.insertMessage(capture(saved)) }
            assertEquals("Decryption failed", saved.captured.text)
            assertEquals(MessageFailureState.DECRYPTION_FAILED, saved.captured.failureState)
            assertFalse(saved.captured.isFromMe)
            coVerify(exactly = 0) { transport.sendPayload(any(), any()) }
        }

    @Test
    fun textPayload_withoutCipher_isDroppedWithoutSaving() =
        runTest {
            val repo =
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
                    transactionRunner =
                        object : TransactionRunner {
                            override suspend fun <T> run(block: suspend () -> T): T = block()
                        },
                ).also { repoUnderTest = it }
            val payload =
                Payload(
                    id = "no-cipher",
                    senderId = "wire-sender",
                    type = Payload.PayloadType.TEXT,
                    data = envelopeBytes("plaintext hello"),
                )

            repo.handleIncomingPayload("peer-a", payload)

            coVerify(exactly = 0) { messageDao.insertMessage(any()) }
            coVerify(exactly = 0) { transport.sendPayload(any(), any()) }
        }

    @Test
    fun keystoreUnavailableFromDeviceIdentity_emitsSecurityEventAndIsReported() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            val identity = DeviceIdentity(FailingKeysetProvider())
            val repo = newRepo(cipher, deviceIdentity = identity)

            assertFalse(repo.isKeystoreUnavailable())

            repo.securityEvents.test {
                assertThrows(KeystoreUnavailableException::class.java) { identity.publicKeyBase64 }
                assertTrue(repo.isKeystoreUnavailable())
                val event = awaitItem()
                assertEquals(SecurityEvent.EventType.KEYSTORE_UNAVAILABLE, event.type)
                assertEquals("device identity unavailable", event.reason)
                assertEquals("", event.peerId)
                assertEquals("", event.messageId)
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
            repo.close()
        }

    @Test
    fun keystoreUnavailableOnDecrypt_savesMarkedPlaceholderAndEmitsKeystoreEventWithoutAck() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            val ciphertext = "undecryptable".toByteArray()
            every { cipher.decrypt(ciphertext, "wire-sender", "self-id", "enc-keystore") } throws
                KeystoreUnavailableException("keystore unavailable")
            val repo = newRepo(cipher)
            val payload =
                Payload(
                    id = "enc-keystore",
                    senderId = "wire-sender",
                    type = Payload.PayloadType.TEXT,
                    data = ciphertext,
                )

            repo.securityEvents.test {
                repo.handleIncomingPayload("peer-a", payload)
                val event = awaitItem()
                assertEquals(SecurityEvent.EventType.KEYSTORE_UNAVAILABLE, event.type)
                assertEquals("device identity unavailable", event.reason)
                assertEquals("", event.peerId)
                assertEquals("", event.messageId)
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }

            val saved = slot<MessageEntity>()
            coVerify(exactly = 1) { messageDao.insertMessage(capture(saved)) }
            assertEquals("enc-keystore", saved.captured.id)
            assertEquals("Decryption failed", saved.captured.text)
            assertEquals(MessageFailureState.DECRYPTION_FAILED, saved.captured.failureState)
            val savedChat = slot<ChatEntity>()
            coVerify { chatDao.insertChat(capture(savedChat)) }
            assertTrue(savedChat.captured.lastMessageFailed)
            coVerify(exactly = 0) { transport.sendPayload(any(), any()) }
        }

    @Test
    fun decryptionFailureSaveFails_emitsNoEventUntilRedeliverySaves() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            val ciphertext = "bad-cipher-retry".toByteArray()
            every { cipher.decrypt(ciphertext, "wire-sender", "self-id", "enc-fail-retry") } throws
                CryptoDecryptionException("bad key")
            var successfulInserts = 0
            coEvery { messageDao.insertMessage(any()) } throws RuntimeException("db down")
            val repo = newRepo(cipher)
            val payload =
                Payload(
                    id = "enc-fail-retry",
                    senderId = "wire-sender",
                    type = Payload.PayloadType.TEXT,
                    data = ciphertext,
                )

            repo.securityEvents.test {
                repo.handleIncomingPayload("peer-a", payload)
                expectNoEvents()

                coEvery { messageDao.insertMessage(any()) } coAnswers {
                    successfulInserts++
                }
                repo.handleIncomingPayload("peer-a", payload)
                val event = awaitItem()
                assertEquals(SecurityEvent.EventType.DECRYPTION_FAILED, event.type)
                assertEquals("enc-fail-retry", event.messageId)
                assertEquals("peer-a", event.peerId)
                assertEquals("decryption failed", event.reason)
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }

            assertEquals(1, successfulInserts)
            coVerify(exactly = 0) { transport.sendPayload(any(), any()) }
        }

    @Test
    fun decryptionFailureRedeliveredAfterSuccess_emitsOneEventAndSavesOnce() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            val ciphertext = "bad-cipher-repeat".toByteArray()
            every { cipher.decrypt(ciphertext, "wire-sender", "self-id", "enc-fail-repeat") } throws
                CryptoDecryptionException("bad key")
            val repo = newRepo(cipher)
            val payload =
                Payload(
                    id = "enc-fail-repeat",
                    senderId = "wire-sender",
                    type = Payload.PayloadType.TEXT,
                    data = ciphertext,
                )

            repo.securityEvents.test {
                repo.handleIncomingPayload("peer-a", payload)
                val event = awaitItem()
                assertEquals(SecurityEvent.EventType.DECRYPTION_FAILED, event.type)
                assertEquals("enc-fail-repeat", event.messageId)
                assertEquals("peer-a", event.peerId)
                repo.handleIncomingPayload("peer-a", payload)
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }

            coVerify(exactly = 1) { messageDao.insertMessage(any()) }
            coVerify(exactly = 0) { transport.sendPayload(any(), any()) }
        }

    /**
     * Decryption succeeds but the plaintext is not a well-formed envelope: the
     * payload is dropped with no chat row, no unread bump, no placeholder and
     * no ACK, and its id is not recorded as processed, so a redelivery reaches
     * the decode step again instead of being deduped away.
     */
    @Test
    fun malformedEnvelope_isDroppedWithoutPlaceholderAndRedeliveryRetries() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            val ciphertext = "cipher-bytes".toByteArray()
            every { cipher.decrypt(ciphertext, "wire-sender", "self-id", "enc-malformed") } returns byteArrayOf(0)
            val repo = newRepo(cipher)
            val payload =
                Payload(
                    id = "enc-malformed",
                    senderId = "wire-sender",
                    type = Payload.PayloadType.TEXT,
                    data = ciphertext,
                )

            repo.handleIncomingPayload("peer-a", payload)
            repo.handleIncomingPayload("peer-a", payload)

            verify(exactly = 2) { cipher.decrypt(ciphertext, "wire-sender", "self-id", "enc-malformed") }
            coVerify(exactly = 0) { messageDao.insertMessage(any()) }
            coVerify(exactly = 0) { chatDao.insertChat(any()) }
            coVerify(exactly = 0) { chatDao.incrementUnreadCount(any()) }
            coVerify(exactly = 0) { transport.sendPayload(any(), any()) }
        }

    @Test
    fun cancellationDuringDecrypt_propagatesWithoutPlaceholderOrProcessedId() =
        runTest {
            val cipher = mockk<MessageCipher>(relaxed = true)
            val ciphertext = "cipher-cancelled".toByteArray()
            every { cipher.decrypt(ciphertext, "wire-sender", "self-id", "enc-cancelled") } throws
                CancellationException("cancelled")
            val repo = newRepo(cipher)
            val payload =
                Payload(
                    id = "enc-cancelled",
                    senderId = "wire-sender",
                    type = Payload.PayloadType.TEXT,
                    data = ciphertext,
                )

            val thrown = runCatching { repo.handleIncomingPayload("peer-a", payload) }.exceptionOrNull()

            assertTrue("cancellation must propagate (thrown=$thrown)", thrown is CancellationException)
            coVerify(exactly = 0) { messageDao.insertMessage(any()) }
            coVerify(exactly = 0) { chatDao.insertChat(any()) }
            coVerify(exactly = 0) { transport.sendPayload(any(), any()) }
        }
}
