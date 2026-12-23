package com.p2p.meshify.core.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.input.TextFieldValue
import com.p2p.meshify.core.ui.components.MediaStagingChatInput
import com.p2p.meshify.core.ui.hooks.HapticPattern
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaStagingChatInputTest {
    @get:Rule val rule = createComposeRule()

    @Test fun `shows message placeholder when empty and no attachments`() {
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue(""),
                    onTextChange = {},
                    onSendClick = {},
                    onGalleryClick = {},
                    onVideoClick = {},
                    hasAttachments = false,
                )
            }
        }
        rule.onNodeWithText("Type a message…").assertIsDisplayed()
        rule.onNodeWithText("Add a caption…").assertDoesNotExist()
    }

    @Test fun `placeholder hidden when text present`() {
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue("hello"),
                    onTextChange = {},
                    onSendClick = {},
                    onGalleryClick = {},
                    onVideoClick = {},
                    hasAttachments = false,
                )
            }
        }
        rule.onNodeWithText("Type a message…").assertDoesNotExist()
        rule.onNodeWithText("Add a caption…").assertDoesNotExist()
    }

    @Test fun `shows caption placeholder when empty and hasAttachments`() {
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue(""),
                    onTextChange = {},
                    onSendClick = {},
                    onGalleryClick = {},
                    onVideoClick = {},
                    hasAttachments = true,
                )
            }
        }
        rule.onNodeWithText("Add a caption…").assertIsDisplayed()
        rule.onNodeWithText("Type a message…").assertDoesNotExist()
    }

    @Test fun `placeholder hidden when text present and hasAttachments`() {
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue("hello"),
                    onTextChange = {},
                    onSendClick = {},
                    onGalleryClick = {},
                    onVideoClick = {},
                    hasAttachments = true,
                )
            }
        }
        rule.onNodeWithText("Type a message…").assertDoesNotExist()
        rule.onNodeWithText("Add a caption…").assertDoesNotExist()
    }

    @Test fun `shows message placeholder when whitespace only and no attachments`() {
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue("   "),
                    onTextChange = {},
                    onSendClick = {},
                    onGalleryClick = {},
                    onVideoClick = {},
                    hasAttachments = false,
                )
            }
        }
        rule.onNodeWithText("Type a message…").assertIsDisplayed()
        rule.onNodeWithText("Add a caption…").assertDoesNotExist()
    }

    @Test fun `shows caption placeholder when whitespace only and hasAttachments`() {
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue("   "),
                    onTextChange = {},
                    onSendClick = {},
                    onGalleryClick = {},
                    onVideoClick = {},
                    hasAttachments = true,
                )
            }
        }
        rule.onNodeWithText("Add a caption…").assertIsDisplayed()
        rule.onNodeWithText("Type a message…").assertDoesNotExist()
    }

    @Test fun `renders gallery video file and send buttons by contentDescription`() {
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue(""),
                    onTextChange = {},
                    onSendClick = {},
                    onGalleryClick = {},
                    onVideoClick = {},
                    onFileClick = {},
                )
            }
        }
        rule.onNodeWithContentDescription("Add attachment").assertIsDisplayed()
        rule.onNodeWithContentDescription("Send").assertIsDisplayed()
        rule.onNodeWithContentDescription("Add attachment").performClick()
        rule.onNodeWithContentDescription("Gallery").assertIsDisplayed()
        rule.onNodeWithContentDescription("Video").assertIsDisplayed()
        rule.onNodeWithContentDescription("File").assertIsDisplayed()
    }

    @Test fun `gallery click triggers callback and haptic Pop`() {
        val fake = FakePremiumHaptics()
        var galleryClicked = false
        rule.setContent {
            DxTestThemeWithFake(fake = fake, dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue(""),
                    onTextChange = {},
                    onSendClick = {},
                    onGalleryClick = { galleryClicked = true },
                    onVideoClick = {},
                )
            }
        }
        rule.onNodeWithContentDescription("Add attachment").performClick()
        rule.onNodeWithContentDescription("Gallery").performClick()
        assertTrue(galleryClicked)
        assertTrue(fake.calls.contains(HapticPattern.Pop))
    }

    @Test fun `video click triggers callback and haptic Pop`() {
        val fake = FakePremiumHaptics()
        var videoClicked = false
        rule.setContent {
            DxTestThemeWithFake(fake = fake, dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue(""),
                    onTextChange = {},
                    onSendClick = {},
                    onGalleryClick = {},
                    onVideoClick = { videoClicked = true },
                )
            }
        }
        rule.onNodeWithContentDescription("Add attachment").performClick()
        rule.onNodeWithContentDescription("Video").performClick()
        assertTrue(videoClicked)
        assertTrue(fake.calls.contains(HapticPattern.Pop))
    }

    @Test fun `file click triggers callback and haptic Pop`() {
        val fake = FakePremiumHaptics()
        var fileClicked = false
        rule.setContent {
            DxTestThemeWithFake(fake = fake, dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue(""),
                    onTextChange = {},
                    onSendClick = {},
                    onGalleryClick = {},
                    onVideoClick = {},
                    onFileClick = { fileClicked = true },
                )
            }
        }
        rule.onNodeWithContentDescription("Add attachment").performClick()
        rule.onNodeWithContentDescription("File").performClick()
        assertTrue(fileClicked)
        assertTrue(fake.calls.contains(HapticPattern.Pop))
    }

    @Test fun `send click triggers when has text content`() {
        val fake = FakePremiumHaptics()
        var sendClicked = false
        rule.setContent {
            DxTestThemeWithFake(fake = fake, dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue("hi"),
                    onTextChange = {},
                    onSendClick = { sendClicked = true },
                    onGalleryClick = {},
                    onVideoClick = {},
                )
            }
        }
        rule.onNodeWithContentDescription("Send").performClick()
        assertTrue(sendClicked)
        assertTrue(fake.calls.contains(HapticPattern.Send))
    }

    @Test fun `send click does nothing when empty and no attachments`() {
        val fake = FakePremiumHaptics()
        var sendClicked = false
        rule.setContent {
            DxTestThemeWithFake(fake = fake, dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue(""),
                    onTextChange = {},
                    onSendClick = { sendClicked = true },
                    onGalleryClick = {},
                    onVideoClick = {},
                    hasAttachments = false,
                )
            }
        }
        rule.onNodeWithContentDescription("Send").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Send").performTouchInput { click() }
        assertTrue(!sendClicked)
        assertTrue(!fake.calls.contains(HapticPattern.Send))
    }

    @Test fun `send click triggers when hasAttachments even if text empty`() {
        var sendClicked = false
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue(""),
                    onTextChange = {},
                    onSendClick = { sendClicked = true },
                    onGalleryClick = {},
                    onVideoClick = {},
                    hasAttachments = true,
                )
            }
        }
        rule.onNodeWithContentDescription("Send").performClick()
        assertTrue(sendClicked)
    }

    @Test fun `send disabled when sendEnabled is false`() {
        var sendClicked = false
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue("hi"),
                    onTextChange = {},
                    onSendClick = { sendClicked = true },
                    onGalleryClick = {},
                    onVideoClick = {},
                    sendEnabled = false,
                )
            }
        }
        rule.onNodeWithContentDescription("Send").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Send").performTouchInput { click() }
        assertTrue(!sendClicked)
    }

    @Test fun `send disabled when isSending`() {
        var sendClicked = false
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue("hi"),
                    onTextChange = {},
                    onSendClick = { sendClicked = true },
                    onGalleryClick = {},
                    onVideoClick = {},
                    isSending = true,
                )
            }
        }
        // When isSending, Send icon is replaced by the MD3E LoadingIndicator — no Send node exists.
        rule.onNodeWithContentDescription("Send").assertDoesNotExist()
        assertTrue(!sendClicked)
    }

    @Test fun `whitespace-only text does not enable send`() {
        var sendClicked = false
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue("   "),
                    onTextChange = {},
                    onSendClick = { sendClicked = true },
                    onGalleryClick = {},
                    onVideoClick = {},
                )
            }
        }
        rule.onNodeWithContentDescription("Send").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Send").performTouchInput { click() }
        assertTrue(!sendClicked)
    }

    @Test fun `send disabled and does nothing while staging`() {
        var sendClicked = false
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue("hi"),
                    onTextChange = {},
                    onSendClick = { sendClicked = true },
                    onGalleryClick = {},
                    onVideoClick = {},
                    isStaging = true,
                )
            }
        }
        rule.onNodeWithContentDescription("Send").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Send").performTouchInput { click() }
        assertTrue(!sendClicked)
    }

    @Test fun `attach disabled while staging`() {
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue(""),
                    onTextChange = {},
                    onSendClick = {},
                    onGalleryClick = {},
                    onVideoClick = {},
                    isStaging = true,
                )
            }
        }
        rule.onNodeWithContentDescription("Add attachment").assertIsNotEnabled()
    }

    @Test fun `text field reflects provided value`() {
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue("Meshify"),
                    onTextChange = {},
                    onSendClick = {},
                    onGalleryClick = {},
                    onVideoClick = {},
                )
            }
        }
        rule.onNodeWithText("Meshify").assertIsDisplayed()
    }

    @Test fun `isSending shows progress and hides send icon behavior`() {
        // isSending renders LoadingIndicator instead of Send icon, but contentDescription Send still present?
        // Verify composable mounts without crash and send not clickable
        var sendClicked = false
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MediaStagingChatInput(
                    textState = TextFieldValue("hi"),
                    onTextChange = {},
                    onSendClick = { sendClicked = true },
                    onGalleryClick = {},
                    onVideoClick = {},
                    isSending = true,
                )
            }
        }
        // Should not fire on click
        rule.onNodeWithContentDescription("Send").assertDoesNotExist() // when isSending, Send icon replaced by progress
        // So the test verifies that Send contentDescription is gone during sending
        assertTrue(!sendClicked)
    }
}
