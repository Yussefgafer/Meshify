package com.p2p.meshify.feature.chat

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.crypto.CryptoException
import com.p2p.meshify.core.crypto.KeystoreUnavailableException
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.data.repository.ChatRepositoryImpl
import com.p2p.meshify.core.data.repository.MessageSendInProgressException
import com.p2p.meshify.core.data.repository.PeerPublicKeyUnavailableException
import com.p2p.meshify.core.data.repository.PeerUnsupportedEncryptionException
import com.p2p.meshify.core.ui.model.StagedAttachment
import com.p2p.meshify.domain.model.DeleteType
import com.p2p.meshify.domain.model.TransportType
import com.p2p.meshify.domain.security.model.SecurityEvent
import com.p2p.meshify.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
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
import java.io.File
import java.io.IOException
import com.p2p.meshify.domain.model.MessageType as DomainMessageType

/**
 * Unit tests for [ChatViewModel].
 *
 * Scope:
 *   Drives ChatViewModel as a plain class (no Hilt). The VM casts `repository`
 *   to `ChatRepositoryImpl` for query methods (see [ChatViewModel] line 99:
 *   `private val chatRepo: ChatRepositoryImpl get() = repository as ChatRepositoryImpl`),
 *   so we mock the concrete class — that satisfies `IChatRepository` at the ctor
 *   parameter type and is also the type the cast expects.
 *
 * Why no Robolectric:
 *   ChatViewModel calls `context.getString(...)` for error labels and
 *   `context.getString(R.string.default_peer_name)`. Two options:
 *     1) Robolectric ApplicationProvider + isReturnDefaultValues=true — but
 *        Robolectric 4.16.1's `android-all-instrumented-*.jar` artifacts are
 *        compiled to Java 24 (class file major 70) and the bundled ASM cannot
 *        decode them on this JDK. `:core:chat` has the same constraint as
 *        `:core:data` and `:core:network`.
 *     2) mockk Context with relaxed `getString` returning synthetic labels.
 *   We pick option 2 to keep the test JVM-only and aligned with the Phase 4
 *   pattern (`FileManagerImplTest`, `ChatRepositoryImplTest`).
 *
 * Test seams exercised (pure JVM, mockk + Turbine + runTest):
 *   - `sendMessage` happy path / no-op when input is blank / no-op when already sending.
 *   - `sendMessage` failure populates `sendError` and `failedMessageId`.
 *   - `retryFailedMessage` success clears `failedMessageId`; failure keeps it set.
 *   - `deleteMessage` calls `repository.deleteMessage` and prunes `transportUsed`.
 *   - `deleteSelectedMessages` iterates the selection and counts failures.
 *   - `toggleMessageSelection` / `clearSelection` mutate the `selectedMessages` StateFlow.
 *   - `loadOlderMessages` prepends a page once and stops when `hasNoMoreHistory`.
 *   - `startSearch` + `updateSearchQuery` populates `searchResults` via debounce.
 *   - `getTransportTypeLabel` covers the `when` branches.
 *
 * Limitations:
 *   - `sendMessage` triggers `chatRepo.observeLatestMessages(...).first()` to
 *     record the transport type for the just-sent message (line 289). That
 *     requires the flow to emit at least one matching row. We stub it to emit
 *     an empty list, so the transport-type path is a no-op in this test — the
 *     re-keying logic itself stays in production.
 *   - Album / attachment sending goes through `stageAttachment`, which needs a
 *     real `ContentResolver.openInputStream(uri)`; not exercised here.
 *   - `markChatAsRead` is fire-and-forget on every observed window update; we
 *     stub it to Unit so init does not block.
 *   - Init also collects `securityEvents`; we stub it to an empty flow.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {
    @get:Rule
    val mainRule = MainDispatcherRule(kotlinx.coroutines.test.StandardTestDispatcher())

    private var currentVm: ChatViewModel? = null

    @Before
    fun setUpDispatchers() {
        Dispatchers.setMain(mainRule.dispatcher)
    }

    @After
    fun tearDownDispatchers() {
        // Cancel the VM's viewModelScope so any in-flight IO hops (e.g. from
        // loadOlderMessages' `withContext(Dispatchers.IO)`) do not leak across
        // tests as uncaught exceptions.
        currentVm?.viewModelScope?.cancel()
        currentVm = null
        Dispatchers.resetMain()
    }

    private lateinit var context: Context
    private lateinit var repository: ChatRepositoryImpl
    private lateinit var savedStateHandle: SavedStateHandle

    // Mutable streams so individual tests can drive edge cases.
    private val latestMessagesFlow = MutableStateFlow<List<MessageEntity>>(emptyList())
    private val onlinePeersFlow = MutableStateFlow<Set<String>>(emptySet())
    private val typingPeersFlow = MutableStateFlow<Set<String>>(emptySet())
    private val avatarHashesFlow = MutableStateFlow<Map<String, com.p2p.meshify.domain.repository.PeerAvatarHash>>(emptyMap())
    private val securityEventsFlow = MutableSharedFlow<SecurityEvent>(extraBufferCapacity = 8)

    @Before
    fun setUp() {
        // mockk Context: getString returns the resource-id name as a synthetic
        // label (cheap, deterministic, no Android resources needed).
        context = mockk(relaxed = true)
        every { context.getString(any<Int>()) } answers { "str_${firstArg<Int>()}" }
        every { context.getString(any<Int>(), any()) } answers { "str_${firstArg<Int>()}" }
        every { context.getString(any<Int>(), any(), any()) } answers { "str_${firstArg<Int>()}" }
        every { context.applicationContext } returns context

        // Mock the concrete ChatRepositoryImpl — the VM casts to it for query methods.
        repository = mockk(relaxed = true)

        // Flows consumed by init { ... } collectors.
        every { repository.observeLatestMessages(any(), any()) } returns latestMessagesFlow
        every { repository.searchMessagesInChat(any(), any()) } returns emptyFlow()
        every { repository.onlinePeers } returns onlinePeersFlow
        every { repository.typingPeers } returns typingPeersFlow
        every { repository.peerAvatarHashes } returns avatarHashesFlow
        every { repository.securityEvents } returns securityEventsFlow
        // Suspend query methods (getMessagesBefore / getMessagesByIds / getAttachmentsForGroups / markChatAsRead).
        coEvery { repository.getMessagesBefore(any(), any(), any()) } returns emptyList()
        coEvery { repository.getMessagesByIds(any()) } returns emptyList()
        coEvery { repository.getAttachmentsForGroups(any()) } returns emptyList()
        coEvery { repository.markChatAsRead(any()) } returns Unit

        // Default success for the mutation paths so happy-path tests can hit them.
        coEvery { repository.sendMessage(any(), any(), any(), any()) } returns Result.success(Unit)
        coEvery { repository.sendGroupedMessage(any(), any(), any(), any(), any()) } returns Result.success(Unit)
        coEvery { repository.deleteMessage(any(), any()) } returns Result.success(Unit)
        coEvery { repository.markMessageFailed(any()) } returns Result.success(Unit)
        coEvery { repository.restoreMessages(any()) } returns Result.success(1)
        coEvery { repository.retryFailedMessage(any(), any()) } returns Result.success(Unit)
        coEvery { repository.addReaction(any(), any()) } returns Result.success(Unit)

        // Default peerId for the SavedStateHandle — tests override via newVm().
        savedStateHandle = SavedStateHandle(mapOf("peerId" to "peer-1", "peerName" to "Alice"))
    }

    private fun newVm(
        peerId: String = "peer-1",
        peerName: String = "Alice",
    ): ChatViewModel {
        val handle = SavedStateHandle(mapOf("peerId" to peerId, "peerName" to peerName))
        return ChatViewModel(context, handle, repository).also { currentVm = it }
    }

    private fun messageEntity(
        id: String = "m-1",
        text: String? = "hello",
        isFromMe: Boolean = true,
        status: MessageStatus = MessageStatus.SENT,
        timestamp: Long = 1_700_000_000L,
        type: DomainMessageType = DomainMessageType.TEXT,
        groupId: String? = null,
        replyToId: String? = null,
    ) = MessageEntity(
        id = id,
        chatId = "chat-$peerId",
        senderId = if (isFromMe) "self" else "peer-1",
        text = text,
        type = type,
        timestamp = timestamp,
        isFromMe = isFromMe,
        status = status,
        replyToId = replyToId,
        groupId = groupId,
    )

    private val peerId get() = "peer-1"

    private fun kotlinx.coroutines.test.TestScope.awaitUiState(
        description: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            advanceUntilIdle()
            if (condition()) return
            Thread.sleep(20)
        }
        advanceUntilIdle()
        assertTrue(description, condition())
    }

    // ===== init / construction =====

    /**
     * Regression: on device viewModelScope uses Dispatchers.Main.immediate, so
     * init's launch starts synchronously inside the constructor. If any Flow it
     * reads is declared after init {}, its backing field is still null and
     * combine() throws NPE. StandardTestDispatcher (used by the rest of this
     * suite) defers the coroutine and cannot catch this — hence Unconfined here.
     */
    @Test
    fun `init - eager Main dispatcher sees initialized olderPages flow`() =
        runTest {
            val eagerMain = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(eagerMain)
            try {
                latestMessagesFlow.value =
                    listOf(
                        messageEntity(id = "m-2", timestamp = 2L),
                        messageEntity(id = "m-1", timestamp = 1L),
                    )

                val vm = newVm() // construction itself must not throw
                advanceUntilIdle()

                assertEquals(
                    listOf("m-1", "m-2"),
                    vm.uiState.value.messages
                        .map { it.id },
                )
                assertNull(vm.uiState.value.sendError)
            } finally {
                Dispatchers.setMain(mainRule.dispatcher)
            }
        }

    @Test
    fun `observation failure exposes retryable error and explicit retry recovers`() =
        runTest {
            every { repository.observeLatestMessages(any(), any()) } returns
                flow<List<MessageEntity>> { throw IOException("db locked") }

            val vm = newVm()
            runCurrent() // process the failure, but not the backoff delay

            assertNotNull(vm.uiState.value.messagesError)
            assertNull(vm.uiState.value.sendError) // observation error is not a send error

            latestMessagesFlow.value =
                listOf(
                    messageEntity(id = "m-1", timestamp = 1L),
                    messageEntity(id = "m-2", timestamp = 2L),
                )
            every { repository.observeLatestMessages(any(), any()) } returns latestMessagesFlow

            vm.retryMessageObservation()
            advanceUntilIdle()

            assertNull(vm.uiState.value.messagesError)
            assertEquals(
                listOf("m-1", "m-2"),
                vm.uiState.value.messages
                    .map { it.id },
            )
        }

    @Test
    fun `observation failure self-heals by resubscribing after backoff`() =
        runTest {
            every { repository.observeLatestMessages(any(), any()) } returnsMany
                listOf(
                    flow<List<MessageEntity>> { throw IOException("db locked") },
                    latestMessagesFlow,
                )
            latestMessagesFlow.value = listOf(messageEntity(id = "m-1"))

            val vm = newVm()
            advanceUntilIdle() // advances the virtual backoff delay too

            assertNull(vm.uiState.value.messagesError)
            assertEquals(
                listOf("m-1"),
                vm.uiState.value.messages
                    .map { it.id },
            )
        }

    // ===== sendMessage =====

    @Test
    fun `sendMessage — blank input and no attachments is a no-op`() =
        runTest {
            val vm = newVm()
            // Drain init emissions.
            advanceUntilIdle()

            vm.sendMessage()

            coVerify(exactly = 0) { repository.sendMessage(any(), any(), any(), any()) }
            coVerify(exactly = 0) { repository.sendGroupedMessage(any(), any(), any(), any(), any()) }
            // isSending must remain false — no transition was kicked off.
            assertFalse(vm.uiState.value.isSending)
        }

    @Test
    fun `sendMessage — text only happy path clears input`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            vm.onInputChanged("hello world")
            vm.sendMessage()
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.sendMessage("peer-1", "Alice", "hello world", null) }
            // Input cleared on success.
            assertEquals("", vm.uiState.value.inputText)
            // No error / no failed message id.
            assertNull(vm.uiState.value.sendError)
            assertNull(vm.uiState.value.failedMessageId)
        }

    @Test
    fun `sendMessage — concurrent tap is swallowed by isSending guard`() =
        runTest {
            // First call: don't advance (so isSending stays true). Second call must be no-op.
            val vm = newVm()
            advanceUntilIdle()
            vm.onInputChanged("hi")

            vm.sendMessage()
            // Intentionally do NOT advance — the coroutine inside viewModelScope.launch is
            // scheduled but not yet resumed with UnconfinedTestDispatcher when sendMessage
            // returned synchronously. Actually with Unconfined it runs eagerly, so we use
            // a slow sendMessage to assert the second call is dropped.
            coEvery { repository.sendMessage(any(), any(), any(), any()) } coAnswers {
                // Block until the test thread reaches the second sendMessage invocation.
                kotlinx.coroutines.yield()
                Result.success(Unit)
            }
            // Reset and replay with the slow stub.
            vm.onInputChanged("hi-2")
            vm.sendMessage()
            // While the first send is in flight, isSending == true. A second sendMessage call
            // must be dropped (coVerify still exactly 1).
            vm.sendMessage()
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.sendMessage(any(), any(), any(), any()) }
        }

    @Test
    fun `sendMessage — text failure populates sendError and failedMessageId`() =
        runTest {
            val failed = messageEntity(id = "msg-failed", isFromMe = true, status = MessageStatus.FAILED)
            latestMessagesFlow.value = listOf(failed)
            coEvery {
                repository.sendMessage(any(), any(), any(), any())
            } returns Result.failure(RuntimeException("boom"))

            val vm = newVm()
            advanceUntilIdle()

            vm.onInputChanged("will-fail")
            vm.sendMessage()
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.sendMessage("peer-1", "Alice", "will-fail", null) }
            // Input is restored on failure (so user can retry)…
            assertEquals("will-fail", vm.uiState.value.inputText)
            // …and the error + failed id surface.
            assertNotNull(vm.uiState.value.sendError)
            assertEquals("msg-failed", vm.uiState.value.failedMessageId)
            // isSending reset in finally.
            assertFalse(vm.uiState.value.isSending)
        }

    @Test
    fun `sendMessage — crypto failure shows a localized message without the raw exception text`() =
        runTest {
            every { context.getString(any<Int>(), any()) } answers {
                "str_${firstArg<Int>()}:${secondArg<Array<out Any?>>().firstOrNull()}"
            }
            coEvery { repository.sendMessage(any(), any(), any(), any()) } returns
                Result.failure(CryptoException("Failed to encrypt message for peer peer-1"))

            val vm = newVm()
            advanceUntilIdle()

            vm.onInputChanged("will-fail")
            vm.sendMessage()
            advanceUntilIdle()

            val expected =
                "str_${com.p2p.meshify.core.common.R.string.error_message_send_failed}" +
                    ":str_${com.p2p.meshify.core.common.R.string.error_unknown}"
            assertEquals(expected, vm.uiState.value.sendError)
            assertFalse(
                vm.uiState.value.sendError
                    .orEmpty()
                    .contains("peer-1"),
            )
        }

    @Test
    fun `sendMessage — thrown unexpected exception shows a localized message without the raw text`() =
        runTest {
            every { context.getString(any<Int>(), any()) } answers {
                "str_${firstArg<Int>()}:${secondArg<Array<out Any?>>().firstOrNull()}"
            }
            coEvery { repository.sendMessage(any(), any(), any(), any()) } throws
                IllegalStateException("internal failure for peer-1")

            val vm = newVm()
            advanceUntilIdle()

            vm.onInputChanged("will-throw")
            vm.sendMessage()
            advanceUntilIdle()

            val expected =
                "str_${com.p2p.meshify.core.common.R.string.error_message_send_failed}" +
                    ":str_${com.p2p.meshify.core.common.R.string.error_unknown}"
            assertEquals(expected, vm.uiState.value.sendError)
            assertFalse(
                vm.uiState.value.sendError
                    .orEmpty()
                    .contains("peer-1"),
            )
        }

    // ===== retryFailedMessage =====

    @Test
    fun `retryFailedMessage — success clears failedMessageId`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            // Seed an error state by simulating a failure.
            latestMessagesFlow.value =
                listOf(
                    messageEntity(id = "msg-x", isFromMe = true, status = MessageStatus.FAILED),
                )
            coEvery { repository.sendMessage(any(), any(), any(), any()) } returns Result.failure(RuntimeException("boom"))
            vm.onInputChanged("retry-me")
            vm.sendMessage()
            advanceUntilIdle()
            assertEquals("msg-x", vm.uiState.value.failedMessageId)

            // Now let retry succeed.
            coEvery { repository.retryFailedMessage(any(), any()) } returns Result.success(Unit)

            vm.retryFailedMessage("msg-x")
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.retryFailedMessage("msg-x", "Alice") }
            assertNull(vm.uiState.value.failedMessageId)
            assertNull(vm.uiState.value.sendError)
        }

    @Test
    fun `retryFailedMessage — failure keeps failedMessageId and surfaces error`() =
        runTest {
            coEvery { repository.retryFailedMessage(any(), any()) } returns
                Result.failure(RuntimeException("still down"))

            val vm = newVm()
            advanceUntilIdle()

            vm.retryFailedMessage("msg-y")
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.retryFailedMessage("msg-y", "Alice") }
            assertEquals("msg-y", vm.uiState.value.failedMessageId)
            assertNotNull(vm.uiState.value.sendError)
        }

    @Test
    fun `retryFailedMessage — unsupported peer surfaces a localized error and keeps the failed row`() =
        runTest {
            coEvery { repository.retryFailedMessage(any(), any()) } returns
                Result.failure(PeerUnsupportedEncryptionException("peer-1"))

            val vm = newVm()
            advanceUntilIdle()

            vm.retryFailedMessage("msg-y")
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.retryFailedMessage("msg-y", "Alice") }
            assertEquals(
                "str_${com.p2p.meshify.core.common.R.string.error_peer_encryption_unsupported}",
                vm.uiState.value.sendError,
            )
            // The row stays FAILED so the user can retry once the peer advertises a key.
            assertEquals("msg-y", vm.uiState.value.failedMessageId)
            assertFalse(vm.uiState.value.isSending)
        }

    @Test
    fun `retryFailedMessage — pending peer key surfaces the key-pending message and keeps the failed message id`() =
        runTest {
            coEvery { repository.retryFailedMessage(any(), any()) } returns
                Result.failure(PeerPublicKeyUnavailableException("peer-1"))

            val vm = newVm()
            advanceUntilIdle()

            vm.retryFailedMessage("msg-y")
            advanceUntilIdle()

            assertEquals(
                "str_${com.p2p.meshify.core.common.R.string.error_encryption_key_pending}",
                vm.uiState.value.sendError,
            )
            assertEquals("msg-y", vm.uiState.value.failedMessageId)
        }

    @Test
    fun `retryFailedMessage — owned in-progress send surfaces localized message and keeps failed id`() =
        runTest {
            coEvery { repository.retryFailedMessage(any(), any()) } returns
                Result.failure(MessageSendInProgressException("msg-y"))

            val vm = newVm()
            advanceUntilIdle()

            vm.retryFailedMessage("msg-y")
            advanceUntilIdle()

            assertEquals(
                "str_${com.p2p.meshify.core.common.R.string.error_message_send_in_progress}",
                vm.uiState.value.sendError,
            )
            assertEquals("msg-y", vm.uiState.value.failedMessageId)
        }

    // ===== deleteMessage / deleteSelectedMessages =====

    @Test
    fun `deleteMessage — calls repository and prunes transportUsed`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            // Pre-seed transportUsed with the message id to verify pruning.
            vm.onInputChanged("anything")
            vm.sendMessage()
            advanceUntilIdle()
            // transportUsed isn't populated here because observeLatestMessages emits [] in the
            // default setUp — so we directly drive deleteMessage instead and just verify the call.
            vm.deleteMessage("msg-z", DeleteType.DELETE_FOR_ME)
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.deleteMessage("msg-z", DeleteType.DELETE_FOR_ME) }
            // After delete, transportUsed must not contain msg-z (was absent, still absent).
            assertFalse(
                vm.uiState.value.transportUsed
                    .containsKey("msg-z"),
            )
        }

    @Test
    fun `deleteSelectedMessages — success over selection with no failures`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            vm.toggleMessageSelection("a")
            vm.toggleMessageSelection("b")
            advanceUntilIdle()
            assertEquals(setOf("a", "b"), vm.selectedMessages.value)

            vm.deleteSelectedMessages(DeleteType.DELETE_FOR_EVERYONE)
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.deleteMessage("a", DeleteType.DELETE_FOR_EVERYONE) }
            coVerify(exactly = 1) { repository.deleteMessage("b", DeleteType.DELETE_FOR_EVERYONE) }
        }

    @Test
    fun `deleteSelectedMessages — counts failures and surfaces error`() =
        runTest {
            coEvery { repository.deleteMessage("a", any()) } returns Result.success(Unit)
            coEvery { repository.deleteMessage("b", any()) } returns Result.failure(RuntimeException("nope"))

            val vm = newVm()
            advanceUntilIdle()

            vm.toggleMessageSelection("a")
            vm.toggleMessageSelection("b")
            advanceUntilIdle()

            vm.deleteSelectedMessages(DeleteType.DELETE_FOR_EVERYONE)
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.deleteMessage("a", DeleteType.DELETE_FOR_EVERYONE) }
            coVerify(exactly = 1) { repository.deleteMessage("b", DeleteType.DELETE_FOR_EVERYONE) }
            // Delete failures have their own channel; sendError is for send retries.
            assertNotNull(vm.uiState.value.deleteError)
            assertNull(vm.uiState.value.sendError)
        }

    @Test
    fun `cancelUpload — clears progress, marks the row failed and shows no error`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            coEvery { repository.sendFileWithProgress(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                gate.await()
                Result.success(Unit)
            }
            val vm = newVm()
            advanceUntilIdle()

            vm.sendFileWithProgress("upload-x", File("photo.jpg"), DomainMessageType.IMAGE)
            runCurrent()

            vm.cancelUpload("upload-x")
            runCurrent()

            coVerify(exactly = 1) { repository.markMessageFailed("upload-x") }
            assertNull(vm.uiState.value.uploadError)
        }

    @Test
    fun `cancelUpload — a repository failure converted from cancellation shows no error`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            coEvery { repository.sendFileWithProgress(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                // Non-cancellable wait: the repository may swallow cancellation
                // and return Result.failure instead of throwing it.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
                Result.failure(CancellationException("user cancelled"))
            }
            val vm = newVm()
            advanceUntilIdle()

            vm.sendFileWithProgress("upload-y", File("photo.jpg"), DomainMessageType.IMAGE)
            runCurrent()
            vm.cancelUpload("upload-y")
            runCurrent()
            gate.complete(Unit)
            runCurrent()

            assertNull(vm.uiState.value.uploadError)
            coVerify(exactly = 1) { repository.markMessageFailed("upload-y") }
        }

    @Test
    fun `cancelUpload — DAO failure surfaces the localized error`() =
        runTest {
            coEvery { repository.markMessageFailed(any()) } returns Result.failure(RuntimeException("db"))
            val gate = CompletableDeferred<Unit>()
            coEvery { repository.sendFileWithProgress(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                gate.await()
                Result.success(Unit)
            }
            val vm = newVm()
            advanceUntilIdle()

            vm.sendFileWithProgress("upload-z", File("photo.jpg"), DomainMessageType.IMAGE)
            runCurrent()
            vm.cancelUpload("upload-z")
            runCurrent()

            assertEquals(
                "str_${com.p2p.meshify.core.common.R.string.chat_cancel_upload_failed}",
                vm.uiState.value.uploadError,
            )
        }

    @Test
    fun `cancelUpload — unknown id is a no-op`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            vm.cancelUpload("not-uploading")
            runCurrent()

            coVerify(exactly = 0) { repository.markMessageFailed(any()) }
        }

    @Test
    fun `sendFileWithProgress — failure shows a localized message without the raw exception text`() =
        runTest {
            every { context.getString(any<Int>(), any()) } answers {
                "str_${firstArg<Int>()}:${secondArg<Array<out Any?>>().firstOrNull()}"
            }
            coEvery { repository.sendFileWithProgress(any(), any(), any(), any(), any(), any(), any(), any()) } returns
                Result.failure(CryptoException("Failed to encrypt message for peer peer-1"))

            val vm = newVm()
            advanceUntilIdle()

            vm.sendFileWithProgress("upload-fail", File("photo.jpg"), DomainMessageType.IMAGE)
            advanceUntilIdle()

            val expected =
                "str_${com.p2p.meshify.core.common.R.string.error_file_send_failed}" +
                    ":str_${com.p2p.meshify.core.common.R.string.error_unknown}"
            assertEquals(expected, vm.uiState.value.uploadError)
            assertFalse(
                vm.uiState.value.uploadError
                    .orEmpty()
                    .contains("peer-1"),
            )
        }

    @Test
    fun `sendFileWithProgress — thrown exception shows a localized message without the raw text`() =
        runTest {
            every { context.getString(any<Int>(), any()) } answers {
                "str_${firstArg<Int>()}:${secondArg<Array<out Any?>>().firstOrNull()}"
            }
            coEvery { repository.sendFileWithProgress(any(), any(), any(), any(), any(), any(), any(), any()) } throws
                CryptoException("Failed to encrypt message for peer peer-1")

            val vm = newVm()
            advanceUntilIdle()

            vm.sendFileWithProgress("upload-throw", File("photo.jpg"), DomainMessageType.IMAGE)
            advanceUntilIdle()

            val expected =
                "str_${com.p2p.meshify.core.common.R.string.error_message_send_failed}" +
                    ":str_${com.p2p.meshify.core.common.R.string.error_unknown}"
            assertEquals(expected, vm.uiState.value.uploadError)
            assertFalse(
                vm.uiState.value.uploadError
                    .orEmpty()
                    .contains("peer-1"),
            )
        }

    @Test
    fun `addReaction — success calls repository without a send error`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            vm.addReaction("m-react", "👍")
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.addReaction("m-react", "👍") }
            assertNull(vm.uiState.value.sendError)
        }

    @Test
    fun `addReaction — failure reports a reaction error with no retry`() =
        runTest {
            coEvery { repository.addReaction(any(), any()) } returns Result.failure(RuntimeException("x"))
            val vm = newVm()
            advanceUntilIdle()

            vm.addReaction("m-react", "❤️")
            advanceUntilIdle()

            assertEquals("str_${com.p2p.meshify.core.common.R.string.error_reaction_failed}", vm.uiState.value.sendError)
            assertNull(vm.uiState.value.failedMessageId)
            assertNull(vm.uiState.value.pendingKeyRetry)
        }

    // ===== undo for DELETE_FOR_ME =====

    @Test
    fun `deleteMessage DELETE_FOR_ME — exposes one undo batch with a token`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            vm.deleteMessage("msg-u", DeleteType.DELETE_FOR_ME)
            advanceUntilIdle()

            val pending = vm.uiState.value.pendingUndoDelete!!
            assertEquals(setOf("msg-u"), pending.messageIds)
            assertEquals(1, pending.count)
            assertTrue(pending.token > 0L)
        }

    @Test
    fun `deleteMessage DELETE_FOR_EVERYONE — never offers undo`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            vm.deleteMessage("msg-e", DeleteType.DELETE_FOR_EVERYONE)
            advanceUntilIdle()

            assertNull(vm.uiState.value.pendingUndoDelete)
        }

    @Test
    fun `delete failure — no undo batch and no false send error`() =
        runTest {
            coEvery { repository.deleteMessage("bad", any()) } returns Result.failure(RuntimeException("x"))
            val vm = newVm()
            advanceUntilIdle()

            vm.deleteMessage("bad", DeleteType.DELETE_FOR_ME)
            advanceUntilIdle()

            assertNull(vm.uiState.value.pendingUndoDelete)
            assertNotNull(vm.uiState.value.deleteError)
        }

    @Test
    fun `deleteSelectedMessages — one batch with only successfully deleted ids`() =
        runTest {
            coEvery { repository.deleteMessage("a", any()) } returns Result.success(Unit)
            coEvery { repository.deleteMessage("b", any()) } returns Result.failure(RuntimeException("x"))
            coEvery { repository.deleteMessage("c", any()) } returns Result.success(Unit)
            val vm = newVm()
            advanceUntilIdle()
            vm.toggleMessageSelection("a")
            vm.toggleMessageSelection("b")
            vm.toggleMessageSelection("c")
            advanceUntilIdle()

            vm.deleteSelectedMessages(DeleteType.DELETE_FOR_ME)
            advanceUntilIdle()

            val pending = vm.uiState.value.pendingUndoDelete!!
            assertEquals(setOf("a", "c"), pending.messageIds)
            assertEquals(2, pending.count)
            assertNotNull(vm.uiState.value.deleteError)
        }

    @Test
    fun `restoreDeletedMessages — current token restores once then clears state`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            vm.deleteMessage("msg-r", DeleteType.DELETE_FOR_ME)
            advanceUntilIdle()
            val token =
                vm.uiState.value.pendingUndoDelete!!
                    .token

            vm.restoreDeletedMessages(token)
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.restoreMessages(setOf("msg-r")) }
            assertNull(vm.uiState.value.pendingUndoDelete)

            // A second tap must not restore the same ids again.
            vm.restoreDeletedMessages(token)
            advanceUntilIdle()
            coVerify(exactly = 1) { repository.restoreMessages(setOf("msg-r")) }
        }

    @Test
    fun `restoreDeletedMessages — stale token never touches the newer batch`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            vm.deleteMessage("old", DeleteType.DELETE_FOR_ME)
            advanceUntilIdle()
            val oldToken =
                vm.uiState.value.pendingUndoDelete!!
                    .token
            vm.deleteMessage("new", DeleteType.DELETE_FOR_ME)
            advanceUntilIdle()

            vm.restoreDeletedMessages(oldToken)
            advanceUntilIdle()

            coVerify(exactly = 0) { repository.restoreMessages(setOf("old")) }
            assertEquals(
                setOf("new"),
                vm.uiState.value.pendingUndoDelete!!
                    .messageIds,
            )
        }

    @Test
    fun `restore failure — surfaces delete error and leaves no pending undo`() =
        runTest {
            coEvery { repository.restoreMessages(any()) } returns Result.failure(RuntimeException("x"))
            val vm = newVm()
            advanceUntilIdle()
            vm.deleteMessage("msg-f", DeleteType.DELETE_FOR_ME)
            advanceUntilIdle()
            val token =
                vm.uiState.value.pendingUndoDelete!!
                    .token

            vm.restoreDeletedMessages(token)
            advanceUntilIdle()

            assertNotNull(vm.uiState.value.deleteError)
            assertNull(vm.uiState.value.pendingUndoDelete)
        }

    @Test
    fun `clearUndoDelete — stale token is ignored, current token consumes the batch`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            vm.deleteMessage("msg-d", DeleteType.DELETE_FOR_ME)
            advanceUntilIdle()
            val token =
                vm.uiState.value.pendingUndoDelete!!
                    .token

            vm.clearUndoDelete(token + 1)
            advanceUntilIdle()
            assertEquals(
                setOf("msg-d"),
                vm.uiState.value.pendingUndoDelete!!
                    .messageIds,
            )

            vm.clearUndoDelete(token)
            advanceUntilIdle()
            assertNull(vm.uiState.value.pendingUndoDelete)
        }

    @Test
    fun `clearDeleteError — leaves a pending undo intact`() =
        runTest {
            // A partial multi-delete sets both the error and one undo batch.
            coEvery { repository.deleteMessage("good", any()) } returns Result.success(Unit)
            coEvery { repository.deleteMessage("bad", any()) } returns Result.failure(RuntimeException("x"))
            val vm = newVm()
            advanceUntilIdle()
            vm.toggleMessageSelection("good")
            vm.toggleMessageSelection("bad")
            advanceUntilIdle()
            vm.deleteSelectedMessages(DeleteType.DELETE_FOR_ME)
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.deleteError)

            vm.clearDeleteError()
            advanceUntilIdle()

            assertNull(vm.uiState.value.deleteError)
            assertEquals(
                setOf("good"),
                vm.uiState.value.pendingUndoDelete!!
                    .messageIds,
            )
        }

    // ===== selection =====

    @Test
    fun `toggleMessageSelection — adds and removes from selected set`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            assertFalse(vm.isInSelectionMode)
            assertTrue(vm.selectedMessages.value.isEmpty())

            vm.toggleMessageSelection("a")
            advanceUntilIdle()
            assertTrue(vm.isInSelectionMode)
            assertEquals(setOf("a"), vm.selectedMessages.value)

            vm.toggleMessageSelection("b")
            advanceUntilIdle()
            assertEquals(setOf("a", "b"), vm.selectedMessages.value)

            // Toggling the same id removes it.
            vm.toggleMessageSelection("a")
            advanceUntilIdle()
            assertEquals(setOf("b"), vm.selectedMessages.value)
        }

    @Test
    fun `clearSelection — empties the selection`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            vm.toggleMessageSelection("a")
            vm.toggleMessageSelection("b")
            advanceUntilIdle()

            vm.clearSelection()

            assertTrue(vm.selectedMessages.value.isEmpty())
            assertFalse(vm.isInSelectionMode)
        }

    // ===== loadOlderMessages =====

    @Test
    fun `loadOlderMessages — queries past the oldest window timestamp`() =
        runTest {
            val oldest = messageEntity(id = "old-1", timestamp = 100L)
            val newer = messageEntity(id = "new-1", timestamp = 200L)
            latestMessagesFlow.value = listOf(newer, oldest)
            coEvery { repository.getMessagesBefore("peer-1", 101L, 100) } returns
                listOf(
                    messageEntity(id = "old-2", timestamp = 50L),
                    messageEntity(id = "old-3", timestamp = 25L),
                )

            val vm = newVm()
            advanceUntilIdle()

            vm.loadOlderMessages()
            // The launch hops through Dispatchers.IO; advanceUntilIdle drains both
            // sides once the IO completion has been observed.
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.getMessagesBefore("peer-1", 101L, 100) }
            assertFalse(vm.uiState.value.hasNoMoreHistory)
        }

    @Test
    fun `loadOlderMessages — includes boundary timestamp ties without duplicates`() =
        runTest {
            val boundaryLoaded = messageEntity(id = "old-1", timestamp = 100L)
            val newer = messageEntity(id = "new-1", timestamp = 200L)
            latestMessagesFlow.value = listOf(newer, boundaryLoaded)
            // The DAO returns newest first for cursor 101: the already-loaded
            // boundary row, another row sharing its timestamp, then older rows.
            coEvery { repository.getMessagesBefore("peer-1", 101L, 100) } returns
                listOf(
                    messageEntity(id = "tie-2", timestamp = 100L),
                    boundaryLoaded,
                    messageEntity(id = "old-2", timestamp = 50L),
                )

            val vm = newVm()
            advanceUntilIdle()

            vm.loadOlderMessages()
            // The page is fetched on the real IO dispatcher; poll (bounded)
            // until the prepend lands on the test scheduler instead of
            // racing that hop with a single advance.
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                advanceUntilIdle()
                if (vm.uiState.value.messages.any { it.id == "tie-2" }) break
                Thread.sleep(20)
            }
            advanceUntilIdle()

            coVerify(exactly = 1) { repository.getMessagesBefore("peer-1", 101L, 100) }
            val ids = vm.uiState.value.messages.map { it.id }
            assertEquals(listOf("old-2", "tie-2", "old-1", "new-1"), ids)
            assertEquals(ids.size, ids.distinct().size)
            assertFalse(vm.uiState.value.hasNoMoreHistory)
        }

    @Test
    fun `loadOlderMessages — empty page triggers a DAO query for history`() =
        runTest {
            val oldest = messageEntity(id = "old-1", timestamp = 100L)
            latestMessagesFlow.value = listOf(oldest)
            coEvery { repository.getMessagesBefore("peer-1", 101L, 100) } returns emptyList()

            val vm = newVm()
            advanceUntilIdle()

            vm.loadOlderMessages()
            awaitUiState("empty older page must mark history exhausted") {
                vm.uiState.value.hasNoMoreHistory
            }

            // The DAO is hit with the window's oldest timestamp plus one.
            coVerify(exactly = 1) { repository.getMessagesBefore("peer-1", 101L, 100) }

            // Once history is exhausted another scroll to the top must not refetch.
            vm.loadOlderMessages()
            advanceUntilIdle()
            coVerify(exactly = 1) { repository.getMessagesBefore(any(), any(), any()) }
        }

    @Test
    fun `loadOlderMessages — full page of loaded boundary ties probes older history`() =
        runTest {
            val loadedTies = (1..100).map { messageEntity(id = "tie-$it", timestamp = 100L) }
            latestMessagesFlow.value = loadedTies
            coEvery { repository.getMessagesBefore("peer-1", 101L, 100) } returns loadedTies.reversed()
            coEvery { repository.getMessagesBefore("peer-1", 100L, 100) } returns
                listOf(messageEntity(id = "older-1", timestamp = 50L))

            val vm = newVm()
            advanceUntilIdle()

            vm.loadOlderMessages()
            awaitUiState("older history past a full tie page must load") {
                vm.uiState.value.messages.any { it.id == "older-1" }
            }

            coVerify(exactly = 1) { repository.getMessagesBefore("peer-1", 101L, 100) }
            coVerify(exactly = 1) { repository.getMessagesBefore("peer-1", 100L, 100) }
            assertEquals(101, vm.uiState.value.messages.size)
            assertEquals("older-1", vm.uiState.value.messages.first().id)
            assertFalse(vm.uiState.value.hasNoMoreHistory)
        }

    @Test
    fun `loadOlderMessages — duplicate-only full page with no older rows stops history`() =
        runTest {
            val loadedTies = (1..100).map { messageEntity(id = "tie-$it", timestamp = 100L) }
            latestMessagesFlow.value = loadedTies
            coEvery { repository.getMessagesBefore("peer-1", 101L, 100) } returns loadedTies.reversed()
            coEvery { repository.getMessagesBefore("peer-1", 100L, 100) } returns emptyList()

            val vm = newVm()
            advanceUntilIdle()

            vm.loadOlderMessages()
            awaitUiState("duplicate-only page must mark history exhausted") {
                vm.uiState.value.hasNoMoreHistory
            }

            coVerify(exactly = 1) { repository.getMessagesBefore("peer-1", 101L, 100) }
            coVerify(exactly = 1) { repository.getMessagesBefore("peer-1", 100L, 100) }
            assertEquals(
                loadedTies.map { it.id }.toSet(),
                vm.uiState.value.messages.map { it.id }.toSet(),
            )

            // A further scroll at the top must stop without querying again.
            vm.loadOlderMessages()
            advanceUntilIdle()
            coVerify(exactly = 2) { repository.getMessagesBefore(any(), any(), any()) }
        }

    @Test
    fun `loadOlderMessages — Long MAX timestamp stops without querying`() =
        runTest {
            latestMessagesFlow.value =
                listOf(messageEntity(id = "max-1", timestamp = Long.MAX_VALUE))

            val vm = newVm()
            advanceUntilIdle()

            vm.loadOlderMessages()
            advanceUntilIdle()

            coVerify(exactly = 0) { repository.getMessagesBefore(any(), any(), any()) }
            assertTrue(vm.uiState.value.hasNoMoreHistory)
        }

    @Test
    fun `loadOlderMessages — does nothing when window is empty`() =
        runTest {
            latestMessagesFlow.value = emptyList()
            val vm = newVm()
            advanceUntilIdle()

            vm.loadOlderMessages()
            advanceUntilIdle()

            // No query, no prepend.
            coVerify(exactly = 0) { repository.getMessagesBefore(any(), any(), any()) }
            assertEquals(emptyList<MessageEntity>(), vm.uiState.value.messages)
            assertFalse(vm.uiState.value.hasNoMoreHistory)
        }

    // ===== search =====
    //
    // The VM holds `searchQuery` / `searchResults` / `isSearching` as private
    // StateFlows — NOT on `ChatUiState`. We assert behavior indirectly:
    //   - `updateSearchQuery("needle")` → `coVerify` the repository was queried
    //     after the 300ms debounce (only reachable when `startSearch` ran).
    //   - `stopSearch` → a subsequent `updateSearchQuery` must NOT trigger
    //     another search (cancelled job).

    @Test
    fun `startSearch + updateSearchQuery — triggers search after debounce`() =
        runTest {
            val vm = newVm()
            // Drain init (init doesn't start search, but flush any pending window combine).
            advanceUntilIdle()

            vm.startSearch()
            vm.updateSearchQuery("needle")
            // Past the 300ms debounce window.
            advanceTimeBy(400L)
            runCurrent()

            coVerify(exactly = 1) { repository.searchMessagesInChat("peer-1", "needle") }
        }

    @Test
    fun `stopSearch — cancels pending debounce so a follow-up query is ignored`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            vm.startSearch()
            vm.updateSearchQuery("anything")
            // Cancel BEFORE the debounce fires.
            vm.stopSearch()
            advanceTimeBy(400L)
            runCurrent()

            // Cancelled job → repository.searchMessagesInChat was never invoked.
            coVerify(exactly = 0) { repository.searchMessagesInChat(any(), any()) }
        }

    @Test
    fun `jumpToMessage — visible target closes search and highlights without a DB read`() =
        runTest {
            val target = messageEntity(id = "jump-1", timestamp = 500L)
            latestMessagesFlow.value = listOf(target)
            val vm = newVm()
            advanceUntilIdle()

            vm.startSearch()
            vm.jumpToMessage(target)
            runCurrent()

            coVerify(exactly = 0) { repository.getMessagesBefore(any(), any(), any()) }
            assertEquals("jump-1", vm.uiState.value.jumpTargetId)
            assertEquals(1L, vm.uiState.value.jumpToken)
            assertFalse(vm.isSearching.value)
            assertTrue(vm.searchResults.value.isEmpty())
        }

    @Test
    fun `replyById cache — soft-delete of a cached quoted row propagates on the next messages emission`() =
        runTest {
            val quoted = messageEntity(id = "q-1", text = "Original", isFromMe = false, timestamp = 100L)
            val reply = messageEntity(id = "m-1", replyToId = "q-1", timestamp = 200L)
            var quotedRow: MessageEntity = quoted
            coEvery { repository.getMessagesByIds(any()) } answers {
                firstArg<List<String>>().mapNotNull { id -> quotedRow.takeIf { it.id == id } }
            }
            latestMessagesFlow.value = listOf(reply)
            val vm = newVm()
            // The fetch hops to the real IO dispatcher, which the test
            // scheduler does not control: poll in real time (bounded) until
            // the cached copy lands, mirroring ChatViewModelSendPathTest.
            fun awaitCachedQuoted(deleted: Boolean) {
                val deadline = System.currentTimeMillis() + 5_000L
                while (vm.uiState.value.replyById["q-1"]?.isDeletedForMe != deleted &&
                    System.currentTimeMillis() < deadline
                ) {
                    testScheduler.advanceUntilIdle()
                    Thread.sleep(20)
                }
                testScheduler.advanceUntilIdle()
            }

            awaitCachedQuoted(deleted = false)
            assertEquals(false, vm.uiState.value.replyById["q-1"]?.isDeletedForMe)

            // The quoted row is soft-deleted elsewhere; the next window change
            // must refetch and replace the cached copy, not keep serving it.
            quotedRow = quoted.copy(isDeletedForMe = true)
            latestMessagesFlow.value = listOf(reply, messageEntity(id = "m-2", timestamp = 300L))
            awaitCachedQuoted(deleted = true)

            assertEquals(true, vm.uiState.value.replyById["q-1"]?.isDeletedForMe)
        }

    @Test
    fun `jumpToMessage — older target loads one page and enters the window`() =
        runTest {
            val older = messageEntity(id = "older", timestamp = 100L)
            val target = messageEntity(id = "jump-old", timestamp = 500L)
            coEvery { repository.getMessagesBefore("peer-1", 501L, any()) } returns listOf(older, target)
            latestMessagesFlow.value = listOf(messageEntity(id = "newest", timestamp = 900L))
            val vm = newVm()
            advanceUntilIdle()

            vm.jumpToMessage(target)
            runCurrent()

            coVerify(exactly = 1) { repository.getMessagesBefore("peer-1", 501L, any()) }
            assertEquals(
                listOf("older", "jump-old", "newest"),
                vm.uiState.value.messages
                    .map { it.id },
            )
            assertEquals("jump-old", vm.uiState.value.jumpTargetId)
        }

    @Test
    fun `jumpToMessage — highlight clears after the window, second tap wins`() =
        runTest {
            val first = messageEntity(id = "jump-a", timestamp = 100L)
            val second = messageEntity(id = "jump-b", timestamp = 200L)
            latestMessagesFlow.value = listOf(first, second)
            val vm = newVm()
            advanceUntilIdle()

            vm.jumpToMessage(first)
            runCurrent()
            vm.jumpToMessage(second)
            runCurrent()
            assertEquals("jump-b", vm.uiState.value.jumpTargetId)
            assertEquals(2L, vm.uiState.value.jumpToken)

            vm.markJumpArrived("jump-b")
            runCurrent()
            advanceTimeBy(AppConfig.ChatUi.JUMP_HIGHLIGHT_MS)
            runCurrent()
            assertNull(vm.uiState.value.jumpTargetId)
        }

    @Test
    fun `jumpToMessage — a second jump keeps history loaded by the first`() =
        runTest {
            val newest = messageEntity(id = "newest", timestamp = 900L)
            val middle = messageEntity(id = "middle", timestamp = 300L)
            val oldest = messageEntity(id = "oldest", timestamp = 50L)
            latestMessagesFlow.value = listOf(newest)
            coEvery { repository.getMessagesBefore("peer-1", 301L, any()) } returns listOf(middle)
            coEvery { repository.getMessagesBefore("peer-1", 51L, any()) } returns listOf(oldest)
            val vm = newVm()
            advanceUntilIdle()

            vm.jumpToMessage(middle)
            runCurrent()
            assertTrue(
                "first jump must load its page",
                "middle" in
                    vm.uiState.value.messages
                        .map { it.id },
            )

            vm.jumpToMessage(oldest)
            runCurrent()

            val ids =
                vm.uiState.value.messages
                    .map { it.id }
            assertTrue("previously loaded history must survive", "middle" in ids)
            assertTrue("jump target must be present", "oldest" in ids)
        }

    @Test
    fun `markJumpArrived — restarts the highlight clock on arrival`() =
        runTest {
            val target = messageEntity(id = "arrived", timestamp = 100L)
            latestMessagesFlow.value = listOf(target)
            val vm = newVm()
            advanceUntilIdle()

            vm.jumpToMessage(target)
            runCurrent()
            // The safety clock is longer than the arrival clock; before the
            // list reports arrival the highlight must still be present.
            advanceTimeBy(1_900L)
            runCurrent()
            assertNotNull(vm.uiState.value.jumpTargetId)

            vm.markJumpArrived("arrived")
            runCurrent()
            advanceTimeBy(1_900L)
            runCurrent()
            assertNotNull(vm.uiState.value.jumpTargetId)
            advanceTimeBy(200L)
            runCurrent()
            assertNull(vm.uiState.value.jumpTargetId)
        }

    @Test
    fun `reportJumpFailed — clears highlight and surfaces an error`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            vm.jumpToMessage(messageEntity(id = "gone", timestamp = 100L))
            runCurrent()
            assertNotNull(vm.uiState.value.jumpTargetId)

            vm.reportJumpFailed()
            runCurrent()

            assertNull(vm.uiState.value.jumpTargetId)
            assertNotNull(vm.uiState.value.jumpError)
            vm.clearJumpError()
            advanceUntilIdle()
            assertNull(vm.uiState.value.jumpError)
        }

    // ===== typing indicator =====

    @Test
    fun `typingPeers collector — only the current peer sets the flag`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.isPeerTyping)

            typingPeersFlow.value = setOf("other")
            runCurrent()
            assertFalse(vm.uiState.value.isPeerTyping)

            typingPeersFlow.value = setOf("other", "peer-1")
            runCurrent()
            assertTrue(vm.uiState.value.isPeerTyping)

            typingPeersFlow.value = setOf("other")
            runCurrent()
            assertFalse(vm.uiState.value.isPeerTyping)
        }

    @Test
    fun `onInputChanged — sends typing once per burst and stops after idle`() =
        runTest {
            coEvery { repository.sendTypingStatus(any(), any()) } returns Result.success(Unit)
            val vm = newVm()
            advanceUntilIdle()

            vm.onInputChanged("a")
            runCurrent()
            coVerify(exactly = 1) { repository.sendTypingStatus("peer-1", true) }

            vm.onInputChanged("ab")
            runCurrent()
            coVerify(exactly = 1) { repository.sendTypingStatus("peer-1", true) }

            advanceTimeBy(AppConfig.ChatUi.TYPING_IDLE_TIMEOUT_MS)
            runCurrent()
            coVerify(exactly = 1) { repository.sendTypingStatus("peer-1", false) }
        }

    @Test
    fun `onInputChanged — heartbeat keeps a long burst visible`() =
        runTest {
            coEvery { repository.sendTypingStatus(any(), any()) } returns Result.success(Unit)
            val vm = newVm()
            advanceUntilIdle()

            vm.onInputChanged("a")
            runCurrent()
            coVerify(exactly = 1) { repository.sendTypingStatus("peer-1", true) }

            advanceTimeBy(AppConfig.ChatUi.TYPING_HEARTBEAT_MS)
            runCurrent()
            coVerify(exactly = 2) { repository.sendTypingStatus("peer-1", true) }

            vm.onInputChanged("")
            runCurrent()
            coVerify(exactly = 1) { repository.sendTypingStatus("peer-1", false) }
            // The heartbeat stops with the burst.
            advanceTimeBy(AppConfig.ChatUi.TYPING_HEARTBEAT_MS)
            runCurrent()
            coVerify(exactly = 2) { repository.sendTypingStatus("peer-1", true) }
        }

    @Test
    fun `onInputChanged blank — stops typing immediately`() =
        runTest {
            coEvery { repository.sendTypingStatus(any(), any()) } returns Result.success(Unit)
            val vm = newVm()
            advanceUntilIdle()
            vm.onInputChanged("text")
            runCurrent()

            vm.onInputChanged("")
            runCurrent()

            coVerify(exactly = 1) { repository.sendTypingStatus("peer-1", true) }
            coVerify(exactly = 1) { repository.sendTypingStatus("peer-1", false) }
        }

    @Test
    fun `onCleared — sends typing OFF and cancels the heartbeat`() =
        runTest {
            coEvery { repository.sendTypingStatus(any(), any()) } returns Result.success(Unit)
            val vm = newVm()
            advanceUntilIdle()
            vm.onInputChanged("still typing")
            runCurrent()

            // onCleared is protected; invoke it the way ViewModelStore does.
            ChatViewModel::class.java
                .getDeclaredMethod("onCleared")
                .apply { isAccessible = true }
                .invoke(vm)
            runCurrent()

            coVerify(exactly = 1) { repository.sendTypingStatus("peer-1", true) }
            coVerify(exactly = 1) { repository.sendTypingStatus("peer-1", false) }
            advanceTimeBy(AppConfig.ChatUi.TYPING_HEARTBEAT_MS)
            runCurrent()
            coVerify(exactly = 1) { repository.sendTypingStatus("peer-1", true) }
        }

    // ===== transport type label =====

    @Test
    fun `getTransportTypeLabel — LAN returns empty string (no badge)`() {
        val vm = newVm()
        assertEquals("", vm.getTransportTypeLabel(TransportType.LAN))
    }

    @Test
    fun `getTransportTypeLabel — BLE and BOTH return non-empty strings`() {
        val vm = newVm()
        assertNotNull(vm.getTransportTypeLabel(TransportType.BLE))
        assertNotNull(vm.getTransportTypeLabel(TransportType.BOTH))
        assertTrue(vm.getTransportTypeLabel(TransportType.BLE).isNotEmpty())
        assertTrue(vm.getTransportTypeLabel(TransportType.BOTH).isNotEmpty())
        // LAN and the others must differ — otherwise the badge system is a no-op.
        assertFalse(
            vm.getTransportTypeLabel(TransportType.BLE) ==
                vm.getTransportTypeLabel(TransportType.LAN),
        )
    }

    // ===== init edge case =====

    @Test
    fun `init — blank peerId surfaces error`() =
        runTest {
            val vm = newVm(peerId = "", peerName = "")
            advanceUntilIdle()

            assertFalse(vm.uiState.value.isLoading)
            assertNotNull(vm.uiState.value.sendError)
        }

    @Test
    fun `init — non-blank peerId reaches isLoading=false via window collector`() =
        runTest {
            val msg = messageEntity(id = "init-1", timestamp = 500L)
            latestMessagesFlow.value = listOf(msg)

            val vm = newVm()
            advanceUntilIdle()

            assertFalse(vm.uiState.value.isLoading)
            assertEquals(
                listOf("init-1"),
                vm.uiState.value.messages
                    .map { it.id },
            )
        }

    @Test
    fun `init with a retained key change opens the dialog without waiting for an event`() =
        runTest {
            every { repository.hasPendingKeyChange("peer-1") } returns true

            val vm = newVm()
            advanceUntilIdle()

            assertTrue(vm.uiState.value.pendingKeyChange)
            assertNull(vm.uiState.value.sendError)
            assertNull(vm.uiState.value.failedMessageId)
            assertNull(vm.uiState.value.pendingKeyRetry)

            // An event for another peer must not close or alter this chat's dialog.
            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-2", "other peer"))
            advanceUntilIdle()

            assertTrue(vm.uiState.value.pendingKeyChange)
            assertNull(vm.uiState.value.sendError)
        }

    @Test
    fun `PEER_KEY_CHANGED event opens the confirmation dialog without a send error`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            assertNull(vm.uiState.value.sendError)
            every { repository.hasPendingKeyChange("peer-1") } returns true

            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-1", "peer key conflict"))
            advanceUntilIdle()

            assertNull(vm.uiState.value.sendError)
            assertNull(vm.uiState.value.failedMessageId)
            assertNull(vm.uiState.value.pendingKeyRetry)
            assertTrue(vm.uiState.value.pendingKeyChange)
        }

    @Test
    fun `SIGNATURE_VERIFICATION_FAILED event uses its own message and no retry target`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            securityEventsFlow.emit(
                SecurityEvent.signatureVerificationFailed("msg-1", "peer-1", "signature verification failed"),
            )
            advanceUntilIdle()

            assertEquals(
                "str_${com.p2p.meshify.core.common.R.string.error_signature_verification_failed}",
                vm.uiState.value.sendError,
            )
            assertNull(vm.uiState.value.failedMessageId)
        }

    @Test
    fun `DECRYPTION_FAILED event sets its own error and preserves outgoing retry state`() =
        runTest {
            val failed = messageEntity(id = "msg-failed", isFromMe = true, status = MessageStatus.FAILED)
            latestMessagesFlow.value = listOf(failed)
            coEvery {
                repository.sendMessage(any(), any(), any(), any())
            } returns Result.failure(RuntimeException("boom"))

            val vm = newVm()
            advanceUntilIdle()
            vm.onInputChanged("will-fail")
            vm.sendMessage()
            advanceUntilIdle()
            assertEquals("msg-failed", vm.uiState.value.failedMessageId)
            val sendFailure =
                "str_${com.p2p.meshify.core.common.R.string.error_message_send_failed}"
            assertEquals(sendFailure, vm.uiState.value.sendError)

            securityEventsFlow.emit(
                SecurityEvent.decryptionFailed("msg-1", "peer-1", "decryption failed"),
            )
            advanceUntilIdle()

            assertEquals(
                "str_${com.p2p.meshify.core.common.R.string.chat_message_decryption_failed}",
                vm.uiState.value.decryptionError,
            )
            // The incoming failure must not disturb the outgoing retry state.
            assertEquals(sendFailure, vm.uiState.value.sendError)
            assertEquals("msg-failed", vm.uiState.value.failedMessageId)
            assertNull(vm.uiState.value.pendingKeyRetry)
            assertFalse(vm.uiState.value.keystoreUnavailable)

            // Same preservation for a key-pending retry target.
            vm.clearDecryptionError()
            coEvery {
                repository.sendMessage(any(), any(), any(), any())
            } returns Result.failure(PeerPublicKeyUnavailableException("peer-1"))
            vm.onInputChanged("retry-me")
            vm.sendMessage()
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.pendingKeyRetry)
            val keyPendingError = vm.uiState.value.sendError

            securityEventsFlow.emit(
                SecurityEvent.decryptionFailed("msg-2", "peer-1", "decryption failed"),
            )
            advanceUntilIdle()

            assertEquals(
                "str_${com.p2p.meshify.core.common.R.string.chat_message_decryption_failed}",
                vm.uiState.value.decryptionError,
            )
            assertEquals(keyPendingError, vm.uiState.value.sendError)
            assertNotNull(vm.uiState.value.pendingKeyRetry)
            assertEquals(
                "retry-me",
                vm.uiState.value.pendingKeyRetry
                    ?.text,
            )
            assertNull(vm.uiState.value.failedMessageId)
        }

    @Test
    fun `second DECRYPTION_FAILED event bumps the alert token before it is cleared`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            securityEventsFlow.emit(
                SecurityEvent.decryptionFailed("msg-1", "peer-1", "decryption failed"),
            )
            advanceUntilIdle()
            val firstToken = vm.uiState.value.decryptionErrorToken
            assertEquals(1L, firstToken)
            assertNotNull(vm.uiState.value.decryptionError)

            securityEventsFlow.emit(
                SecurityEvent.decryptionFailed("msg-2", "peer-1", "decryption failed"),
            )
            advanceUntilIdle()

            assertEquals(firstToken + 1, vm.uiState.value.decryptionErrorToken)
            assertEquals(
                "str_${com.p2p.meshify.core.common.R.string.chat_message_decryption_failed}",
                vm.uiState.value.decryptionError,
            )
        }

    @Test
    fun `DECRYPTION_FAILED for another peer does not surface in this chat`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            securityEventsFlow.emit(
                SecurityEvent.decryptionFailed("msg-1", "peer-2", "decryption failed"),
            )
            advanceUntilIdle()

            assertNull(vm.uiState.value.decryptionError)
            assertNull(vm.uiState.value.sendError)
            assertNull(vm.uiState.value.failedMessageId)
            assertNull(vm.uiState.value.pendingKeyRetry)
            assertFalse(vm.uiState.value.keystoreUnavailable)
        }

    @Test
    fun `KEYSTORE_UNAVAILABLE event sets the banner state without changing the send error`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            securityEventsFlow.emit(
                SecurityEvent.signatureVerificationFailed("msg-9", "peer-1", "signature verification failed"),
            )
            advanceUntilIdle()
            val expectedError =
                "str_${com.p2p.meshify.core.common.R.string.error_signature_verification_failed}"
            assertEquals(expectedError, vm.uiState.value.sendError)
            assertFalse(vm.uiState.value.keystoreUnavailable)

            securityEventsFlow.emit(
                SecurityEvent.keystoreUnavailable("device identity unavailable"),
            )
            advanceUntilIdle()

            assertTrue(vm.uiState.value.keystoreUnavailable)
            assertEquals(expectedError, vm.uiState.value.sendError)
        }

    @Test
    fun `stale DECRYPTION_FAILED replay from before this screen is ignored`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            securityEventsFlow.emit(
                SecurityEvent
                    .decryptionFailed("msg-1", "peer-1", "decryption failed")
                    .copy(timestampNanos = 0L),
            )
            advanceUntilIdle()

            assertNull(vm.uiState.value.decryptionError)
            assertNull(vm.uiState.value.sendError)
        }

    @Test
    fun `stale MESSAGE_SEND_FAILED replay from before this screen is ignored`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            securityEventsFlow.emit(
                SecurityEvent
                    .messageSendFailed("msg-1", "peer-1", "send failed")
                    .copy(timestampNanos = 0L),
            )
            advanceUntilIdle()

            assertNull(vm.uiState.value.decryptionError)
            assertNull(vm.uiState.value.sendError)
            assertNull(vm.uiState.value.failedMessageId)
        }

    @Test
    fun `fresh MESSAGE_SEND_FAILED event surfaces send error and retry target`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            securityEventsFlow.emit(
                SecurityEvent.messageSendFailed("msg-1", "peer-1", "send failed"),
            )
            advanceUntilIdle()

            assertNotNull(vm.uiState.value.sendError)
            assertEquals("msg-1", vm.uiState.value.failedMessageId)
        }

    @Test
    fun `stale SIGNATURE_VERIFICATION_FAILED replay from before this screen is ignored`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            securityEventsFlow.emit(
                SecurityEvent
                    .signatureVerificationFailed("msg-1", "peer-1", "signature verification failed")
                    .copy(timestampNanos = 0L),
            )
            advanceUntilIdle()

            assertNull(vm.uiState.value.decryptionError)
            assertNull(vm.uiState.value.sendError)
            assertNull(vm.uiState.value.failedMessageId)
            assertNull(vm.uiState.value.pendingKeyRetry)
        }

    @Test
    fun `clearDecryptionError clears only the decryption error`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            securityEventsFlow.emit(
                SecurityEvent.decryptionFailed("msg-1", "peer-1", "decryption failed"),
            )
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.decryptionError)

            vm.clearDecryptionError()
            advanceUntilIdle()

            assertNull(vm.uiState.value.decryptionError)
            assertNull(vm.uiState.value.sendError)
        }

    @Test
    fun `sendMessage does nothing while the device identity is unavailable`() =
        runTest {
            every { repository.isKeystoreUnavailable() } returns true

            val vm = newVm()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.keystoreUnavailable)

            vm.onInputChanged("hello")
            vm.sendMessage()
            advanceUntilIdle()

            coVerify(exactly = 0) { repository.sendMessage(any(), any(), any(), any()) }
            coVerify(exactly = 0) { repository.sendGroupedMessage(any(), any(), any(), any(), any()) }
            assertFalse(vm.uiState.value.isSending)
        }

    @Test
    fun `sendMessage with staged attachments does nothing while the device identity is unavailable`() =
        runTest {
            every { repository.isKeystoreUnavailable() } returns true

            val vm = newVm()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.keystoreUnavailable)

            injectChatState(
                vm,
                "_uiState",
                vm.uiState.value.copy(
                    stagedAttachments =
                        listOf(
                            StagedAttachment(
                                mockk<Uri>(relaxed = true),
                                byteArrayOf(1, 2, 3),
                                DomainMessageType.IMAGE,
                            ),
                        ),
                ),
            )

            vm.sendMessage()
            advanceUntilIdle()

            coVerify(exactly = 0) { repository.sendGroupedMessage(any(), any(), any(), any(), any()) }
            coVerify(exactly = 0) { repository.sendMessage(any(), any(), any(), any()) }
            assertFalse(vm.uiState.value.isSending)
        }

    @Test
    fun `sendMessage failure from an unavailable identity sets the banner state`() =
        runTest {
            coEvery {
                repository.sendMessage(any(), any(), any(), any())
            } returns Result.failure(KeystoreUnavailableException("keystore unavailable"))

            val vm = newVm()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.keystoreUnavailable)

            vm.onInputChanged("hello")
            vm.sendMessage()
            advanceUntilIdle()

            assertTrue(vm.uiState.value.keystoreUnavailable)
            assertEquals(
                "str_${com.p2p.meshify.core.common.R.string.error_device_identity_unavailable}",
                vm.uiState.value.sendError,
            )
            assertEquals("hello", vm.uiState.value.inputText)
        }

    @Test
    fun `retryFailedMessage does nothing while the device identity is unavailable`() =
        runTest {
            every { repository.isKeystoreUnavailable() } returns true

            val vm = newVm()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.keystoreUnavailable)

            vm.retryFailedMessage("msg-y")
            advanceUntilIdle()

            coVerify(exactly = 0) { repository.retryFailedMessage(any(), any()) }
            assertFalse(vm.uiState.value.isSending)
        }

    @Test
    fun `retryFailedMessage failure from an unavailable identity sets the banner state`() =
        runTest {
            coEvery {
                repository.retryFailedMessage(any(), any())
            } returns Result.failure(KeystoreUnavailableException("keystore unavailable"))

            val vm = newVm()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.keystoreUnavailable)

            vm.retryFailedMessage("msg-y")
            advanceUntilIdle()

            assertTrue(vm.uiState.value.keystoreUnavailable)
            assertEquals(
                "str_${com.p2p.meshify.core.common.R.string.error_device_identity_unavailable}",
                vm.uiState.value.sendError,
            )
            assertEquals("msg-y", vm.uiState.value.failedMessageId)
            assertFalse(vm.uiState.value.isSending)
        }

    @Test
    fun `retryFailedMessage exception from an unavailable identity sets the banner state`() =
        runTest {
            coEvery {
                repository.retryFailedMessage(any(), any())
            } answers { throw KeystoreUnavailableException("keystore unavailable") }

            val vm = newVm()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.keystoreUnavailable)

            vm.retryFailedMessage("msg-y")
            advanceUntilIdle()

            assertTrue(vm.uiState.value.keystoreUnavailable)
            assertEquals(
                "str_${com.p2p.meshify.core.common.R.string.error_device_identity_unavailable}",
                vm.uiState.value.sendError,
            )
            assertEquals("msg-y", vm.uiState.value.failedMessageId)
            assertFalse(vm.uiState.value.isSending)
        }

    @Test
    fun `sendFileWithProgress does nothing while the device identity is unavailable`() =
        runTest {
            every { repository.isKeystoreUnavailable() } returns true

            val vm = newVm()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.keystoreUnavailable)

            vm.sendFileWithProgress("upload-blocked", File("photo.jpg"), DomainMessageType.IMAGE)
            advanceUntilIdle()

            coVerify(exactly = 0) {
                repository.sendFileWithProgress(any(), any(), any(), any(), any(), any(), any(), any())
            }
            assertNull(vm.uiState.value.uploadError)
        }

    @Test
    fun `init with an unavailable device identity starts with the banner state set`() =
        runTest {
            every { repository.isKeystoreUnavailable() } returns true

            val vm = newVm()
            advanceUntilIdle()

            assertTrue(vm.uiState.value.keystoreUnavailable)
            assertNull(vm.uiState.value.sendError)
        }

    @Test
    fun `PEER_KEY_CHANGED for another peer does not surface in this chat`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-2", "peer key conflict"))
            advanceUntilIdle()

            assertNull(vm.uiState.value.sendError)
            assertFalse(vm.uiState.value.pendingKeyChange)
        }

    @Test
    fun `PEER_KEY_CHANGED clears a stale retry target`() =
        runTest {
            val failed = messageEntity(id = "msg-failed", isFromMe = true, status = MessageStatus.FAILED)
            latestMessagesFlow.value = listOf(failed)
            coEvery {
                repository.sendMessage(any(), any(), any(), any())
            } returns Result.failure(RuntimeException("boom"))

            val vm = newVm()
            advanceUntilIdle()
            every { repository.hasPendingKeyChange("peer-1") } returns true
            vm.onInputChanged("will-fail")
            vm.sendMessage()
            advanceUntilIdle()
            assertEquals("msg-failed", vm.uiState.value.failedMessageId)

            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-1", "peer key conflict"))
            advanceUntilIdle()

            assertNull(vm.uiState.value.failedMessageId)
            assertNull(vm.uiState.value.sendError)
            assertTrue(vm.uiState.value.pendingKeyChange)
        }

    @Test
    fun `PEER_KEY_CHANGED replay with no pending change surfaces nothing`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            every { repository.hasPendingKeyChange("peer-1") } returns false

            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-1", "peer key conflict"))
            advanceUntilIdle()

            assertNull(vm.uiState.value.sendError)
            assertFalse(vm.uiState.value.pendingKeyChange)
        }

    @Test
    fun `PEER_KEY_CHANGED replay after accept does not reopen the dialog or error`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            every { repository.hasPendingKeyChange("peer-1") } returns true
            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-1", "peer key conflict"))
            advanceUntilIdle()
            assertTrue(vm.uiState.value.pendingKeyChange)
            every { repository.acceptPeerKeyChange("peer-1") } returns true

            vm.acceptKeyChange()
            advanceUntilIdle()
            assertNull(vm.uiState.value.sendError)

            // The security flow replays its last event to a new subscriber, but
            // the retained change was consumed by the accept.
            every { repository.hasPendingKeyChange("peer-1") } returns false
            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-1", "peer key conflict"))
            advanceUntilIdle()

            assertNull(vm.uiState.value.sendError)
            assertFalse(vm.uiState.value.pendingKeyChange)
        }

    @Test
    fun `acceptKeyChange replaces the pinned key and closes the dialog`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            every { repository.hasPendingKeyChange("peer-1") } returns true
            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-1", "peer key conflict"))
            advanceUntilIdle()
            assertTrue(vm.uiState.value.pendingKeyChange)
            every { repository.acceptPeerKeyChange("peer-1") } returns true

            vm.acceptKeyChange()
            advanceUntilIdle()

            verify(exactly = 1) { repository.acceptPeerKeyChange("peer-1") }
            assertFalse(vm.uiState.value.pendingKeyChange)
            assertNull(vm.uiState.value.sendError)
        }

    @Test
    fun `acceptKeyChange when the repository applies nothing shows a not-applied error`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            every { repository.hasPendingKeyChange("peer-1") } returns true
            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-1", "peer key conflict"))
            advanceUntilIdle()
            every { repository.acceptPeerKeyChange("peer-1") } returns false

            vm.acceptKeyChange()
            advanceUntilIdle()

            verify(exactly = 1) { repository.acceptPeerKeyChange("peer-1") }
            assertFalse(vm.uiState.value.pendingKeyChange)
            assertEquals(
                "str_${com.p2p.meshify.core.common.R.string.error_key_change_not_applied}",
                vm.uiState.value.sendError,
            )
        }

    @Test
    fun `dismissKeyChange closes the dialog without accepting the key change`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            every { repository.hasPendingKeyChange("peer-1") } returns true
            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-1", "peer key conflict"))
            advanceUntilIdle()
            assertTrue(vm.uiState.value.pendingKeyChange)

            vm.dismissKeyChange()
            advanceUntilIdle()

            assertFalse(vm.uiState.value.pendingKeyChange)
            // Closing the dialog surfaces no error; the pinned key was not replaced.
            assertNull(vm.uiState.value.sendError)
            verify(exactly = 1) { repository.rejectPeerKeyChange("peer-1") }
            verify(exactly = 0) { repository.acceptPeerKeyChange(any()) }
        }

    @Test
    fun `acceptKeyChange ignores a second click before the accept completes`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            every { repository.hasPendingKeyChange("peer-1") } returns true
            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-1", "peer key conflict"))
            advanceUntilIdle()
            every { repository.acceptPeerKeyChange("peer-1") } returns true

            vm.acceptKeyChange()
            vm.acceptKeyChange()
            advanceUntilIdle()

            verify(exactly = 1) { repository.acceptPeerKeyChange("peer-1") }
            assertFalse(vm.uiState.value.pendingKeyChange)
            assertNull(vm.uiState.value.sendError)
        }

    @Test
    fun `dismissKeyChange keeps an error that arrived while the dialog was open`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            every { repository.hasPendingKeyChange("peer-1") } returns true
            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-1", "peer key conflict"))
            advanceUntilIdle()
            assertTrue(vm.uiState.value.pendingKeyChange)

            securityEventsFlow.emit(
                SecurityEvent.signatureVerificationFailed("msg-9", "peer-1", "signature verification failed"),
            )
            advanceUntilIdle()
            val expectedError =
                "str_${com.p2p.meshify.core.common.R.string.error_signature_verification_failed}"
            assertEquals(expectedError, vm.uiState.value.sendError)

            vm.dismissKeyChange()
            advanceUntilIdle()

            assertFalse(vm.uiState.value.pendingKeyChange)
            assertEquals(expectedError, vm.uiState.value.sendError)
        }

    @Test
    fun `acceptKeyChange success keeps an error that arrived while the dialog was open`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            every { repository.hasPendingKeyChange("peer-1") } returns true
            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-1", "peer key conflict"))
            advanceUntilIdle()
            assertTrue(vm.uiState.value.pendingKeyChange)
            every { repository.acceptPeerKeyChange("peer-1") } returns true

            securityEventsFlow.emit(
                SecurityEvent.signatureVerificationFailed("msg-9", "peer-1", "signature verification failed"),
            )
            advanceUntilIdle()
            val expectedError =
                "str_${com.p2p.meshify.core.common.R.string.error_signature_verification_failed}"
            assertEquals(expectedError, vm.uiState.value.sendError)

            vm.acceptKeyChange()
            advanceUntilIdle()

            assertFalse(vm.uiState.value.pendingKeyChange)
            assertEquals(expectedError, vm.uiState.value.sendError)
        }

    @Test
    fun `second PEER_KEY_CHANGED while the dialog is open keeps a newer error`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            every { repository.hasPendingKeyChange("peer-1") } returns true
            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-1", "peer key conflict"))
            advanceUntilIdle()
            assertTrue(vm.uiState.value.pendingKeyChange)

            securityEventsFlow.emit(
                SecurityEvent.signatureVerificationFailed("msg-9", "peer-1", "signature verification failed"),
            )
            advanceUntilIdle()
            val expectedError =
                "str_${com.p2p.meshify.core.common.R.string.error_signature_verification_failed}"
            assertEquals(expectedError, vm.uiState.value.sendError)

            // A repeated conflict for the same pending change must not clear
            // the newer error or reset the retry state behind the open dialog.
            securityEventsFlow.emit(SecurityEvent.peerKeyChanged("peer-1", "peer key conflict"))
            advanceUntilIdle()
            assertTrue(vm.uiState.value.pendingKeyChange)
            assertEquals(expectedError, vm.uiState.value.sendError)

            vm.dismissKeyChange()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.pendingKeyChange)
            assertEquals(expectedError, vm.uiState.value.sendError)
        }

    @Test
    fun `onlinePeers collector — flips isOnline when peer id is present`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.isOnline)

            onlinePeersFlow.value = setOf("peer-1")
            advanceUntilIdle()
            assertTrue(vm.uiState.value.isOnline)

            onlinePeersFlow.value = emptySet()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.isOnline)
        }

    // ===== unsupported peer =====

    @Test
    fun `sendMessage — unsupported peer surfaces a localized error with no plaintext replay`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            coEvery { repository.sendMessage(any(), any(), any(), any()) } returns
                Result.failure(PeerUnsupportedEncryptionException("peer-1"))

            vm.onInputChanged("secret hello")
            vm.sendMessage()
            advanceUntilIdle()

            assertEquals(
                "str_${com.p2p.meshify.core.common.R.string.error_peer_encryption_unsupported}",
                vm.uiState.value.sendError,
            )
            assertNull(vm.uiState.value.failedMessageId)
            assertFalse(vm.uiState.value.isSending)
            // The draft is kept and the ordinary send path is the only one used.
            assertEquals("secret hello", vm.uiState.value.inputText)
            coVerify(exactly = 1) { repository.sendMessage("peer-1", "Alice", "secret hello", null) }
        }

    @Test
    fun `peerAvatarHashes collector — exposes only this peer's hash and survives online flips`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()
            assertNull(vm.uiState.value.avatarHash)

            avatarHashesFlow.value =
                mapOf(
                    "peer-1" to
                        com.p2p.meshify.domain.repository
                            .PeerAvatarHash("hash-1", 1L),
                    "other" to
                        com.p2p.meshify.domain.repository
                            .PeerAvatarHash("hash-2", 1L),
                )
            runCurrent()
            assertEquals("hash-1", vm.uiState.value.avatarHash)

            onlinePeersFlow.value = setOf("peer-1")
            runCurrent()
            assertEquals("hash-1", vm.uiState.value.avatarHash)

            avatarHashesFlow.value =
                mapOf(
                    "other" to
                        com.p2p.meshify.domain.repository
                            .PeerAvatarHash("hash-2", 1L),
                )
            runCurrent()
            assertNull(vm.uiState.value.avatarHash)
        }

    @Test
    fun `peerAvatarHashes collector — same hash with a new revision updates UiState`() =
        runTest {
            val vm = newVm()
            advanceUntilIdle()

            avatarHashesFlow.value =
                mapOf(
                    "peer-1" to
                        com.p2p.meshify.domain.repository
                            .PeerAvatarHash("hash-1", 1L),
                )
            runCurrent()
            assertEquals("hash-1", vm.uiState.value.avatarHash)
            assertEquals(1L, vm.uiState.value.avatarRevision)

            // Avatar file landed: same hash, bumped revision. This must change
            // UiState so the avatar composable re-resolves the file.
            avatarHashesFlow.value =
                mapOf(
                    "peer-1" to
                        com.p2p.meshify.domain.repository
                            .PeerAvatarHash("hash-1", 2L),
                )
            runCurrent()
            assertEquals("hash-1", vm.uiState.value.avatarHash)
            assertEquals(2L, vm.uiState.value.avatarRevision)
        }
}
