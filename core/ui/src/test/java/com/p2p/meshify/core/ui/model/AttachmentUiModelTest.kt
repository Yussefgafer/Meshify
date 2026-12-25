package com.p2p.meshify.core.ui.model

import com.p2p.meshify.domain.model.MessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AttachmentUiModelTest {

    @Test
    fun `all properties are exposed and retained through copy`() {
        val model = AttachmentUiModel(
            id = "attachment-1",
            type = MessageType.IMAGE,
            filePath = "/data/local/attachment-1.jpg"
        )

        val copy = model.copy(filePath = "/data/local/attachment-1-copy.jpg")

        assertEquals("attachment-1", copy.id)
        assertEquals(MessageType.IMAGE, copy.type)
        assertEquals("/data/local/attachment-1-copy.jpg", copy.filePath)
    }

    @Test
    fun `stored album name strips exactly one internal prefix`() {
        assertEquals(
            "received_photo_final.jpg",
            displayNameFromStoredPath("/data/media/received_album_g_0_received_photo_final.jpg"),
        )
        assertEquals(
            "sent_report_final.pdf",
            displayNameFromStoredPath("sent_album_abc_12_sent_report_final.pdf"),
        )
    }

    @Test
    fun `stored single name strips exactly one internal prefix`() {
        assertEquals(
            "received_album_q_0_doc.txt",
            displayNameFromStoredPath("received_xyz_received_album_q_0_doc.txt"),
        )
    }

    @Test
    fun `name without a known prefix is returned unchanged`() {
        assertEquals("photo.jpg", displayNameFromStoredPath("/data/media/photo.jpg"))
        assertEquals("my_received_photo.jpg", displayNameFromStoredPath("my_received_photo.jpg"))
    }

    @Test
    fun `different ids are not equal`() {
        val a = AttachmentUiModel("a", MessageType.TEXT, "/a.txt")
        val b = AttachmentUiModel("b", MessageType.TEXT, "/a.txt")

        assertNotEquals(a, b)
    }
}
