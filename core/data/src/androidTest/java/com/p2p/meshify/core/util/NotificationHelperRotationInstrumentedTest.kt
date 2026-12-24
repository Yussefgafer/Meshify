package com.p2p.meshify.core.util

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.p2p.meshify.testing.android.DeviceCapabilities
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore

/**
 * Rotates the reply key under this library test APK's own UID, which is
 * distinct from the production com.p2p.meshify UID; app-UID rotation is
 * covered separately by ReplyReceiverRotationInstrumentedTest behind an opt-in.
 */
@RunWith(AndroidJUnit4::class)
class NotificationHelperRotationInstrumentedTest {
    private lateinit var context: Context
    private lateinit var helper: NotificationHelper
    private lateinit var preferences: SharedPreferences

    @Before
    fun setUp() {
        DeviceCapabilities.requireApiLevel(26)
        context = ApplicationProvider.getApplicationContext()
        helper = NotificationHelper(context)
        preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        resetReplyKey()
    }

    @After
    fun tearDown() {
        resetReplyKey()
    }

    @Test
    fun agedReplyKey_rotatesAndRejectsPreviousSignature() {
        val rotation = rotateReplyKey()

        assertFalse(helper.verifyReplySignature(CHAT_ID, rotation.oldSignature, rotation.oldTimestamp))
        assertTrue(helper.verifyReplySignature(CHAT_ID, rotation.newSignature, rotation.newTimestamp))
        assertTrue(
            "Rotation must refresh the key timestamp",
            preferences.getLong(KEY_TIMESTAMP_KEY, 0L) >= rotation.newTimestamp,
        )
        assertTrue(keyStoreContains(REPLY_SECRET_KEY_ALIAS))
    }

    @Test
    fun forgedSignatureAfterRotation_isRejected() {
        val rotation = rotateReplyKey()
        val decoded = Base64.decode(rotation.newSignature, Base64.NO_WRAP)
        assertTrue(decoded.isNotEmpty())
        decoded[0] = (decoded[0].toInt() xor 0xFF).toByte()
        val forged = Base64.encodeToString(decoded, Base64.NO_WRAP)

        assertFalse(helper.verifyReplySignature(CHAT_ID, forged, rotation.newTimestamp))
    }

    private fun rotateReplyKey(): Rotation {
        val oldTimestamp = System.currentTimeMillis()
        val oldSignature = helper.generateReplySignature(CHAT_ID, oldTimestamp)
        assertTrue(helper.verifyReplySignature(CHAT_ID, oldSignature, oldTimestamp))

        val agedTimestamp = System.currentTimeMillis() - ROTATION_INTERVAL_MS - 1_000L
        val aged = preferences.edit().putLong(KEY_TIMESTAMP_KEY, agedTimestamp).commit()
        assertTrue("Could not age the reply-key timestamp", aged)

        val newTimestamp = System.currentTimeMillis()
        val newSignature = helper.generateReplySignature(CHAT_ID, newTimestamp)
        return Rotation(oldSignature, oldTimestamp, newSignature, newTimestamp)
    }

    private fun resetReplyKey() {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (keyStore.containsAlias(REPLY_SECRET_KEY_ALIAS)) keyStore.deleteEntry(REPLY_SECRET_KEY_ALIAS)
        val cleared = preferences.edit().clear().commit()
        assertTrue("Could not clear reply-key preferences", cleared)

        val timestamp = System.currentTimeMillis()
        val signature = helper.generateReplySignature(CHAT_ID, timestamp)
        assertTrue("Fresh reply key is not usable", helper.verifyReplySignature(CHAT_ID, signature, timestamp))
        assertTrue(
            "Could not retain a fresh reply-key timestamp",
            preferences.edit().putLong(KEY_TIMESTAMP_KEY, timestamp).commit(),
        )
    }

    private fun keyStoreContains(alias: String): Boolean =
        KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }.containsAlias(alias)

    private data class Rotation(
        val oldSignature: String,
        val oldTimestamp: Long,
        val newSignature: String,
        val newTimestamp: Long,
    )

    private companion object {
        const val PREFS_NAME = "notification_helper"
        const val KEY_TIMESTAMP_KEY = "meshify_key_timestamp"
        const val REPLY_SECRET_KEY_ALIAS = "meshify_reply_key"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val CHAT_ID = "notification-rotation-test-peer"
        const val ROTATION_INTERVAL_MS = 30L * 24 * 60 * 60 * 1000
    }
}
