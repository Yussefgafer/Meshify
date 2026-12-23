package com.p2p.meshify.feature.chat

import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.feature.chat.components.MediaPickerConfig
import com.p2p.meshify.feature.chat.components.VisualMediaLaunch
import com.p2p.meshify.feature.chat.components.imagePickerConfig
import com.p2p.meshify.feature.chat.components.mediaPickerConfigForKey
import com.p2p.meshify.feature.chat.components.mediaPickerConfigKey
import com.p2p.meshify.feature.chat.components.remainingAttachmentSlots
import com.p2p.meshify.feature.chat.components.stagePickedVisualMedia
import com.p2p.meshify.feature.chat.components.stagePickedVisualMediaForPendingConfig
import com.p2p.meshify.feature.chat.components.toRequest
import com.p2p.meshify.feature.chat.components.videoPickerConfig
import com.p2p.meshify.feature.chat.components.visualMediaLaunch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Covers the Photo Picker routing and staging mapping in ChatInputBar. The
 * system picker activity itself cannot run under Robolectric, so these tests
 * exercise the launch routing (by free staging slots), the request building,
 * and the result-to-batch-callback mapping that the launchers delegate to.
 * Against the previous GetContent launchers a picker result could stage at
 * most one URI; the multi-select tests below pin the new behavior.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatInputBarPickerTest {
    private fun uri(path: String): Uri = Uri.parse("content://media/$path")

    @Test
    fun `picker configs pair each MessageType with its VisualMediaType`() {
        assertEquals(MessageType.IMAGE, imagePickerConfig.messageType)
        assertEquals(ActivityResultContracts.PickVisualMedia.ImageOnly, imagePickerConfig.visualMediaType)
        assertEquals(MessageType.VIDEO, videoPickerConfig.messageType)
        assertEquals(ActivityResultContracts.PickVisualMedia.VideoOnly, videoPickerConfig.visualMediaType)
    }

    @Test
    fun `remainingAttachmentSlots subtracts staged count and floors at zero`() {
        assertEquals(MAX_STAGED_ATTACHMENTS, remainingAttachmentSlots(0))
        assertEquals(MAX_STAGED_ATTACHMENTS - 3, remainingAttachmentSlots(3))
        assertEquals(0, remainingAttachmentSlots(MAX_STAGED_ATTACHMENTS))
        assertEquals(0, remainingAttachmentSlots(MAX_STAGED_ATTACHMENTS + 5))
    }

    @Test
    fun `visualMediaLaunch routes to None when no slot is free`() {
        assertEquals(VisualMediaLaunch.None, visualMediaLaunch(imagePickerConfig, MAX_STAGED_ATTACHMENTS))
        assertEquals(VisualMediaLaunch.None, visualMediaLaunch(videoPickerConfig, MAX_STAGED_ATTACHMENTS + 2))
    }

    @Test
    fun `visualMediaLaunch routes to Single when exactly one slot is free`() {
        val launch = visualMediaLaunch(imagePickerConfig, MAX_STAGED_ATTACHMENTS - 1)

        assertEquals(VisualMediaLaunch.Single(imagePickerConfig), launch)
    }

    @Test
    fun `visualMediaLaunch routes to Multiple capped at the free slots`() {
        val launch = visualMediaLaunch(videoPickerConfig, stagedCount = 3)

        assertEquals(
            VisualMediaLaunch.Multiple(videoPickerConfig, MAX_STAGED_ATTACHMENTS - 3),
            launch,
        )
    }

    @Test
    fun `visualMediaLaunch routes to Multiple with the full cap when nothing is staged`() {
        val launch = visualMediaLaunch(imagePickerConfig, stagedCount = 0)

        assertEquals(VisualMediaLaunch.Multiple(imagePickerConfig, MAX_STAGED_ATTACHMENTS), launch)
    }

    @Test
    fun `toRequest builds an ordered image-only request for a multiple launch`() {
        val request = visualMediaLaunch(imagePickerConfig, stagedCount = 3).toRequest()

        assertEquals(ActivityResultContracts.PickVisualMedia.ImageOnly, request.mediaType)
        assertEquals(MAX_STAGED_ATTACHMENTS - 3, request.maxItems)
        assertTrue(request.isOrderedSelection)
    }

    @Test
    fun `toRequest builds an ordered video-only request for a single launch`() {
        val request = visualMediaLaunch(videoPickerConfig, MAX_STAGED_ATTACHMENTS - 1).toRequest()

        assertEquals(ActivityResultContracts.PickVisualMedia.VideoOnly, request.mediaType)
        assertEquals(1, request.maxItems)
        assertTrue(request.isOrderedSelection)
    }

    @Test
    fun `stagePickedVisualMediaForPendingConfig stages with the pending config type`() {
        val uris = listOf(uri("image/1"), uri("image/2"))
        var batchUris: List<Uri>? = null
        var batchType: MessageType? = null
        var missingCalls = 0

        // The pending config is what the click stored, so even a callback
        // shared across launchers reports that config's type.
        stagePickedVisualMediaForPendingConfig(uris, videoPickerConfig, { picked, type ->
            batchUris = picked
            batchType = type
        }, { missingCalls++ })

        assertEquals(uris, batchUris)
        assertEquals(MessageType.VIDEO, batchType)
        assertEquals(0, missingCalls)
    }

    @Test
    fun `stagePickedVisualMediaForPendingConfig surfaces feedback and stages nothing without a config`() {
        var calls = 0
        var missingCalls = 0

        stagePickedVisualMediaForPendingConfig(listOf(uri("image/1")), null, { _, _ -> calls++ }, { missingCalls++ })

        assertEquals(0, calls)
        assertEquals(1, missingCalls)
    }

    @Test
    fun `stagePickedVisualMediaForPendingConfig stays silent for a cancelled result without a config`() {
        var calls = 0
        var missingCalls = 0

        stagePickedVisualMediaForPendingConfig(emptyList(), null, { _, _ -> calls++ }, { missingCalls++ })

        assertEquals(0, calls)
        assertEquals(0, missingCalls)
    }

    @Test
    fun `media picker config key round-trips through the saveable string form`() {
        // The pending config is held as this key in rememberSaveable state, so
        // a round-trip here is what survives rotation/process death.
        assertEquals(imagePickerConfig, mediaPickerConfigForKey(mediaPickerConfigKey(imagePickerConfig)))
        assertEquals(videoPickerConfig, mediaPickerConfigForKey(mediaPickerConfigKey(videoPickerConfig)))
    }

    @Test
    fun `media picker config key resolves missing and unknown keys to null`() {
        assertEquals(null, mediaPickerConfigForKey(null))
        assertEquals(null, mediaPickerConfigForKey(""))
        assertEquals(null, mediaPickerConfigForKey("bogus"))
        assertEquals(null, mediaPickerConfigForKey("IMAGE:UNKNOWN"))
        assertEquals(null, mediaPickerConfigForKey("UNKNOWN:IMAGE_ONLY"))
    }

    @Test
    fun `stagePickedVisualMedia does not invoke the batch callback for an empty or cancelled result`() {
        var calls = 0

        stagePickedVisualMedia(emptyList(), MessageType.IMAGE) { _, _ -> calls++ }

        assertEquals(0, calls)
    }

    @Test
    fun `stagePickedVisualMedia hands every picked image to the batch callback in selection order`() {
        val uris = listOf(uri("image/1"), uri("image/2"), uri("image/3"))
        var batchUris: List<Uri>? = null
        var batchType: MessageType? = null

        stagePickedVisualMedia(uris, MessageType.IMAGE) { picked, type ->
            batchUris = picked
            batchType = type
        }

        assertEquals(uris, batchUris)
        assertEquals(MessageType.IMAGE, batchType)
    }

    @Test
    fun `stagePickedVisualMedia hands picked videos to the batch callback as VIDEO`() {
        val uris = listOf(uri("video/1"), uri("video/2"))
        var batchUris: List<Uri>? = null
        var batchType: MessageType? = null

        stagePickedVisualMedia(uris, MessageType.VIDEO) { picked, type ->
            batchUris = picked
            batchType = type
        }

        assertEquals(uris, batchUris)
        assertEquals(MessageType.VIDEO, batchType)
    }

    @Test
    fun `stagePickedVisualMedia passes the full list through so the batch callback owns the cap`() {
        val uris = listOf(uri("image/1"), uri("image/2"), uri("image/3"))
        var batchUris: List<Uri>? = null

        stagePickedVisualMedia(uris, imagePickerConfig.messageType) { picked, _ -> batchUris = picked }

        assertEquals(uris, batchUris)
    }

    @Test
    fun `stagePickedVisualMedia preserves duplicates like the staging path`() {
        val picked = uri("image/duplicate")
        var batchUris: List<Uri>? = null

        stagePickedVisualMedia(listOf(picked, picked), MessageType.IMAGE) { uris, _ -> batchUris = uris }

        assertEquals(2, batchUris?.size)
        assertSame(picked, batchUris?.get(0))
        assertSame(picked, batchUris?.get(1))
    }

    @Test
    fun `custom config keeps MessageType and VisualMediaType paired`() {
        val config =
            MediaPickerConfig(
                MessageType.IMAGE,
                ActivityResultContracts.PickVisualMedia.ImageAndVideo,
            )

        val launch = visualMediaLaunch(config, stagedCount = 0)

        assertEquals(VisualMediaLaunch.Multiple(config, MAX_STAGED_ATTACHMENTS), launch)
        assertEquals(MessageType.IMAGE, (launch as VisualMediaLaunch.Multiple).config.messageType)
    }
}
