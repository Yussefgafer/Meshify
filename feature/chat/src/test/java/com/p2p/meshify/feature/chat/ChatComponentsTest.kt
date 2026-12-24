package com.p2p.meshify.feature.chat

import android.net.Uri
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.LayoutDirection
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageFailureState
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.ui.model.StagedAttachment
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.feature.chat.components.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatComponentsTest {
    @get:Rule val rule = createComposeRule()

    @Test fun `ChatTopBar shows peer and online`() {
        rule.setContent { DxTestThemeChat { ChatTopBar(peerName = "Ahmed", isOnline = true, onBackClick = {}, onSearchClick = {}) } }
        rule.onNodeWithText("Ahmed").assertIsDisplayed()
        rule.onNodeWithText("Online").assertIsDisplayed()
        rule.onNode(hasContentDescription("Search")).assertIsDisplayed()
    }

    @Test fun `ChatTopBar accepts an avatar hash without changing labels`() {
        rule.setContent { DxTestThemeChat { ChatTopBar(peerName = "Sara", avatarHash = "hash-1", isOnline = false, onBackClick = {}) } }
        rule.onNodeWithText("Sara").assertIsDisplayed()
        rule.onNodeWithText("Offline").assertIsDisplayed()
    }

    @Test fun `ChatTopBar shows typing instead of presence`() {
        rule.setContent {
            DxTestThemeChat {
                ChatTopBar(
                    peerName = "Sara",
                    isOnline = true,
                    isPeerTyping = true,
                    onBackClick = {},
                )
            }
        }
        rule.onNodeWithText("typing…").assertIsDisplayed()
        rule.onNodeWithText("Online").assertDoesNotExist()
    }

    @Test fun `ChatTopBar offline label`() {
        rule.setContent { DxTestThemeChat { ChatTopBar(peerName = "Sara", isOnline = false, onBackClick = {}) } }
        rule.onNodeWithText("Offline").assertIsDisplayed()
    }

    @Test fun `SelectionModeTopBar shows count`() {
        rule.setContent {
            DxTestThemeChat { SelectionModeTopBar(selectedCount = 2, onBackClick = {}, onDeleteClick = {}, onCopyClick = {}) }
        }
        rule.onNodeWithText("2 selected").assertIsDisplayed()
    }

    @Test fun `MessageBubble text and time`() {
        val msg =
            MessageEntity(
                id = "1",
                chatId = "c",
                senderId = "me",
                text = "Hello world",
                timestamp = System.currentTimeMillis(),
                isFromMe = true,
                status = MessageStatus.SENT,
            )
        rule.setContent {
            DxTestThemeChat {
                MessageBubble(
                    message = msg,
                    attachments = emptyList(),
                    peerName = "Ahmed",
                    onLongClick = { _ -> },
                    onImageClick = {},
                    onReactionClick = { _: String? -> },
                    onCancelUpload = {},
                )
            }
        }
        rule.onNodeWithText("Hello world").assertIsDisplayed()
    }

    @Test fun `MessageBubble deleted shows placeholder`() {
        val msg =
            MessageEntity(
                id = "2",
                chatId = "c",
                senderId = "peer",
                text = null,
                timestamp = 0,
                isFromMe = false,
                isDeletedForEveryone = true,
            )
        rule.setContent {
            DxTestThemeChat {
                MessageBubble(
                    message = msg,
                    attachments = emptyList(),
                    peerName = "P",
                    onLongClick = { _ -> },
                    onImageClick = {},
                    onReactionClick = { _: String? -> },
                    onCancelUpload = {},
                )
            }
        }
        rule.onNodeWithText("This message was deleted").assertIsDisplayed()
    }

    @Test fun `MessageList decryption failure shows pill instead of bubble`() {
        val healthy =
            MessageEntity(
                id = "healthy-1",
                chatId = "c",
                senderId = "peer",
                text = "Hello",
                timestamp = System.currentTimeMillis(),
                isFromMe = false,
                status = MessageStatus.SENT,
            )
        val failed =
            MessageEntity(
                id = "decrypt-failed-1",
                chatId = "c",
                senderId = "peer",
                text = "[Decryption Failed: Security Error]",
                timestamp = System.currentTimeMillis() + 1,
                isFromMe = false,
                status = MessageStatus.SENT,
                failureState = MessageFailureState.DECRYPTION_FAILED,
            )
        rule.setContent {
            DxTestThemeChat {
                MessageList(
                    attachmentsByGroupId = emptyMap(),
                    replyById = emptyMap(),
                    messages = listOf(healthy, failed),
                    isLoading = false,
                    selectedMessages = emptySet(),
                    uploadProgressMap = emptyMap(),
                    transportUsed = emptyMap(),
                    peerName = "P",
                    onLongClick = { _, _ -> },
                    onClick = { _, _ -> },
                    onImageClick = {},
                    onReaction = { _: String, _: String? -> },
                    onCancelUpload = {},
                )
            }
        }
        rule.onNodeWithTag("message_failure_state", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Couldn't decrypt this message").assertIsDisplayed()
        rule.onNodeWithText("Hello").assertIsDisplayed()
        rule.onNodeWithText("[Decryption Failed: Security Error]").assertDoesNotExist()
    }

    @Test fun `MessageList failure pill forwards click and long-click handlers`() {
        val failed =
            MessageEntity(
                id = "decrypt-failed-2",
                chatId = "c",
                senderId = "peer",
                text = "[Decryption Failed: Security Error]",
                timestamp = System.currentTimeMillis(),
                isFromMe = false,
                status = MessageStatus.SENT,
                failureState = MessageFailureState.DECRYPTION_FAILED,
            )
        var clickedId: String? = null
        var longClickedId: String? = null
        rule.setContent {
            DxTestThemeChat {
                MessageList(
                    attachmentsByGroupId = emptyMap(),
                    replyById = emptyMap(),
                    messages = listOf(failed),
                    isLoading = false,
                    selectedMessages = emptySet(),
                    uploadProgressMap = emptyMap(),
                    transportUsed = emptyMap(),
                    peerName = "P",
                    onLongClick = { message, _ -> longClickedId = message.id },
                    onClick = { message, _ -> clickedId = message.id },
                    onImageClick = {},
                    onReaction = { _: String, _: String? -> },
                    onCancelUpload = {},
                )
            }
        }
        val pill = rule.onNodeWithTag("message_failure_state", useUnmergedTree = true)
        pill.performClick()
        // combinedClickable postpones onClick by doubleTapTimeoutMillis (300ms)
        // to disambiguate a double tap; the injected tap needs the test clock
        // advanced past that window before the handler runs.
        rule.mainClock.advanceTimeBy(401)
        rule.runOnIdle { assertEquals("decrypt-failed-2", clickedId) }
        pill.performTouchInput { longClick() }
        rule.runOnIdle { assertEquals("decrypt-failed-2", longClickedId) }
    }

    @Test fun `MessageBubble with reply shows quote`() {
        val reply = MessageEntity(id = "r1", chatId = "c", senderId = "peer", text = "Original", timestamp = 0, isFromMe = false)
        val msg =
            MessageEntity(id = "m1", chatId = "c", senderId = "me", text = "Reply text", timestamp = 0, isFromMe = true, replyToId = "r1")
        rule.setContent {
            DxTestThemeChat {
                MessageBubble(
                    message = msg,
                    replyMessage = reply,
                    attachments = emptyList(),
                    peerName = "P",
                    onLongClick = { _ -> },
                    onImageClick = {},
                    onReactionClick = { _: String? -> },
                    onCancelUpload = {},
                )
            }
        }
        rule.onNodeWithText("Original").assertIsDisplayed()
        rule.onNodeWithText("Reply text").assertIsDisplayed()
    }

    @Test fun `MessageBubble with deleted quoted message shows deleted placeholder not its text`() {
        val reply =
            MessageEntity(
                id = "r1",
                chatId = "c",
                senderId = "peer",
                text = "Original",
                timestamp = 0,
                isFromMe = false,
                isDeletedForMe = true,
            )
        val msg =
            MessageEntity(id = "m1", chatId = "c", senderId = "me", text = "Reply text", timestamp = 0, isFromMe = true, replyToId = "r1")
        rule.setContent {
            DxTestThemeChat {
                MessageBubble(
                    message = msg,
                    replyMessage = reply,
                    attachments = emptyList(),
                    peerName = "P",
                    onLongClick = { _ -> },
                    onImageClick = {},
                    onReactionClick = { _: String? -> },
                    onCancelUpload = {},
                )
            }
        }
        rule.onNodeWithText("This message was deleted").assertIsDisplayed()
        rule.onNodeWithText("Original").assertDoesNotExist()
        rule.onNodeWithText("Reply text").assertIsDisplayed()
    }

    @Test fun `MessageList prefers fresh deleted quoted row over stale cached reply copy`() {
        // The fresh in-window row is soft-deleted; replyById still caches the
        // pre-delete copy. The quote must show the deleted placeholder, never
        // the stale cached text.
        val freshDeleted =
            MessageEntity(
                id = "r1",
                chatId = "c",
                senderId = "peer",
                text = "Original",
                timestamp = 0,
                isFromMe = false,
                isDeletedForMe = true,
            )
        val staleCached =
            MessageEntity(id = "r1", chatId = "c", senderId = "peer", text = "Original", timestamp = 0, isFromMe = false)
        val msg =
            MessageEntity(id = "m1", chatId = "c", senderId = "me", text = "Reply text", timestamp = 1, isFromMe = true, replyToId = "r1")
        rule.setContent {
            DxTestThemeChat {
                MessageList(
                    attachmentsByGroupId = emptyMap(),
                    replyById = mapOf("r1" to staleCached),
                    messages = listOf(freshDeleted, msg),
                    isLoading = false,
                    selectedMessages = emptySet(),
                    uploadProgressMap = emptyMap(),
                    transportUsed = emptyMap(),
                    peerName = "P",
                    onLongClick = { _, _ -> },
                    onClick = { _, _ -> },
                    onImageClick = {},
                    onReaction = { _: String, _: String? -> },
                    onCancelUpload = {},
                )
            }
        }
        rule.onNodeWithText("This message was deleted").assertIsDisplayed()
        rule.onNodeWithText("Original").assertDoesNotExist()
        rule.onNodeWithText("Reply text").assertIsDisplayed()
    }

    @Test fun `MessageBubble with blank quoted media caption shows media label`() {
        val reply =
            MessageEntity(
                id = "r1",
                chatId = "c",
                senderId = "peer",
                text = "  ",
                timestamp = 0,
                isFromMe = false,
                type = com.p2p.meshify.domain.model.MessageType.IMAGE,
            )
        val msg =
            MessageEntity(id = "m1", chatId = "c", senderId = "me", text = "Reply text", timestamp = 0, isFromMe = true, replyToId = "r1")
        rule.setContent {
            DxTestThemeChat {
                MessageBubble(
                    message = msg,
                    replyMessage = reply,
                    attachments = emptyList(),
                    peerName = "P",
                    onLongClick = { _ -> },
                    onImageClick = {},
                    onReactionClick = { _: String? -> },
                    onCancelUpload = {},
                )
            }
        }
        rule.onNodeWithText("Media").assertIsDisplayed()
        rule.onNodeWithText("Reply text").assertIsDisplayed()
    }

    @Test fun `ReplyIndicator hidden when null`() {
        rule.setContent { DxTestThemeChat { ReplyIndicator(replyTo = null, onDismissClick = {}) } }
        rule.onNodeWithText("Replying to").assertDoesNotExist()
    }

    @Test fun `ReplyIndicator shows reply label when reply present`() {
        val reply = MessageEntity(id = "r", chatId = "c", senderId = "peer", text = "Hi", timestamp = 0, isFromMe = false)
        rule.setContent { DxTestThemeChat { ReplyIndicator(replyTo = reply, onDismissClick = {}) } }
        rule.onNodeWithText("Replying to").assertIsDisplayed()
    }

    @Test fun `ReplyIndicator dismiss button has a close content description`() {
        val reply = MessageEntity(id = "r", chatId = "c", senderId = "peer", text = "Hi", timestamp = 0, isFromMe = false)
        rule.setContent { DxTestThemeChat { ReplyIndicator(replyTo = reply, onDismissClick = {}) } }
        rule.onNode(hasContentDescription("Close")).assertIsDisplayed()
    }

    @Test fun `ScrollToFAB gating visible false does not show`() {
        rule.setContent { DxTestThemeChat { ScrollToFAB(isVisible = false, onScrollToBottom = {}) } }
        // FAB icon description "Scroll to bottom" hidden when not visible -> not displayed
        rule.onNode(hasContentDescription("Scroll to bottom")).assertDoesNotExist()
    }

    @Test fun `ScrollToFAB visible shows`() {
        rule.setContent { DxTestThemeChat { ScrollToFAB(isVisible = true, onScrollToBottom = {}) } }
        rule.onNode(hasContentDescription("Scroll to bottom")).assertIsDisplayed()
    }

    @Test fun `MessageBubble upload progress exposes a cancel action`() {
        val msg =
            MessageEntity(
                id = "upload-1",
                chatId = "c",
                senderId = "me",
                text = "photo.jpg",
                timestamp = System.currentTimeMillis(),
                isFromMe = true,
                status = MessageStatus.SENDING,
            )
        var cancelledId: String? = null
        rule.setContent {
            DxTestThemeChat {
                MessageBubble(
                    message = msg,
                    attachments = emptyList(),
                    peerName = "Ahmed",
                    onLongClick = { _ -> },
                    onImageClick = {},
                    onReactionClick = { _: String? -> },
                    uploadProgress = 45,
                    onCancelUpload = { cancelledId = it },
                )
            }
        }
        rule.onNodeWithContentDescription("Cancel upload").assertIsDisplayed()
        rule.onNodeWithContentDescription("Cancel upload").performClick()
        assertEquals("upload-1", cancelledId)
    }

    @Test fun `MessageBubble single tap forwards click with bubble bounds`() {
        val msg =
            MessageEntity(
                id = "tap",
                chatId = "c",
                senderId = "me",
                text = "Tap me",
                timestamp = System.currentTimeMillis(),
                isFromMe = true,
                status = MessageStatus.SENT,
            )
        var calls = 0
        rule.setContent {
            DxTestThemeChat {
                MessageBubble(
                    message = msg,
                    attachments = emptyList(),
                    peerName = "Ahmed",
                    onLongClick = { _ -> },
                    onClick = { _ -> calls++ },
                    onImageClick = {},
                    onReactionClick = { _: String? -> },
                    onCancelUpload = {},
                )
            }
        }
        rule.onNodeWithText("Tap me").performTouchInput { click() }
        // combinedClickable postpones onClick past the double-tap timeout.
        rule.mainClock.advanceTimeBy(401)
        rule.runOnIdle { assertEquals(1, calls) }
    }

    @Test fun `ChatContextMenu reaction picker selects a reaction and clears the active one`() {
        val msg =
            MessageEntity(
                id = "rp",
                chatId = "c",
                senderId = "me",
                text = "React here",
                timestamp = System.currentTimeMillis(),
                isFromMe = true,
                status = MessageStatus.SENT,
            )
        var selected: String? = "unset"
        var currentReaction by mutableStateOf<String?>(null)
        rule.setContent {
            DxTestThemeChat {
                ChatContextMenu(
                    message = msg.copy(reaction = currentReaction),
                    anchorBounds = androidx.compose.ui.geometry.Rect(0f, 0f, 100f, 100f),
                    reactionOptions = listOf("👍", "❤️"),
                    reactionLabels = mapOf("👍" to "Thumbs up", "❤️" to "Heart"),
                    onReactionSelected = { _, reaction -> selected = reaction },
                    onCopy = {},
                    onDismiss = {},
                    onReply = {},
                    onDeleteForEveryone = {},
                )
            }
        }
        rule.onNodeWithContentDescription("Thumbs up").performClick()
        assertEquals("👍", selected)

        // The active reaction is checked; tapping it again clears it.
        currentReaction = "👍"
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Thumbs up").performClick()
        assertEquals(null, selected)

        rule.onNodeWithContentDescription("Reply").assertIsDisplayed()
        rule.onNodeWithContentDescription("Copy").assertIsDisplayed()
        rule.onNodeWithContentDescription("Delete for Everyone").assertIsDisplayed()
        rule.onNodeWithContentDescription("Delete for Me").assertDoesNotExist()
    }

    @Test fun `ChatContextMenu hides copy on a textless message`() {
        val msg =
            MessageEntity(
                id = "media-only",
                chatId = "c",
                senderId = "me",
                text = null,
                timestamp = System.currentTimeMillis(),
                isFromMe = true,
                status = MessageStatus.SENT,
            )
        rule.setContent {
            DxTestThemeChat {
                ChatContextMenu(
                    message = msg,
                    anchorBounds = androidx.compose.ui.geometry.Rect(0f, 0f, 100f, 100f),
                    reactionOptions = listOf("👍"),
                    reactionLabels = mapOf("👍" to "Thumbs up"),
                    onReactionSelected = { _, _ -> },
                    onCopy = {},
                    onDismiss = {},
                    onReply = {},
                    onDeleteForEveryone = {},
                )
            }
        }
        rule.onNodeWithContentDescription("Copy").assertDoesNotExist()
        rule.onNodeWithContentDescription("Reply").assertIsDisplayed()
        rule.onNodeWithContentDescription("Delete for Everyone").assertIsDisplayed()
    }

    @Test fun `DeleteConfirmationDialog single shows`() {
        rule.setContent {
            DxTestThemeChat {
                DeleteConfirmationDialog(
                    action = DeleteAction.Single("id1", com.p2p.meshify.domain.model.DeleteType.DELETE_FOR_ME),
                    onDismiss = {},
                    onConfirm = {},
                )
            }
        }
        rule.onNodeWithText("Delete Message?").assertIsDisplayed()
    }

    @Test fun `DeleteConfirmationDialog for me says the delete is undoable`() {
        rule.setContent {
            DxTestThemeChat {
                DeleteConfirmationDialog(
                    action = DeleteAction.Single("id1", com.p2p.meshify.domain.model.DeleteType.DELETE_FOR_ME),
                    onDismiss = {},
                    onConfirm = {},
                )
            }
        }
        rule.onNodeWithText("You can undo this right after deleting.").assertIsDisplayed()
        rule.onNodeWithText("This action cannot be undone.").assertDoesNotExist()
    }

    @Test fun `DeleteConfirmationDialog for everyone stays irreversible`() {
        rule.setContent {
            DxTestThemeChat {
                DeleteConfirmationDialog(
                    action = DeleteAction.Single("id1", com.p2p.meshify.domain.model.DeleteType.DELETE_FOR_EVERYONE),
                    onDismiss = {},
                    onConfirm = {},
                )
            }
        }
        rule.onNodeWithText("This action cannot be undone.").assertIsDisplayed()
        rule.onNodeWithText("You can undo this right after deleting.").assertDoesNotExist()
    }

    @Test fun `DeleteConfirmationDialog multiple shows plural`() {
        rule.setContent {
            DxTestThemeChat {
                DeleteConfirmationDialog(action = DeleteAction.Multiple(setOf("1", "2")), onDismiss = {}, onConfirm = {})
            }
        }
        rule.onNodeWithText("Delete Messages?").assertIsDisplayed()
    }

    @Test fun `BackConfirmationDialog renders`() {
        rule.setContent { DxTestThemeChat { BackConfirmationDialog(onDismiss = {}, onDiscard = {}) } }
        rule.onNodeWithText("Discard Message?").assertIsDisplayed()
    }

    @Test fun `MessageList empty shows placeholder`() {
        rule.setContent {
            DxTestThemeChat {
                MessageList(
                    attachmentsByGroupId = emptyMap(),
                    replyById = emptyMap(),
                    messages = emptyList(),
                    isLoading = false,
                    selectedMessages = emptySet(),
                    uploadProgressMap = emptyMap(),
                    transportUsed = emptyMap(),
                    peerName = "Ahmed",
                    onLongClick = { _, _ -> },
                    onClick = { _, _ -> },
                    onImageClick = {},
                    onReaction = { _: String, _: String? -> },
                    onCancelUpload = {},
                )
            }
        }
        rule.onNodeWithText("No messages yet").assertIsDisplayed()
    }

    @Test fun `MessageList with three messages shows first and last`() {
        val msgs =
            (0..2).map { i ->
                MessageEntity(
                    id = "$i",
                    chatId = "c",
                    senderId = if (i % 2 == 0) "me" else "peer",
                    text = "Msg $i",
                    timestamp = i.toLong(),
                    isFromMe = i % 2 == 0,
                    status = MessageStatus.SENT,
                )
            }
        rule.setContent {
            DxTestThemeChat {
                MessageList(
                    attachmentsByGroupId = emptyMap(),
                    replyById = emptyMap(),
                    messages = msgs,
                    isLoading = false,
                    selectedMessages = emptySet(),
                    uploadProgressMap = emptyMap(),
                    transportUsed = emptyMap(),
                    peerName = "P",
                    onLongClick = { _, _ -> },
                    onClick = { _, _ -> },
                    onImageClick = {},
                    onReaction = { _: String, _: String? -> },
                    onCancelUpload = {},
                )
            }
        }
        rule.onNodeWithText("Msg 0").assertIsDisplayed()
        rule.onNodeWithText("Msg 2").assertIsDisplayed()
    }

    @Test fun `MessageList groups messages under a Today separator`() {
        val msg =
            MessageEntity(
                id = "today-1",
                chatId = "c",
                senderId = "me",
                text = "Today message",
                timestamp = System.currentTimeMillis(),
                isFromMe = true,
                status = MessageStatus.SENT,
            )
        rule.setContent {
            DxTestThemeChat {
                MessageList(
                    attachmentsByGroupId = emptyMap(),
                    replyById = emptyMap(),
                    messages = listOf(msg),
                    isLoading = false,
                    selectedMessages = emptySet(),
                    uploadProgressMap = emptyMap(),
                    transportUsed = emptyMap(),
                    peerName = "Ahmed",
                    onLongClick = { _, _ -> },
                    onClick = { _, _ -> },
                    onImageClick = {},
                    onReaction = { _, _ -> },
                    onCancelUpload = {},
                )
            }
        }
        rule.onNodeWithText("Today").assertIsDisplayed()
        rule.onNodeWithText("Today message").assertIsDisplayed()
    }

    @Test fun `MessageList hides messages deleted for me`() {
        val msg =
            MessageEntity(
                id = "gone",
                chatId = "c",
                senderId = "peer",
                text = "Hidden message",
                timestamp = System.currentTimeMillis(),
                isFromMe = false,
                isDeletedForMe = true,
            )
        rule.setContent {
            DxTestThemeChat {
                MessageList(
                    attachmentsByGroupId = emptyMap(),
                    replyById = emptyMap(),
                    messages = listOf(msg),
                    isLoading = false,
                    selectedMessages = emptySet(),
                    uploadProgressMap = emptyMap(),
                    transportUsed = emptyMap(),
                    peerName = "Ahmed",
                    onLongClick = { _, _ -> },
                    onClick = { _, _ -> },
                    onImageClick = {},
                    onReaction = { _, _ -> },
                    onCancelUpload = {},
                )
            }
        }
        rule.onNodeWithText("Hidden message").assertDoesNotExist()
        rule.onNodeWithText("No messages yet").assertIsDisplayed()
    }

    @Test fun `ChatInputBar renders attach affordance`() {
        rule.setContent {
            DxTestThemeChat {
                ChatInputBar(
                    textState = TextFieldValue(""),
                    onTextChange = {},
                    onSendClick = {},
                    stagedAttachments = emptyList(),
                    onRemoveAttachment = {},
                    onStageAttachment = { _, _ -> },
                    onStageAttachments = { _, _ -> },
                    onAttachmentLimitReached = {},
                    onMissingPickerConfig = {},
                )
            }
        }
        rule.onNode(hasContentDescription("Add attachment")).assertIsDisplayed()
    }

    @Test fun `ChatInputBar renders`() {
        rule.setContent {
            DxTestThemeChat {
                ChatInputBar(
                    textState = TextFieldValue("hello"),
                    onTextChange = {},
                    onSendClick = {},
                    stagedAttachments = emptyList(),
                    onRemoveAttachment = {},
                    onStageAttachment = { _, _ -> },
                    onStageAttachments = { _, _ -> },
                    onAttachmentLimitReached = {},
                    onMissingPickerConfig = {},
                    isSending = false,
                    isStaging = false,
                )
            }
        }
        rule.onNode(hasText("hello")).assertIsDisplayed()
    }

    @Test fun `ChatInputBar staged remove is disabled while sending`() {
        var removeCalls = 0
        val staged =
            listOf(
                StagedAttachment(
                    uri = Uri.parse("content://media/sending"),
                    bytes = byteArrayOf(1, 2, 3),
                    type = MessageType.IMAGE,
                ),
            )
        rule.setContent {
            DxTestThemeChat {
                ChatInputBar(
                    textState = TextFieldValue(""),
                    onTextChange = {},
                    onSendClick = {},
                    stagedAttachments = staged,
                    onRemoveAttachment = { removeCalls++ },
                    onStageAttachment = { _, _ -> },
                    onStageAttachments = { _, _ -> },
                    onAttachmentLimitReached = {},
                    onMissingPickerConfig = {},
                    isSending = true,
                    isStaging = false,
                )
            }
        }
        // The send already captured these bytes: the X must not pretend the
        // item can still be pulled out of the in-flight message.
        rule.onNode(hasContentDescription("Remove attachment")).assertIsNotEnabled()
        rule.onNode(hasContentDescription("Remove attachment")).performTouchInput { click() }
        assertEquals(0, removeCalls)
    }

    @Test fun `RTL MessageBubble no crash`() {
        val msg = MessageEntity(id = "1", chatId = "c", senderId = "me", text = "RTL", timestamp = 0, isFromMe = true)
        rule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                DxTestThemeChat {
                    MessageBubble(
                        message = msg,
                        attachments = emptyList(),
                        peerName = "P",
                        onLongClick = { _ -> },
                        onImageClick = {},
                        onReactionClick = { _: String? -> },
                        onCancelUpload = {},
                    )
                }
            }
        }
        rule.onNodeWithText("RTL").assertIsDisplayed()
    }
}
