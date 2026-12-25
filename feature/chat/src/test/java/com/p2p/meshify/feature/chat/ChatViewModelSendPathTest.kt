package com.p2p.meshify.feature.chat

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.data.repository.ChatRepositoryImpl
import com.p2p.meshify.core.data.repository.PeerPublicKeyUnavailableException
import com.p2p.meshify.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import com.p2p.meshify.domain.model.MessageType as DomainMessageType

/**
 * Focused send-path tests for [ChatViewModel]:
 * - `sendMessage` concurrent guard when `isSending=true`
 * - `stageAttachment` 10-file limit and oversized file rejection
 * - `transportUsed` cap at 100 entries
 *
 * `stageAttachment` reads bytes via `context.contentResolver.openInputStream`,
 * so a relaxed [ContentResolver] mock is installed in setUp — the same
 * JVM-only pattern used by `ChatViewModelTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelSendPathTest {
    @get:Rule
    val mainRule = MainDispatcherRule(kotlinx.coroutines.test.StandardTestDispatcher())

    private var currentVm: ChatViewModel? = null

    @Before
    fun setUpDispatchers() {
        Dispatchers.setMain(mainRule.dispatcher)
    }

    @After
    fun tearDownDispatchers() {
        currentVm?.viewModelScope?.cancel()
        currentVm = null
        Dispatchers.resetMain()
    }

    private lateinit var context: Context
    private lateinit var contentResolver: ContentResolver
    private lateinit var repository: ChatRepositoryImpl

    private val latestMessagesFlow = MutableStateFlow<List<MessageEntity>>(emptyList())
    private val onlinePeersFlow = MutableStateFlow<Set<String>>(emptySet())
    private val avatarHashesFlow = MutableStateFlow<Map<String, com.p2p.meshify.domain.repository.PeerAvatarHash>>(emptyMap())
    private val securityEventsFlow = MutableSharedFlow<com.p2p.meshify.domain.security.model.SecurityEvent>(extraBufferCapacity = 8)

    @Before
    fun setUp() {
        context = mockk(relaxed = true)
        every { context.getString(any<Int>()) } answers { "str_${firstArg<Int>()}" }
        every { context.getString(any<Int>(), any()) } answers { "str_${firstArg<Int>()}" }
        every { context.getString(any<Int>(), any(), any()) } answers { "str_${firstArg<Int>()}" }
        every { context.getString(any<Int>(), any(), any(), any()) } answers { "str_${firstArg<Int>()}" }
        every { context.applicationContext } returns context

        contentResolver = mockk(relaxed = true)
        every { context.contentResolver } returns contentResolver

        repository = mockk(relaxed = true)

        every { repository.observeLatestMessages(any(), any()) } returns latestMessagesFlow
        every { repository.searchMessagesInChat(any(), any()) } returns emptyFlow()
        every { repository.onlinePeers } returns onlinePeersFlow
        every { repository.typingPeers } returns MutableStateFlow(emptySet<String>())
        every { repository.peerAvatarHashes } returns avatarHashesFlow
        every { repository.securityEvents } returns securityEventsFlow
        coEvery { repository.getMessagesBefore(any(), any(), any(), any()) } returns emptyList()
        coEvery { repository.getMessagesByIds(any()) } returns emptyList()
        coEvery { repository.getAttachmentsForGroups(any()) } returns emptyList()
        coEvery { repository.markChatAsRead(any()) } returns Unit

        coEvery { repository.sendMessage(any(), any(), any(), any()) } returns Result.success(Unit)
        coEvery { repository.sendGroupedMessage(any(), any(), any(), any(), any()) } returns Result.success(Unit)
        coEvery { repository.deleteMessage(any(), any()) } returns Result.success(Unit)
        coEvery { repository.retryFailedMessage(any(), any()) } returns Result.success(Unit)
        coEvery { repository.addReaction(any(), any()) } returns Result.success(Unit)
    }

    private fun newVm(
        peerId: String = "peer-1",
        peerName: String = "Alice",
    ): ChatViewModel {
        val handle = SavedStateHandle(mapOf("peerId" to peerId, "peerName" to peerName))
        return ChatViewModel(context, handle, repository).also { currentVm = it }
    }

    private val peerId get() = "peer-1"

    private fun messageEntity(
        id: String = "m-1",
        status: MessageStatus = MessageStatus.SENT,
    ) = MessageEntity(
        id = id,
        chatId = "chat-$peerId",
        senderId = "self",
        text = "hello",
        type = DomainMessageType.TEXT,
        timestamp = 1_700_000_000L,
        isFromMe = true,
        status = status,
    )

    // ===== sendMessage guard =====

    @Test
    fun `sendMessage — concurrent tap while isSending=true is swallowed`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            var firstCallEntered = false
            coEvery { repository.sendMessage(any(), any(), any(), any()) } coAnswers {
                if (!firstCallEntered) {
                    firstCallEntered = true
                    kotlinx.coroutines.yield()
                }
                Result.success(Unit)
            }

            vm.onInputChanged("hi")
            vm.sendMessage()
            vm.sendMessage() // second tap while isSending still true — must be dropped
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.sendMessage(any(), any(), any(), any()) }
            assertFalse(vm.uiState.value.isSending)
        }

    // ===== key-pending recovery =====

    @Test
    fun `key-pending send preserves text and retryKeyPendingSend replays it`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            coEvery { repository.sendMessage(any(), any(), any(), any()) } returns
                Result.failure(PeerPublicKeyUnavailableException(peerId))

            vm.onInputChanged("secret text")
            vm.sendMessage()
            advanceUntilIdle()

            assertEquals("secret text", vm.uiState.value.inputText)
            assertNotNull(vm.uiState.value.pendingKeyRetry)
            assertNull(vm.uiState.value.failedMessageId)
            assertNotNull(vm.uiState.value.sendError)

            coEvery { repository.sendMessage(any(), any(), any(), any()) } returns Result.success(Unit)
            vm.retryKeyPendingSend()
            advanceUntilIdle()

            coVerify(exactly = 2) { repository.sendMessage(peerId, "Alice", "secret text", null) }
            assertNull(vm.uiState.value.pendingKeyRetry)
            assertNull(vm.uiState.value.sendError)
        }

    // ===== stageAttachment =====

    /**
     * stageAttachment reads bytes via `withContext(Dispatchers.IO)`, which in a
     * JVM test is the REAL IO thread pool — not the test scheduler. So the
     * launch-and-advance rhythm alone races the assertion. This helper polls
     * (real time, bounded) until the staging coroutine has landed back on the
     * test scheduler (`isStagingAttachment` is cleared at its very end), then
     * drains one more advance so any append done before that flag flip is
     * re-applied before the caller asserts.
     */
    private fun awaitStagingSettled(
        vm: ChatViewModel,
        scheduler: TestCoroutineScheduler,
        timeoutMs: Long = 5_000L,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            scheduler.advanceUntilIdle()
            if (!vm.uiState.value.isStagingAttachment) {
                scheduler.advanceUntilIdle()
                return
            }
            Thread.sleep(20)
        }
        scheduler.advanceUntilIdle()
    }

    @Test
    fun `stageAttachment — accepts attachment under the 10-file limit`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            every { contentResolver.openInputStream(any()) } answers { ByteArray(8).inputStream() }

            repeat(9) { index ->
                val mockUri = mockk<Uri>("uri_$index")
                vm.stageAttachment(mockUri, DomainMessageType.FILE)
                awaitStagingSettled(vm, testScheduler)
            }

            assertEquals(9, vm.uiState.value.stagedAttachments.size)
        }

    @Test
    fun `stageAttachment — 11th attachment is dropped at the 10-file limit`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            every { contentResolver.openInputStream(any()) } answers { ByteArray(8).inputStream() }

            repeat(10) { index ->
                val mockUri = mockk<Uri>("uri_$index")
                vm.stageAttachment(mockUri, DomainMessageType.FILE)
                awaitStagingSettled(vm, testScheduler)
            }
            // 11th must be ignored.
            val extraUri = mockk<Uri>("uri_extra")
            vm.stageAttachment(extraUri, DomainMessageType.FILE)
            awaitStagingSettled(vm, testScheduler)

            assertEquals(10, vm.uiState.value.stagedAttachments.size)
        }

    @Test
    fun `stageAttachment — oversized file is rejected`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            // 11 MB > ~10 MB limit (MAX_FILE_SIZE_BYTES).
            every { contentResolver.openInputStream(any()) } answers { ByteArray(11 * 1024 * 1024).inputStream() }

            val mockUri = mockk<Uri>()
            vm.stageAttachment(mockUri, DomainMessageType.FILE)
            awaitStagingSettled(vm, testScheduler)

            assertFalse(vm.uiState.value.isStagingAttachment)
            assertTrue(
                vm.uiState.value.stagedAttachments
                    .isEmpty(),
            )
            assertEquals(
                "str_${R.string.chat_attachment_read_failed}",
                vm.uiState.value.uploadError,
            )
        }

    @Test
    fun `stageAttachment — null stream is a no-op`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            every { contentResolver.openInputStream(any()) } answers { null }

            val mockUri = mockk<Uri>()
            vm.stageAttachment(mockUri, DomainMessageType.IMAGE)
            awaitStagingSettled(vm, testScheduler)

            assertFalse(vm.uiState.value.isStagingAttachment)
            assertTrue(
                vm.uiState.value.stagedAttachments
                    .isEmpty(),
            )
            assertEquals(
                "str_${R.string.chat_attachment_read_failed}",
                vm.uiState.value.uploadError,
            )
        }

    // ===== stageAttachments (batch) =====

    @Test
    fun `stageAttachments — stages the batch in selection order with its type`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            every { contentResolver.openInputStream(any()) } answers { ByteArray(8).inputStream() }

            val uris = listOf(mockk<Uri>("batch_1"), mockk<Uri>("batch_2"), mockk<Uri>("batch_3"))
            vm.stageAttachments(uris, DomainMessageType.IMAGE)
            awaitStagingSettled(vm, testScheduler)

            assertEquals(
                uris,
                vm.uiState.value.stagedAttachments
                    .map { it.uri },
            )
            assertTrue(
                vm.uiState.value.stagedAttachments
                    .all { it.type == DomainMessageType.IMAGE },
            )
            assertNull(vm.uiState.value.uploadError)
            assertFalse(vm.uiState.value.isStagingAttachment)
        }

    @Test
    fun `stageAttachments — empty batch is a no-op`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            vm.stageAttachments(emptyList(), DomainMessageType.IMAGE)
            awaitStagingSettled(vm, testScheduler)

            assertTrue(
                vm.uiState.value.stagedAttachments
                    .isEmpty(),
            )
            assertNull(vm.uiState.value.uploadError)
            assertFalse(vm.uiState.value.isStagingAttachment)
        }

    @Test
    fun `stageAttachments — caps the batch at the limit and surfaces the limit error`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            every { contentResolver.openInputStream(any()) } answers { ByteArray(8).inputStream() }

            repeat(9) { index ->
                vm.stageAttachment(mockk<Uri>("seed_$index"), DomainMessageType.FILE)
                awaitStagingSettled(vm, testScheduler)
            }

            val batch = listOf(mockk<Uri>("batch_a"), mockk<Uri>("batch_b"), mockk<Uri>("batch_c"))
            vm.stageAttachments(batch, DomainMessageType.IMAGE)
            awaitStagingSettled(vm, testScheduler)

            assertEquals(MAX_STAGED_ATTACHMENTS, vm.uiState.value.stagedAttachments.size)
            assertEquals(
                batch.first(),
                vm.uiState.value.stagedAttachments
                    .last()
                    .uri,
            )
            assertEquals(
                "str_${R.string.chat_attachment_limit_reached}",
                vm.uiState.value.uploadError,
            )
        }

    @Test
    fun `stageAttachments — unreadable item surfaces the read error and stages the rest`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            val badUri = mockk<Uri>("bad")
            every { contentResolver.openInputStream(any()) } answers {
                if (firstArg<Uri>() == badUri) null else ByteArray(8).inputStream()
            }

            val goodFirst = mockk<Uri>("good_1")
            val goodLast = mockk<Uri>("good_2")
            vm.stageAttachments(listOf(goodFirst, badUri, goodLast), DomainMessageType.VIDEO)
            awaitStagingSettled(vm, testScheduler)

            assertEquals(
                listOf(goodFirst, goodLast),
                vm.uiState.value.stagedAttachments
                    .map { it.uri },
            )
            assertTrue(
                vm.uiState.value.stagedAttachments
                    .all { it.type == DomainMessageType.VIDEO },
            )
            assertEquals(
                "str_${R.string.chat_attachment_read_failed}",
                vm.uiState.value.uploadError,
            )
            assertFalse(vm.uiState.value.isStagingAttachment)
        }

    @Test
    fun `stageAttachments — batch that both fails to read and overflows reports both causes`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            every { contentResolver.openInputStream(any()) } answers { ByteArray(8).inputStream() }

            repeat(MAX_STAGED_ATTACHMENTS - 1) { index ->
                vm.stageAttachment(mockk<Uri>("seed_$index"), DomainMessageType.FILE)
                awaitStagingSettled(vm, testScheduler)
            }

            val badUri = mockk<Uri>("bad")
            every { contentResolver.openInputStream(any()) } answers {
                if (firstArg<Uri>() == badUri) null else ByteArray(8).inputStream()
            }
            val goodUris = listOf(mockk<Uri>("good_1"), mockk<Uri>("good_2"), mockk<Uri>("good_3"))
            vm.stageAttachments(listOf(badUri) + goodUris, DomainMessageType.IMAGE)
            awaitStagingSettled(vm, testScheduler)

            assertEquals(MAX_STAGED_ATTACHMENTS, vm.uiState.value.stagedAttachments.size)
            assertEquals(
                goodUris.first(),
                vm.uiState.value.stagedAttachments
                    .last()
                    .uri,
            )
            assertEquals(
                "str_${R.string.chat_attachment_read_failed_and_truncated}",
                vm.uiState.value.uploadError,
            )
            assertFalse(vm.uiState.value.isStagingAttachment)
        }

    @Test
    fun `stageAttachments — overlapping batches append in launch order, not completion order`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            val slowUri = mockk<Uri>("slow")
            val fastUri = mockk<Uri>("fast")
            every { contentResolver.openInputStream(any()) } answers {
                if (firstArg<Uri>() == slowUri) Thread.sleep(300)
                ByteArray(8).inputStream()
            }

            // The first batch reads slowly; without serialization the second
            // batch would finish first and append ahead of it.
            vm.stageAttachments(listOf(slowUri), DomainMessageType.IMAGE)
            vm.stageAttachments(listOf(fastUri), DomainMessageType.IMAGE)
            awaitStagingSettled(vm, testScheduler)

            assertEquals(
                listOf(slowUri, fastUri),
                vm.uiState.value.stagedAttachments.map { it.uri },
            )
            assertFalse(vm.uiState.value.isStagingAttachment)
        }

    @Test
    fun `sendMessage — batch staged during a grouped send survives its success`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            every { contentResolver.openInputStream(any()) } answers { ByteArray(8).inputStream() }

            val sentUri = mockk<Uri>("sent")
            vm.stageAttachments(listOf(sentUri), DomainMessageType.IMAGE)
            awaitStagingSettled(vm, testScheduler)

            val sendGate = CompletableDeferred<Unit>()
            coEvery { repository.sendGroupedMessage(any(), any(), any(), any(), any()) } coAnswers {
                sendGate.await()
                Result.success(Unit)
            }

            vm.onInputChanged("caption")
            vm.sendMessage()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.isSending)

            val survivedUri = mockk<Uri>("survived")
            vm.stageAttachments(listOf(survivedUri), DomainMessageType.IMAGE)
            awaitStagingSettled(vm, testScheduler)
            assertEquals(
                listOf(sentUri, survivedUri),
                vm.uiState.value.stagedAttachments.map { it.uri },
            )

            sendGate.complete(Unit)
            advanceUntilIdle()

            assertEquals(
                listOf(survivedUri),
                vm.uiState.value.stagedAttachments.map { it.uri },
            )
            assertEquals("", vm.uiState.value.inputText)
            assertFalse(vm.uiState.value.isSending)
        }

    @Test
    fun `sendMessage — reply target set during a grouped send survives its success`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            every { contentResolver.openInputStream(any()) } answers { ByteArray(8).inputStream() }

            val sentUri = mockk<Uri>("sent-reply")
            vm.stageAttachments(listOf(sentUri), DomainMessageType.IMAGE)
            awaitStagingSettled(vm, testScheduler)

            val sendGate = CompletableDeferred<Unit>()
            coEvery { repository.sendGroupedMessage(any(), any(), any(), any(), any()) } coAnswers {
                sendGate.await()
                Result.success(Unit)
            }

            vm.setReplyTo(messageEntity(id = "m-original"))
            vm.onInputChanged("caption")
            vm.sendMessage()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.isSending)

            // The user starts replying to something else while the send flies.
            vm.setReplyTo(messageEntity(id = "m-next"))

            sendGate.complete(Unit)
            advanceUntilIdle()

            // The sent reply target clears; the newly set one is preserved.
            assertEquals("m-next", vm.uiState.value.replyTo?.id)
            assertTrue(vm.uiState.value.stagedAttachments.isEmpty())
            assertEquals("", vm.uiState.value.inputText)
            assertFalse(vm.uiState.value.isSending)
        }

    @Test
    fun `onAttachmentLimitReached — surfaces the limit error`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            vm.onAttachmentLimitReached()

            assertEquals(
                "str_${R.string.chat_attachment_limit_reached}",
                vm.uiState.value.uploadError,
            )
        }

    @Test
    fun `removeStagedAttachment — removes the exact duplicated entry staged second`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            every { contentResolver.openInputStream(any()) } answers { ByteArray(8).inputStream() }

            val duplicateUri = mockk<Uri>("duplicate")
            val otherUri = mockk<Uri>("other")
            vm.stageAttachments(listOf(duplicateUri, otherUri, duplicateUri), DomainMessageType.IMAGE)
            awaitStagingSettled(vm, testScheduler)
            assertEquals(3, vm.uiState.value.stagedAttachments.size)

            val secondDuplicate = vm.uiState.value.stagedAttachments[2]
            vm.removeStagedAttachment(secondDuplicate.id)
            advanceUntilIdle()

            // The later duplicate entry is removed by id; the first copy keeps
            // its place instead of being matched first by URI.
            assertEquals(2, vm.uiState.value.stagedAttachments.size)
            assertEquals(
                listOf(duplicateUri, otherUri),
                vm.uiState.value.stagedAttachments.map { it.uri },
            )
        }

    // ===== transportUsed cap =====

    @Test
    fun `transportUsed — caps at 100 entries after 101 distinct sends`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            // Each send records the newest from-me message in the observed window,
            // so feed a fresh message id per send to grow the map past its cap.
            for (i in 1..101) {
                latestMessagesFlow.value = listOf(messageEntity(id = "m-$i"))
                vm.onInputChanged("tick-$i")
                vm.sendMessage()
                advanceUntilIdle()
            }

            assertEquals(100, vm.uiState.value.transportUsed.size)
            // Oldest entry dropped.
            assertNull(vm.uiState.value.transportUsed["m-1"])
            // Newest entry retained.
            assertNotNull(vm.uiState.value.transportUsed["m-101"])
        }

    @Test
    fun `sendMessage — post-send transport read failure leaves the successful send untouched`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            // The send succeeds; only the follow-up read that records the
            // transport label fails. The window observer keeps the flow it
            // already subscribed to, so swapping the stub here affects only
            // the post-send read.
            coEvery { repository.sendMessage(any(), any(), any(), any()) } coAnswers {
                every { repository.observeLatestMessages(any(), any()) } returns
                    flow { throw IllegalStateException("window read failed") }
                Result.success(Unit)
            }

            vm.onInputChanged("hello")
            vm.sendMessage()
            advanceUntilIdle()

            // The successful send stays successful: no restored draft that
            // could be sent again, no send error, and no crash.
            assertEquals("", vm.uiState.value.inputText)
            assertEquals("", vm.uiState.value.draftText)
            assertNull(vm.uiState.value.sendError)
            assertNull(vm.uiState.value.failedMessageId)
            assertFalse(vm.uiState.value.isSending)
            assertTrue(vm.uiState.value.transportUsed.isEmpty())
        }

    @Test
    fun `sendMessage — failed-message lookup failure keeps the send error`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            coEvery { repository.sendMessage(any(), any(), any(), any()) } coAnswers {
                every { repository.observeLatestMessages(any(), any()) } returns
                    flow { throw IllegalStateException("failed-message lookup failed") }
                Result.failure(IllegalStateException("send failed"))
            }

            vm.onInputChanged("hello")
            vm.sendMessage()
            advanceUntilIdle()

            assertEquals("hello", vm.uiState.value.inputText)
            assertNotNull(vm.uiState.value.sendError)
            assertNull(vm.uiState.value.failedMessageId)
            assertFalse(vm.uiState.value.isSending)
        }
}
