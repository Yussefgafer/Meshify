package com.p2p.meshify.core.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.p2p.meshify.core.ui.components.AlbumMediaGrid
import com.p2p.meshify.core.ui.model.AttachmentUiModel
import com.p2p.meshify.domain.model.MessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class AlbumMediaGridTest {
    @get:Rule val rule = createComposeRule()

    @Test fun `empty attachments render caption only`() {
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                AlbumMediaGrid(
                    attachments=emptyList(),
                    caption="Holiday",
                    onImageClick={}
                )
            }
        }
        rule.onNodeWithText("Holiday").assertIsDisplayed()
    }

    @Test fun `image attachment renders without crash`() {
        val attachments = listOf(
            AttachmentUiModel(id="1", type=MessageType.IMAGE, filePath="/data/img.jpg")
        )
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                AlbumMediaGrid(
                    attachments=attachments,
                    caption=null,
                    onImageClick={}
                )
            }
        }
    }

    @Test fun `video attachment renders without crash`() {
        val attachments = listOf(
            AttachmentUiModel(id="v1", type=MessageType.VIDEO, filePath="/data/vid.mp4")
        )
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                AlbumMediaGrid(
                    attachments=attachments,
                    caption=null,
                    onImageClick={}
                )
            }
        }
    }

    @Test fun `mixed attachments render without crash`() {
        val attachments = listOf(
            AttachmentUiModel(id="1", type=MessageType.IMAGE, filePath="/data/a.jpg"),
            AttachmentUiModel(id="2", type=MessageType.VIDEO, filePath="/data/b.mp4"),
            AttachmentUiModel(id="3", type=MessageType.IMAGE, filePath="/data/c.jpg")
        )
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                AlbumMediaGrid(
                    attachments=attachments,
                    caption="Trip",
                    onImageClick={}
                )
            }
        }
        rule.onNodeWithText("Trip").assertIsDisplayed()
    }

    @Test fun `video tap routes to video handler not image handler`() {
        val imageClicks = mutableListOf<String>()
        val videoClicks = mutableListOf<String>()
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                AlbumMediaGrid(
                    attachments=listOf(
                        AttachmentUiModel(id="v1", type=MessageType.VIDEO, filePath="/data/vid.mp4")
                    ),
                    caption=null,
                    onImageClick={ imageClicks.add(it) },
                    onVideoClick={ videoClicks.add(it) }
                )
            }
        }
        rule.onAllNodes(hasClickAction()).onFirst().performClick()
        assertEquals(listOf("/data/vid.mp4"), videoClicks)
        assertTrue("video must never open the image viewer", imageClicks.isEmpty())
    }

    @Test fun `file attachment renders name and routes tap to file handler`() {
        val fileClicks = mutableListOf<String>()
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                AlbumMediaGrid(
                    attachments=listOf(
                        AttachmentUiModel(
                            id="f1",
                            type=MessageType.FILE,
                            filePath="/data/received_x_notes.txt",
                            fileName="meshify-test-doc.txt",
                            fileSizeBytes=45L
                        )
                    ),
                    caption=null,
                    onImageClick={},
                    onFileClick={ fileClicks.add(it) }
                )
            }
        }
        rule.onNodeWithText("meshify-test-doc.txt").assertIsDisplayed()
        rule.onAllNodes(hasClickAction()).onFirst().performClick()
        assertEquals(listOf("/data/received_x_notes.txt"), fileClicks)
    }

    @Test fun `missing attachment renders placeholder without click target`() {
        val clicks = mutableListOf<String>()
        rule.setContent {
            DxTestTheme(dynamicColor=false) {
                AlbumMediaGrid(
                    attachments=listOf(
                        AttachmentUiModel(
                            id="gone",
                            type=MessageType.IMAGE,
                            filePath="/data/gone.jpg",
                            available=false
                        )
                    ),
                    caption=null,
                    onImageClick={ clicks.add(it) }
                )
            }
        }
        rule.onNodeWithText("Media file not found").assertIsDisplayed()
        rule.onAllNodes(hasClickAction()).assertCountEquals(0)
        assertTrue(clicks.isEmpty())
    }
}
