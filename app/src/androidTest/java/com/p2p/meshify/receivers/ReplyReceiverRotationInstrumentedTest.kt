package com.p2p.meshify.receivers

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.core.app.NotificationManagerCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.testing.android.DeviceCapabilities
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore

/**
 * Rotates the production reply key on the app UID. Requires the instrumentation
 * argument {@code allow_destructive_identity_tests=true}; without the opt-in,
 * all tests are skipped via [Assume] and the reply key and preferences are untouched.
 */
@RunWith(AndroidJUnit4::class)
class ReplyReceiverRotationInstrumentedTest {
    private lateinit var context: Context
    private lateinit var preferences: SharedPreferences
    private lateinit var receiver: ReplyReceiver
    private lateinit var errors: MutableList<String>
    private var destructiveOptIn = false

    @Before
    fun setUp() {
        destructiveOptIn = InstrumentationRegistry.getArguments().getString(OPT_IN_ARGUMENT) == "true"
        Assume.assumeTrue(
            "Destructive reply-key tests require -e $OPT_IN_ARGUMENT=true; " +
                "refusing to rotate or delete the production reply key without explicit opt-in",
            destructiveOptIn,
        )
        DeviceCapabilities.requireApiLevel(26)
        context = ApplicationProvider.getApplicationContext()
        preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        receiver = ReplyReceiver()
        receiver.notificationHelperFactory = { NotificationHelper(context) }
        errors = mutableListOf()
        receiver.errorNotificationSink = { _, error -> errors += error }

        val notificationManager = mockk<NotificationManagerCompat>(relaxed = true)
        mockkStatic(NotificationManagerCompat::class)
        every { NotificationManagerCompat.from(any()) } returns notificationManager
        resetReplyKey()
    }

    @After
    fun tearDown() {
        unmockkStatic(NotificationManagerCompat::class)
        if (destructiveOptIn) resetReplyKey()
    }

    @Test
    fun replayOldTimestampAfterRotation_isRejected() {
        rotateReplyKey()
        val helper = NotificationHelper(context)
        val oldTimestamp = System.currentTimeMillis() - 16 * 60 * 1000L
        val signature = helper.generateReplySignature(CHAT_ID, oldTimestamp)

        receiver.onReceive(context, replyIntent(signature, oldTimestamp))

        assertEquals(listOf(context.getString(R.string.error_reply_expired)), errors)
    }

    private fun rotateReplyKey() {
        val helper = NotificationHelper(context)
        val oldTimestamp = System.currentTimeMillis()
        val oldSignature = helper.generateReplySignature(CHAT_ID, oldTimestamp)
        assertTrue(helper.verifyReplySignature(CHAT_ID, oldSignature, oldTimestamp))

        val agedTimestamp = System.currentTimeMillis() - ROTATION_INTERVAL_MS - 1_000L
        val aged = preferences.edit().putLong(KEY_TIMESTAMP_KEY, agedTimestamp).commit()
        assertTrue("Could not age the reply-key timestamp", aged)

        val newTimestamp = System.currentTimeMillis()
        val newSignature = helper.generateReplySignature(CHAT_ID, newTimestamp)
        assertFalse(helper.verifyReplySignature(CHAT_ID, oldSignature, oldTimestamp))
        assertTrue(helper.verifyReplySignature(CHAT_ID, newSignature, newTimestamp))
    }

    private fun resetReplyKey() {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (keyStore.containsAlias(REPLY_SECRET_KEY_ALIAS)) keyStore.deleteEntry(REPLY_SECRET_KEY_ALIAS)
        val cleared = preferences.edit().clear().commit()
        assertTrue("Could not clear reply-key preferences", cleared)

        val helper = NotificationHelper(context)
        val timestamp = System.currentTimeMillis()
        val signature = helper.generateReplySignature(CHAT_ID, timestamp)
        assertTrue("Fresh reply key is not usable", helper.verifyReplySignature(CHAT_ID, signature, timestamp))
        assertTrue(
            "Could not retain a fresh reply-key timestamp",
            preferences.edit().putLong(KEY_TIMESTAMP_KEY, timestamp).commit(),
        )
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
        const val OPT_IN_ARGUMENT = "allow_destructive_identity_tests"
        const val PREFS_NAME = "notification_helper"
        const val KEY_TIMESTAMP_KEY = "meshify_key_timestamp"
        const val REPLY_SECRET_KEY_ALIAS = "meshify_reply_key"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val CHAT_ID = "reply-rotation-receiver-test-peer"
        const val ROTATION_INTERVAL_MS = 30L * 24 * 60 * 60 * 1000
    }
}
