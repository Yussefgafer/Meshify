package com.p2p.meshify.core.ui

import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.p2p.meshify.core.ui.components.StagedMediaRow
import com.p2p.meshify.core.ui.model.StagedAttachment
import com.p2p.meshify.domain.model.MessageType
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class StagedMediaRowTest {
    @get:Rule val rule = createComposeRule()

    @Test fun `empty attachments do not render row`() {
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                StagedMediaRow(
                    attachments=emptyList(),
                    onRemoveClick={}
                )
            }
        }
        rule.onNodeWithText("A").assertDoesNotExist()
    }

    @Test fun `image attachment renders thumbnail`() {
        val attachments = listOf(
            StagedAttachment(
                uri=Uri.parse("content://media/img"),
                bytes=byteArrayOf(1, 2, 3),
                type=MessageType.IMAGE
            )
        )
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                StagedMediaRow(
                    attachments=attachments,
                    onRemoveClick={}
                )
            }
        }
    }

    @Test fun `video attachment renders without crash`() {
        val attachments = listOf(
            StagedAttachment(
                uri=Uri.parse("content://media/vid"),
                bytes=byteArrayOf(4, 5, 6),
                type=MessageType.VIDEO
            )
        )
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                StagedMediaRow(
                    attachments=attachments,
                    onRemoveClick={}
                )
            }
        }
    }

    @Test fun `remove tap invokes callback when removal is enabled`() {
        val attachment = StagedAttachment(uri=Uri.parse("content://media/removable"), bytes=byteArrayOf(1), type=MessageType.IMAGE)
        val removed = mutableListOf<String>()
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                StagedMediaRow(
                    attachments=listOf(attachment),
                    onRemoveClick={ removed.add(it) },
                    removeEnabled=true
                )
            }
        }
        rule.onNodeWithContentDescription("Remove attachment").performClick()
        assertEquals(listOf(attachment.id), removed)
    }

    @Test fun `remove tap on the second duplicate passes that entry id`() {
        val uri = Uri.parse("content://media/duplicate")
        val first = StagedAttachment(uri=uri, bytes=byteArrayOf(1), type=MessageType.IMAGE)
        val second = StagedAttachment(uri=uri, bytes=byteArrayOf(2), type=MessageType.IMAGE)
        val removed = mutableListOf<String>()
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                StagedMediaRow(
                    attachments=listOf(first, second),
                    onRemoveClick={ removed.add(it) },
                    removeEnabled=true
                )
            }
        }
        rule.onAllNodesWithContentDescription("Remove attachment")[1].performClick()
        assertEquals(listOf(second.id), removed)
    }

    @Test fun `file attachment renders a file tile preferring fileName over the uri segment`() {
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                StagedMediaRow(
                    attachments=listOf(
                        StagedAttachment(
                            uri=Uri.parse("content://media/report.pdf"),
                            bytes=byteArrayOf(1, 2, 3),
                            type=MessageType.FILE,
                            fileName="Chosen Report.pdf"
                        )
                    ),
                    onRemoveClick={}
                )
            }
        }
        rule.onNodeWithText("Chosen Report.pdf").assertIsDisplayed()
        rule.onNodeWithText("report.pdf").assertDoesNotExist()
    }

    @Test fun `file attachment falls back from blank fileName to uri segment and generic label`() {
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                StagedMediaRow(
                    attachments=listOf(
                        StagedAttachment(
                            uri=Uri.parse("content://media/notes.txt"),
                            bytes=byteArrayOf(1),
                            type=MessageType.FILE,
                            fileName=null
                        ),
                        StagedAttachment(
                            uri=Uri.parse("content://media/doc"),
                            bytes=byteArrayOf(2),
                            type=MessageType.FILE,
                            fileName="  "
                        ),
                        StagedAttachment(
                            uri=Uri.EMPTY,
                            bytes=byteArrayOf(3),
                            type=MessageType.FILE,
                            fileName=""
                        )
                    ),
                    onRemoveClick={}
                )
            }
        }
        rule.onNodeWithText("notes.txt").assertIsDisplayed()
        rule.onNodeWithText("doc").assertIsDisplayed()
        rule.onNodeWithText("Attachment").assertIsDisplayed()
    }

    @Test fun `remove is disabled and inert while sending or staging`() {
        val uri = Uri.parse("content://media/sending")
        var removeCalls = 0
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                StagedMediaRow(
                    attachments=listOf(StagedAttachment(uri=uri, bytes=byteArrayOf(1), type=MessageType.IMAGE)),
                    onRemoveClick={ removeCalls++ },
                    removeEnabled=false
                )
            }
        }
        rule.onNodeWithContentDescription("Remove attachment").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Remove attachment").performTouchInput { click() }
        assertEquals(0, removeCalls)
    }

    @Test fun `multiple attachments show index badge`() {
        val attachments = listOf(
            StagedAttachment(uri=Uri.parse("content://media/1"), bytes=byteArrayOf(1), type=MessageType.IMAGE),
            StagedAttachment(uri=Uri.parse("content://media/2"), bytes=byteArrayOf(2), type=MessageType.IMAGE)
        )
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                StagedMediaRow(
                    attachments=attachments,
                    onRemoveClick={}
                )
            }
        }
        rule.onNodeWithText("2").assertIsDisplayed()
    }
}
