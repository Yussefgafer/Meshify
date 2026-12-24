package com.p2p.meshify.receivers

import android.content.Context
import android.content.Intent
import android.util.Base64
import androidx.core.app.NotificationManagerCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.testing.android.DeviceCapabilities
import com.p2p.meshify.testing.android.ReplyKeyTestIsolation
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReplyReceiverInstrumentedTest {
    private lateinit var context: Context
    private lateinit var isolation: ReplyKeyTestIsolation
    private lateinit var receiver: ReplyReceiver
    private lateinit var errors: MutableList<String>

    @Before
    fun setUp() {
        DeviceCapabilities.requireApiLevel(26)
        context = ApplicationProvider.getApplicationContext()
        isolation = ReplyKeyTestIsolation(context)
        isolation.prepare()
        receiver = ReplyReceiver()
        receiver.notificationHelperFactory = { NotificationHelper(context) }
        errors = mutableListOf()
        receiver.errorNotificationSink = { _, error -> errors += error }

        val notificationManager = mockk<NotificationManagerCompat>(relaxed = true)
        mockkStatic(NotificationManagerCompat::class)
        every { NotificationManagerCompat.from(any()) } returns notificationManager
    }

    @After
    fun tearDown() {
        unmockkStatic(NotificationManagerCompat::class)
        isolation.tearDown()
    }

    @Test
    fun replayOldTimestamp_isRejected() {
        val helper = NotificationHelper(context)
        val timestamp = System.currentTimeMillis() - 16 * 60 * 1000L
        val signature = helper.generateReplySignature(CHAT_ID, timestamp)

        receiver.onReceive(context, replyIntent(signature, timestamp))

        assertEquals(listOf(context.getString(R.string.error_reply_expired)), errors)
    }

    @Test
    fun forgedSignature_isRejectedBeforeTimestampValidation() {
        val helper = NotificationHelper(context)
        val timestamp = System.currentTimeMillis()
        val signature = helper.generateReplySignature(CHAT_ID, timestamp)
        val decoded = Base64.decode(signature, Base64.NO_WRAP)
        assertTrue(decoded.isNotEmpty())
        decoded[0] = (decoded[0].toInt() xor 0xFF).toByte()
        val forged = Base64.encodeToString(decoded, Base64.NO_WRAP)

        receiver.onReceive(context, replyIntent(forged, timestamp))

        assertEquals(listOf(context.getString(R.string.error_reply_not_authorized)), errors)
    }

    private fun replyIntent(
        signature: String,
        timestamp: Long,
    ): Intent =
        Intent("com.p2p.meshify.REPLY_ACTION").apply {
            putExtra("chat_id", CHAT_ID)
            putExtra("signature", signature)
            putExtra("timestamp", timestamp)
        }

    private companion object {
        const val CHAT_ID = "reply-receiver-test-peer"
    }
}
