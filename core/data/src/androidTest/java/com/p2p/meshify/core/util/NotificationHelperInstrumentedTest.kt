package com.p2p.meshify.core.util

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.p2p.meshify.testing.android.DeviceCapabilities
import com.p2p.meshify.testing.android.ReplyKeyTestIsolation
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationHelperInstrumentedTest {
    private lateinit var context: Context
    private lateinit var helper: NotificationHelper
    private lateinit var isolation: ReplyKeyTestIsolation

    @Before
    fun setUp() {
        DeviceCapabilities.requireApiLevel(26)
        context = ApplicationProvider.getApplicationContext()
        isolation = ReplyKeyTestIsolation(context)
        isolation.prepare()
        helper = NotificationHelper(context)
    }

    @After
    fun tearDown() {
        isolation.tearDown()
    }

    @Test
    fun validReplySignature_isAccepted() {
        val timestamp = System.currentTimeMillis()
        val signature = helper.generateReplySignature(CHAT_ID, timestamp)

        assertTrue(helper.verifyReplySignature(CHAT_ID, signature, timestamp))
    }

    @Test
    fun signatureVerification_isIndependentOfTimestampAge() {
        val oldTimestamp = System.currentTimeMillis() - 16 * 60 * 1000L
        val signature = helper.generateReplySignature(CHAT_ID, oldTimestamp)

        assertTrue(helper.verifyReplySignature(CHAT_ID, signature, oldTimestamp))
    }

    @Test
    fun forgedReplySignature_isRejected() {
        val timestamp = System.currentTimeMillis()
        val signature = helper.generateReplySignature(CHAT_ID, timestamp)
        val decoded = Base64.decode(signature, Base64.NO_WRAP)
        assertTrue(decoded.isNotEmpty())
        decoded[0] = (decoded[0].toInt() xor 0xFF).toByte()
        val forged = Base64.encodeToString(decoded, Base64.NO_WRAP)

        assertFalse(helper.verifyReplySignature(CHAT_ID, forged, timestamp))
        assertFalse(helper.verifyReplySignature("another-chat", signature, timestamp))
    }

    private companion object {
        const val CHAT_ID = "notification-helper-test-peer"
    }
}
