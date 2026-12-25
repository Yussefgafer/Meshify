package com.p2p.meshify.feature.chat

import android.content.Context
import android.net.Uri
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageFailureState
import com.p2p.meshify.core.data.repository.ChatRepositoryImpl
import com.p2p.meshify.core.ui.model.StagedAttachment
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.testing.MainDispatcherRule
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatScreenTest {
    @get:Rule val dispatcherRule = MainDispatcherRule(StandardTestDispatcher())

    @get:Rule val compose = createComposeRule()

    private fun createVm(
        peerId: String = "p1",
        latestMessages: Flow<List<MessageEntity>> = MutableStateFlow(emptyList()),
        configureRepository: (ChatRepositoryImpl) -> Unit = {},
    ): ChatViewModel {
        // ChatViewModel casts the repository as ChatRepositoryImpl, so the mock must be the concrete impl
        val impl = mockk<ChatRepositoryImpl>(relaxed = true)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val handle = SavedStateHandle(mapOf("peerId" to peerId, "peerName" to "Ahmed"))
        every { impl.onlinePeers } returns MutableStateFlow(setOf(peerId))
        every { impl.securityEvents } returns kotlinx.coroutines.flow.MutableSharedFlow()
        every { impl.typingPeers } returns MutableStateFlow(emptySet())
        every { impl.peerAvatarHashes } returns
            MutableStateFlow<Map<String, com.p2p.meshify.domain.repository.PeerAvatarHash>>(emptyMap())
        every { impl.observeLatestMessages(any(), any()) } returns latestMessages
        io.mockk.coEvery { impl.getMessagesByIds(any()) } returns emptyList()
        io.mockk.coEvery { impl.getAttachmentsForGroups(any()) } returns emptyList()
        io.mockk.coEvery { impl.getMessagesBefore(any(), any(), any(), any()) } returns emptyList()
        io.mockk.coEvery { impl.markChatAsRead(any()) } returns Unit
        configureRepository(impl)
        return ChatViewModel(context, handle, impl)
    }

    @Test fun `loading shows spinner when messages empty and isLoading`() {
        val vm = createVm()
        injectChatState(vm, "_uiState", ChatUiState(isLoading = true, messages = emptyList()))
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }
        compose.onNode(hasContentDescription("Loading messages")).assertIsDisplayed()
    }

    @Test fun `empty state shows placeholder`() {
        val vm = createVm()
        injectChatState(vm, "_uiState", ChatUiState(isLoading = false, messages = emptyList()))
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }
        compose.onNodeWithText("No messages yet").assertIsDisplayed()
    }

    @Test fun `decryption failure shows a dismissible snackbar`() {
        val vm = createVm()
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(
                isLoading = false,
                messages = emptyList(),
                decryptionError = "Couldn't decrypt this message",
            ),
        )
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }

        compose.onNodeWithText("Couldn't decrypt this message").assertIsDisplayed()
    }

    @Test fun `keystore unavailable banner shows when device identity is unavailable`() {
        val vm = createVm()
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(isLoading = false, messages = emptyList(), keystoreUnavailable = true),
        )
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }
        compose
            .onNodeWithText(
                "This device could not load its own security key. Messages cannot be sent until the device storage is working again.",
            ).assertIsDisplayed()
        compose
            .onNodeWithText("Clear app data (this erases your chats and keys), or uninstall and reinstall the app to create a new device key. Messages remain blocked until then.")
            .assertIsDisplayed()
    }

    @Test fun `keystore unavailable banner shows over a non-empty message list`() {
        val vm = createVm()
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(
                isLoading = false,
                messages =
                    listOf(
                        MessageEntity(
                            id = "m1",
                            chatId = "p1",
                            senderId = "peer",
                            text = "Hi",
                            timestamp = 1,
                            isFromMe = false,
                        ),
                    ),
                keystoreUnavailable = true,
            ),
        )
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }
        compose
            .onNodeWithText(
                "This device could not load its own security key. Messages cannot be sent until the device storage is working again.",
            ).assertIsDisplayed()
        compose.onNodeWithText("Hi").assertIsDisplayed()
    }

    @Test fun `keystore unavailable banner is absent when device identity is available`() {
        val vm = createVm()
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(isLoading = false, messages = emptyList(), keystoreUnavailable = false),
        )
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }
        compose
            .onNodeWithText(
                "This device could not load its own security key. Messages cannot be sent until the device storage is working again.",
            ).assertDoesNotExist()
        compose
            .onNodeWithText("Clear app data (this erases your chats and keys), or uninstall and reinstall the app to create a new device key. Messages remain blocked until then.")
            .assertDoesNotExist()
    }

    @Test fun `send button does not send when the device identity is unavailable`() {
        val vm = createVm()
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(
                isLoading = false,
                messages = emptyList(),
                draftText = "hello",
                inputText = "hello",
                keystoreUnavailable = true,
            ),
        )
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }

        // The send button is disabled in this state, so tap it with a raw touch
        // instead of the semantics click action.
        compose
            .onNodeWithContentDescription("Send")
            .performTouchInput { click() }
        compose.runOnIdle { }

        org.junit.Assert.assertFalse(vm.uiState.value.isSending)
    }

    @Test fun `send button sends when the device identity is available`() {
        val vm = createVm()
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(
                isLoading = false,
                messages = emptyList(),
                draftText = "hello",
                inputText = "hello",
                keystoreUnavailable = false,
            ),
        )
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }

        compose.onNodeWithContentDescription("Send").performClick()

        // sendMessage marks the send in flight synchronously, before its
        // coroutine runs on the (still unadvanced) test dispatcher.
        org.junit.Assert.assertTrue(vm.uiState.value.isSending)
    }

    @Test fun `load error owns empty chat without mixing with no-messages state`() {
        val vm = createVm()
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(isLoading = false, messages = emptyList(), messagesError = "Failed"),
        )
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }
        compose.onNodeWithText("Messages could not be loaded").assertIsDisplayed()
        compose.onNodeWithText("No messages yet").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertIsDisplayed()
    }

    @Test fun `selection mode top bar appears when selectedMessages not empty`() {
        val vm = createVm()
        injectChatState(vm, "_selectedMessages", setOf("m1"))
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(
                isLoading = false,
                messages = listOf(MessageEntity(id = "m1", chatId = "p1", senderId = "me", text = "Hi", timestamp = 0, isFromMe = true)),
            ),
        )
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }
        compose.onNodeWithText("1 selected").assertIsDisplayed()
    }

    @Test fun `search mode shows search field`() {
        val vm = createVm()
        injectChatState(vm, "_isSearching", true)
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }
        compose.onNodeWithText("Search messages…").assertIsDisplayed()
    }

    @Test fun `search highlighting handles dotted capital I without crashing`() {
        // Lowercasing the dotted capital I expands it to two chars, so indices
        // taken from a lowercased copy point past the end of this text.
        val highlightedX = buildHighlightedText("İx", "x", Color.Red)
        org.junit.Assert.assertEquals("İx", highlightedX.text)
        org.junit.Assert.assertEquals(
            listOf(1 to 2),
            highlightedX.spanStyles.map { it.start to it.end },
        )

        val highlightedQuery = buildHighlightedText("İ", "xyz", Color.Red)
        org.junit.Assert.assertEquals("İ", highlightedQuery.text)
        org.junit.Assert.assertTrue(highlightedQuery.spanStyles.isEmpty())
    }

    @Test fun `search highlighting stays case insensitive across repeated matches`() {
        val highlighted = buildHighlightedText("Hello HELLO İstanbul İ", "hello", Color.Red)
        org.junit.Assert.assertEquals("Hello HELLO İstanbul İ", highlighted.text)
        org.junit.Assert.assertEquals(
            listOf(0 to 5, 6 to 11),
            highlighted.spanStyles.map { it.start to it.end },
        )

        val dotted = buildHighlightedText("İstanbul İ", "İ", Color.Red)
        org.junit.Assert.assertEquals(
            listOf(0 to 1, 9 to 10),
            dotted.spanStyles.map { it.start to it.end },
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `clearing loading at the top requests older messages`() {
        val oldest =
            MessageEntity(
                id = "old-1",
                chatId = "p1",
                senderId = "peer",
                text = "old",
                timestamp = 100L,
                isFromMe = false,
            )
        // No window emission yet: the screen starts in its loading state. The
        // first window emission clears loading while the list is at the top;
        // the pagination trigger must then request older history.
        val latestMessages = MutableSharedFlow<List<MessageEntity>>(extraBufferCapacity = 1)
        val queried = CountDownLatch(1)
        val vm =
            createVm(latestMessages = latestMessages) { impl ->
                io.mockk.coEvery { impl.getMessagesBefore("p1", 100L, 101, "old-1") } coAnswers {
                    queried.countDown()
                    emptyList()
                }
            }

        compose.setContent {
            DxTestThemeChat {
                ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {})
            }
        }
        compose.waitForIdle()
        val subscribeDeadline = System.currentTimeMillis() + 5_000L
        while (latestMessages.subscriptionCount.value == 0 &&
            System.currentTimeMillis() < subscribeDeadline
        ) {
            dispatcherRule.dispatcher.scheduler.runCurrent()
            compose.waitForIdle()
            Thread.sleep(20)
        }
        org.junit.Assert.assertEquals(1, latestMessages.subscriptionCount.value)
        org.junit.Assert.assertEquals(
            "pagination must wait while the initial window is still loading",
            1,
            queried.count,
        )

        org.junit.Assert.assertTrue(latestMessages.tryEmit(listOf(oldest)))
        val queryDeadline = System.currentTimeMillis() + 5_000L
        while (queried.count > 0L && System.currentTimeMillis() < queryDeadline) {
            dispatcherRule.dispatcher.scheduler.runCurrent()
            compose.waitForIdle()
            Thread.sleep(20)
        }

        org.junit.Assert.assertEquals(
            "clearing loading at the top must request older messages",
            0,
            queried.count,
        )
    }

    @Test fun `typing during send keeps the extra characters after success`() {
        // The snapshot is the text actually sent; anything appended while the
        // send was in flight is the next draft and must not be wiped.
        org.junit.Assert.assertEquals("world", stripSentPrefix("helloworld", "hello"))
        org.junit.Assert.assertEquals("", stripSentPrefix("hello", "hello"))
        org.junit.Assert.assertNull(stripSentPrefix("hell", "hello"))
    }

    @Test fun `RTL no crash`() {
        val vm = createVm()
        injectChatState(vm, "_uiState", ChatUiState(isLoading = false, messages = emptyList()))
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) }
            }
        }
        compose.onNodeWithText("No messages yet").assertIsDisplayed()
    }

    @Test fun `input bar renders peer name when empty and not sending`() {
        val vm = createVm()
        injectChatState(vm, "_uiState", ChatUiState(isLoading = false, messages = emptyList(), isSending = false))
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }
        compose.onNodeWithText("Ahmed").assertIsDisplayed()
    }

    @Test fun `tap on failed message opens actions without reactions and keeps back from leaving the screen`() {
        val vm = createVm()
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(
                isLoading = false,
                messages =
                    listOf(
                        MessageEntity(
                            id = "m1",
                            chatId = "p1",
                            senderId = "peer",
                            text = "Hi",
                            timestamp = 1,
                            isFromMe = false,
                            failureState = MessageFailureState.DECRYPTION_FAILED,
                        ),
                    ),
            ),
        )
        var backPresses = 0
        var backDispatcher: OnBackPressedDispatcher? = null
        compose.setContent {
            DxTestThemeChat {
                backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
                ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = { backPresses++ })
            }
        }

        compose
            .onNodeWithTag("message_failure_state", useUnmergedTree = true)
            .performTouchInput { click() }
        // combinedClickable postpones onClick by doubleTapTimeoutMillis (300ms);
        // the test clock must pass that window before the handlers run.
        compose.mainClock.advanceTimeBy(401)
        compose.runOnIdle { }

        compose.onNodeWithContentDescription("Thumbs up").assertDoesNotExist()
        compose.onNodeWithContentDescription("Copy").assertDoesNotExist()
        compose.onNodeWithContentDescription("Delete for Everyone").assertIsDisplayed()

        val dispatcher =
            requireNotNull(backDispatcher) {
                "no OnBackPressedDispatcher owner found in the composition"
            }
        compose.runOnUiThread { dispatcher.onBackPressed() }
        compose.runOnIdle { }
        org.junit.Assert.assertEquals(0, backPresses)

        // Once the menu is dismissed, Back reaches the screen again.
        compose.onNodeWithContentDescription("Reply").performClick()
        compose.runOnIdle { }
        compose.runOnUiThread { dispatcher.onBackPressed() }
        compose.runOnIdle { }
        org.junit.Assert.assertEquals(1, backPresses)
    }

    @Test fun `single tap on regular message opens the anchored action card`() {
        val vm = createVm()
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(
                isLoading = false,
                messages =
                    listOf(
                        MessageEntity(
                            id = "m1",
                            chatId = "p1",
                            senderId = "peer",
                            text = "Hi",
                            timestamp = 1,
                            isFromMe = false,
                        ),
                    ),
            ),
        )
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }

        compose.onNodeWithText("Hi").performTouchInput { click() }
        compose.mainClock.advanceTimeBy(401)
        compose.runOnIdle { }

        compose.onNodeWithContentDescription("Thumbs up").assertIsDisplayed()
        compose.onNodeWithContentDescription("Reply").assertIsDisplayed()
        compose.onNodeWithContentDescription("Copy").assertIsDisplayed()
        compose.onNodeWithContentDescription("Delete for Everyone").assertIsDisplayed()
    }

    @Test fun `long press on regular message also opens the anchored action card`() {
        val vm = createVm()
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(
                isLoading = false,
                messages =
                    listOf(
                        MessageEntity(
                            id = "m1",
                            chatId = "p1",
                            senderId = "peer",
                            text = "Hi",
                            timestamp = 1,
                            isFromMe = false,
                        ),
                    ),
            ),
        )
        compose.setContent { DxTestThemeChat { ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = {}) } }

        compose.onNodeWithText("Hi").performTouchInput { longClick() }
        compose.runOnIdle { }

        compose.onNodeWithContentDescription("Thumbs up").assertIsDisplayed()
        compose.onNodeWithContentDescription("Reply").assertIsDisplayed()
    }

    @Test fun `top bar back arrow asks to discard an unsaved draft with staged attachments`() {
        val vm = createVm()
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(
                isLoading = false,
                messages = emptyList(),
                draftText = "unsent draft",
                inputText = "unsent draft",
                stagedAttachments =
                    listOf(
                        StagedAttachment(
                            uri = Uri.parse("content://media/staged"),
                            bytes = byteArrayOf(1, 2, 3),
                            type = MessageType.IMAGE,
                        ),
                    ),
            ),
        )
        var backClicks = 0
        compose.setContent {
            DxTestThemeChat {
                ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = { backClicks++ })
            }
        }

        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { }

        // The arrow takes the same path as system back: confirmation first,
        // and only the dialog's Discard action actually leaves.
        compose.onNodeWithText("Discard Message?").assertIsDisplayed()
        org.junit.Assert.assertEquals(0, backClicks)

        compose.onNodeWithText("Discard").performClick()
        compose.runOnIdle { }
        org.junit.Assert.assertEquals(1, backClicks)
    }

    @Test fun `top bar back arrow asks to discard while staging is in flight`() {
        val vm = createVm()
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(
                isLoading = false,
                messages = emptyList(),
                isStagingAttachment = true,
            ),
        )
        var backClicks = 0
        compose.setContent {
            DxTestThemeChat {
                ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = { backClicks++ })
            }
        }

        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { }

        compose.onNodeWithText("Discard Message?").assertIsDisplayed()
        org.junit.Assert.assertEquals(0, backClicks)
    }

    @Test fun `top bar back arrow leaves a clean chat without confirmation`() {
        val vm = createVm()
        injectChatState(
            vm,
            "_uiState",
            ChatUiState(isLoading = false, messages = emptyList()),
        )
        var backClicks = 0
        compose.setContent {
            DxTestThemeChat {
                ChatScreen(viewModel = vm, peerId = "p1", peerName = "Ahmed", onBackClick = { backClicks++ })
            }
        }

        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { }

        org.junit.Assert.assertEquals(1, backClicks)
        compose.onNodeWithText("Discard Message?").assertDoesNotExist()
    }
}
